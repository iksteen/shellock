package org.thegraveyard.shellock.ui

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.thegraveyard.shellock.AppContainer
import org.thegraveyard.shellock.core.KeyException
import org.thegraveyard.shellock.core.KeyMaterial
import org.thegraveyard.shellock.core.KeySpec
import org.thegraveyard.shellock.core.exportKey
import org.thegraveyard.shellock.core.generateKey
import org.thegraveyard.shellock.core.importKey
import org.thegraveyard.shellock.core.keyNeedsPassphrase
import org.thegraveyard.shellock.data.Identity
import org.thegraveyard.shellock.data.SshKey
import org.thegraveyard.shellock.data.keyComment
import org.thegraveyard.shellock.vault.Secret
import org.thegraveyard.shellock.vault.access
import org.thegraveyard.shellock.vault.setAlwaysAsk

private const val MAX_KEY_FILE = 64 * 1024

private enum class KeyType(val label: String, val hint: String, val specs: List<KeySpec>) {
    ED25519("Ed25519", "Small and fast. Works with nearly every server.", listOf(KeySpec.Ed25519)),
    HYBRID(
        "ML-DSA-44 + Ed25519",
        "Also safe against future quantum computers. Needs OpenSSH 10.6 or later on the server.",
        listOf(KeySpec.MlDsa44Ed25519),
    ),
    ECDSA("ECDSA", "For servers that require the NIST curves.", listOf(KeySpec.EcdsaP256, KeySpec.EcdsaP384, KeySpec.EcdsaP521)),
    RSA("RSA", "For old servers. Large and slow.", listOf(KeySpec.Rsa(4096u), KeySpec.Rsa(3072u))),
}

private fun name(spec: KeySpec) = when (spec) {
    KeySpec.Ed25519 -> "256 bits"
    KeySpec.MlDsa44Ed25519 -> "Hybrid"
    KeySpec.EcdsaP256 -> "P-256"
    KeySpec.EcdsaP384 -> "P-384"
    KeySpec.EcdsaP521 -> "P-521"
    is KeySpec.Rsa -> "${spec.bits} bits"
}

private suspend fun AppContainer.saveKey(name: String, material: KeyMaterial, alwaysAsk: Boolean) = try {
    val sealed = vault.access(alwaysAsk) { it.seal(Secret.PRIVATE_KEY, material.privateKey) }
    val title = name.trim().ifEmpty { material.comment }.ifEmpty { keyTypeName(material.algorithm, material.bits?.toInt()) }
    database.keys().insert(
        SshKey(0, title, material.algorithm, material.bits?.toInt(), material.publicKey, material.fingerprint, alwaysAsk, sealed),
    )
} finally {
    material.privateKey.fill(0)
}

@Composable
fun AddKeyScreen(onDone: () -> Unit) {
    SecureWindow()
    var tab by remember { mutableIntStateOf(0) }
    FormScreen("Add key", onDone) {
        PrimaryTabRow(tab) {
            listOf("Generate", "Import").forEachIndexed { index, title ->
                Tab(tab == index, { tab = index }, text = { Text(title) })
            }
        }
        if (tab == 0) GenerateKey(onDone) else ImportKey(onDone)
    }
}

@Composable
private fun GenerateKey(onDone: () -> Unit) {
    val container = LocalContainer.current
    val messages = LocalMessages.current
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var type by remember { mutableStateOf(KeyType.ED25519) }
    var spec by remember(type) { mutableStateOf(type.specs.first()) }
    var alwaysAsk by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    NameField(name, { name = it }, placeholder = "My phone")
    KeyType.entries.forEach {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.RadioButton) { type = it },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(type == it, null, Modifier.padding(end = 16.dp))
            Column {
                Text(it.label)
                Hint(it.hint)
            }
        }
    }
    if (type.specs.size > 1) Choice("Size", type.specs, spec, { spec = it }, name = ::name)
    AskEveryTime(alwaysAsk) { alwaysAsk = it }
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    Button({
        busy = true
        scope.launchReporting(messages) {
            try {
                val material = withContext(Dispatchers.Default) { generateKey(spec) }
                container.saveKey(name, material, alwaysAsk)
                onDone()
            } finally {
                busy = false
            }
        }
    }, Modifier.fillMaxWidth(), enabled = !busy) { Text("Generate key") }
}

