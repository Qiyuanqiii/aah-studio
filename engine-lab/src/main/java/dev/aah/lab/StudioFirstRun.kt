package dev.aah.lab

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

internal enum class FirstRunUiState { INTRO, CHOOSING, STARTING, BUILDING, STOPPING, READY, FAILED, STOPPED }
internal enum class FirstRunUiIssue { PICKER, LOCAL_DIRECTORY, BUSY, ENGINE, ACTION }

internal fun FirstRunSampleResult.verifiedSample(): Boolean =
    error == null && projectUri != null && !projectName.isNullOrBlank() &&
        apk?.applicationId == FIRST_RUN_COUNTER_PACKAGE && !apk.customSigning &&
        identity?.applicationId == FIRST_RUN_COUNTER_PACKAGE && !junit.isNullOrBlank()

internal fun firstRunProjectMatches(granted: Uri, child: Uri): Boolean {
    if (granted.scheme != "content" || granted.authority != "com.android.externalstorage.documents" ||
        granted.authority != child.authority || !DocumentsContract.isTreeUri(granted) ||
        granted.pathSegments.size != 2 || child.pathSegments.size != 4 || child.pathSegments[2] != "document") return false
    return DocumentsContract.getTreeDocumentId(granted) == DocumentsContract.getDocumentId(child)
}

/** Process-wide slot acquired and released only through StudioQueue's shared admission monitor. */
internal object StudioFirstRunBuildSlot {
    private val held = AtomicBoolean(false)
    val occupied get() = held.get()
    fun acquire() = held.compareAndSet(false, true)
    fun release() { check(held.compareAndSet(true, false)) }
}

/** Only explicit picker results may create a sample. Keep in-memory progress across configuration changes. */
internal class StudioFirstRunModel : ViewModel() {
    var visible by mutableStateOf(false)
        private set
    var state by mutableStateOf(FirstRunUiState.INTRO)
        private set
    var result by mutableStateOf<FirstRunSampleResult?>(null)
        private set
    var phase by mutableStateOf(FirstRunSamplePhase.CREATING_PROJECT)
        private set
    var issue by mutableStateOf<FirstRunUiIssue?>(null)
        private set
    var action by mutableStateOf(false)
        private set
    var installed by mutableStateOf(false)
        private set
    private var job: Job? = null
    private var beforePicker = FirstRunUiState.INTRO
    val building get() = state in setOf(FirstRunUiState.STARTING, FirstRunUiState.BUILDING, FirstRunUiState.STOPPING)
    val busy get() = building || action || state == FirstRunUiState.CHOOSING

    fun show() { visible = true }
    fun close() { if (!busy) visible = false }

    fun beginPicker(): Boolean {
        if (busy) return false
        issue = null
        beforePicker = state
        state = FirstRunUiState.CHOOSING
        return true
    }

    fun pickerUnavailable() {
        if (state != FirstRunUiState.CHOOSING) return
        state = beforePicker
        issue = FirstRunUiIssue.PICKER
    }

    fun onWorkspaceChosen(app: Context, queue: StudioQueue, uri: Uri?) {
        if (state != FirstRunUiState.CHOOSING) return
        state = beforePicker
        // A cancel keeps the previous workspace, current project, last APK and any prior sample.
        if (uri == null) return
        if (uri.scheme != "content" || uri.authority != "com.android.externalstorage.documents" ||
            !DocumentsContract.isTreeUri(uri) || uri.pathSegments.size != 2) {
            issue = FirstRunUiIssue.LOCAL_DIRECTORY
            return
        }
        if (!queue.takeFirstRunBuild()) {
            issue = FirstRunUiIssue.BUSY
            return
        }
        state = FirstRunUiState.STARTING
        job = viewModelScope.launch {
            try {
                result = null
                installed = false
                state = FirstRunUiState.BUILDING
                phase = FirstRunSamplePhase.CREATING_PROJECT
                // Use only the picker-granted activity/task URI permission; never persist this workspace.
                val built = buildFirstRunSample(app, uri) { progress -> phase = progress.phase }
                result = built
                state = if (built.verifiedSample()) FirstRunUiState.READY else FirstRunUiState.FAILED
                if (state == FirstRunUiState.FAILED) issue = FirstRunUiIssue.ENGINE
            } catch (e: CancellationException) {
                state = FirstRunUiState.STOPPED
                throw e
            } catch (e: Exception) {
                result = null
                installed = false
                state = FirstRunUiState.FAILED
                issue = FirstRunUiIssue.ENGINE
            }
        }.also { it.invokeOnCompletion { queue.finishFirstRunBuild() } }
    }

    fun cancelBuild() {
        if (!building || state == FirstRunUiState.STOPPING) return
        state = FirstRunUiState.STOPPING
        job?.cancel()
    }

    fun beginAction(): Boolean {
        if (busy) return false
        issue = null
        action = true
        return true
    }

    fun endAction() { action = false }
    fun actionFailed() { issue = FirstRunUiIssue.ACTION }
    fun installed(value: Boolean) { installed = value }
}

/** Retrieve this sample's checked version, never whatever happens to be the latest APK. */
internal suspend fun firstRunArchivedApk(
    library: StudioLibrary, result: FirstRunSampleResult,
): ProjectApk = runInterruptible(Dispatchers.IO) {
    check(result.verifiedSample())
    val artifact = checkNotNull(result.apk)
    val identity = checkNotNull(result.identity)
    val path = artifact.displayName
    val version = checkNotNull(library.list().singleOrNull {
        it.project == result.projectUri.toString() && it.name == result.projectName &&
            it.buildFile == artifact.file.name && it.packageName == identity.applicationId &&
            it.certificate == identity.signer && it.tests == redactTaskText(checkNotNull(result.junit)).take(1600) && it.apkPath == path &&
            it.files[path] == identity.sha256 && it.sizes["files/$path"]?.toLongOrNull() == identity.bytes
    })
    ProjectApk(library.file(version, path), identity.applicationId)
}

