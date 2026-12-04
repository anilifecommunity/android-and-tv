package com.anilili.data.extensions

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Real host JNI, not an alternate JS engine or an Android/device execution claim. */
class QuickJsVmTest {
    @Test fun nativeHtmlCallbackUsesTheBoundedParserWithoutDoubleDecoding() {
        QuickJsVm().use { vm ->
            assertEquals(JsonPrimitive("safe &lt;b&gt;"), run(vm,
                "__anilifeHtmlText('<script>secret()</script ><p>safe &amp;lt;b&amp;gt;</p>', false)"))
            assertEquals(JsonPrimitive("First\n\nSecond\nline"), run(vm,
                "__anilifeHtmlText('<p>First</p><p>Second<br>line</p>', true)"))
            assertEquals(JsonPrimitive("RangeError"), run(vm,
                "try { __anilifeHtmlText('<br>'.repeat(20001), false) } catch(error) { error.name }"))
            assertEquals(JsonPrimitive(42), run(vm, "42"))
        }
    }

    private fun run(vm: QuickJsVm, script: String, timeout: Int = 1000,
        host: (QuickJsHostCall) -> Pair<JsonElement, Boolean> = { it.arguments to false }): JsonElement {
        vm.begin(script, timeout)
        while (true) when (val step = vm.step()) {
            is QuickJsStep.Complete -> return step.value
            is QuickJsStep.Pending -> {
                for (request in step.requests.reversed()) {
                    val (value, rejected) = host(request)
                    vm.respond(request.id, value, rejected)
                }
                if (step.requests.isEmpty()) Thread.yield()
            }
        }
    }

    private fun fails(reason: Set<String>, block: () -> Unit): QuickJsFailure {
        try { block(); fail("Expected native source failure") } catch (failure: QuickJsFailure) {
            assertTrue(failure.reason, failure.reason in reason)
            return failure
        }
        error("unreachable")
    }

    @Test fun jsonAndPersistentGlobalsUseExactUnicode() {
        QuickJsVm().use { vm ->
            assertEquals(JsonPrimitive(42), run(vm, "function answer() { return 42 }; answer()"))
            val value = run(vm, "({text:'日本語😀', value:answer(), fractional:1.25, absent:null})").jsonObject
            assertEquals("日本語😀", value.getValue("text").jsonPrimitive.content)
            assertEquals(42, value.getValue("value").jsonPrimitive.int)
            assertEquals(1.25, value.getValue("fractional").jsonPrimitive.double, 0.0)
            assertEquals(JsonNull, value.getValue("absent"))
            assertEquals(JsonNull, run(vm, "undefined"))
        }
    }

    @Test fun promisesCaptureArgumentsAndMatchOutOfOrderReplies() {
        QuickJsVm().use { vm ->
            val value = run(vm, """
                (async () => {
                    const input = {name:'before'};
                    const first = __anilifeHost('echo', input);
                    input.name = 'after';
                    const second = __anilifeHost('echo', {name:'second'});
                    return await Promise.all([first, second]);
                })()
            """.trimIndent()).jsonArray
            assertEquals(listOf("before", "second"), value.map { it.jsonObject.getValue("name").jsonPrimitive.content })
        }
    }

    @Test fun hostRejectionsRemainCatchableWithoutHidingSourceErrors() {
        QuickJsVm().use { vm ->
            val value = run(vm, "__anilifeHost('test', {}).catch(error => error.code)") {
                buildJsonObject { put("code", "refused") } to true
            }
            assertEquals(JsonPrimitive("refused"), value)
            assertEquals(JsonPrimitive(2), run(vm, "1 + 1"))
            val failure = fails(setOf("script")) { run(vm, "throw new Error('test-only-private-value')") }
            assertFalse(failure.toString().contains("test-only-private-value"))
        }
    }

