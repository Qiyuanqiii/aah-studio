package dev.aah.lab

import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import androidx.annotation.MainThread
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import java.util.Locale

internal enum class StudioUiLanguage(val tag: String, val label: Int) {
    CHINESE("zh-CN", R.string.studio_ui_terms_name_zh),
    ENGLISH("en-US", R.string.studio_ui_terms_name_en);

    companion object {
        fun forTag(tag: String?): StudioUiLanguage = entries.firstOrNull { it.tag == tag } ?: CHINESE
    }
}

private const val STUDIO_UI_PREFS = "studio-ui"
private const val STUDIO_UI_LANGUAGE = "language"

// Activity-scoped resources: localizing visible labels must not change model language or protocol values.
internal fun Context.readStudioUiLanguage(): StudioUiLanguage = StudioUiLanguage.forTag(
    getSharedPreferences(STUDIO_UI_PREFS, Context.MODE_PRIVATE).getString(STUDIO_UI_LANGUAGE, null)
)

internal fun Context.writeStudioUiLanguage(language: StudioUiLanguage): Boolean =
    getSharedPreferences(STUDIO_UI_PREFS, Context.MODE_PRIVATE).edit()
        .putString(STUDIO_UI_LANGUAGE, language.tag).commit()

internal fun Context.studioLocalizedContext(language: StudioUiLanguage = readStudioUiLanguage()): Context {
    val locale = Locale.forLanguageTag(language.tag)
    // Override only locale. A copied full configuration would freeze window sizes and fonts.
    val values = Configuration().apply { setLocales(LocaleList(locale)) }
    return createConfigurationContext(values)
}

@Composable
internal fun StudioPage.localizedPageTitle(): String = stringResource(when (this) {
    StudioPage.SESSION -> R.string.studio_ui_nav_chat
    StudioPage.PROJECTS -> R.string.studio_ui_nav_projects
    StudioPage.TASKS -> R.string.studio_ui_nav_tasks
    StudioPage.LIBRARY -> R.string.studio_ui_nav_library
})

@Composable
internal fun RunPhase.localizedRunPhase(): String = stringResource(when (this) {
    RunPhase.QUEUED -> R.string.studio_ui_phase_queued
    RunPhase.ACTIVE -> R.string.studio_ui_task_running
    RunPhase.PAUSING -> R.string.studio_ui_phase_pausing
    RunPhase.PAUSED -> R.string.studio_ui_phase_paused
    RunPhase.WAITING -> R.string.studio_ui_phase_waiting
    RunPhase.NETWORK -> R.string.studio_ui_phase_network
    RunPhase.REVIEW -> R.string.studio_ui_phase_review
    RunPhase.BUDGET -> R.string.studio_ui_phase_budget
    RunPhase.DONE -> R.string.studio_ui_phase_done
    RunPhase.FAILED -> R.string.studio_ui_phase_failed
    RunPhase.CANCELLED -> R.string.studio_ui_phase_cancelled
})

@Composable
internal fun ApprovalMode.localizedApprovalTitle(): String = stringResource(when (this) {
    ApprovalMode.REQUEST -> R.string.studio_ui_approval_request
    ApprovalMode.AUTO -> R.string.studio_ui_approval_auto
    ApprovalMode.FULL -> R.string.studio_ui_approval_full
})

/** Android's stable installer reason is separate from the original diagnostic detail. */
internal fun Context.localizedInstallFailure(failure: ProjectInstallRefused): String {
    val reason = when (failure.reason) {
        "blocked" -> R.string.studio_ui_install_blocked
        "conflict" -> R.string.studio_ui_install_conflict
        "incompatible" -> R.string.studio_ui_install_incompatible
        "invalid" -> R.string.studio_ui_install_invalid
        "storage" -> R.string.studio_ui_install_storage
        "aborted" -> R.string.studio_ui_install_aborted
        else -> R.string.studio_ui_install_unknown
    }
    return getString(R.string.studio_ui_install_failed_code, getString(reason), failure.detail)
}

/** Activity-wide guard. Overlapping operations release only their own reservation. */
internal class StudioUiLocaleOperations {
    private var count by mutableIntStateOf(0)
    val active get() = count != 0

    @MainThread fun hold(): () -> Unit {
        count++
        var held = true
        return {
            if (held) {
                held = false
                count--
            }
        }
    }
}

internal class StudioUiLocalePicker(private val operations: StudioUiLocaleOperations) {
    private var release: (() -> Unit)? = null
    fun begin(): Boolean {
        if (release != null) return false
        release = operations.hold()
        return true
    }

    fun finish() {
        release?.invoke()
        release = null
    }
}

@Composable
internal fun rememberStudioUiLocalePicker(operations: StudioUiLocaleOperations): StudioUiLocalePicker {
    val picker = remember(operations) { StudioUiLocalePicker(operations) }
    DisposableEffect(picker) { onDispose { picker.finish() } }
    return picker
}
