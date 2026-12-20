package org.thegraveyard.shellock.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import kotlin.math.roundToInt
import org.thegraveyard.shellock.R
import org.thegraveyard.shellock.data.BackgroundPolicy
import org.thegraveyard.shellock.data.FontSizes
import org.thegraveyard.shellock.data.KnownHost
import org.thegraveyard.shellock.data.Settings

private val timeouts = listOf(0, 1, 5, 15, 60)

@Composable
fun SettingsScreen(navigation: NavHostController) {
    val container = LocalContainer.current
    val messages = LocalMessages.current
    val scope = rememberCoroutineScope()
    val settings by container.settings.settings.collectAsStateWithLifecycle()
    val unlocked by container.vault.unlocked.collectAsStateWithLifecycle()
    val vaultKeys by remember { container.database.vault().keys() }.collectAsStateWithLifecycle(emptyList())
    var confirmReset by remember { mutableStateOf(false) }
    fun update(change: (Settings) -> Settings) = scope.launchReporting(messages) { container.settings.update(change) }

    Screen("Settings") { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            Arrangement.spacedBy(8.dp),
        ) {
            SectionTitle("Vault")
            when {
                vaultKeys.isEmpty() -> LinkRow("Set up the vault", "Happens by itself when you save a password or key") {
                    scope.launchReporting(messages) { container.vault.unlock() }
                }

                unlocked -> LinkRow("Lock now", "The vault is open") { scope.launchReporting(messages) { container.vault.lock() } }

                else -> LinkRow("Unlock", "The vault is locked") { scope.launchReporting(messages) { container.vault.unlock() } }
            }
            Choice(
                "Lock after leaving the app", timeouts, settings.vaultTimeoutMinutes,
                { update { old -> old.copy(vaultTimeoutMinutes = it) } },
            ) {
                when (it) {
                    0 -> "Immediately"
                    1 -> "After 1 minute"
                    60 -> "After 1 hour"
                    else -> "After $it minutes"
                }
            }
            if (vaultKeys.isNotEmpty()) {
                LinkRow("Reset the vault", "Deletes all saved passwords and keys") { confirmReset = true }
            }

            SectionTitle("Sessions")
            Choice(
                "When leaving an SSH or telnet session", BackgroundPolicy.entries, settings.backgroundPolicy,
                { update { old -> old.copy(backgroundPolicy = it) } },
                "Connections can have their own setting. Mosh always pauses in the background.",
            ) { it.label }
            SwitchRow("Keep the screen on", "While a terminal is open", settings.keepScreenOn) {
                update { old -> old.copy(keepScreenOn = it) }
            }
            LinkRow("Known hosts", "Servers whose identity you have confirmed") { navigation.navigate(KnownHosts) }

            SectionTitle("Terminal")
            var size by remember(settings.fontSize) { mutableFloatStateOf(settings.fontSize.toFloat()) }
            Text("Text size: ${size.roundToInt()}")
            Text("user@host:~$ ls -la", fontFamily = FontFamily.Monospace, fontSize = size.sp)
            Slider(
                size, { size = it },
                Modifier.semantics { contentDescription = "Text size" },
                valueRange = FontSizes.first.toFloat()..FontSizes.last.toFloat(),
                steps = FontSizes.count() - 2,
                onValueChangeFinished = { update { it.copy(fontSize = size.roundToInt()) } },
            )
            Hint("In a terminal, the volume keys change it too.")
            SwitchRow(
                "Let programs copy",
                "Programs on a server, such as tmux, can put text on your clipboard, but not read it. Connections can have their own setting.",
                settings.remoteCopy,
            ) {
                update { old -> old.copy(remoteCopy = it) }
            }
            LinkRow("Key bar", "The row of keys above the keyboard") { navigation.navigate(EditKeyBar) }

            SectionTitle("About")
            LinkRow("Licences", "Of Shellock and the software it contains") { navigation.navigate(ShowLicenses) }
        }
    }
    if (confirmReset) {
        ConfirmDialog(
            "Reset the vault?",
            "All saved passwords and private keys are deleted for good. Connections and usernames are kept.",
            "Reset", { confirmReset = false },
        ) { scope.launchReporting(messages) { container.vault.reset() } }
    }
}

@Composable
fun KnownHostsScreen(onBack: () -> Unit) {
    val dao = LocalContainer.current.database.knownHosts()
    val messages = LocalMessages.current
    val scope = rememberCoroutineScope()
    val hosts by remember { dao.all() }.collectAsStateWithLifecycle(null)
    var removing by remember { mutableStateOf<KnownHost?>(null) }
    Screen("Known hosts", onBack) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(bottom = 24.dp)) {
            items(hosts.orEmpty(), { "${it.host} ${it.port} ${it.algorithm}" }) { host ->
                ListItem(
                    overlineContent = { Text(keyTypeName(host.algorithm, null)) },
                    headlineContent = { Text(if (host.port == 22) host.host else "${host.host}:${host.port}") },
                    supportingContent = { Text(host.fingerprint, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) },
                    trailingContent = { IconButton({ removing = host }) { AppIcon(R.drawable.ic_close, "Forget ${host.host}") } },
                )
            }
            if (hosts?.isEmpty() == true) {
                item { EmptyState("No known hosts", "Servers appear here after you confirm their key.") }
            }
        }
    }
    removing?.let { host ->
        ConfirmDialog(
            "Forget this key?", "You will be asked to confirm the key of ${host.host} at the next connection.", "Forget",
            { removing = null },
        ) { scope.launchReporting(messages) { dao.delete(host) } }
    }
}
