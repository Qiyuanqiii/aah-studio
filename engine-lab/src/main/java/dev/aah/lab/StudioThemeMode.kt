// Stable theme IDs adapted for Kotlin from Universal Code's web/src/lib/appearance.ts
// at 95b9e31bbc003a183c135bc708d63c10219ed205. "native" is AAH's original system-aware pair.
package dev.aah.lab

import androidx.annotation.StringRes
import android.app.UiModeManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.view.accessibility.AccessibilityManager
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

internal enum class StudioThemeMode(val wire: String, @StringRes val labelRes: Int) {
    NATIVE("native", R.string.studio_settings_theme_native),
    LIGHT("light", R.string.studio_settings_theme_light),
    DARK("dark", R.string.studio_settings_theme_dark),
    MIST("glass", R.string.studio_settings_theme_mist),
    SKETCHBOOK("sketchbook", R.string.studio_settings_theme_sketchbook);

    companion object {
        fun fromPreference(value: String?): StudioThemeMode = entries.firstOrNull { it.wire == value } ?: NATIVE
    }
}

/** Independent 0–100 controls for the app-owned glass material. */
internal data class StudioMistAppearance(
    val opacity: Int = DEFAULT_OPACITY,
    val depth: Int = DEFAULT_DEPTH,
) {
    init {
        require(opacity in 0..100 && depth in 0..100)
    }

    companion object {
        const val DEFAULT_OPACITY = 20
        const val DEFAULT_DEPTH = 11

        fun fromPreferences(opacity: Any?, depth: Any?) = StudioMistAppearance(
            (opacity as? Int)?.coerceIn(0, 100) ?: DEFAULT_OPACITY,
            (depth as? Int)?.coerceIn(0, 100) ?: DEFAULT_DEPTH,
        )
    }
}

private const val ModeKey = "mode"
private const val MistOpacityKey = "mist-glass-opacity"
private const val MistDepthKey = "mist-depth"
private fun Context.themePreferences() = getSharedPreferences("studio-theme", Context.MODE_PRIVATE)

internal fun readStudioTheme(context: Context): StudioThemeMode =
    StudioThemeMode.fromPreference(context.themePreferences().all[ModeKey] as? String)

internal fun saveStudioTheme(context: Context, mode: StudioThemeMode) {
    context.themePreferences().edit().putString(ModeKey, mode.wire).apply()
}

@Composable
internal fun rememberStudioThemeMode(context: Context): StudioThemeMode {
    var mode by remember(context) { mutableStateOf(readStudioTheme(context)) }
    DisposableEffect(context) {
        val preferences = context.themePreferences()
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == ModeKey || key == null) mode = readStudioTheme(context)
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        mode = readStudioTheme(context)
        onDispose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return mode
}

private fun SharedPreferences.mistAppearance(): StudioMistAppearance {
    val values = all
    return StudioMistAppearance.fromPreferences(values[MistOpacityKey], values[MistDepthKey])
}

internal fun saveStudioMistAppearance(context: Context, appearance: StudioMistAppearance) {
    context.themePreferences().edit()
        .putInt(MistOpacityKey, appearance.opacity)
        .putInt(MistDepthKey, appearance.depth)
        .apply()
}

@Composable
internal fun rememberStudioMistAppearance(context: Context): StudioMistAppearance {
    val preferences = remember(context) { context.themePreferences() }
    var appearance by remember(preferences) { mutableStateOf(preferences.mistAppearance()) }
    DisposableEffect(preferences) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == MistOpacityKey || key == MistDepthKey || key == null) {
                appearance = preferences.mistAppearance()
            }
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        appearance = preferences.mistAppearance()
        onDispose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return appearance
}

// Keep the original Mist switch key so upgrades retain the previous opt-in.
internal val StudioThemeMode.wallpaperKey: String
    get() = if (this == StudioThemeMode.MIST) "mist-system-wallpaper" else "$wire-system-wallpaper"

internal val StudioThemeMode.defaultWallpaperBrightness: Int
    get() = if (this == StudioThemeMode.MIST) 7 else 65

internal data class StudioSystemWallpaper(val enabled: Boolean, val brightness: Int) {
    init { require(brightness in 0..100) }

    fun selected(apiLevel: Int) =
        enabled && apiLevel >= 34

    fun save(context: Context, mode: StudioThemeMode) {
        context.themePreferences().edit()
            .putBoolean(mode.wallpaperKey, enabled)
            .putInt("${mode.wallpaperKey}-brightness", brightness)
            .apply()
    }

    companion object {
        fun read(mode: StudioThemeMode, values: Map<String, *>) = StudioSystemWallpaper(
            values[mode.wallpaperKey] as? Boolean ?: false,
            (values["${mode.wallpaperKey}-brightness"] as? Int)?.coerceIn(0, 100)
                ?: mode.defaultWallpaperBrightness,
        )
    }
}

@Composable
internal fun rememberStudioSystemWallpaper(context: Context, mode: StudioThemeMode): StudioSystemWallpaper {
    val preferences = remember(context) { context.themePreferences() }
    fun read() = StudioSystemWallpaper.read(mode, preferences.all)
    var wallpaper by remember(preferences, mode) { mutableStateOf(read()) }
    DisposableEffect(preferences, mode) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == mode.wallpaperKey || key == "${mode.wallpaperKey}-brightness") {
                wallpaper = read()
            }
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        wallpaper = read()
        onDispose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return wallpaper
}

// Android exposes the system color contrast setting from API 34 and the separate
// high-contrast text setting from API 36. Keep both live while Settings is open.
@Composable
internal fun studioHighContrast(context: Context): Boolean {
    val contrast = Build.VERSION.SDK_INT >= 34 && increasedContrast(context)
    val text = Build.VERSION.SDK_INT >= 36 && highContrastText(context)
    return contrast || text
}

@RequiresApi(34)
@Composable
private fun increasedContrast(context: Context): Boolean {
    val manager = context.getSystemService(UiModeManager::class.java) ?: return false
    var enabled by remember(manager) { mutableStateOf(manager.contrast > 0f) }
    DisposableEffect(manager) {
        val listener = UiModeManager.ContrastChangeListener { enabled = it > 0f }
        manager.addContrastChangeListener(context.mainExecutor, listener)
        onDispose { manager.removeContrastChangeListener(listener) }
    }
    return enabled
}

@RequiresApi(36)
@Composable
private fun highContrastText(context: Context): Boolean {
    val manager = context.getSystemService(AccessibilityManager::class.java) ?: return false
    var enabled by remember(manager) { mutableStateOf(manager.isHighContrastTextEnabled) }
    DisposableEffect(manager) {
        val listener = AccessibilityManager.HighContrastTextStateChangeListener { enabled = it }
        manager.addHighContrastTextStateChangeListener(context.mainExecutor, listener)
        onDispose { manager.removeHighContrastTextStateChangeListener(listener) }
    }
    return enabled
}

private const val LandscapeKey = "studio-landscape"

@Composable
internal fun rememberStudioLandscape(context: Context): Boolean {
    val preferences = remember(context) { context.themePreferences() }
    fun read() = preferences.all[LandscapeKey] as? Boolean ?: true
    var enabled by remember(preferences) { mutableStateOf(read()) }
    DisposableEffect(preferences) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == LandscapeKey || key == null) enabled = read()
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        enabled = read()
        onDispose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return enabled
}

internal fun saveStudioLandscape(context: Context, enabled: Boolean) {
    context.themePreferences().edit().putBoolean(LandscapeKey, enabled).apply()
}
