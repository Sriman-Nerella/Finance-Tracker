package com.example.financetracker.data.prefs

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.financetracker.domain.model.Money
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.uiDataStore by preferencesDataStore(name = "ui_prefs")

enum class ThemeMode { SYSTEM, LIGHT, DARK }

/** App-level user preferences: monthly allowance, theme, and whether chat may use the on-device model. */
class UiPrefs private constructor(context: Context) {
    private val ds = context.applicationContext.uiDataStore

    /** Null until the user sets one. */
    val allowance: Flow<Money?> = ds.data.map { p -> p[ALLOWANCE]?.takeIf { it > 0 }?.let(::Money) }

    val themeMode: Flow<ThemeMode> = ds.data.map { p ->
        p[THEME]?.let { name -> ThemeMode.entries.firstOrNull { it.name == name } } ?: ThemeMode.SYSTEM
    }

    /** User switch for on-device AI in chat. Only has an effect when a local model is available. */
    val localAiEnabled: Flow<Boolean> = ds.data.map { p -> p[LOCAL_AI] ?: true }

    /** True while an allowance or theme change hasn't been backed up to the account yet. */
    val settingsDirty: Flow<Boolean> = ds.data.map { it[SETTINGS_DIRTY] ?: false }

    suspend fun setAllowance(value: Money?) {
        ds.edit { p ->
            if (value == null || value.minor <= 0) p.remove(ALLOWANCE) else p[ALLOWANCE] = value.minor
            p.touchSettings()
        }
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        ds.edit {
            it[THEME] = mode.name
            it.touchSettings()
        }
    }

    // --- Account sync of allowance + theme (newest change wins, see SyncEngine) ---

    data class SyncedSettings(val allowanceMinor: Long?, val themeMode: ThemeMode?, val updatedAt: Long, val dirty: Boolean)

    suspend fun syncedSettings(): SyncedSettings {
        val p = ds.data.first()
        return SyncedSettings(
            allowanceMinor = p[ALLOWANCE]?.takeIf { it > 0 },
            themeMode = p[THEME]?.let { name -> ThemeMode.entries.firstOrNull { it.name == name } },
            updatedAt = p[SETTINGS_AT] ?: 0L,
            dirty = p[SETTINGS_DIRTY] ?: false,
        )
    }

    /** After a push: clean only if nothing changed while it was uploading. */
    suspend fun markSettingsClean(pushedAt: Long) {
        ds.edit { if ((it[SETTINGS_AT] ?: 0L) == pushedAt) it[SETTINGS_DIRTY] = false }
    }

    /** Forgets the account's allowance (theme stays as a device preference until the next sync). */
    suspend fun clearAccountSettings() {
        ds.edit {
            it.remove(ALLOWANCE)
            it.remove(SETTINGS_AT)
            it.remove(SETTINGS_DIRTY)
        }
    }

    /** Takes the account's settings (newer than ours) without marking them for upload. */
    suspend fun applyRemoteSettings(allowanceMinor: Long?, themeMode: ThemeMode?, updatedAt: Long) {
        ds.edit { p ->
            if (allowanceMinor == null || allowanceMinor <= 0) p.remove(ALLOWANCE) else p[ALLOWANCE] = allowanceMinor
            if (themeMode == null) p.remove(THEME) else p[THEME] = themeMode.name
            p[SETTINGS_AT] = updatedAt
            p[SETTINGS_DIRTY] = false
        }
    }

    private fun MutablePreferences.touchSettings() {
        this[SETTINGS_AT] = System.currentTimeMillis()
        this[SETTINGS_DIRTY] = true
    }

    suspend fun setLocalAiEnabled(enabled: Boolean) {
        ds.edit { it[LOCAL_AI] = enabled }
    }

    companion object {
        private val ALLOWANCE = longPreferencesKey("allowance_minor")
        private val THEME = stringPreferencesKey("theme_mode")
        private val LOCAL_AI = booleanPreferencesKey("local_ai_enabled")
        private val SETTINGS_AT = longPreferencesKey("settings_updated_at")
        private val SETTINGS_DIRTY = booleanPreferencesKey("settings_dirty")

        @Volatile private var instance: UiPrefs? = null

        fun get(context: Context): UiPrefs =
            instance ?: synchronized(this) {
                instance ?: UiPrefs(context.applicationContext).also { instance = it }
            }
    }
}
