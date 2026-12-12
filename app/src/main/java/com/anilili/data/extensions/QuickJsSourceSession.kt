package com.anilili.data.extensions

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.concurrent.Executors
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal enum class SourceMethod(val function: String, val fallback: String? = null) {
    INFO("getInfo"), SETTINGS("getSettings"), HOME("getHome"), HOME_PAGE("getHomePage"),
    POPULAR("popular"), SEARCH("search"), DETAIL("getDetail"), EPISODES("getEpisodes", "getChapters"),
    STREAMS("getVideoSources"), PAGES("getPages"), CHAPTERS("getChapters", "getEpisodes"),
    TEXT("getText", "getChapterContent");

    val capability: String? get() = when (this) {
        INFO -> null
        SETTINGS -> "settings"
        HOME, HOME_PAGE, POPULAR, SEARCH -> "search"
        DETAIL -> "detail"
        EPISODES -> "episodes"
        STREAMS -> "streams"
        PAGES -> "pages"
        CHAPTERS -> "chapters"
        TEXT -> "text"
    }
}

internal class SourceMethodUnavailable(val method: SourceMethod) : IllegalStateException("Source method unavailable: ${method.function}")

internal fun interface QuickJsSourceHost : java.io.Closeable {
    suspend operator fun invoke(method: String, arguments: JsonElement): JsonElement
    override fun close() = Unit
}

