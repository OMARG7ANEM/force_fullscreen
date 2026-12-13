package com.fullstage.tablet.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.fullStageDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "fullstage_preferences"
)

class ProfileRepository(context: Context) {

    private val dataStore = context.applicationContext.fullStageDataStore
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val prettyJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    private val keyProfiles = stringPreferencesKey("app_profiles_json")
    private val keySettings = stringPreferencesKey("global_settings_json")

    private val _profiles = MutableStateFlow<Map<String, AppProfile>>(emptyMap())
    val profiles: StateFlow<Map<String, AppProfile>> = _profiles.asStateFlow()

    private val _settings = MutableStateFlow(GlobalSettings())
    val settings: StateFlow<GlobalSettings> = _settings.asStateFlow()

    private val _recentPackages = MutableStateFlow<List<String>>(emptyList())
    val recentPackages: StateFlow<List<String>> = _recentPackages.asStateFlow()

    private val _isLoaded = MutableStateFlow(false)
    val isLoaded: StateFlow<Boolean> = _isLoaded.asStateFlow()

    init {
        scope.launch {
            dataStore.data.map { prefs ->
                val rawProfiles = prefs[keyProfiles]
                val decodedProfiles = if (rawProfiles.isNullOrBlank()) {
                    emptyMap()
                } else {
                    runCatching { json.decodeFromString<Map<String, AppProfile>>(rawProfiles) }
                        .getOrDefault(emptyMap())
                        .mapValues { (_, profile) ->
                            // Seamlessly migrate deprecated strategies to HyperOS Native (120Hz)
                            if (profile.strategy == FullscreenStrategy.FIXED_ROTATION ||
                                profile.strategy == FullscreenStrategy.LETTERBOX_EXPAND
                            ) {
                                profile.copy(strategy = FullscreenStrategy.HYPEROS_NATIVE)
                            } else {
                                profile
                            }
                        }
                }

                val rawSettings = prefs[keySettings]
                val decodedSettings = if (rawSettings.isNullOrBlank()) {
                    GlobalSettings()
                } else {
                    runCatching { json.decodeFromString<GlobalSettings>(rawSettings) }
                        .getOrDefault(GlobalSettings())
                }
                decodedProfiles to decodedSettings
            }.collect { (decodedProfiles, decodedSettings) ->
                _profiles.value = decodedProfiles
                _settings.value = decodedSettings
                _isLoaded.value = true
            }
        }
    }

    fun getProfile(packageName: String): AppProfile? = _profiles.value[packageName]

    fun getOrCreateDefaultProfile(packageName: String): AppProfile {
        val currentSettings = _settings.value
        return _profiles.value[packageName] ?: AppProfile(
            packageName = packageName,
            enabled = false,
            orientationMode = currentSettings.defaultOrientationMode,
            dpiScalePercent = currentSettings.defaultDpiScalePercent
        )
    }

    fun recordRecentPackage(packageName: String) {
        if (packageName.isBlank()) return
        val current = _recentPackages.value
        if (current.firstOrNull() == packageName) return
        val updated = buildList(25) {
            add(packageName)
            for (pkg in current) {
                if (pkg != packageName && size < 25) add(pkg)
            }
        }
        _recentPackages.value = updated
    }

    suspend fun saveProfile(profile: AppProfile) {
        val updated = _profiles.value.toMutableMap().apply {
            put(profile.packageName, profile)
        }
        _profiles.value = updated
        dataStore.edit { prefs ->
            prefs[keyProfiles] = json.encodeToString(updated)
        }
    }

    suspend fun removeProfile(packageName: String) {
        val updated = _profiles.value.toMutableMap().apply {
            remove(packageName)
        }
        _profiles.value = updated
        dataStore.edit { prefs ->
            prefs[keyProfiles] = json.encodeToString(updated)
        }
    }

    suspend fun setAppEnabled(packageName: String, enabled: Boolean) {
        val current = getOrCreateDefaultProfile(packageName)
        saveProfile(current.copy(enabled = enabled))
    }

    suspend fun adjustDpiScale(packageName: String, deltaPercent: Int): AppProfile {
        val current = getOrCreateDefaultProfile(packageName)
        val clamped = (current.dpiScalePercent + deltaPercent).coerceIn(65, 115)
        val updated = current.copy(dpiScalePercent = clamped)
        saveProfile(updated)
        return updated
    }

    suspend fun updateSettings(transform: (GlobalSettings) -> GlobalSettings) {
        val updated = transform(_settings.value)
        _settings.value = updated
        dataStore.edit { prefs ->
            prefs[keySettings] = json.encodeToString(updated)
        }
    }

    fun exportBackupJson(): String {
        val backup = FullStageBackup(
            version = 1,
            settings = _settings.value,
            profiles = _profiles.value
        )
        return prettyJson.encodeToString(backup)
    }

    suspend fun importBackupJson(rawJson: String): Result<Int> = runCatching {
        val parsed = json.decodeFromString<FullStageBackup>(rawJson)
        val migratedProfiles = parsed.profiles.mapValues { (_, profile) ->
            if (profile.strategy == FullscreenStrategy.FIXED_ROTATION ||
                profile.strategy == FullscreenStrategy.LETTERBOX_EXPAND
            ) {
                profile.copy(strategy = FullscreenStrategy.HYPEROS_NATIVE)
            } else {
                profile
            }
        }
        _profiles.value = migratedProfiles
        _settings.value = parsed.settings
        dataStore.edit { prefs ->
            prefs[keyProfiles] = json.encodeToString(migratedProfiles)
            prefs[keySettings] = json.encodeToString(parsed.settings)
        }
        migratedProfiles.size
    }
}