@Composable
private fun AskEveryTime(checked: Boolean, requiredBy: Identity? = null, onChange: (Boolean) -> Unit) = SwitchRow(
    "Ask every time",
    if (requiredBy == null) {
        "Needs your fingerprint or screen lock for each use, even if the vault is open."
    } else {
        "Needed for the identity “${requiredBy.name}”, which asks every time."
    },
    checked, enabled = requiredBy == null, onChange,
)

private fun readKeyFile(context: Context, uri: Uri): String {
    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readNBytesCompat(MAX_KEY_FILE + 1) }
        ?: error("The file could not be opened")
    check(bytes.size <= MAX_KEY_FILE) { "That file is too large to be a key" }
    return bytes.decodeToString()
}

private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
    val buffer = ByteArray(limit)
    var size = 0
    while (size < limit) {
        val count = read(buffer, size, limit - size)
        if (count < 0) break
        size += count
    }
    return buffer.copyOf(size).also { buffer.fill(0) }
}

@Composable
private fun ImportKey(onDone: () -> Unit) {
    val container = LocalContainer.current
    val messages = LocalMessages.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var text by remember { mutableStateOf("") }
    val isProtected = remember(text) { keyNeedsPassphrase(text.toByteArray()) }
    var passphrase by remember(isProtected) { mutableStateOf("") }
    var passphraseError by remember(text) { mutableStateOf<String?>(null) }
    var alwaysAsk by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launchReporting(messages) {
                text = withContext(Dispatchers.IO) { readKeyFile(context, uri) }
                passphrase = ""
            }
        }
    }

    Hint("OpenSSH, PEM (PKCS#1, PKCS#8) and PuTTY files. The key is stored in the vault; the original file is not changed.")
    OutlinedButton({ picker.launch(arrayOf("*/*")) }, Modifier.fillMaxWidth()) { Text("Choose a file") }
    CodeField(
        text,
        { text = it },
        "Or paste the private key",
        Modifier.heightIn(min = 140.dp, max = 260.dp),
        placeholder = "-----BEGIN OPENSSH PRIVATE KEY-----",
        keyboard = androidx.compose.ui.text.input.KeyboardType.Password,
        singleLine = false,
    )
    PasswordField(
        passphrase,
        {
            passphrase = it
            passphraseError = null
        },
        "Passphrase",
        supporting = passphraseError
            ?: if (isProtected) "This key is protected with a passphrase" else "Only for a key that is protected with one",
        error = passphraseError != null,
        enabled = isProtected,
    )
    NameField(name, { name = it }, "Name (optional)")
    AskEveryTime(alwaysAsk) { alwaysAsk = it }
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    Button({
        busy = true
        scope.launchReporting(messages) {
            try {
                // Deriving the key from a passphrase is slow on purpose.
                val material = withContext(Dispatchers.Default) { importKey(text.toByteArray(), passphrase) }
                container.saveKey(name, material, alwaysAsk)
                onDone()
            } catch (_: KeyException.PassphraseRequired) {
                passphraseError = "Enter the passphrase of this key"
            } catch (_: KeyException.WrongPassphrase) {
                passphraseError = "That passphrase is not correct"
            } finally {
                busy = false
            }
        }
    }, Modifier.fillMaxWidth(), enabled = !busy && text.isNotBlank()) { Text("Import key") }
}

