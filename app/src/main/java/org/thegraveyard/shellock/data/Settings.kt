package org.thegraveyard.shellock.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import org.thegraveyard.shellock.keybar.BarKey
import org.thegraveyard.shellock.keybar.DefaultKeyBar
import org.thegraveyard.shellock.keybar.decodeKeyBar
import org.thegraveyard.shellock.keybar.encodeKeyBar

data class Settings(
    val vaultTimeoutMinutes: Int = 5,
    val backgroundPolicy: BackgroundPolicy = BackgroundPolicy.ASK,
    val fontSize: Int = 12,
    val keepScreenOn: Boolean = false,
    val keyBar: List<BarKey> = DefaultKeyBar,
)

private val Context.store: DataStore<Preferences> by preferencesDataStore(
    "settings",
    ReplaceFileCorruptionHandler { emptyPreferences() },
)

class SettingsStore(private val context: Context, scope: CoroutineScope) {
    val settings: StateFlow<Settings> = context.store.data
        .map { stored ->
            val default = Settings()
            Settings(
                vaultTimeoutMinutes = stored[VAULT_TIMEOUT] ?: default.vaultTimeoutMinutes,
                backgroundPolicy = BackgroundPolicy.entries.find { it.name == stored[BACKGROUND_POLICY] }
                    ?: default.backgroundPolicy,
                fontSize = stored[FONT_SIZE] ?: default.fontSize,
                keepScreenOn = stored[KEEP_SCREEN_ON] ?: default.keepScreenOn,
                keyBar = stored[KEY_BAR]?.let(::decodeKeyBar) ?: default.keyBar,
            )
        }
        .stateIn(scope, SharingStarted.Eagerly, Settings())

    suspend fun update(change: (Settings) -> Settings) {
        val new = change(settings.value)
        context.store.edit { stored ->
            stored[VAULT_TIMEOUT] = new.vaultTimeoutMinutes
            stored[BACKGROUND_POLICY] = new.backgroundPolicy.name
            stored[FONT_SIZE] = new.fontSize
            stored[KEEP_SCREEN_ON] = new.keepScreenOn
            // Not stored while unchanged, so that a better default reaches everyone else.
            if (new.keyBar == DefaultKeyBar) {
                stored.remove(KEY_BAR)
            } else {
                stored[KEY_BAR] = encodeKeyBar(new.keyBar)
            }
        }
    }

    private companion object {
        val VAULT_TIMEOUT = intPreferencesKey("vault_timeout_minutes")
        val BACKGROUND_POLICY = stringPreferencesKey("background_policy")
        val FONT_SIZE = intPreferencesKey("font_size")
        val KEEP_SCREEN_ON = booleanPreferencesKey("keep_screen_on")
        val KEY_BAR = stringPreferencesKey("key_bar")
    }
}
