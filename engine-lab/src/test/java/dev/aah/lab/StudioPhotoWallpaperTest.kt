package dev.aah.lab

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class StudioPhotoWallpaperTest {
    @get:Rule val directory = TemporaryFolder()

    @Test fun photoIsLimitedToPhoneChatAndProjectsAndWideChatAndBuild() {
        for (wide in listOf(false, true)) for (tab in DeskTab.entries) {
            assertEquals(!wide || tab != DeskTab.FILES, studioPhotoVisible(wide, tab, false, false, false))
            assertFalse(studioPhotoVisible(wide, tab, true, false, false))
            assertFalse(studioPhotoVisible(wide, tab, false, true, false))
            assertFalse(studioPhotoVisible(wide, tab, false, false, true))
        }
    }

    @Test fun transparencyAndBlurAreIndependentAndKeepTheOldThemeDefaults() {
        val defaults = StudioPhotoEffects()
        assertEquals(.24f, defaults.alpha(false), .0001f)
        assertEquals(.27f, defaults.alpha(true), .0001f)
        assertEquals(0, defaults.blur)
        assertEquals(.24f, defaults.copy(blur = 100).alpha(false), .0001f)
        for (dark in listOf(false, true)) {
            assertEquals(1f, StudioPhotoEffects(0).alpha(dark), 0f)
            assertEquals(.5f, StudioPhotoEffects(50).alpha(dark), 0f)
            assertEquals(0f, StudioPhotoEffects(100).alpha(dark), 0f)
        }
    }

    @Test fun localTextBackingOnlyLimitsStrongPhotosBehindText() {
        for (percent in 0..100) {
            val alpha = StudioPhotoEffects(percent).alpha(false)
            val backing = studioPhotoBackingAlpha(alpha, .20f)
            assertTrue(backing in 0f..1f)
            assertEquals(minOf(alpha, .20f), alpha * (1f - backing), .0001f)
            if (alpha <= .20f) assertEquals(0f, backing, 0f)
        }
    }

    @Test fun malformedEffectPreferencesCannotBreakTheWorkspace() {
        assertEquals(StudioPhotoEffects(), StudioPhotoEffects.fromPreferences(
            mapOf("photo-transparency" to "bad", "photo-blur" to true)))
        assertEquals(StudioPhotoEffects(0, 100), StudioPhotoEffects.fromPreferences(
            mapOf("photo-transparency" to -1, "photo-blur" to 101)))
        assertEquals(StudioPhotoEffects(68, 35), StudioPhotoEffects.fromPreferences(
            mapOf("photo-transparency" to 68, "photo-blur" to 35, "mist-depth" to 90)))
    }

    @Test fun downscalesPortraitAndLandscapeWithoutUpscalingOrZeroDimensions() {
        assertEquals(480 to 640, studioPhotoSize(480, 640))
        assertEquals(1536 to 2048, studioPhotoSize(3000, 4000))
        assertEquals(2048 to 1536, studioPhotoSize(4000, 3000))
        assertEquals(1 to 2048, studioPhotoSize(1, 8192))
        assertThrows(IllegalArgumentException::class.java) { studioPhotoSize(0, 100) }
        assertThrows(IllegalArgumentException::class.java) { studioPhotoSize(Int.MAX_VALUE, Int.MAX_VALUE) }
    }

    @Test fun failedReplacementPreservesLastGoodCopyAndRestoreDoesNotTouchOtherFiles() {
        val other = directory.newFile("unrelated")
        val store = StudioPhotoStore(directory.root)
        val file = { directory.root.listFiles()!!.single { it != other } }
        store.replace { it.write(1) }
        assertThrows(IOException::class.java) {
            store.replace {
                it.write(2)
                throw IOException("out of space")
            }
        }
        assertArrayEquals(byteArrayOf(1), file().readBytes())
        store.replace { it.write(3) }
        assertArrayEquals(byteArrayOf(3), file().readBytes())
        StudioPhotoStore(directory.root).clear()
        store.clear()
        assertEquals(listOf(other), directory.root.listFiles()!!.toList())
    }
}
