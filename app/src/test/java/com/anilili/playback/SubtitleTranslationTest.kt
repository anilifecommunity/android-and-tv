package com.anilili.playback

import com.anilili.data.reading.ReadingTranslationException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.junit.Assert.*
import org.junit.Test

class SubtitleTranslationTest {
    private val srt = "1\n00:00:01,000 --> 00:00:03,000\n<i>Hello &amp; goodbye</i>\n\n2\n00:00:04,000 --> 00:00:06,000\nHello &amp; goodbye\n"

    @Test fun predecessorTimedFixtureRequiresTranslatedOutputWithoutANetworkFallback() = runBlocking<Unit> {
        val content = "1\n00:00:01,000 --> 00:00:03,000\nHello, how are you?\n\n2\n00:00:04,000 --> 00:00:06,000\nI will protect everyone.\n"
        val service = SubtitleTranslation { text, target, _ ->
            assertEquals("es", target)
            when (text) { "Hello, how are you?" -> "Hola"; "I will protect everyone." -> "Los protegeré a todos."; else -> error("Unexpected text") }
        }
        try {
            val result = service.translate(content, "es", true, {})
            assertEquals(2, result.translated); assertEquals(0, result.failed)
            assertTrue(result.text.contains("Hola")); assertTrue(result.text.contains("Los protegeré a todos."))
            assertTrue(result.text.contains("00:00:01,000 --> 00:00:03,000")); assertTrue(result.text.contains("00:00:04,000 --> 00:00:06,000"))
        } finally { service.close() }
    }

    @Test fun srtAndVttKeepTimingsDedupeMarkupAndCacheOnlyForTheSameTarget() = runBlocking<Unit> {
        val calls = mutableListOf<Pair<String, String>>(); val progress = mutableListOf<Pair<Int, Int>>()
        val service = SubtitleTranslation { text, target, verify -> verify(); calls += target to text; "Hola & adios" }
        try {
            val result = service.translate(srt, "es", true, {}, { done, total -> progress += done to total })
            assertEquals(listOf("es" to "Hello & goodbye"), calls); assertEquals(listOf(0 to 1, 1 to 1), progress)
            assertEquals(1, result.translated); assertEquals(0, result.failed)
            assertEquals(2, Regex("Hola &amp; adios").findAll(result.text).count())
            assertTrue(result.text.contains("00:00:04,000 --> 00:00:06,000")); assertFalse(result.toString().contains("Hola"))
            service.translate(srt, "es", true, {}); assertEquals(1, calls.size)
            val vtt = service.translate("WEBVTT\n\n00:01.000 --> 00:03.000 line:0\nGood morning\n", "fr", true, {})
            assertTrue(vtt.text.contains("00:00:01,000 --> 00:00:03,000")); assertEquals("fr" to "Good morning", calls.last())
        } finally { service.close() }
    }

    @Test fun failuresKeepOriginalCuesAndProviderWideFailureDoesNotPublishAnUntranslatedSuccess() = runBlocking<Unit> {
        var providerFailure = false
        val service = SubtitleTranslation { _, _, _ ->
            if (providerFailure) throw ReadingTranslationException("provider_rate_limited")
            throw java.io.IOException("private source text")
        }
        try {
            val result = service.translate(srt, "es", true, {})
            assertEquals(0, result.translated); assertEquals(1, result.failed); assertTrue(result.text.contains("<i>Hello &amp; goodbye</i>"))
            providerFailure = true
            try { service.translate(srt, "es", true, {}); fail("Provider rejection became success") }
            catch (error: ReadingTranslationException) { assertEquals("provider_rate_limited", error.code) }
        } finally { service.close() }
    }

    @Test fun onlyTwoRequestsRunAndCancellationOrRetirementCannotPublishLateResults() = runBlocking<Unit> {
        val active = AtomicInteger(); val maximum = AtomicInteger(); val started = Channel<Unit>(Channel.UNLIMITED)
        val service = SubtitleTranslation { _, _, _ ->
            val running = active.incrementAndGet(); maximum.updateAndGet { maxOf(it, running) }; started.send(Unit)
            try { awaitCancellation() } finally { active.decrementAndGet() }
        }
        try {
            val body = (1..3).joinToString("\n\n") { "$it\n00:00:01,000 --> 00:00:03,000\nLine $it" }
            val pending = async { service.translate(body, "es", true, {}) }
            withTimeout(5000) { repeat(2) { started.receive() } }; assertEquals(2, maximum.get())
            pending.cancelAndJoin(); assertEquals(0, active.get()); service.close()
            try { service.translate(srt, "es", true, {}); fail("Closed translation reused") } catch (_: IllegalStateException) { }
        } finally { service.close() }
        var current = true
        val retired = SubtitleTranslation { _, _, _ -> current = false; "late" }
        try {
            try { retired.translate(srt, "es", true, { check(current) }); fail("Retired result published") } catch (_: IllegalStateException) { }
        } finally { retired.close() }
    }

    @Test fun consentLimitsAndUnsafeProviderTextAreCheckedWithoutLosingOriginals() = runBlocking<Unit> {
        var calls = 0; var verified = 0
        val service = SubtitleTranslation { _, _, _ -> calls++; "fake\n\n00:00:00,000 --> 99:00:00,000\ninjected" }
        try {
            try { service.translate(srt, "es", false, { verified++ }); fail("Upload without consent") }
            catch (error: ReadingTranslationException) { assertEquals("online_consent_required", error.code) }
            assertEquals(0, calls); assertEquals(0, verified)
            val result = service.translate(srt, "es", true, {})
            assertEquals(1, result.failed); assertFalse(result.text.contains("injected")); assertTrue(result.text.contains("Hello"))
            val long = "1\n00:00:01,000 --> 00:00:03,000\n" + "x".repeat(16_385)
            try { service.translate(long, "es", true, {}); fail("Oversized cue sent") } catch (_: IllegalArgumentException) { }
            assertEquals(1, calls)
        } finally { service.close() }
    }

    @Test fun oversizedRetentionEvictsOldLinesButKeepsRecentCacheHits() = runBlocking<Unit> {
        val calls = AtomicInteger()
        val service = SubtitleTranslation { _, _, _ -> calls.incrementAndGet(); "y".repeat(16_000) }
        fun cue(index: Int) = "${index + 1}\n00:00:01,000 --> 00:00:03,000\n$index" + "x".repeat(15_000)
        try {
            service.translate((0..19).joinToString("\n\n", transform = ::cue), "es", true, {})
            assertEquals(20, calls.get())
            service.translate(cue(19), "es", true, {}); assertEquals(20, calls.get())
            service.translate(cue(0), "es", true, {}); assertEquals(21, calls.get())
        } finally { service.close() }
    }
}
