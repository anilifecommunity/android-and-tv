package com.anilili.data.extensions

import android.app.Application
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [22, 35], manifest = Config.NONE, application = Application::class)
class MihonFilterModelTest {
    private class Flag : Filter.CheckBox("Published", true)
    private class Tag(name: String, state: Int = 0) : Filter.TriState(name, state)
    private class Author : Filter.Text("Author", "Original")
    private class Format : Filter.Select<String>("Format", arrayOf("Any", "Manga", "Manhwa"), 1)
    private class Order : Filter.Sort("Sort", arrayOf("Title", "Updated"), Filter.Sort.Selection(1, false))
    private class Group(children: List<Filter<*>>) : Filter.Group<Filter<*>>("Metadata", children)
    private fun edited() = buildJsonObject {
        put("f1.0", false); put("f1.1", "2"); put("f1.2", "2"); put("f1.3", "Edited"); put("f2", "0:asc")
    }

    @Test fun actualSubclassesGroupsDefaultsAndDirectionReachSdkAndAreRestoredOnSuccessAndFailure() = runBlocking<Unit> {
        val flag = Flag(); val tag = Tag("Action"); val format = Format(); val author = Author(); val order = Order()
        val group = Group(listOf(flag, tag, format, author))
        val filters = FilterList(object : Filter.Header("Heading") {}, group, order, object : Filter.Separator() {})
        val model = MihonFilterModel(filters)
        assertEquals(5, model.schema.fields.size); assertEquals(0, model.schema.skipped)
        suspend fun checkOriginal() = model.withValues(JsonObject(emptyMap())) {
            assertSame(filters, it); assertSame(group, it[1]); assertSame(flag, group.state[0])
            assertTrue(flag.state); assertEquals(0, tag.state); assertEquals(1, format.state); assertEquals("Original", author.state)
            assertEquals(Filter.Sort.Selection(1, false), order.state)
        }
        model.withValues(edited()) {
            assertSame(filters, it); assertSame(tag, (it[1] as Group).state[1])
            assertFalse(flag.state); assertEquals(2, tag.state); assertEquals(2, format.state); assertEquals("Edited", author.state)
            assertEquals(Filter.Sort.Selection(0, true), order.state)
        }
        checkOriginal()
        assertTrue(runCatching { model.withValues(edited()) { error("Fixture request failed") } }.isFailure)
        checkOriginal()
    }

    @Test fun invalidSelectionsFailBeforeMutatingAnyOriginalFieldAndOptionsChangesRequireReload() = runBlocking<Unit> {
        val flag = Flag(); val format = Format(); val model = MihonFilterModel(FilterList(flag, format))
        for (values in listOf(buildJsonObject { put("f0", false); put("f1", "999") },
            buildJsonObject { put("unknown", true) }, buildJsonObject { put("f0", "false") })) {
            assertTrue(runCatching { model.withValues(values) { error("Invalid values reached SDK") } }.isFailure)
            assertTrue(flag.state); assertEquals(1, format.state)
        }
        format.values[1] = "Changed format"
        assertTrue(runCatching { model.withValues(buildJsonObject { put("f0", false) }) { error("Changed options reached SDK") } }.isFailure)
        assertTrue(flag.state)
    }

    @Test fun cancellationRestoresOriginalStatesBeforeTheSdkCanServeAnotherRequest() = runBlocking<Unit> {
        val flag = Flag(); val model = MihonFilterModel(FilterList(flag))
        val entered = CompletableDeferred<Unit>()
        val call = async { model.withValues(buildJsonObject { put("f0", false) }) { entered.complete(Unit); awaitCancellation() } }
        withTimeout(5000) { entered.await() }; assertFalse(flag.state)
        call.cancelAndJoin(); assertTrue(flag.state)
        model.withValues(JsonObject(emptyMap())) { assertTrue(flag.state) }
    }

    @Test fun largeGenreGroupsUseTwoLazySelectionsAndPreserveThreeStateDefaults() = runBlocking<Unit> {
        val tags = (0 until 1000).map { Tag("Genre $it", if (it == 0) 2 else 0) }
        val group = Group(tags); val model = MihonFilterModel(FilterList(group))
        assertEquals(2, model.schema.fields.size)
        assertTrue(model.schema.fields.all { it.type == SourceSettingType.MULTI_ENUM && it.options.size == 1000 })
        val values = buildJsonObject { put("f0.in", buildJsonArray { add("1"); add("999") }); put("f0.out", buildJsonArray { add("0") }) }
        model.withValues(values) { assertEquals(1, tags[1].state); assertEquals(1, tags[999].state); assertEquals(2, tags[0].state) }
        assertEquals(0, tags[1].state); assertEquals(2, tags[0].state)
        assertTrue(runCatching { model.withValues(buildJsonObject { put("f0.in", buildJsonArray { add("0") }) }) {} }.isFailure)
        val checks = List(10) { Flag() }; val checkModel = MihonFilterModel(FilterList(Group(checks)))
        checkModel.withValues(buildJsonObject { put("f0", buildJsonArray { add("2") }) }) {
            assertEquals(listOf(2), checks.indices.filter { checks[it].state })
        }
        assertTrue(checks.all { it.state })
    }

    @Test fun unsupportedGroupValuesStayUntouchedAndCyclesReject() = runBlocking<Unit> {
        val opaque = object : Filter.Group<String>("Private unsupported", listOf("original")) {}
        val model = MihonFilterModel(FilterList(opaque))
        assertEquals(1, model.schema.skipped); assertTrue(model.schema.fields.isEmpty())
        model.withValues(JsonObject(emptyMap())) { assertEquals(listOf("original"), opaque.state) }
        val cycle = Group(emptyList()); cycle.state = listOf(cycle)
        assertTrue(runCatching { MihonFilterModel(FilterList(cycle)) }.isFailure)
    }
}
