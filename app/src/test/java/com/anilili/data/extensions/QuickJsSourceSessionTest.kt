package com.anilili.data.extensions

import com.anilili.data.model.MediaKind
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import okhttp3.OkHttpClient

class QuickJsSourceSessionTest {
    private val bootstrap = File("src/main/assets/extensions/predecessor-bootstrap.js").readText()

    @Test fun compiledInternalOperationsCannotExecuteSignedScriptExports() = runBlocking<Unit> {
        val runtime = session("function __compiledSelectedLink(){throw new Error('must not execute')}; function __compiledArtwork(){throw new Error('must not execute')}")
        try {
            for (method in listOf(SourceMethod.SELECTED_LINK, SourceMethod.ARTWORK)) {
                val failure = runCatching { runtime.call(method) }.exceptionOrNull()
                assertTrue(failure is SourceMethodUnavailable)
            }
        } finally { runtime.close() }
    }

    @Test fun sourceSettingsSchemaAndSavedEditsReachTheActualNativeRuntime() = runBlocking<Unit> {
        val code = """
            function getSettings() { return [
              {key:'language',label:'Language',type:'enum',options:[{value:'en',label:'English'},{value:'ja',label:'Japanese'}],default:'en'},
              {key:'token',label:'Token',type:'text',default:''}]; }
            function search() { return __settings.sample; }
        """.trimIndent()
        val saved = buildJsonObject { put("language", "ja"); put("token", "private-local-fixture"); put("future", true) }
        val runtime = session(code, saved)
        try {
            val schema = decodeSourceSettingsSchema(runtime.call(SourceMethod.SETTINGS))
            assertEquals(JsonPrimitive("ja"), schema.fields.first().value(saved["language"]))
            assertEquals(saved, runtime.call(SourceMethod.SEARCH))
            assertEquals(buildJsonObject { put("future", true) }, schema.reset(saved))
        } finally { runtime.close() }
    }

    private fun source(code: ByteArray, id: String = "sample"): ExtensionPackage {
        val artifact = ExtensionArtifact("https://extensions.example/source.js", code.size, extensionSha256(code))
        return ExtensionPackage(id, "Test source", "1", 1, 1, 1, 22, emptySet(),
            setOf("search", "detail", "episodes", "streams", "chapters", "pages", "text", "settings"),
            setOf(MediaKind.NOVEL), listOf("en"), "general", artifact, "GPL-3.0-only", artifact, artifact,
            "a".repeat(40), "b".repeat(64))
    }

    private fun session(code: String, settings: JsonObject = JsonObject(emptyMap()),
        host: suspend (String, JsonElement) -> JsonElement = { _, _ -> error("Unexpected host call") }): QuickJsSourceSession {
        val bytes = code.toByteArray()
        return QuickJsSourceSession(source(bytes), bytes, bootstrap, settings, QuickJsSourceHost(host))
    }

    @Test fun settingsUnicodeArgumentsAndGlobalsStayWithTheirSource() = runBlocking {
        val code = """
            var count = 0;
            function getInfo() { return ++count; }
            function search(query) { return {query:query, setting:__settings.sample.language,
                literalPrototypeKey:Object.prototype.hasOwnProperty.call(__settings.sample, '__proto__')}; }
        """.trimIndent()
        val first = session(code, buildJsonObject { put("language", "日本語"); put("__proto__", buildJsonObject { put("literal", true) }) })
        val second = session(code)
        try {
            assertEquals(JsonPrimitive(1), first.call(SourceMethod.INFO))
            assertEquals(JsonPrimitive(2), first.call(SourceMethod.INFO))
            assertEquals(JsonPrimitive(1), second.call(SourceMethod.INFO))
            val query = "😀'); throw new Error('injection'); //"
            val result = first.call(SourceMethod.SEARCH, buildJsonArray { add(query) }).jsonObject
            assertEquals(JsonPrimitive(query), result["query"])
            assertEquals(JsonPrimitive("日本語"), result["setting"])
            assertEquals(JsonPrimitive(true), result["literalPrototypeKey"])
        } finally { first.close(); second.close() }
    }