/** Create off main after publisher/package approval. The broker belongs to that source, never JS __src. */
internal class QuickJsSourceSession(
    private val source: ExtensionPackage,
    code: ByteArray,
    private val bootstrap: String,
    settings: JsonObject = JsonObject(emptyMap()),
    private val host: QuickJsSourceHost,
) {
    private val script: String
    private val settingsText = settings.toString()
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "AnilifeSource").apply { isDaemon = true } }
    private val mutex = Mutex()
    @Volatile private var vm: QuickJsVm? = null
    @Volatile private var operation: Job? = null
    @Volatile private var closed = false
    private var loaded = false

    init {
        require(EXTENSION_ID.matches(source.sourceId))
        val snapshot = code.copyOf()
        ExtensionFeedVerifier.verifyArtifact(snapshot, source.code)
        script = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(snapshot)).toString()
        require(Charsets.UTF_8.newEncoder().canEncode(settingsText) && settingsText.toByteArray(Charsets.UTF_8).size <= 32768)
    }

    suspend fun call(method: SourceMethod, arguments: JsonArray = JsonArray(emptyList()), timeoutMillis: Int = 15_000): JsonElement =
        withContext(Dispatchers.Default) {
            require(timeoutMillis in 1..60_000)
            mutex.withLock {
                check(!closed) { "Source session is closed" }
                if (method.capability?.let { it !in source.capabilities } == true) throw SourceMethodUnavailable(method)
                coroutineScope {
                    operation = currentCoroutineContext().job
                    try {
                        check(!closed) { "Source session is closed" }
                        withTimeout(timeoutMillis.toLong()) {
                            if (!loaded) {
                                onWorker { vm = QuickJsVm() }
                                execute(bootstrap, timeoutMillis)
                                execute(configuration(), timeoutMillis)
                                execute(script, timeoutMillis)
                                execute(registration(), timeoutMillis)
                                loaded = true
                            }
                            val result = execute(invocation(method, arguments), timeoutMillis).jsonObject
                            if (result["missing"] == JsonPrimitive(true)) throw SourceMethodUnavailable(method)
                            result.getValue("value")
                        }
                    } catch (failure: Throwable) {
                        if (failure !is SourceMethodUnavailable) withContext(NonCancellable) { onWorker { retire() } }
                        throw failure
                    } finally {
                        operation = null
                    }
                }
            }
        }

    suspend fun close() {
        closed = true
        operation?.cancel()
        vm?.interrupt()
        withContext(NonCancellable) {
            mutex.withLock {
                if (!worker.isShutdown) {
                    onWorker { retire() }
                    try { host.close() } finally { worker.shutdown() }
                }
            }
        }
    }

    private fun retire() {
        vm?.close()
        vm = null
        loaded = false
    }

    private suspend fun <T> onWorker(block: () -> T): T = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { vm?.interrupt() }
        worker.execute {
            if (continuation.isActive) try {
                continuation.resume(block())
            } catch (failure: Throwable) {
                continuation.resumeWithException(failure)
            }
        }
    }

    private data class Reply(val id: Int, val value: JsonElement, val rejected: Boolean)

    private suspend fun execute(code: String, timeoutMillis: Int): JsonElement = coroutineScope {
        val replies = Channel<Reply>(32)
        val owner = this
        val sharedReads = ConcurrentHashMap<JsonObject, Deferred<Result<JsonElement>>>()
        try {
            onWorker { requireNotNull(vm).begin(code, timeoutMillis) }
            while (true) {
                ensureActive()
                when (val step = onWorker { requireNotNull(vm).step() }) {
                    is QuickJsStep.Complete -> return@coroutineScope step.value
                    is QuickJsStep.Pending -> for (request in step.requests) launch(start = CoroutineStart.UNDISPATCHED) {
                        val reply = try {
                            require(request.method in setOf("fetch", "crypto", "timer", "timerCancel"))
                            val bound = JsonObject(request.arguments.jsonObject + ("__src" to JsonPrimitive(source.sourceId)))
                            val value = if (request.method == "fetch" &&
                                (bound["method"]?.jsonPrimitive?.contentOrNull ?: "GET") in setOf("GET", "HEAD")) {
                                // Share only active reads in this operation; headers and all options remain in the key.
                                val key = JsonObject(bound.filterKeys { it != "id" })
                                val flight = synchronized(sharedReads) {
                                    sharedReads[key]?.takeUnless { it.isCompleted } ?: owner.async(start = CoroutineStart.LAZY) {
                                        try { Result.success(host(request.method, bound)) } catch (failure: Exception) { Result.failure(failure) }
                                    }.also { created ->
                                        sharedReads[key] = created
                                        created.invokeOnCompletion { sharedReads.remove(key, created) }
                                    }
                                }
                                flight.start()
                                flight.await().getOrThrow()
                            } else host(request.method, bound)
                            Reply(request.id, value, false)
                        } catch (failure: Exception) {
                            Reply(request.id, JsonPrimitive("Source host request failed"), true)
                        }
                        replies.trySend(reply)
                    }
                }
                // Pump finite JS microtask batches even while network/timer work is pending.
                // A timed receive can consume then lose a reply when its timeout cancels the continuation.
                val reply = replies.tryReceive().getOrNull()
                if (reply != null) onWorker { requireNotNull(vm).respond(reply.id, reply.value, reply.rejected) }
                else delay(5)
            }
            @Suppress("UNREACHABLE_CODE")
            error("Source loop ended")
        } finally {
            replies.close()
        }
    }

    private fun configuration(): String {
        val id = JsonPrimitive(source.sourceId)
        return """
            __settings[$id] = JSON.parse(${JsonPrimitive(settingsText)});
            globalThis.fetch = function(url, opts) { return __fetch($id, url, opts); };
            globalThis.console = {};
            ['log','warn','error','info','debug'].forEach(function(level) {
                console[level] = function() { __console($id, level, arguments); };
            });
        """.trimIndent()
    }

    private fun registration(): String {
        val exports = SourceMethod.entries.flatMap { listOfNotNull(it.function, it.fallback) }.distinct()
            .joinToString(",") { "$it: typeof $it === 'function' ? $it : null" }
        return "__providers[${JsonPrimitive(source.sourceId)}] = {$exports}; null;"
    }

    private fun invocation(method: SourceMethod, arguments: JsonArray): String {
        val id = JsonPrimitive(source.sourceId)
        val primary = JsonPrimitive(method.function)
        val fallback = method.fallback?.let(::JsonPrimitive) ?: JsonNull
        val args = JsonPrimitive(arguments.toString())
        return """
            (async function() {
                var namespace = __providers[$id], method = $primary;
                if (typeof namespace[method] !== 'function') method = $fallback;
                if (!method || typeof namespace[method] !== 'function') return {missing:true};
                return {value:JSON.parse(await __callProvider($id, method, $args))};
            })()
        """.trimIndent()
    }
}
