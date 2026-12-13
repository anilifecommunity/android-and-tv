package com.anilili.ui.sources

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.anilili.data.AppGraph
import com.anilili.data.library.SourceList
import com.anilili.data.library.SourceLibraryCounts
import com.anilili.data.library.SourceLibraryFilter
import com.anilili.data.library.sourceListKindsFor
import com.anilili.data.library.supports
import com.anilili.data.model.MediaRef
import com.anilili.data.storage.AccountScope
import com.anilili.ui.components.CustomListNameDialog
import com.anilili.ui.dialogs.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private class ListPage(val revision: Long, val offset: Int, val filter: SourceLibraryFilter, val lists: List<SourceList>, val membership: Set<String>,
    val counts: SourceLibraryCounts? = null, val countError: Boolean = false)

@Composable
internal fun SourceListsDialog(account: AccountScope, selected: String?, media: MediaRef?, filter: SourceLibraryFilter = SourceLibraryFilter(),
    onChoose: (String?) -> Unit, onDismiss: () -> Unit) {
    val revision by AppGraph.mediaDatabase.libraryChanges.collectAsState()
    var offset by remember(account) { mutableIntStateOf(0) }
    var saving by remember(account) { mutableStateOf(false) }
    var message by remember(account) { mutableStateOf<String?>(null) }
    var retry by remember(account) { mutableIntStateOf(0) }
    var naming by remember(account) { mutableStateOf(false) }
    var renamed by remember(account) { mutableStateOf<SourceList?>(null) }
    var deleting by remember(account) { mutableStateOf<SourceList?>(null) }
    var options by remember(account) { mutableStateOf<Pair<SourceList, Int>?>(null) }
    LaunchedEffect(revision) { options = null }
    val scope = rememberCoroutineScope()
    val load by produceState<ListPage?>(null, account, revision, offset, media, filter, retry) {
        try {
            AppGraph.requireReadingAccount(account)
            val lists = AppGraph.sourceLists.page(account, offset, 101)
            val membership = media?.let { AppGraph.sourceLists.listsOf(account, it) }.orEmpty()
            var countError = false
            val counts = if (media != null) null else try { AppGraph.sourceLibrary.counts(account, filter, revision) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { countError = true; null }
            AppGraph.requireReadingAccount(account)
            value = ListPage(revision, offset, filter, lists, membership, counts, countError)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { message = "Lists could not be loaded. Check your profile and available storage, then retry." }
    }
    val current = load?.takeIf { it.revision == revision && it.offset == offset && it.filter == filter }
    val rows = current?.lists.orEmpty().take(100)
    val visible = rows.withIndex().filter { (_, list) -> media != null || (current?.counts?.shows(list, selected) ?: list.supports(filter)) }
    fun write(operation: suspend () -> Unit, done: () -> Unit = {}) {
        if (saving) return
        saving = true; message = null
        scope.launch {
            try { AppGraph.requireReadingAccount(account); operation(); AppGraph.requireReadingAccount(account); options = null; done() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { message = "The list change could not be saved. Check the name, profile and storage, then retry." }
            finally { saving = false }
        }
    }
    MidnightPage(onDismiss = { if (!saving) onDismiss() }) {
        Text("Source custom lists", style = MaterialTheme.typography.headlineSmall)
        Text(if (media == null) "Choose a list to browse. Deleting a list keeps its titles and saved positions." else "A title can be in several lists. Its status and other lists stay unchanged.")
        MidnightQuietAction("New list", { renamed = null; naming = true; message = null }, enabled = !saving && current != null)
        if (current == null || saving) LinearProgressIndicator(Modifier.fillMaxWidth())
        message?.let { Text(it); MidnightQuietAction("Retry", { message = null; retry++ }, enabled = !saving) }
        if (current?.countError == true) {
            Text("Counts could not be loaded. You can still browse lists or narrow the library filters.")
            MidnightQuietAction("Retry counts", { retry++ }, enabled = !saving)
        }
        if (media == null) MidnightQuietAction("All source titles", { onChoose(null) }, enabled = !saving)
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (current != null && visible.isEmpty()) item { Text("No lists match this view on this page.") }
            items(visible, key = { it.value.id }) { (index, list) ->
                val family = list.kinds?.joinToString(" / ") { it.name.lowercase().replaceFirstChar { initial -> initial.uppercase() } } ?: "Shared list"
                val matches = current?.counts?.matching?.get(list.id) ?: 0L
                val summary = if (current?.counts == null) family else "$family · $matches ${if (filter.history) "history" else "saved"} matches"
                if (media == null) MidnightChoiceRow(list.name, selected == list.id, { onChoose(list.id) }, subtitle = summary, enabled = !saving)
                else MidnightSelectionRow(list.name, list.id in current?.membership.orEmpty(),
                    { checked -> write({ AppGraph.sourceLists.setMember(account, list.id, media, checked) }) }, subtitle = family, enabled = !saving)
                MidnightQuietAction("Options for ${list.name}", { options = list to (offset + index) }, enabled = !saving)
            }
            if (offset > 0) item { MidnightQuietAction("Previous page", { offset = (offset - 100).coerceAtLeast(0) }, enabled = !saving) }
            if (current?.lists?.size == 101) item { MidnightQuietAction("Next page", { offset += 100 }, enabled = !saving) }
        }
    }
    options?.let { (list, index) -> MidnightDialogHost(onDismiss = { if (!saving) options = null }, canDismiss = !saving, header = { Text(list.name) }) {
        MidnightQuietAction("Rename", { renamed = list; naming = true; options = null; message = null }, enabled = !saving)
        MidnightQuietAction("Delete", { deleting = list; options = null; message = null }, enabled = !saving, destructive = true)
        MidnightQuietAction("Move earlier", { write({ AppGraph.sourceLists.move(account, list.id, index - 1) }) }, enabled = !saving && index > 0)
        MidnightQuietAction("Move later", { write({ AppGraph.sourceLists.move(account, list.id, index + 1) }) },
            enabled = !saving && (index - offset < rows.lastIndex || current?.lists?.size == 101))
        message?.let { Text(it) }
    } }
    if (naming) CustomListNameDialog(if (renamed == null) "New source list" else "Rename source list", if (renamed == null) "Create" else "Save",
        onSave = { name ->
            val target = renamed
            saving = true; message = null
            try {
                AppGraph.requireReadingAccount(account)
                if (target == null) AppGraph.sourceLists.create(account, name, media, sourceListKindsFor(filter.kind ?: media?.kind ?: filter.selection?.mode?.kinds?.firstOrNull()))
                else AppGraph.sourceLists.rename(account, target.id, name)
                AppGraph.requireReadingAccount(account)
                naming = false
                name
            } finally { saving = false }
        }, onDismiss = { if (!saving) naming = false }, initial = renamed?.name.orEmpty(),
        description = "Choose a name for this list.", saving = saving, saveError = message)
    deleting?.let { list -> MidnightConfirmDialog("Source custom lists", "Delete ${list.name}?",
        "This removes only this list and its labels. Titles, other lists and saved positions stay on this profile.", "Delete",
        onConfirm = { write({ AppGraph.sourceLists.delete(account, list.id) }, {
            deleting = null; if (selected == list.id) onChoose(null)
        }) }, onDismiss = { if (!saving) deleting = null }, confirmEnabled = !saving, dismissEnabled = !saving, details = { message?.let { Text(it) } }) }
}