    @Test fun readingAliasesApplyOnlyWhenThePrimaryMethodIsAbsent() = runBlocking {
        val old = session("function getEpisodes(){return ['legacy']}; function getText(){return 'text'}")
        try {
            assertEquals(buildJsonArray { add("legacy") }, old.call(SourceMethod.CHAPTERS))
            assertEquals(JsonPrimitive("text"), old.call(SourceMethod.TEXT))
            try { old.call(SourceMethod.INFO); fail("Missing method") } catch (_: SourceMethodUnavailable) { }
            assertEquals(JsonPrimitive("text"), old.call(SourceMethod.TEXT))
        } finally { old.close() }
        val reading = session("function getChapters(){return ['reading']}; function getText(){return '<p>Legacy</p>'}; function getChapterContent(){return 'alternate'}")
        try {
            assertEquals(buildJsonArray { add("reading") }, reading.call(SourceMethod.EPISODES))
            assertEquals("Legacy", decodeSourceChapterText(reading.call(SourceMethod.TEXT)).text)
        } finally { reading.close() }
        val broken = session("function getText(){throw new Error('private')}; function getChapterContent(){return 'hidden failure'}")
        try {
            try { broken.call(SourceMethod.TEXT); fail("Primary failure must propagate") } catch (failure: QuickJsFailure) {
                assertEquals("script", failure.reason)
            }
        } finally { broken.close() }
    }

    @Test fun fetchPromisesRunConcurrentlyAndUseTheBoundSourceIdentity() = runBlocking {
        val seen = ConcurrentHashMap.newKeySet<String>()
        val runtime = session("""
            async function search() {
                var replies = await Promise.all([fetch('first'), fetch('second')]);
                var raw = await __anilifeHost('fetch', {__src:'another-source', url:'spoof'});
                return [await replies[0].json(), await replies[1].text(), raw.body];
            }
        """.trimIndent()) { method, arguments ->
            assertEquals("fetch", method)
            val payload = arguments.jsonObject
            assertEquals(JsonPrimitive("sample"), payload["__src"])
            val url = payload.getValue("url").jsonPrimitive.content
            seen.add(url)
            if (url == "first") delay(40)
            buildJsonObject { put("status", 200); put("body", if (url == "first") "{\"id\":1}" else url) }
        }
        try {
            assertEquals(Json.parseToJsonElement("[{\"id\":1},\"second\",\"spoof\"]"), runtime.call(SourceMethod.SEARCH))
            assertEquals(setOf("first", "second", "spoof"), seen)
        } finally { runtime.close() }
    }

    @Test fun hostRepliesAtThePumpBoundaryAreNeverConsumedByATimeout() = runBlocking {
        val runtime = session("""
            async function search() {
                var total = 0;
                for (var index = 0; index < 48; index++) {
                    var reply = await __anilifeHost('crypto', {op:'test', index:index});
                    total += reply;
                }
                return total;
            }
        """.trimIndent()) { _, args ->
            delay(5)
            args.jsonObject.getValue("index")
        }
        try { assertEquals(JsonPrimitive((0 until 48).sum()), runtime.call(SourceMethod.SEARCH, timeoutMillis = 5000)) }
        finally { runtime.close() }
    }