@Composable
fun KeyDetailsScreen(id: Long, navigation: NavHostController) {
    val onDone: () -> Unit = { navigation.popBackStack() }
    val container = LocalContainer.current
    val messages = LocalMessages.current
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val stored by produceState<Pair<SshKey?, Identity?>>(null to null, id) {
        value = container.database.keys().get(id) to container.database.identities().askingForKey(id)
    }
    val (key, requiredBy) = stored
    var name by remember(key) { mutableStateOf(key?.name.orEmpty()) }
    var alwaysAsk by remember(key) { mutableStateOf(key?.alwaysAsk == true) }
    var exporting by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    val current = key ?: return
    // Follows the name while it is being changed.
    val publicLine = current.publicLine(name.ifBlank { current.name })

    FormScreen("Key", onDone, {
        TextButton({
            scope.launchReporting(messages) {
                container.database.setAlwaysAsk(container.vault, id, alwaysAsk)
                container.database.keys().rename(id, name.trim())
                onDone()
            }
        }, enabled = name.isNotBlank() && (name != current.name || alwaysAsk != current.alwaysAsk)) { Text("Save") }
    }) {
        NameField(name, { name = it })
        Text(keyTypeName(current.algorithm, current.bits))
        SelectionContainer {
            Text(current.fingerprint, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
        }
        SectionTitle("Public key")
        Button({ navigation.navigate(InstallKey(id)) }, Modifier.fillMaxWidth()) { Text("Install on a server") }
        Hint("Or add this line to ~/.ssh/authorized_keys on the server yourself. It is not secret.")
        // A part of a key is of no use, so it cannot be selected.
        val shortened = publicLine.length > 400
        @Composable
        fun line(text: String) = Text(text, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
        if (shortened) {
            line(publicLine.take(300) + "…" + publicLine.takeLast(60))
            Hint("Shortened here. Copy and Share give the whole line.")
        } else {
            SelectionContainer { line(publicLine) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton({
                scope.launch {
                    clipboard.setClipEntry(ClipData.newPlainText("SSH public key", publicLine).toClipEntry())
                }
            }) { Text("Copy") }
            OutlinedButton({
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, publicLine)
                context.startActivity(Intent.createChooser(send, null))
            }) { Text("Share") }
        }
        SectionTitle("Private key")
        Hint("Stored in the vault.")
        AskEveryTime(alwaysAsk, requiredBy) { alwaysAsk = it }
        OutlinedButton({ exporting = true }) { Text("Export with a passphrase") }
        TextButton({ confirmDelete = true }) { Text("Delete key", color = MaterialTheme.colorScheme.error) }
    }
    if (exporting) ExportDialog(current) { exporting = false }
    if (confirmDelete) {
        ConfirmDialog(
            "Delete key?",
            "“${current.name}” will be gone for good, unless you exported it. Identities and connections that use it lose it.",
            "Delete", { confirmDelete = false },
        ) {
            scope.launchReporting(messages) {
                container.database.keys().delete(id)
                onDone()
            }
        }
    }
}

@Composable
private fun ExportDialog(key: SshKey, onDone: () -> Unit) {
    SecureWindow()
    val container = LocalContainer.current
    val messages = LocalMessages.current
    val context = LocalContext.current
    // Outlives the dialog, which is closed before the file is written.
    val scope = container.scope
    var passphrase by remember { mutableStateOf("") }
    var repeated by remember { mutableStateOf("") }
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        onDone()
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launchReporting(messages) {
            // Always asks, because this takes the key out of the vault.
            val private = container.vault.run {
                if (!key.alwaysAsk) lock()
                access(key.alwaysAsk) { it.open(Secret.PRIVATE_KEY, key.privateKey) }
            }
            val exported = try {
                withContext(Dispatchers.Default) { exportKey(private, passphrase, keyComment(key.name)) }
            } finally {
                private.fill(0)
            }
            withContext(Dispatchers.IO) {
                context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(exported.toByteArray()) }
                    ?: error("The file could not be written")
            }
            messages.showSnackbar("Key exported")
        }
    }
    val mismatch = repeated.isNotEmpty() && repeated != passphrase
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDone,
        title = { Text("Export private key") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("The file can be used by anyone who has it and knows this passphrase.")
                PasswordField(passphrase, { passphrase = it }, "Passphrase")
                PasswordField(repeated, { repeated = it }, "Repeat passphrase", error = mismatch, supporting = if (mismatch) "Not the same" else null)
            }
        },
        confirmButton = {
            TextButton(
                { saver.launch(key.name.replace(Regex("[^A-Za-z0-9._-]+"), "_").ifEmpty { "id" }) },
                enabled = passphrase.isNotEmpty() && passphrase == repeated,
            ) { Text("Choose where") }
        },
        dismissButton = { TextButton(onDone) { Text("Cancel") } },
    )
}
