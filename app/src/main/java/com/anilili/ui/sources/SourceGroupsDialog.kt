package com.anilili.ui.sources

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.anilili.data.AppGraph
import com.anilili.data.library.SourceGroup
import com.anilili.data.model.MediaRef
import com.anilili.data.storage.AccountScope
import com.anilili.ui.components.CustomListNameDialog
import com.anilili.ui.dialogs.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private class GroupPage(val revision: Long, val offset: Int, val groups: List<SourceGroup>, val membership: Set<String>)

@Composable
internal fun SourceGroupsDialog(account: AccountScope, selected: String?, media: MediaRef?,
    onChoose: (String?) -> Unit, onDismiss: () -> Unit) {
    val revision by AppGraph.mediaDatabase.changes.collectAsState()
    var offset by remember(account) { mutableIntStateOf(0) }
    var saving by remember(account) { mutableStateOf(false) }
    var message by remember(account) { mutableStateOf<String?>(null) }
    var retry by remember(account) { mutableIntStateOf(0) }
    var naming by remember(account) { mutableStateOf(false) }
    var renamed by remember(account) { mutableStateOf<SourceGroup?>(null) }
    var deleting by remember(account) { mutableStateOf<SourceGroup?>(null) }
    val scope = rememberCoroutineScope()
    val load by produceState<GroupPage?>(null, account, revision, offset, media, retry) {
        try {
            AppGraph.requireReadingAccount(account)
            val groups = AppGraph.sourceGroups.page(account, offset, 101)
            val membership = media?.let { AppGraph.sourceGroups.groupsOf(account, it) }.orEmpty()
            AppGraph.requireReadingAccount(account)
            value = GroupPage(revision, offset, groups, membership)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { message = "Groups could not be loaded. Check your profile and available storage, then retry." }
    }
    val current = load?.takeIf { it.revision == revision && it.offset == offset }
    val rows = current?.groups.orEmpty().take(100)
    fun write(operation: suspend () -> Unit, done: () -> Unit = {}) {
        if (saving) return
        saving = true; message = null
        scope.launch {
            try { AppGraph.requireReadingAccount(account); operation(); AppGraph.requireReadingAccount(account); done() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { message = "The group change could not be saved. Check the name, profile and storage, then retry." }
            finally { saving = false }
        }
    }
    val dismiss = { if (!saving) onDismiss() }
    MidnightPage(onDismiss = dismiss) {
        Text("Series groups", style = MaterialTheme.typography.headlineSmall)
        Text("Groups keep your titles together. Removing a group keeps its titles and saved positions.")
        MidnightQuietAction("New group", { renamed = null; naming = true; message = null }, enabled = !saving && current != null)
        if (current == null || saving) LinearProgressIndicator(Modifier.fillMaxWidth())
        message?.let { Text(it); MidnightQuietAction("Retry", { message = null; retry++ }, enabled = !saving) }
        MidnightQuietAction(if (media == null) "All source titles" else "Remove from group", {
            if (media == null) onChoose(null)
            else write({ AppGraph.sourceGroups.ungroup(account, media) }, { onChoose(null) })
        }, enabled = !saving && current != null)
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (current != null && rows.isEmpty()) item { Text("No groups on this page.") }
            itemsIndexed(rows, key = { _, group -> group.id }) { index, group ->
                MidnightChoiceRow(group.name, if (media == null) selected == group.id else group.id in current?.membership.orEmpty(), {
                    if (media == null) onChoose(group.id)
                    else write({ AppGraph.sourceGroups.add(account, group.id, media) }, { onChoose(group.id) })
                }, enabled = !saving)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MidnightQuietAction("Rename", { renamed = group; naming = true; message = null }, enabled = !saving)
                    MidnightQuietAction("Delete", { deleting = group; message = null }, enabled = !saving, destructive = true)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MidnightQuietAction("Move earlier", { write({ AppGraph.sourceGroups.moveGroup(account, group.id, offset + index - 1) }) },
                        enabled = !saving && offset + index > 0)
                    MidnightQuietAction("Move later", { write({ AppGraph.sourceGroups.moveGroup(account, group.id, offset + index + 1) }) },
                        enabled = !saving && (index < rows.lastIndex || current?.groups?.size == 101))
                }
            }
            if (offset > 0) item { MidnightQuietAction("Previous page", { offset = (offset - 100).coerceAtLeast(0) }, enabled = !saving) }
            if (current?.groups?.size == 101) item { MidnightQuietAction("Next page", { offset += 100 }, enabled = !saving) }
        }
    }
    if (naming) CustomListNameDialog(if (renamed == null) "New series group" else "Rename series group",
        if (renamed == null) "Create" else "Save", onSave = { name ->
            val target = renamed
            saving = true; message = null
            try {
                AppGraph.requireReadingAccount(account)
                if (target == null) {
                    val made = AppGraph.sourceGroups.create(account, name, media)
                    AppGraph.requireReadingAccount(account)
                    if (media != null) onChoose(made.id)
                } else AppGraph.sourceGroups.rename(account, target.id, name)
                AppGraph.requireReadingAccount(account)
                naming = false
                name
            } finally { saving = false }
        }, onDismiss = { if (!saving) naming = false }, initial = renamed?.name.orEmpty(),
        description = "Choose a name for titles you want to keep together.", saving = saving, saveError = message)
    deleting?.let { group -> MidnightConfirmDialog("Series groups", "Delete ${group.name}?",
        "This removes the group. Its titles and saved positions stay in your library.", "Delete",
        onConfirm = { write({ AppGraph.sourceGroups.delete(account, group.id) }, {
            deleting = null
            if (selected == group.id) onChoose(null)
        }) }, onDismiss = { if (!saving) deleting = null }, confirmEnabled = !saving, dismissEnabled = !saving,
        details = { message?.let { Text(it) } }) }
}
