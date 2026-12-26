package dev.aah.lab

import android.app.Activity
import android.app.KeyguardManager
import android.app.WallpaperManager
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.Display
import android.view.Window
import android.view.WindowManager.LayoutParams
import androidx.annotation.RequiresApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Dim only the system-composited backdrop. Never change device brightness or read the wallpaper. */
internal fun studioWallpaperTint(
    apiLevel: Int,
    mode: StudioThemeMode,
    highContrast: Boolean,
    privateSurface: Boolean,
    wallpaper: StudioSystemWallpaper,
    mist: StudioMistAppearance,
): Int? {
    if (!wallpaper.selected(apiLevel) || highContrast || privateSurface) return null
    val brightness = wallpaper.brightness
    if (mode != StudioThemeMode.MIST) return (255 - (255 * brightness + 50) / 100) shl 24
    if (mist.opacity == 100) return null
    // The previous Mist tint exposed 17/255 of the wallpaper at zero glass opacity.
    // Keep its exact color and rounding at the default brightness on upgrade.
    val baseline = StudioThemeMode.MIST.defaultWallpaperBrightness
    val oldAlpha = 238 + (16 * mist.opacity + 49) / 99
    val original = 255 - oldAlpha
    val maximum = (255 * (100 - mist.opacity) + 50) / 100
    val visible = if (brightness <= baseline) original * brightness / baseline
        else original + (maximum - original) * (brightness - baseline) / (100 - baseline)
    return ((255 - visible) shl 24) or 0x303438
}

/**
 * Owns only the main Activity's wallpaper request and decor background. Keep the Activity's
 * original opaque theme/task occlusion; never convert the Activity to a translucent one.
 * A dim, potentially translucent drawable is installed only after disabling wallpaper touch.
 */
internal class StudioWallpaperWindow(private val activity: Activity) {
    private data class Original(val opaqueBackground: ColorDrawable, val touchesEnabled: Boolean)

    private var original: Original? = null
    private var offeredTint: Int? = null
    private var activeTint: Int? = null
    private var resumed = false
    private var topResumed = false
    private var focused = false
    private var failed = false
    private var alphaPrepared = false
    private var updatingWindow = false

    var showing by mutableStateOf(false)
        private set

    /** Allocate an alpha-capable buffer before decor attach, with no wallpaper flag
     * and the normal opaque theme background. This never makes the Activity translucent.
     */
    fun prepareMainSurface() {
        if (Build.VERSION.SDK_INT < 34) return
        val window = activity.window
        if (window.attributes.flags and LayoutParams.FLAG_SHOW_WALLPAPER != 0) return
        try {
            window.setFormat(PixelFormat.RGBA_8888)
            alphaPrepared = window.attributes.format == PixelFormat.RGBA_8888
        } catch (_: RuntimeException) {
            failed = true
        }
    }

    fun offer(tint: Int?) {
        // Status, focus, and resize callbacks separately recheck window eligibility.
        // Do not query the system again on every unrelated Compose recomposition.
        if (offeredTint == tint) return
        offeredTint = tint
        refresh()
    }

    fun setResumed(value: Boolean) {
        resumed = value
        refresh()
    }

    fun setTopResumed(value: Boolean) {
        topResumed = value
        refresh()
    }

    fun setFocused(value: Boolean) {
        focused = value
        refresh()
    }

    fun refresh() {
        if (Build.VERSION.SDK_INT < 34 || updatingWindow) return
        updatingWindow = true
        val window = activity.window
        try {
            val tint = offeredTint?.takeIf { !failed && confirmedMainWindow(window) }
            if (activeTint != null && !safeWallpaperAttributes(window.attributes)) failed = true
            if (tint == null || failed) {
                restore(window)
            } else if (tint != activeTint) {
                if (original == null && !request(window)) return
                window.setBackgroundDrawable(WallpaperScrim(tint))
                if (!safeWallpaperAttributes(window.attributes)) {
                    failed = true
                    restore(window)
                    return
                }
                activeTint = tint
                showing = true
            }
        } catch (_: RuntimeException) {
            // Unsupported host/window behavior disables wallpaper for this Activity.
            failed = true
            showing = false
            runCatching { restore(window) }
        } finally {
            updatingWindow = false
        }
    }