    @Test fun unhandledPromiseRejectionsAreFailures() {
        QuickJsVm().use { vm -> fails(setOf("script")) { run(vm, "Promise.reject('ignored'); 42") } }
        QuickJsVm().use { vm -> assertEquals(JsonPrimitive(42), run(vm, "Promise.reject('handled').catch(() => 1); 42")) }
    }

    @Test fun cpuMicrotaskAndUnresolvedPromiseDeadlinesAreEnforced() {
        for (script in listOf("while (true) {}", "(function spin(){return Promise.resolve().then(spin)})()", "new Promise(() => {})")) {
            QuickJsVm().use { vm ->
                val before = System.nanoTime()
                fails(setOf("timeout")) { run(vm, script, timeout = 40) }
                assertTrue("native deadline exceeded tolerance", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - before) < 3000)
            }
        }
    }

    @Test fun regexpBacktrackingIsBoundedByTheNativeLimits() {
        QuickJsVm().use { vm ->
            assertEquals(JsonPrimitive(true), run(vm, "var pattern=/^(a+)+$/; pattern.test('aaa')"))
            assertEquals(JsonPrimitive(100001), run(vm, "var input='a'.repeat(100000)+'!'; input.length"))
            val before = System.nanoTime()
            fails(setOf("timeout", "memory", "script")) { run(vm, "pattern.test(input)", timeout = 40) }
            assertTrue("native regexp deadline exceeded tolerance", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - before) < 3000)
        }
    }

    @Test fun heapAndRecursionExhaustionRetireTheRuntime() {
        QuickJsVm(3 * 1024 * 1024).use { vm ->
            assertTrue(vm.memoryUsage in 1..(3L * 1024 * 1024 + 4096))
            fails(setOf("script", "memory")) { run(vm, "new Uint8Array(10 * 1024 * 1024)") }
            try { vm.begin("42"); fail("failed VM was reused") } catch (_: IllegalStateException) { }
        }
        QuickJsVm().use { vm -> fails(setOf("script")) { run(vm, "function recurse(){return recurse()}; recurse()") } }
    }

    @Test fun pendingAndTotalHostWorkAreBounded() {
        QuickJsVm().use { vm ->
            fails(setOf("limit")) { run(vm, "Promise.all(Array.from({length:33}, () => __anilifeHost('echo', {})))") }
        }
        QuickJsVm().use { vm ->
            var calls = 0
            fails(setOf("limit")) {
                run(vm, "(async()=>{for(let i=0;i<65;i++)await __anilifeHost('echo',i);return true})()") {
                    calls++; it.arguments to false
                }
            }
            assertEquals(64, calls)
        }
    }

    @Test fun boundedInputsAndUnknownResponsesPreserveValidPendingWork() {
        QuickJsVm().use { vm ->
            try { vm.begin("x".repeat(1024 * 1024 + 1)); fail("oversized script accepted") } catch (_: IllegalArgumentException) { }
            try { vm.begin("\uD800"); fail("invalid Unicode accepted") } catch (_: IllegalArgumentException) { }
            vm.begin("__anilifeHost('echo', {})")
            val id = (vm.step() as QuickJsStep.Pending).requests.single().id
            try { vm.respond(id + 1, JsonNull); fail("unknown response accepted") } catch (_: IllegalArgumentException) { }
            try { vm.respond(id, JsonPrimitive("x".repeat(8 * 1024 * 1024))); fail("oversized response accepted") } catch (_: IllegalArgumentException) { }
            vm.respond(id, JsonPrimitive("kept"))
            try { vm.respond(id, JsonNull); fail("duplicate response accepted") } catch (_: IllegalArgumentException) { }
            assertEquals(JsonPrimitive("kept"), (vm.step() as QuickJsStep.Complete).value)
        }
    }

    @Test fun oversizedResultsCannotEscapeTheVm() {
        QuickJsVm(64 * 1024 * 1024).use { vm ->
            fails(setOf("limit", "memory", "script")) { run(vm, "'x'.repeat(9 * 1024 * 1024)") }
        }
    }

    @Test fun runtimesKeepGlobalsAndHostWorkSeparate() {
        QuickJsVm().use { first -> QuickJsVm().use { second ->
            run(first, "globalThis.onlyHere = 42")
            assertEquals(JsonPrimitive("undefined"), run(second, "typeof onlyHere"))
            assertEquals(JsonPrimitive(42), run(first, "onlyHere"))
            first.begin("__anilifeHost('echo', 'first')")
            second.begin("__anilifeHost('echo', 'second')")
            val one = (first.step() as QuickJsStep.Pending).requests.single()
            val two = (second.step() as QuickJsStep.Pending).requests.single()
            second.respond(two.id, two.arguments)
            first.respond(one.id, one.arguments)
            assertEquals(JsonPrimitive("first"), (first.step() as QuickJsStep.Complete).value)
            assertEquals(JsonPrimitive("second"), (second.step() as QuickJsStep.Complete).value)
        } }
    }

    @Test fun filesystemModulesJavaReflectionAndBlockingAtomicsAreUnavailable() {
        QuickJsVm().use { vm ->
            val globals = run(vm, "[typeof std,typeof os,typeof Worker,typeof Java,typeof Packages,typeof require,typeof load]").jsonArray
            assertTrue(globals.all { it.jsonPrimitive.content == "undefined" })
            for (module in listOf("std", "os", "file:///not-a-source-module")) {
                assertEquals(JsonPrimitive("unavailable"), run(vm, "import('$module').then(()=> 'bad',()=> 'unavailable')"))
            }
            val result = run(vm, """
                (()=>{if(typeof Atomics==='undefined')return 'unavailable';
                try{Atomics.wait(new Int32Array(new SharedArrayBuffer(4)),0,0,10000);return 'bad'}catch(e){return 'blocked'}})()
            """.trimIndent(), timeout = 100)
            assertTrue(result.jsonPrimitive.content in setOf("blocked", "unavailable"))
        }
    }

    @Test fun prototypeChangesCannotSpoofTheControlProtocol() {
        QuickJsVm().use { vm ->
            assertEquals(JsonPrimitive(42), run(vm, "Object.prototype.toJSON=()=>({status:'error'});Array.prototype.toJSON=()=> 'spoof';42"))
            assertEquals(JsonPrimitive("spoof"), run(vm, "__anilifeHost('echo', [1,2])"))
        }
    }

    @Test fun onlyInterruptMayCrossTheWorkerBoundary() {
        QuickJsVm().use { vm ->
            val pool = Executors.newSingleThreadExecutor()
            try {
                assertTrue(pool.submit<Boolean> { try { vm.begin("42"); false } catch (_: IllegalStateException) { true } }.get(3, TimeUnit.SECONDS))
                assertTrue(pool.submit<Boolean> { try { vm.close(); false } catch (_: IllegalStateException) { true } }.get(3, TimeUnit.SECONDS))
                assertEquals(JsonPrimitive(42), run(vm, "42"))
            } finally { pool.shutdownNow() }
        }
    }

    @Test fun crossThreadInterruptStopsARealNativeLoop() {
        val runtime = AtomicReference<QuickJsVm>()
        val started = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val future = pool.submit<String> {
                QuickJsVm().use { vm ->
                    runtime.set(vm)
                    try {
                        run(vm, "(async()=>{await __anilifeHost('started',{});while(true){}})()", timeout = 5000) {
                            started.countDown(); JsonNull to false
                        }
                        "unexpected"
                    } catch (failure: QuickJsFailure) { failure.reason }
                }
            }
            assertTrue(started.await(3, TimeUnit.SECONDS))
            Thread.sleep(50)
            assertFalse(future.isDone)
            runtime.get().interrupt()
            assertEquals("cancelled", future.get(2, TimeUnit.SECONDS))
            runtime.get().interrupt()
        } finally { pool.shutdownNow() }
    }
}
