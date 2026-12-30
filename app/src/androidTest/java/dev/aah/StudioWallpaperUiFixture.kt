package dev.aah

import android.view.accessibility.AccessibilityNodeInfo
import dev.aah.lab.R
import org.junit.Assert.assertEquals

/** Scroll the wider details pane on a tablet, not the independently scrollable settings rail. */
abstract class StudioWallpaperUiFixture : StudioUiFixture() {
    protected val advanced get() = app.getString(R.string.wallpaper_advanced)
    protected fun themeItem(label: String): AccessibilityNodeInfo {
        for (direction in listOf(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN,
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP)) {
            for (page in 0 until 12) {
                val nodes = current()
                nodes.lastOrNull { it.matches(label) }?.let { return it }
                val pane = nodes.filter { it.isScrollable && direction in it.actionList }
                    .maxByOrNull { it.bounds().width() } ?: break
                if (!pane.performAction(direction.id)) break
                ui.waitForIdle(180, 5_000)
            }
        }
        return find(label)
    }

    protected fun assertDisclosure(expanded: Boolean) {
        val state = app.getString(if (expanded) R.string.wallpaper_advanced_open else R.string.wallpaper_advanced_closed)
        themeItem(advanced)
        val node = find(advanced) { it.control()?.stateDescription?.toString() == state }
        assertEquals(state, node.control()?.stateDescription?.toString())
    }

    protected fun expandWallpaperSettings() {
        val closed = app.getString(R.string.wallpaper_advanced_closed)
        if (themeItem(advanced).control()?.stateDescription?.toString() == closed) click(advanced)
        assertDisclosure(true)
    }
}
