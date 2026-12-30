package com.craftglass.mcserver.runtime

import android.content.Context
import android.content.SharedPreferences
import com.craftglass.mcserver.model.AppSettings
import com.craftglass.mcserver.model.BackdropStyle
import com.craftglass.mcserver.model.GlassStyle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * SharedPreferences-backed reactive store for [AppSettings].
 */
class AppSettingsStore(
    private val prefs: SharedPreferences,
) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    )

    private val _settings = MutableStateFlow(readFromPrefs())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    val current: AppSettings
        get() = _settings.value

    fun update(transform: (AppSettings) -> AppSettings): AppSettings {
        val updated = sanitize(transform(_settings.value))
        writeToPrefs(updated)
        _settings.value = updated
        return updated
    }

    fun setDarkTheme(dark: Boolean): AppSettings = update { it.copy(darkTheme = dark) }

    fun setGlassStyle(style: GlassStyle): AppSettings = update { it.copy(glassStyle = style) }

    fun setBackdropStyle(style: BackdropStyle): AppSettings = update { it.copy(backdropStyle = style) }

    fun setUseChinaMirror(enabled: Boolean): AppSettings = update { it.copy(useChinaMirror = enabled) }

    fun setDefaultRam(minRamMb: Int, maxRamMb: Int): AppSettings = update {
        val safeMin = minRamMb.coerceIn(256, 8192)
        val safeMax = maxRamMb.coerceIn(safeMin, 12288)
        it.copy(defaultMinRamMb = safeMin, defaultMaxRamMb = safeMax)
    }

    fun setAutoAcceptEula(enabled: Boolean): AppSettings = update { it.copy(autoAcceptEula = enabled) }

    fun setCustomMirrorUrl(url: String): AppSettings = update { it.copy(customMirrorUrl = url.trim()) }

    fun setAutoCheckUpdates(enabled: Boolean): AppSettings = update { it.copy(autoCheckUpdates = enabled) }

    fun resetToDefaults(): AppSettings = update { AppSettings() }

    private fun readFromPrefs(): AppSettings {
        val defaults = AppSettings()
        val glassName = prefs.getString(KEY_GLASS_STYLE, defaults.glassStyle.name)
        val backdropName = prefs.getString(KEY_BACKDROP_STYLE, defaults.backdropStyle.name)
        return sanitize(
            AppSettings(
                darkTheme = prefs.getBoolean(KEY_DARK_THEME, defaults.darkTheme),
                glassStyle = GlassStyle.entries.firstOrNull { it.name == glassName }
                    ?: defaults.glassStyle,
                backdropStyle = BackdropStyle.entries.firstOrNull { it.name == backdropName }
                    ?: defaults.backdropStyle,
                useChinaMirror = prefs.getBoolean(KEY_USE_CHINA_MIRROR, defaults.useChinaMirror),
                defaultMinRamMb = prefs.getInt(KEY_DEFAULT_MIN_RAM, defaults.defaultMinRamMb),
                defaultMaxRamMb = prefs.getInt(KEY_DEFAULT_MAX_RAM, defaults.defaultMaxRamMb),
                autoAcceptEula = prefs.getBoolean(KEY_AUTO_ACCEPT_EULA, defaults.autoAcceptEula),
                customMirrorUrl = prefs.getString(KEY_CUSTOM_MIRROR_URL, defaults.customMirrorUrl)
                    .orEmpty(),
                autoCheckUpdates = prefs.getBoolean(KEY_AUTO_CHECK_UPDATES, defaults.autoCheckUpdates),
            )
        )
    }

    private fun writeToPrefs(s: AppSettings) {
        prefs.edit()
            .putBoolean(KEY_DARK_THEME, s.darkTheme)
            .putString(KEY_GLASS_STYLE, s.glassStyle.name)
            .putString(KEY_BACKDROP_STYLE, s.backdropStyle.name)
            .putBoolean(KEY_USE_CHINA_MIRROR, s.useChinaMirror)
            .putInt(KEY_DEFAULT_MIN_RAM, s.defaultMinRamMb)
            .putInt(KEY_DEFAULT_MAX_RAM, s.defaultMaxRamMb)
            .putBoolean(KEY_AUTO_ACCEPT_EULA, s.autoAcceptEula)
            .putString(KEY_CUSTOM_MIRROR_URL, s.customMirrorUrl)
            .putBoolean(KEY_AUTO_CHECK_UPDATES, s.autoCheckUpdates)
            .apply()
    }

    private fun sanitize(s: AppSettings): AppSettings {
        val minRam = s.defaultMinRamMb.coerceIn(256, 8192)
        val maxRam = s.defaultMaxRamMb.coerceIn(minRam, 12288)
        return s.copy(
            defaultMinRamMb = minRam,
            defaultMaxRamMb = maxRam,
            customMirrorUrl = s.customMirrorUrl.trim(),
        )
    }

    companion object {
        private const val PREFS_NAME = "craftglass_app_settings"
        private const val KEY_DARK_THEME = "dark_theme"
        private const val KEY_GLASS_STYLE = "glass_style"
        private const val KEY_BACKDROP_STYLE = "backdrop_style"
        private const val KEY_USE_CHINA_MIRROR = "use_china_mirror"
        private const val KEY_DEFAULT_MIN_RAM = "default_min_ram_mb"
        private const val KEY_DEFAULT_MAX_RAM = "default_max_ram_mb"
        private const val KEY_AUTO_ACCEPT_EULA = "auto_accept_eula"
        private const val KEY_CUSTOM_MIRROR_URL = "custom_mirror_url"
        private const val KEY_AUTO_CHECK_UPDATES = "auto_check_updates"
    }
}
