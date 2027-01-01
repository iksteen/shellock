package org.thegraveyard.shellock.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import org.thegraveyard.shellock.AppContainer
import org.thegraveyard.shellock.R
import org.thegraveyard.shellock.keybar.KeyBarEditorScreen

@Serializable object Home

@Serializable data class SessionRoute(val id: String)

@Serializable data class EditConnection(val id: Long = 0)

@Serializable data class EditIdentity(val id: Long = 0)

@Serializable object AddKey

@Serializable data class KeyDetails(val id: Long)

@Serializable data class InstallKey(val id: Long)

@Serializable object KnownHosts

@Serializable object EditKeyBar

@Serializable object ShowLicenses

@Serializable data class ShowLicense(val index: Int)

@Serializable data class FilesRoute(val id: String)

@Serializable object ShareRoute

private enum class Tab(val label: String, val icon: Int) {
    CONNECTIONS("Connections", R.drawable.ic_connections),
    IDENTITIES("Identities", R.drawable.ic_key),
    SNIPPETS("Snippets", R.drawable.ic_snippet),
    SETTINGS("Settings", R.drawable.ic_settings),
}

val NavHostController.shownSession: String?
    get() = currentBackStackEntry?.takeIf { it.destination.hasRoute<SessionRoute>() }?.toRoute<SessionRoute>()?.id

/** Shows a session in place of any other, so that Back always leads to the overview. */
fun NavHostController.showSession(id: String) {
    if (shownSession == id) return
    navigate(SessionRoute(id)) {
        popUpTo<Home>()
        launchSingleTop = true
    }
}

/** Opens the connection of a shortcut, or returns to its session if there is one. */
private suspend fun AppContainer.showConnection(id: Long, navigation: NavHostController): Boolean {
    // An earlier session may still have to be read from storage.
    sessions.restored.first { it }
    val connection = database.connections().get(id) ?: return false
    sessions.endInstallation()
    val session = sessions.openSession(connection) ?: sessions.open(connection)
    navigation.showSession(session.id)
    return true
}

@Composable
private fun RequestedConnection(container: AppContainer, navigation: NavHostController, messages: SnackbarHostState) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        // Not earlier: a session that starts in the background is paused or ended at once.
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            container.requestedConnection.filterNotNull().collect { id ->
                val found = container.showConnection(id, navigation)
                container.requestedConnection.compareAndSet(id, null)
                if (!found) launch { messages.showSnackbar("This connection no longer exists") }
            }
        }
    }
}

@Composable
private fun RequestedBrowser(container: AppContainer, navigation: NavHostController) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            container.requestedBrowser.filterNotNull().collect { id ->
                container.requestedBrowser.compareAndSet(id, null)
                if (container.sessions.findBrowser(id) != null) navigation.navigate(FilesRoute(id)) { launchSingleTop = true }
            }
        }
    }
}

@Composable
private fun RequestedShare(container: AppContainer, navigation: NavHostController) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            container.shared.filterNotNull().collect {
                if (navigation.currentBackStackEntry?.destination?.hasRoute<ShareRoute>() != true) {
                    navigation.navigate(ShareRoute) { launchSingleTop = true }
                }
            }
        }
    }
}

@Composable
private fun SessionMessages(container: AppContainer, messages: SnackbarHostState) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            container.sessions.messages.collect { messages.showSnackbar(it, duration = SnackbarDuration.Long) }
        }
    }
}

@Composable
fun App(container: AppContainer) {
    val navigation = rememberNavController()
    val messages = remember { SnackbarHostState() }
    CompositionLocalProvider(LocalContainer provides container, LocalMessages provides messages) {
        NavHost(navigation, startDestination = Home) {
            composable<Home> { HomeScreen(navigation) }
            composable<SessionRoute> { SessionScreen(it.toRoute<SessionRoute>().id, navigation) }
            composable<EditConnection> { ConnectionEditScreen(it.toRoute<EditConnection>().id, navigation) }
            composable<EditIdentity> { IdentityEditScreen(it.toRoute<EditIdentity>().id, navigation::popBackStack) }
            composable<AddKey> { AddKeyScreen(navigation::popBackStack) }
            composable<KeyDetails> { KeyDetailsScreen(it.toRoute<KeyDetails>().id, navigation) }
            composable<InstallKey> { InstallKeyScreen(it.toRoute<InstallKey>().id, navigation) }
            composable<KnownHosts> { KnownHostsScreen(navigation::popBackStack) }
            composable<EditKeyBar> { KeyBarEditorScreen(navigation::popBackStack) }
            composable<ShowLicenses> { LicensesScreen(navigation::popBackStack) { navigation.navigate(ShowLicense(it)) } }
            composable<ShareRoute> { ShareScreen(navigation) }
            composable<FilesRoute> { FileBrowserScreen(it.toRoute<FilesRoute>().id, navigation, it.lifecycle) }
            composable<ShowLicense> { LicenseScreen(it.toRoute<ShowLicense>().index, navigation::popBackStack) }
        }
        RequestedConnection(container, navigation, messages)
        RequestedBrowser(container, navigation)
        RequestedShare(container, navigation)
        SessionMessages(container, messages)
    }
}

@Composable
private fun HomeScreen(navigation: NavHostController) {
    var tab by rememberSaveable { mutableStateOf(Tab.CONNECTIONS) }
    Scaffold(
        bottomBar = {
            NavigationBar {
                Tab.entries.forEach {
                    NavigationBarItem(
                        selected = tab == it,
                        onClick = { tab = it },
                        icon = { AppIcon(it.icon, null) },
                        label = { Text(it.label) },
                    )
                }
            }
        },
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0),
    ) { padding ->
        androidx.compose.foundation.layout.Box(Modifier.padding(padding)) {
            when (tab) {
                Tab.CONNECTIONS -> ConnectionsScreen(navigation)
                Tab.IDENTITIES -> IdentitiesScreen(navigation)
                Tab.SNIPPETS -> SnippetsScreen()
                Tab.SETTINGS -> SettingsScreen(navigation)
            }
        }
    }
}
