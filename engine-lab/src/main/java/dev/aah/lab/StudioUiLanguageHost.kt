package dev.aah.lab

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.Configuration
import android.os.Build
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.LayoutDirection
import androidx.core.app.LocaleManagerCompat
import androidx.core.content.ContextCompat
import java.util.Locale

private const val FILE = "studio-ui-language"
private const val KEY = "choice"
private data class LanguagePicker(val value: StudioUiLanguage, val select: (StudioUiLanguage) -> Unit)
private val LocalPicker = compositionLocalOf<LanguagePicker> { error("No Studio UI language host") }

private fun deviceLocales(context: Context): List<Locale> {
    // Read the real preference order, not the list already reordered by Android's resource matcher.
    val preferred = buildList {
        if (Build.VERSION.SDK_INT >= 33) {
            val perApp = LocaleManagerCompat.getApplicationLocales(context)
            for (i in 0 until perApp.size()) perApp[i]?.let(::add)
        }
        val system = LocaleManagerCompat.getSystemLocales(context)
        for (i in 0 until system.size()) system[i]?.let(::add)
    }
    return preferred.distinct()
}

internal fun studioUiResources(host: Context, locale: Locale) =
    host.createConfigurationContext(Configuration().apply { setLocale(locale) }).resources

@Composable
internal fun StudioUiLanguageHost(content: @Composable () -> Unit) {
    val host = LocalContext.current
    val app = host.applicationContext
    val configuration = LocalConfiguration.current
    val prefs = remember(app) { app.getSharedPreferences(FILE, Context.MODE_PRIVATE) }
    fun readChoice() = StudioUiLanguage.fromStored(prefs.all[KEY])
    var choice by remember(prefs) { mutableStateOf(readChoice()) }
    val frameworkLanguages = configuration.locales
    var device by remember(app, frameworkLanguages) { mutableStateOf(deviceLocales(app)) }
    DisposableEffect(app, prefs, frameworkLanguages) {
        val changed = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == KEY || key == null) choice = readChoice()
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_LOCALE_CHANGED) device = deviceLocales(app)
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(changed)
        ContextCompat.registerReceiver(app, receiver, IntentFilter(Intent.ACTION_LOCALE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        // Close the observation gap between first composition and listener registration.
        choice = readChoice()
        device = deviceLocales(app)
        onDispose {
            app.unregisterReceiver(receiver)
            prefs.unregisterOnSharedPreferenceChangeListener(changed)
        }
    }
    val locale = choice.resolve(device)
    val localConfiguration = remember(configuration, locale) { Configuration(configuration).apply { setLocale(locale) } }
    // Only the locale is an override; density, multi-window, font scale, and night mode inherit from the host.
    val resources = remember(host, configuration, locale) {
        studioUiResources(host, locale)
    }
    val picker = remember(prefs, choice) {
        LanguagePicker(choice) { selected ->
            val editor = prefs.edit()
            if (selected.wire == null) editor.remove(KEY) else editor.putString(KEY, selected.wire)
            editor.apply()
        }
    }
    // Keep the real Activity as LocalContext (dialogs, permission launchers, tasks and device tools).
    // Android stringResource uses LocalResources, including in dialog subcompositions.
    CompositionLocalProvider(
        LocalResources provides resources,
        LocalConfiguration provides localConfiguration,
        LocalLayoutDirection provides LayoutDirection.Ltr, // Both supported display languages are LTR.
        LocalPicker provides picker,
        content = content,
    )
}

@Composable
internal fun StudioLanguageSettings() {
    val picker = LocalPicker.current
    Text(stringResource(R.string.studio_language_explanation), color = MaterialTheme.colorScheme.onSurfaceVariant)
    StudioChoices(StudioUiLanguage.entries.map {
        stringResource(when (it) {
            StudioUiLanguage.SYSTEM -> R.string.studio_language_system
            StudioUiLanguage.CHINESE -> R.string.studio_language_chinese
            StudioUiLanguage.ENGLISH -> R.string.studio_language_english
        })
    }, picker.value.ordinal, role = Role.RadioButton) { picker.select(StudioUiLanguage.entries[it]) }
}