    @Test fun timersFireAndClearedTimersReleasePendingHostWork() = runBlocking {
        val timers = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        val runtime = session("""
            async function search() {
                var cancelled = setTimeout(function(){throw new Error('must not run')}, 5000);
                clearTimeout(cancelled);
                return await new Promise(function(resolve){setTimeout(function(){resolve(9)}, 10)});
            }
        """.trimIndent()) { method, arguments ->
            val payload = arguments.jsonObject
            val id = payload.getValue("id").jsonPrimitive.content
            if (method == "timer") {
                val timer = CompletableDeferred<Unit>()
                timers[id] = timer
                try { withTimeoutOrNull(payload.getValue("ms").jsonPrimitive.long) { timer.await() } }
                finally { timers.remove(id, timer) }
            } else {
                assertEquals("timerCancel", method)
                timers[id]?.complete(Unit)
            }
            JsonNull
        }
        try {
            val start = System.nanoTime()
            assertEquals(JsonPrimitive(9), runtime.call(SourceMethod.SEARCH, timeoutMillis = 3000))
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 3000)
            assertTrue(timers.isEmpty())
        } finally { runtime.close() }
    }

    @Test fun cancelledQueuedCallsDoNotInterruptTheActiveSource() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val runtime = session("async function search(){await fetch('wait'); return 7}; function getInfo(){return 3}") { _, _ ->
            started.complete(Unit)
            release.await()
            buildJsonObject { put("status", 200); put("body", "") }
        }
        try {
            val first = async { runtime.call(SourceMethod.SEARCH) }
            started.await()
            val queued = async { runtime.call(SourceMethod.INFO) }
            yield()
            queued.cancelAndJoin()
            release.complete(Unit)
            assertEquals(JsonPrimitive(7), first.await())
            assertEquals(JsonPrimitive(3), runtime.call(SourceMethod.INFO))
        } finally { runtime.close() }
    }

    @Test fun cancellationRetiresTheVmAndCancelsItsHostRequests() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val runtime = session("async function search(){return await fetch('wait')}; function getInfo(){return 4}") { _, _ ->
            started.complete(Unit)
            try { awaitCancellation() } finally { stopped.complete(Unit) }
        }
        try {
            val call = async { runtime.call(SourceMethod.SEARCH) }
            started.await()
            call.cancelAndJoin()
            assertTrue(stopped.isCompleted)
            assertEquals(JsonPrimitive(4), runtime.call(SourceMethod.INFO))
        } finally { runtime.close() }
    }

    @Test fun closeInterruptsNativeCpuWorkWithoutCancellingTheCallerScope() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val runtime = session("async function search(){await fetch('start'); while(true){}}") { _, _ ->
            started.complete(Unit)
            buildJsonObject { put("status", 200); put("body", "") }
        }
        val call = async { runtime.call(SourceMethod.SEARCH, timeoutMillis = 30_000) }
        try {
            started.await()
            delay(30)
            val start = System.nanoTime()
            runtime.close()
            call.join()
            assertTrue(call.isCancelled)
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 5000)
            ensureActive()
            try { runtime.call(SourceMethod.INFO); fail("Closed session") } catch (_: IllegalStateException) { }
        } finally { runtime.close() }
    }

    @Test fun hostFailuresAndUnsupportedChannelsDoNotExposePrivateExceptions() = runBlocking {
        val runtime = session("""
            async function search() {
                console.log('private console value');
                var failure = await fetch('private').catch(function(e){return String(e)});
                var unknown = await __anilifeHost('app-account', {}).catch(function(){return 'refused'});
                return [failure, unknown];
            }
        """.trimIndent()) { method, _ ->
            assertEquals("fetch", method)
            throw IllegalStateException("private credential value")
        }
        try {
            assertEquals(buildJsonArray { add("Source request failed"); add("refused") }, runtime.call(SourceMethod.SEARCH))
        } finally { runtime.close() }
    }

    @Test fun artifactBytesAndStrictUnicodeAreCheckedBeforeSourceEvaluation() {
        val bytes = "function getInfo(){return 1}".toByteArray()
        try {
            QuickJsSourceSession(source(bytes), bytes + 0, bootstrap) { _, _ -> JsonNull }
            fail("Changed artifact")
        } catch (_: IllegalArgumentException) { }
        val malformed = byteArrayOf(0xc3.toByte(), 0x28)
        try {
            QuickJsSourceSession(source(malformed), malformed, bootstrap) { _, _ -> JsonNull }
            fail("Malformed Unicode")
        } catch (_: java.nio.charset.CharacterCodingException) { }
    }

    @Test fun realBrokerConnectsCryptoTimersAndPredecessorHelpersAndClosesWithTheSession() = runBlocking {
        val code = """
            async function search() {
                var timer = setTimeout(function(){throw new Error('cancelled timer fired')}, 50000);
                clearTimeout(timer);
                var hash = await sha256Hex('Xot36i3lK3:v1');
                var text = await aesCtrDecrypt({
                    keyHex:'000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f',
                    counterHex:'aabbccddeeff00112233445566778899', dataB64:'3t9fAEwGPNSaDqg4RX6JzX8rIZ/1Vpw='
                });
                var result = await new Promise(function(resolve){setTimeout(function(){resolve(9)}, 5)});
                return [hash, text, result, htmlText('<p>hello &amp; &#x1f600;</p>'), bytesToHex(base64ToBytes('aGk='))];
            }
        """.trimIndent().toByteArray()
        val broker = QuickJsHostBroker("sample", SourceHttpBroker(OkHttpClient()))
        val runtime = QuickJsSourceSession(source(code), code, bootstrap, host = broker)
        try {
            assertEquals(buildJsonArray {
                add("a254aa27c410f297bd04ba33a0c0df7ff4e706bf3ae27271c6703f84e750f552")
                add("hello-watch_app-aes-ctr"); add(9); add("hello & 😀"); add("6869")
            }, runtime.call(SourceMethod.SEARCH, timeoutMillis = 5000))
        } finally { runtime.close() }
        try { broker("crypto", buildJsonObject { put("__src", "sample"); put("op", "sha256"); put("message", "test") }); fail("Closed host") }
        catch (_: IllegalStateException) { }
    }

    @Test fun packagedBootstrapMatchesItsAdaptedProvenanceHash() {
        val provenance = Json.parseToJsonElement(File("src/main/assets/extensions/PREDECESSOR.json").readText()).jsonObject
        assertEquals(provenance.getValue("adaptedSha256").jsonPrimitive.content, extensionSha256(bootstrap.toByteArray()))
        assertEquals(JsonPrimitive("GPL-3.0-only"), provenance["license"])
    }

    @Test fun undeclaredCapabilitiesCannotBeInvokedEvenWhenTheScriptExportsThem() = runBlocking {
        val bytes = "function getText(){return 'not declared'}; function getInfo(){return 'info'}".toByteArray()
        val runtime = QuickJsSourceSession(source(bytes).copy(capabilities = setOf("search")), bytes, bootstrap) { _, _ -> JsonNull }
        try {
            try { runtime.call(SourceMethod.TEXT); fail("Undeclared text capability") } catch (_: SourceMethodUnavailable) { }
            assertEquals(JsonPrimitive("info"), runtime.call(SourceMethod.INFO))
        } finally { runtime.close() }
    }

    @Test fun onlyIdenticalActiveReadsShareWorkAndFinishedResponsesAreNotCached() = runBlocking {
        val calls = AtomicInteger()
        val runtime = session("""
            async function search() {
                var options = {headers:{Authorization:'a'}};
                var responses = await Promise.all([
                    fetch('same', options), fetch('same', options),
                    fetch('same', {headers:{Authorization:'b'}}),
                    fetch('same', {headers:{Authorization:'a'}, followRedirects:false}),
                    fetch('same', {headers:{Authorization:'a'}, timeoutMs:1000}),
                    fetch('same', {method:'POST', body:'write'}), fetch('same', {method:'POST', body:'write'})
                ]);
                var results = await Promise.all(responses.map(function(r){return r.text()}));
                results.push(await (await fetch('same', options)).text());
                return results;
            }
        """.trimIndent()) { _, arguments ->
            calls.incrementAndGet()
            delay(30)
            val request = arguments.jsonObject
            buildJsonObject { put("status", 200); put("body", if (request["method"] == JsonPrimitive("POST")) "post"
                else request.getValue("headers").jsonObject.getValue("Authorization").jsonPrimitive.content) }
        }
        try {
            assertEquals(buildJsonArray { listOf("a", "a", "b", "a", "a", "post", "post", "a").forEach { add(it) } }, runtime.call(SourceMethod.SEARCH))
            assertEquals(7, calls.get())
        } finally { runtime.close() }
    }
}
