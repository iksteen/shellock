package org.thegraveyard.shellock.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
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

private enum class Tab(val label: String, val icon: Int) {
    CONNECTIONS("Connections", R.drawable.ic_connections),
    IDENTITIES("Identities", R.drawable.ic_key),
    SNIPPETS("Snippets", R.drawable.ic_snippet),
    SETTINGS("Settings", R.drawable.ic_settings),
}

/** Shows a session in place of any other, so that Back always leads to the overview. */
fun NavHostController.showSession(id: String) = navigate(SessionRoute(id)) {
    popUpTo<Home>()
    launchSingleTop = true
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
        }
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
