package com.anilili.data.extensions

import androidx.annotation.WorkerThread
import androidx.annotation.AnyThread
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import kotlinx.serialization.json.*

internal class QuickJsUnavailable(cause: LinkageError) : IllegalStateException("JavaScript runtime unavailable", cause)
internal class QuickJsFailure(val reason: String) : IllegalStateException("Source runtime failed: $reason")
internal data class QuickJsHostCall(val id: Int, val method: String, val arguments: JsonElement)
internal sealed interface QuickJsStep {
    data class Pending(val requests: List<QuickJsHostCall>) : QuickJsStep
    data class Complete(val value: JsonElement) : QuickJsStep
}

/** Create, pump and close on one source worker. Only interrupt may cross threads. */
@WorkerThread
internal class QuickJsVm(heapBytes: Int = 32 * 1024 * 1024) : Closeable {
    private val owner = Thread.currentThread()
    private val lifecycle = Any()
    private var pointer = 0L
    private var active = false
    private val pending = mutableSetOf<Int>()

    init {
        require(heapBytes in 1024 * 1024..64 * 1024 * 1024)
        synchronized(lifecycle) {
            pointer = try { QuickJsNative.create(heapBytes) } catch (failure: LinkageError) { throw QuickJsUnavailable(failure) }
            if (pointer == 0L) throw QuickJsFailure("memory")
        }
    }

    fun begin(script: String, timeoutMillis: Int = 15_000) {
        checkOwner()
        check(!active) { "A source operation is already active" }
        require(timeoutMillis in 1..60_000 && Charsets.UTF_8.newEncoder().canEncode(script))
        val bytes = script.toByteArray(Charsets.UTF_8)
        require(bytes.size <= 1024 * 1024) { "Source script byte limit" }
        nativeCall { QuickJsNative.begin(it, bytes, timeoutMillis) }
        active = true
    }

    fun step(): QuickJsStep {
        checkOwner()
        check(active) { "No active source operation" }
        return nativeCall { handle ->
            val bytes = QuickJsNative.step(handle)
            check(bytes.size <= MAX_WIRE)
            val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
            val root = Json.parseToJsonElement(text).jsonObject
            when (root.getValue("status").jsonPrimitive.content) {
                "error" -> throw QuickJsFailure(root.getValue("reason").jsonPrimitive.content.takeIf {
                    it in setOf("cancelled", "timeout", "script", "memory", "limit")
                } ?: "protocol")
                "complete" -> {
                    check(pending.isEmpty()) { "Source completed with pending host work" }
                    active = false
                    QuickJsStep.Complete(Json.parseToJsonElement(root.getValue("value").jsonPrimitive.content))
                }
                "pending" -> QuickJsStep.Pending(root.getValue("requests").jsonArray.map { value ->
                    val request = value.jsonObject
                    val id = request.getValue("id").jsonPrimitive.int
                    check(id > 0 && pending.add(id)) { "Duplicate source request" }
                    QuickJsHostCall(id, request.getValue("method").jsonPrimitive.content,
                        Json.parseToJsonElement(request.getValue("arguments").jsonPrimitive.content))
                })
                else -> throw QuickJsFailure("protocol")
            }
        }
    }

    fun respond(id: Int, value: JsonElement, rejected: Boolean = false) {
        checkOwner()
        require(id in pending) { "Unknown source request" }
        val bytes = value.toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_WIRE) { "Source response byte limit" }
        nativeCall { QuickJsNative.respond(it, id, bytes, rejected) }
        pending.remove(id)
    }

    /** Interrupt stays sticky: a cancelled VM must be retired, never reused for another call. */
    @AnyThread
    fun interrupt() = synchronized(lifecycle) {
        if (pointer != 0L) QuickJsNative.interrupt(pointer)
    }

    val memoryUsage: Long get() { checkOwner(); return nativeCall(QuickJsNative::memoryUsage) }

    private fun checkOwner() { check(Thread.currentThread() === owner) { "Source runtime belongs to its worker" } }

    private inline fun <T> nativeCall(block: (Long) -> T): T {
        check(pointer != 0L) { "Source runtime is closed" }
        return try { block(pointer) } catch (failure: Throwable) {
            close()
            if (failure is Exception && failure !is QuickJsFailure) throw QuickJsFailure("protocol")
            throw failure
        }
    }

    override fun close() {
        checkOwner()
        synchronized(lifecycle) {
            if (pointer != 0L) {
                QuickJsNative.dispose(pointer)
                pointer = 0
            }
        }
        active = false
        pending.clear()
    }

    companion object { private const val MAX_WIRE = 8 * 1024 * 1024 }
}

internal object QuickJsNative {
    init { System.loadLibrary("anilife_quickjs") }
    fun extractHtml(input: ByteArray, paragraphs: Boolean): ByteArray = SourceHtmlText.extract(input, paragraphs)
    external fun create(heapBytes: Int): Long
    external fun begin(pointer: Long, script: ByteArray, timeoutMillis: Int)
    external fun step(pointer: Long): ByteArray
    external fun respond(pointer: Long, id: Int, value: ByteArray, rejected: Boolean)
    external fun interrupt(pointer: Long)
    external fun memoryUsage(pointer: Long): Long
    external fun dispose(pointer: Long)
}
