package dev.aah.lab

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

class StudioUiLanguageTest {
    private fun locales(vararg tags: String) = tags.map(Locale::forLanguageTag)

    @Test fun missingCorruptAndUnknownPreferencesFollowTheDevice() {
        for (stored in listOf(null, 3, true, "", "invalid", "system")) {
            assertEquals(StudioUiLanguage.SYSTEM, StudioUiLanguage.fromStored(stored))
        }
        for (choice in StudioUiLanguage.entries) assertEquals(choice, StudioUiLanguage.fromStored(choice.wire))
    }

    @Test fun firstSupportedDeviceLanguageWinsBeforeFallback() {
        val system = StudioUiLanguage.SYSTEM
        assertEquals(Locale.SIMPLIFIED_CHINESE, system.resolve(locales("zh-TW", "en-GB")))
        assertEquals(Locale.SIMPLIFIED_CHINESE, system.resolve(locales("ja-JP", "zh-Hant-HK", "en-US")))
        assertEquals(Locale.UK, system.resolve(locales("ja-JP", "en-GB", "zh-CN")))
        assertEquals(Locale.ENGLISH, system.resolve(locales("ar", "ja-JP")))
        assertEquals(Locale.ENGLISH, system.resolve(emptyList()))
    }

    @Test fun manualSelectionIsIndependentOfDeviceOrProcessDefaults() {
        val process = Locale.getDefault()
        assertEquals(Locale.ENGLISH, StudioUiLanguage.ENGLISH.resolve(locales("zh-CN")))
        assertEquals(Locale.SIMPLIFIED_CHINESE, StudioUiLanguage.CHINESE.resolve(locales("en-US")))
        assertEquals(process, Locale.getDefault())
    }
}
