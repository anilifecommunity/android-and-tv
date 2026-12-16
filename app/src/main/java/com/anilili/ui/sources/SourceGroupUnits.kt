package com.anilili.ui.sources

import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import com.anilili.data.AppGraph
import com.anilili.data.extensions.*
import com.anilili.data.library.SourceLibraryEntry
import com.anilili.data.model.MediaRef
import com.anilili.data.model.MediaTarget
import com.anilili.data.storage.AccountScope
import com.anilili.ui.dialogs.MidnightQuietAction
import com.anilili.ui.dialogs.MidnightSettingRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal class GroupUnitRow(val id: String, val title: String, val label: String, val available: Boolean)
internal class GroupUnitLoad(val rows: List<GroupUnitRow>? = null, val busy: Boolean = false)

/** Screen-owned summaries contain no source locators, artwork bytes or credentials. Access on the UI dispatcher. */
internal class SourceGroupUnitCache(private val read: suspend (MediaRef) -> List<GroupUnitRow>) {
    val entries = mutableStateMapOf<MediaTarget, GroupUnitLoad>()
    private val slots = Semaphore(2)
    private val order = LinkedHashSet<MediaTarget>()

    private fun complete(key: MediaTarget, value: GroupUnitLoad) {
        entries[key] = value
        order.remove(key); order.add(key)
        // shortcut: four members and 32 MiB of summaries per window; older members reload on demand.
        fun bytes() = order.sumOf { target -> entries[target]?.rows.orEmpty().sumOf { 96L + 2L * (it.id.length + it.title.length + it.label.length) } }
        while (order.size > 4 || bytes() > 32L * 1024 * 1024) {
            val oldest = order.first(); order.remove(oldest); entries.remove(oldest)
        }
    }

    suspend fun load(ref: MediaRef, retry: Boolean = false) {
        val key = ref.target
        if (entries[key]?.busy == true || !retry && entries.containsKey(key)) return
        val loading = GroupUnitLoad(busy = true)
        entries[key] = loading
        try {
            val rows = slots.withPermit { read(ref) }
            require(rows.size <= 20_000 && rows.all { it.id.length in 1..128 && it.title.length <= 160 && it.label.length <= 320 })
            complete(key, GroupUnitLoad(rows))
        } catch (cancelled: CancellationException) {
            if (entries[key] === loading) { entries.remove(key); order.remove(key) }
            throw cancelled
        } catch (_: Exception) { complete(key, GroupUnitLoad()) }
    }
}

internal suspend fun sourceGroupUnitRows(account: AccountScope, ref: MediaRef, dub: Boolean, hideAdult: Boolean): List<GroupUnitRow> {
    AppGraph.requireReadingAccount(account)
    val saved = requireNotNull(AppGraph.sourceLibrary.open(account, ref))
    val installed = AppGraph.sourceSessions.installedSources(account.profileId).firstOrNull { it.ownerKey == saved.ownerKey && it.active }
    checkNotNull(installed)
    val category = if (dub) "dub" else "sub"
    val route = "group-units:${ref.mediaKey}"
    val detail = AppGraph.sourceCatalog.detail(installed.ownerKey, route, saved.item, category)
    check(detail.item.ref.target == ref.target && (!hideAdult || detail.item.isAdult == false))
    val units = detail.units ?: AppGraph.sourceCatalog.units(installed.ownerKey, route, detail.item, category)
    AppGraph.requireReadingAccount(account)
    return units.map { unit ->
        check(unit.media.target == ref.target && unit.profileId == account.profileId && unit.configurationSha256 == detail.item.configurationSha256)
        GroupUnitRow(unit.unitId, unit.title.take(160), listOfNotNull(unit.season?.let { "Season $it" }, unit.ordinal,
            unit.scanlatorLabel, unit.date, "Filler".takeIf { unit.filler == true }, unit.unavailable).joinToString(" · ").take(320), unit.unavailable == null)
    }
}

internal fun LazyListScope.sourceGroupUnits(entries: List<SourceLibraryEntry>, cache: SourceGroupUnitCache,
    enabled: Boolean, open: (SourceLibraryEntry, String?) -> Unit) {
    entries.forEach { member ->
        val key = "${member.ref.kind}:${member.ref.mediaKey}"
        item(key = "member:$key") {
            LaunchedEffect(cache, member.ref.target) { cache.load(member.ref) }
            val scope = rememberCoroutineScope()
            Text(member.title)
            MidnightQuietAction("Open ${member.title}", { open(member, null) }, enabled = enabled)
            val result = cache.entries[member.ref.target]
            when {
                result?.busy == true -> LinearProgressIndicator()
                result?.rows == null -> MidnightQuietAction(if (result == null) "Load episodes or chapters" else "Unavailable: retry original source",
                    { scope.launch { cache.load(member.ref, retry = true) } }, enabled = enabled)
                result.rows.isEmpty() -> Text("No episodes or chapters found.")
            }
        }
        items(cache.entries[member.ref.target]?.rows.orEmpty(), key = { "unit:$key:${it.id}" }) { unit ->
            MidnightSettingRow(unit.title, description = unit.label.ifEmpty { null }, enabled = enabled && unit.available,
                onClick = { open(member, unit.id) })
        }
    }
}
