package com.anilili.ui.sources

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.anilili.data.extensions.ExtensionRepositoryRecord
import com.anilili.data.extensions.ExtensionRepositoryTrust
import com.anilili.ui.adaptive.LocalAppDeviceProfile
import com.anilili.ui.adaptive.TvNativeTextField
import com.anilili.ui.dialogs.*

internal fun approvedRepositoryTrust(previous: ExtensionRepositoryTrust, keyId: String, publicKey: String,
    revoked: Set<String>): ExtensionRepositoryTrust {
    require(revoked.containsAll(previous.revokedKeyIds) && revoked.size <= 64)
    val keys = previous.publicKeys.toMutableMap()
    val id = keyId.trim()
    val key = publicKey.trim().lowercase()
    if (id.isNotEmpty() || key.isNotEmpty()) {
        require(id.isNotEmpty() && key.isNotEmpty())
        require(keys[id] == null || keys[id] == key) { "Signing key IDs cannot be replaced" }
        keys[id] = key
    }
    return previous.copy(publicKeys = keys.toMap(), revokedKeyIds = revoked.toSet())
}

@Composable
internal fun RepositoryTrustDialog(repository: ExtensionRepositoryRecord, onDismiss: () -> Unit,
    onApprove: (ExtensionRepositoryTrust, ExtensionRepositoryTrust) -> Unit) {
    val previous = repository.trust
    var id by rememberSaveable { mutableStateOf("") }
    var key by rememberSaveable { mutableStateOf("") }
    var revoked by remember(previous) { mutableStateOf(previous.revokedKeyIds) }
    var confirmed by remember { mutableStateOf(false) }
    val approved = remember(previous, id, key, revoked) { runCatching { approvedRepositoryTrust(previous, id, key, revoked) }.getOrNull() }
    MidnightModal(onDismiss = onDismiss) {
        MidnightModalTitle("Repository approval", "Signing keys", "Keys authenticate this repository's offers. They do not prove another source has the same author.")
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(previous.baseUrl, style = MaterialTheme.typography.bodySmall)
            (previous.publicKeys.keys + previous.revokedKeyIds).sorted().forEach { name ->
                Text("$name\n${previous.publicKeys[name].orEmpty()}", style = MaterialTheme.typography.bodySmall)
                MidnightSettingSwitchRow("Revoke $name", name in revoked, { value -> revoked = if (value) revoked + name else revoked - name },
                    enabled = name !in previous.revokedKeyIds, description = if (name in previous.revokedKeyIds) "Already revoked; this cannot be undone." else null)
            }
            SourceManagementField("New signing key ID", id, { id = it.take(65) })
            SourceManagementField("New public key (64 x-only hex characters)", key, { key = it.take(130) })
            MidnightInlineNotice("Revocation stops installed code signed by that key from loading. Install packages verified by a new approved key before retiring an old one.", tone = MidnightNoticeTone.WARNING)
            if (approved == null) MidnightInlineNotice("Check the new key ID and public key. Existing IDs cannot be assigned different keys.", tone = MidnightNoticeTone.ERROR)
            MidnightSettingSwitchRow("I approve these repository key changes", confirmed, { confirmed = it })
        }
        MidnightFilledAction("Save approval", { approved?.let { onApprove(previous, it) } }, enabled = confirmed && approved != null && approved != previous)
        MidnightQuietAction("Cancel", onDismiss)
    }
}

@Composable
internal fun RepositoryRenameDialog(repository: ExtensionRepositoryRecord, onDismiss: () -> Unit, onRename: (String?) -> Unit) {
    var name by rememberSaveable { mutableStateOf(repository.customName.orEmpty()) }
    MidnightModal(onDismiss = onDismiss) {
        MidnightModalTitle("Repository", "Display name", "An empty name restores the repository's published name. Refreshes preserve your choice.")
        SourceManagementField("Custom name", name, { name = it.take(128) })
        Spacer(Modifier.height(12.dp))
        MidnightFilledAction("Save", { onRename(name.trim().ifEmpty { null }) })
        MidnightQuietAction("Cancel", onDismiss)
    }
}

@Composable
internal fun SourceManagementField(label: String, value: String, onChange: (String) -> Unit) {
    if (LocalAppDeviceProfile.current.isTv) {
        Text(label, style = MaterialTheme.typography.labelMedium)
        TvNativeTextField(value, onChange, hint = label, modifier = Modifier.fillMaxWidth())
    } else OutlinedTextField(value, onChange, label = { Text(label) }, singleLine = true, modifier = Modifier.fillMaxWidth())
}
