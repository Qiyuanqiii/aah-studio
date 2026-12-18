// Stable theme IDs adapted for Kotlin from Universal Code's web/src/lib/appearance.ts
// at 95b9e31bbc003a183c135bc708d63c10219ed205. "native" is AAH's original system-aware pair.
package dev.aah.lab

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

internal enum class StudioThemeMode(val wire: String, val label: String) {
    NATIVE("native", "原生"),
    LIGHT("light", "浅色"),
    DARK("dark", "深色"),
    MIST("glass", "雾透"),
    SKETCHBOOK("sketchbook", "速写本");

    companion object {
        fun fromPreference(value: String?): StudioThemeMode = entries.firstOrNull { it.wire == value } ?: NATIVE
    }
}

/** Independent 0–100 controls for the app-owned glass material. */
internal data class StudioMistAppearance(
    val opacity: Int = DEFAULT_OPACITY,
    val depth: Int = DEFAULT_DEPTH,
    val useSystemWallpaper: Boolean = false,
) {
    init {
        require(opacity in 0..100 && depth in 0..100)
    }

    companion object {
        const val DEFAULT_OPACITY = 20
        const val DEFAULT_DEPTH = 11

        fun fromPreferences(opacity: Any?, depth: Any?, wallpaper: Any? = null) = StudioMistAppearance(
            (opacity as? Int)?.coerceIn(0, 100) ?: DEFAULT_OPACITY,
            (depth as? Int)?.coerceIn(0, 100) ?: DEFAULT_DEPTH,
            wallpaper as? Boolean ?: false,
        )
    }
}

private const val ModeKey = "mode"
private const val MistOpacityKey = "mist-glass-opacity"
private const val MistDepthKey = "mist-depth"
private const val MistWallpaperKey = "mist-system-wallpaper"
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
    return StudioMistAppearance.fromPreferences(values[MistOpacityKey], values[MistDepthKey], values[MistWallpaperKey])
}

internal fun saveStudioMistAppearance(context: Context, appearance: StudioMistAppearance) {
    context.themePreferences().edit()
        .putInt(MistOpacityKey, appearance.opacity)
        .putInt(MistDepthKey, appearance.depth)
        .putBoolean(MistWallpaperKey, appearance.useSystemWallpaper)
        .apply()
}

@Composable
internal fun rememberStudioMistAppearance(context: Context): StudioMistAppearance {
    val preferences = remember(context) { context.themePreferences() }
    var appearance by remember(preferences) { mutableStateOf(preferences.mistAppearance()) }
    DisposableEffect(preferences) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == MistOpacityKey || key == MistDepthKey || key == MistWallpaperKey || key == null) {
                appearance = preferences.mistAppearance()
            }
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        appearance = preferences.mistAppearance()
        onDispose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return appearance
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