@Composable
internal fun StudioFirstRunEntry(enabled: Boolean, onClick: () -> Unit) {
    ToolRow(stringResource(R.string.studio_first_run_title), StudioSymbol.Build, onClick,
        stringResource(R.string.studio_first_run_subtitle), enabled = enabled && LocalStudioActive.current)
}

@Composable
internal fun StudioFirstRunDialog(
    model: StudioFirstRunModel, canChoose: Boolean, onChoose: () -> Unit,
    onOpenProject: () -> Unit, onInstall: () -> Unit, onLaunch: () -> Unit,
) {
    val result = model.result
    val identity = result?.identity
    val state = model.state
    ToolDialogFrame(stringResource(R.string.studio_first_run_title), StudioSymbol.Build, model::close,
        busy = model.busy, dismissEnabled = !model.busy, reserveHostSystemBars = true) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val text = when (state) {
                FirstRunUiState.INTRO -> R.string.studio_first_run_intro
                FirstRunUiState.CHOOSING -> R.string.studio_first_run_choosing
                FirstRunUiState.STARTING -> R.string.studio_first_run_starting
                FirstRunUiState.BUILDING -> when (model.phase) {
                    FirstRunSamplePhase.CREATING_PROJECT -> R.string.studio_first_run_creating
                    FirstRunSamplePhase.BUILDING -> R.string.studio_first_run_building
                    FirstRunSamplePhase.VERIFYING -> R.string.studio_first_run_verifying
                }
                FirstRunUiState.STOPPING -> R.string.studio_first_run_stopping
                FirstRunUiState.READY -> if (model.installed) R.string.studio_first_run_installed
                    else R.string.studio_first_run_ready
                FirstRunUiState.FAILED -> R.string.studio_first_run_failed
                FirstRunUiState.STOPPED -> R.string.studio_first_run_stopped
            }
            Text(stringResource(text), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyLarge)
            val problem = model.issue
            if (problem != null && problem != FirstRunUiIssue.ENGINE) {
                ToolNotice(stringResource(when (problem) {
                    FirstRunUiIssue.PICKER -> R.string.studio_first_run_picker_error
                    FirstRunUiIssue.LOCAL_DIRECTORY -> R.string.studio_first_run_local_only
                    FirstRunUiIssue.BUSY -> R.string.studio_first_run_wait
                    FirstRunUiIssue.ACTION, FirstRunUiIssue.ENGINE -> R.string.studio_first_run_action_error
                }), error = true)
            }
            if (state == FirstRunUiState.BUILDING || state == FirstRunUiState.STARTING) {
                OutlinedButton(onClick = model::cancelBuild, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.studio_first_run_stop))
                }
            }
            if (!model.building) result?.projectName?.let {
                Text(it, style = MaterialTheme.typography.titleSmall)
            }
            if (state == FirstRunUiState.READY && identity != null) {
                Text(stringResource(R.string.studio_first_run_try), style = MaterialTheme.typography.bodyMedium)
                if (!model.installed) {
                    StudioButton(onClick = onInstall, enabled = !model.busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        ToolButtonLabel(StudioSymbol.Package, stringResource(R.string.studio_first_run_install))
                    }
                } else {
                    StudioButton(onClick = onLaunch, enabled = !model.busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        ToolButtonLabel(StudioSymbol.Play, stringResource(R.string.studio_first_run_launch))
                    }
                }
            }
            if ((state == FirstRunUiState.READY || state == FirstRunUiState.FAILED) && result?.projectUri != null) {
                OutlinedButton(onClick = onOpenProject, enabled = !model.busy && canChoose,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    ToolButtonLabel(StudioSymbol.FolderOpen, stringResource(R.string.studio_first_run_open_project))
                }
            }
            if (state in setOf(FirstRunUiState.INTRO, FirstRunUiState.FAILED, FirstRunUiState.STOPPED)) {
                StudioButton(onClick = onChoose, enabled = canChoose && !model.busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    ToolButtonLabel(StudioSymbol.Workspace, stringResource(R.string.studio_first_run_choose))
                }
                if (!canChoose) Text(stringResource(R.string.studio_first_run_wait), style = MaterialTheme.typography.bodySmall)
            }
            if (state == FirstRunUiState.READY && identity != null) {
                FirstRunValue(stringResource(R.string.studio_first_run_package), identity.applicationId)
                FirstRunValue("SHA-256", identity.sha256)
                FirstRunValue(stringResource(R.string.studio_first_run_certificate), identity.signer)
                Text(stringResource(R.string.studio_first_run_archived), style = MaterialTheme.typography.bodySmall)
            }
            // Compiler/JUnit diagnostics are the original technical evidence, not translated claims.
            if (state == FirstRunUiState.READY || state == FirstRunUiState.FAILED) {
                result?.junit?.take(1400)?.let { ToolCodeBlock(it) }
                result?.error?.let { ToolNotice(it, error = true) }
            }
        }
    }
}

@Composable
private fun FirstRunValue(label: String, value: String) {
    Text(label, style = MaterialTheme.typography.labelMedium)
    ToolCodeBlock(value)
}
