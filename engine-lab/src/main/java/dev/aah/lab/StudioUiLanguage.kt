package dev.aah.lab

import java.util.Locale

/** UI-only; never derive prompts, tool schemas, or cache keys from this choice. */
internal enum class StudioUiLanguage(val wire: String?) {
    SYSTEM(null), CHINESE("zh-Hans"), ENGLISH("en");

    fun resolve(device: List<Locale>): Locale = when (this) {
        CHINESE -> Locale.SIMPLIFIED_CHINESE
        ENGLISH -> Locale.ENGLISH
        SYSTEM -> device.firstNotNullOfOrNull { locale ->
            when (locale.language) {
                "zh" -> Locale.SIMPLIFIED_CHINESE
                "en" -> locale // Keep the user's regional formatting when supported.
                else -> null
            }
        } ?: Locale.ENGLISH
    }

    companion object {
        fun fromStored(value: Any?): StudioUiLanguage = entries.firstOrNull { it.wire == value } ?: SYSTEM
    }
}
