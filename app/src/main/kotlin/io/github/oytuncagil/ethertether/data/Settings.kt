// SPDX-FileCopyrightText: 2026 Oytun Cagil Koltuk
// SPDX-License-Identifier: Apache-2.0 OR GPL-3.0-or-later

package io.github.oytuncagil.ethertether.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.SharedPreferencesMigration
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/** The app theme. */
enum class ThemeChoice { SYSTEM, LIGHT, DARK }

/**
 * Every setting of the app.
 *
 * @property loaded false only for the placeholder before the stored settings were read
 * @property keepArmed start again whenever the adapter is plugged in again
 * @property startAtBoot arm the selected profile after the phone starts (needs Shizuku running)
 * @property alertOnExternalStop notify when tethering stops without EtherTether stopping it
 * @property language a language tag ("en", "tr", "de"), or empty for the phone's language
 * @property armedProfileId the profile EtherTether kept armed or serving, or that waited for
 *   Shizuku, so the state survives Android ending the app process; null when nothing was armed
 * @property armedServed whether [armedProfileId] served (or Android reported it serving) when it
 *   was saved; if it no longer serves in a new process, it stopped meanwhile
 * @property armedInterface the Ethernet interface the engine reported last, to find it in
 *   Android's tethering broadcast in a new process
 * @property stopPending a Stop that could not reach Android while Shizuku was away
 * @property savedBoot the phone's boot when the state above was saved; a state from an earlier
 *   boot is not restored. Null for a state saved before EtherTether recorded the boot
 */
data class Settings(
    val loaded: Boolean = false,
    val theme: ThemeChoice = ThemeChoice.SYSTEM,
    val dynamicColor: Boolean = true,
    val language: String = "",
    val keepArmed: Boolean = false,
    val startAtBoot: Boolean = false,
    val alertOnExternalStop: Boolean = true,
    val developerMode: Boolean = false,
    val onboardingDone: Boolean = false,
    val armedProfileId: String? = null,
    val armedServed: Boolean = false,
    val armedInterface: String? = null,
    val stopPending: Boolean = false,
    val savedBoot: BootMark? = null,
)

/** Reads and changes [Settings]. Faked in tests. */
interface SettingsStore {
    /** The current settings; [Settings.loaded] is false until they were read. */
    val settings: StateFlow<Settings>

    /** Changes the settings with [transform]. */
    suspend fun update(transform: (Settings) -> Settings)
}

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "settings_v2",
    // Early builds kept the developer switch in SharedPreferences "settings".
    produceMigrations = { context -> listOf(SharedPreferencesMigration(context, "settings")) },
)

/** [SettingsStore] in DataStore, private to the app and never backed up. */
class DataStoreSettings(context: Context, scope: CoroutineScope) : SettingsStore {
    private val store = context.applicationContext.settingsDataStore

    override val settings: StateFlow<Settings> = store.data
        .map(::read)
        .stateIn(scope, SharingStarted.Eagerly, Settings())

    override suspend fun update(transform: (Settings) -> Settings) {
        store.edit { preferences ->
            val next = transform(read(preferences))
            preferences[THEME] = next.theme.name
            preferences[DYNAMIC] = next.dynamicColor
            preferences[LANGUAGE] = next.language
            preferences[KEEP_ARMED] = next.keepArmed
            preferences[BOOT] = next.startAtBoot
            preferences[ALERTS] = next.alertOnExternalStop
            preferences[DEVELOPER] = next.developerMode
            preferences[ONBOARDING] = next.onboardingDone
            next.armedProfileId?.let { preferences[ARMED] = it } ?: preferences.remove(ARMED)
            preferences[ARMED_SERVED] = next.armedServed
            next.armedInterface?.let { preferences[ARMED_INTERFACE] = it } ?: preferences.remove(ARMED_INTERFACE)
            preferences[STOP_PENDING] = next.stopPending
            next.savedBoot?.let {
                preferences[BOOT_COUNT] = it.count
                preferences[BOOT_STARTED] = it.startedAtMs
            } ?: run {
                preferences.remove(BOOT_COUNT)
                preferences.remove(BOOT_STARTED)
            }
        }
    }

    private fun read(preferences: Preferences) = Settings(
        loaded = true,
        theme = ThemeChoice.entries.firstOrNull { it.name == preferences[THEME] } ?: ThemeChoice.SYSTEM,
        dynamicColor = preferences[DYNAMIC] ?: true,
        language = preferences[LANGUAGE].orEmpty(),
        keepArmed = preferences[KEEP_ARMED] ?: false,
        startAtBoot = preferences[BOOT] ?: false,
        alertOnExternalStop = preferences[ALERTS] ?: true,
        developerMode = preferences[DEVELOPER] ?: false,
        onboardingDone = preferences[ONBOARDING] ?: false,
        armedProfileId = preferences[ARMED],
        armedServed = preferences[ARMED_SERVED] ?: false,
        armedInterface = preferences[ARMED_INTERFACE],
        stopPending = preferences[STOP_PENDING] ?: false,
        savedBoot = preferences[BOOT_STARTED]?.let { BootMark(preferences[BOOT_COUNT] ?: -1, it) },
    )

    private companion object {
        val THEME = stringPreferencesKey("theme")
        val DYNAMIC = booleanPreferencesKey("dynamic_color")
        val LANGUAGE = stringPreferencesKey("language")
        val KEEP_ARMED = booleanPreferencesKey("keep_armed")
        val BOOT = booleanPreferencesKey("start_at_boot")
        val ALERTS = booleanPreferencesKey("alert_external_stop")

        /** Same key as in the old SharedPreferences, so the migrated value is picked up. */
        val DEVELOPER = booleanPreferencesKey("developer_mode")
        val ONBOARDING = booleanPreferencesKey("onboarding_done")
        val ARMED = stringPreferencesKey("armed_profile")
        val ARMED_SERVED = booleanPreferencesKey("armed_served")
        val ARMED_INTERFACE = stringPreferencesKey("armed_interface")
        val STOP_PENDING = booleanPreferencesKey("stop_pending")
        val BOOT_COUNT = intPreferencesKey("saved_boot_count")
        val BOOT_STARTED = longPreferencesKey("saved_boot_started")
    }
}
