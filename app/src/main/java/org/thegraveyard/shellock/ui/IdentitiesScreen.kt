package org.thegraveyard.shellock.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import org.thegraveyard.shellock.AppContainer
import org.thegraveyard.shellock.R
import org.thegraveyard.shellock.data.Identity
import org.thegraveyard.shellock.data.SshKey
import org.thegraveyard.shellock.vault.Sealer
import org.thegraveyard.shellock.vault.Secret
import org.thegraveyard.shellock.vault.Vault

suspend fun <T> Vault.access(alwaysAsk: Boolean, block: (Sealer) -> T): T =
    if (alwaysAsk) accessAskingAlways(block) else access(block)

private suspend fun AppContainer.makeKeyAlwaysAsk(id: Long) {
    val key = database.keys().get(id)?.takeUnless { it.alwaysAsk } ?: return
    val plain = vault.access { it.open(Secret.PRIVATE_KEY, key.privateKey) }
    try {
        database.keys().makeAlwaysAsk(id, vault.accessAskingAlways { it.seal(Secret.PRIVATE_KEY, plain) })
    } finally {
        plain.fill(0)
    }
}

/** `ssh-ed25519` and the like, as people know them. */
fun keyTypeName(algorithm: String, bits: Int?) = when (algorithm) {
    "ssh-ed25519" -> "Ed25519"
    "ssh-mldsa44-ed25519" -> "ML-DSA-44 + Ed25519"
    "ssh-rsa" -> "RSA" + (bits?.let { " $it" } ?: "")
    else -> if (algorithm.startsWith("ecdsa-sha2-nistp")) "ECDSA P-" + algorithm.takeLast(3) else algorithm
}

@Composable
fun IdentitiesScreen(navigation: NavHostController) {
    val container = LocalContainer.current
    val identities by remember { container.database.identities().all() }.collectAsStateWithLifecycle(null)
    val keys by remember { container.database.keys().all() }.collectAsStateWithLifecycle(null)
    Screen("Identities and keys") { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(bottom = 24.dp)) {
            item {
                Section("Identities", "Add identity") { navigation.navigate(EditIdentity()) }
            }
            if (identities?.isEmpty() == true) {
                item { Hint("A username, password and key that several connections can share.", Modifier.padding(horizontal = 16.dp)) }
            }
            items(identities.orEmpty(), { "identity-${it.id}" }) { identity ->
                ListItem(
                    headlineContent = { Text(identity.name) },
                    supportingContent = { Text(describe(identity, keys.orEmpty())) },
                    trailingContent = { if (identity.alwaysAsk) AppIcon(R.drawable.ic_lock, "Asks every time") },
                    modifier = Modifier.clickable { navigation.navigate(EditIdentity(identity.id)) },
                )
            }
            item { Section("Keys", "Add key") { navigation.navigate(AddKey) } }
            if (keys?.isEmpty() == true) {
                item { Hint("Generate an SSH key here, or import one you already have.", Modifier.padding(horizontal = 16.dp)) }
            }
            items(keys.orEmpty(), { "key-${it.id}" }) { key ->
                ListItem(
                    headlineContent = { Text(key.name) },
                    supportingContent = { Text(keyTypeName(key.algorithm, key.bits)) },
                    trailingContent = { if (key.alwaysAsk) AppIcon(R.drawable.ic_lock, "Asks every time") },
                    modifier = Modifier.clickable { navigation.navigate(KeyDetails(key.id)) },
                )
            }
        }
    }
}

private fun describe(identity: Identity, keys: List<SshKey>) = listOfNotNull(
    identity.username,
    "password".takeIf { identity.password != null },
    keys.find { it.id == identity.keyId }?.let { "key “${it.name}”" },
).joinToString(" · ").ifEmpty { "Empty" }

@Composable
private fun Section(title: String, action: String, onAction: () -> Unit) = Row(
    Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Text(title, Modifier.weight(1f).semantics { heading() }, MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall)
    TextButton(onAction) { Text(action) }
}

@Composable
fun IdentityEditScreen(id: Long, onDone: () -> Unit) {
    SecureWindow()
    val container = LocalContainer.current
    val messages = LocalMessages.current
    val scope = rememberCoroutineScope()
    var stored by remember { mutableStateOf<Identity?>(null) }
    var ready by remember { mutableStateOf(id == 0L) }
    var name by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf<PasswordEdit>(PasswordEdit.Keep) }
    var keyId by remember { mutableStateOf<Long?>(null) }
    var alwaysAsk by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    val keys by remember { container.database.keys().all() }.collectAsStateWithLifecycle(emptyList())

    LaunchedEffect(id) {
        if (ready) return@LaunchedEffect
        container.database.identities().get(id)?.let {
            stored = it
            name = it.name
            username = it.username.orEmpty()
            keyId = it.keyId
            alwaysAsk = it.alwaysAsk
        }
        ready = true
    }
    if (!ready) return

    fun save() {
        scope.launchReporting(messages) {
            val old = stored
            val sealed = when (val edit = password) {
                is PasswordEdit.Replace -> edit.text.takeIf { it.isNotEmpty() }?.let { text ->
                    container.vault.access(alwaysAsk) { it.seal(Secret.PASSWORD, text.toByteArray()) }
                }

                PasswordEdit.Keep -> if (old?.password != null && old.alwaysAsk != alwaysAsk) {
                    // Has to move to the other data key.
                    val plain = container.vault.access(old.alwaysAsk) { it.open(Secret.PASSWORD, old.password) }
                    try {
                        container.vault.access(alwaysAsk) { it.seal(Secret.PASSWORD, plain) }
                    } finally {
                        plain.fill(0)
                    }
                } else {
                    old?.password
                }
            }
            // Otherwise the key would stay available without asking, for example to another connection.
            if (alwaysAsk) keyId?.let { container.makeKeyAlwaysAsk(it) }
            val user = username.trim().ifEmpty { null }
            val title = name.trim().ifEmpty { user ?: "Identity" }
            container.database.identities().save(Identity(id, title, user, sealed, keyId, alwaysAsk))
            onDone()
        }
    }

    FormScreen(if (id == 0L) "New identity" else "Edit identity", onDone, { TextButton(::save) { Text("Save") } }) {
        NameField(name, { name = it }, placeholder = username.ifEmpty { "Work" })
        CodeField(username, { username = it }, "Username")
        SavedPasswordField(stored?.password != null, password, { password = it }, "Password", "Leave empty to be asked")
        Choice("Key", listOf(null) + keys, keys.find { it.id == keyId }, { keyId = it?.id }) { it?.name ?: "None" }
        SwitchRow("Ask every time", "Needs your fingerprint or screen lock for each connection, even if the vault is open.", alwaysAsk) { alwaysAsk = it }
        val key = keys.find { it.id == keyId }
        if (alwaysAsk && key?.alwaysAsk == false) Hint("The key “${key.name}” will then also ask every time, wherever it is used.")
        if (id != 0L) {
            TextButton({ confirmDelete = true }) { Text("Delete identity", color = MaterialTheme.colorScheme.error) }
        }
    }
    if (confirmDelete) {
        ConfirmDialog(
            "Delete identity?", "Connections that use “$name” will ask for a login instead.", "Delete",
            { confirmDelete = false },
        ) {
            scope.launchReporting(messages) {
                container.database.identities().delete(id)
                onDone()
            }
        }
    }
}