    @RequiresApi(34)
    private fun safeWallpaperAttributes(attributes: LayoutParams): Boolean =
        attributes.format == PixelFormat.RGBA_8888 && attributes.alpha == 1f &&
            attributes.flags and LayoutParams.FLAG_SHOW_WALLPAPER != 0 &&
            !attributes.areWallpaperTouchEventsEnabled()

    @RequiresApi(34)
    private fun confirmedMainWindow(window: Window): Boolean {
        if (!alphaPrepared || !resumed || !topResumed || !focused || activity.isFinishing || activity.isDestroyed ||
            !activity.isTaskRoot || activity.isInMultiWindowMode || activity.isInPictureInPictureMode ||
            activity.display?.displayId != Display.DEFAULT_DISPLAY || window.isFloating ||
            activity.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false) return false
        val decor = window.peekDecorView() ?: return false
        if (!decor.isAttachedToWindow || !decor.hasWindowFocus()) return false
        val attributes = window.attributes
        if (attributes.type != LayoutParams.TYPE_BASE_APPLICATION || attributes.alpha != 1f ||
            attributes.format != PixelFormat.RGBA_8888 ||
            attributes.flags and LayoutParams.FLAG_SECURE != 0) return false
        val manager = activity.windowManager
        return manager.currentWindowMetrics.bounds == manager.maximumWindowMetrics.bounds
    }

    @RequiresApi(34)
    private fun request(window: Window): Boolean {
        val attributes = window.attributes
        // Leave any independently configured wallpaper request alone.
        if (attributes.flags and LayoutParams.FLAG_SHOW_WALLPAPER != 0) return false
        // Read only the platform support bit. Never request a wallpaper drawable,
        // bitmap, file, or a capture of what lies behind the application.
        if (activity.getSystemService(WallpaperManager::class.java)?.isWallpaperSupported != true) return false
        val theme = activity.obtainStyledAttributes(intArrayOf(android.R.attr.windowBackground))
        val fallback = try { theme.getDrawable(0) as? ColorDrawable } finally { theme.recycle() }
        if (fallback == null || (fallback.color ushr 24) != 255) return false
        original = Original(fallback, attributes.areWallpaperTouchEventsEnabled())
        window.attributes = LayoutParams().apply {
            copyFrom(attributes)
            setWallpaperTouchEventsEnabled(false)
            flags = flags or LayoutParams.FLAG_SHOW_WALLPAPER
        }
        if (window.attributes.areWallpaperTouchEventsEnabled() ||
            window.attributes.flags and LayoutParams.FLAG_SHOW_WALLPAPER == 0) {
            failed = true
            restore(window)
            return false
        }
        return true
    }

    @RequiresApi(34)
    private fun restore(window: Window) {
        val saved = original ?: return
        // Cover with opaque app material before removing the wallpaper. Attribute
        // copy starts from current values so this never reverts system bar or IME changes.
        // Set the live value before changing the drawable: its format callback must
        // not dispatch a flagged window with touch forwarding enabled, even on drift.
        window.attributes.setWallpaperTouchEventsEnabled(false)
        window.setBackgroundDrawable(saved.opaqueBackground)
        showing = false
        activeTint = null
        window.attributes = LayoutParams().apply {
            copyFrom(window.attributes)
            flags = flags and LayoutParams.FLAG_SHOW_WALLPAPER.inv()
            setWallpaperTouchEventsEnabled(saved.touchesEnabled)
        }
        original = null
    }
}

/**
 * Paint only the owned decor background, before views/Compose draw any content.
 * SRC writes the actual alpha into the buffer instead of preblending over decor
 * backing pixels. The Compose tree never gets a SRC layer that could clear the
 * restored opaque background during a secure transition.
 */
private class WallpaperScrim(color: Int) : Drawable() {
    private val paint = Paint().apply {
        this.color = color
        blendMode = BlendMode.SRC
    }

    override fun draw(canvas: Canvas) {
        canvas.drawRect(bounds, paint)
    }

    // The app owns the tint. Do not let the drawable host fade it independently.
    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    @Suppress("DEPRECATION")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
