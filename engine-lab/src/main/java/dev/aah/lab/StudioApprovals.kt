package dev.aah.lab

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

internal val ApprovalMode.studioTitle: String
    @Composable get() = stringResource(when (this) {
        ApprovalMode.REQUEST -> R.string.studio_approval_request
        ApprovalMode.AUTO -> R.string.studio_approval_auto
        ApprovalMode.FULL -> R.string.studio_approval_full
    })

private val ApprovalMode.details: String
    @Composable get() = stringResource(when (this) {
        ApprovalMode.REQUEST -> R.string.studio_approval_request_details
        ApprovalMode.AUTO -> R.string.studio_approval_auto_details
        ApprovalMode.FULL -> R.string.studio_approval_full_details
    })

@Composable
internal fun StudioApprovalSettings(mode: ApprovalMode, editable: Boolean, onSave: (ApprovalMode) -> Unit, onClose: () -> Unit) {
    // A task may take the lock while the form is open. Never display a draft as the active policy.
    var draft by rememberSaveable(mode, editable, LocalStudioActive.current) { mutableStateOf(mode) }
    val selected = if (editable) draft else mode
    val colors = MaterialTheme.colorScheme
    val selectingFullPermissions = selected == ApprovalMode.FULL && selected != mode
    Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (option in ApprovalMode.entries) {
            StudioChoiceRow(option.studioTitle, option.details, selected = selected == option,
                enabled = editable, warning = option == ApprovalMode.FULL) { draft = option }
        }
    }
    Text(
        stringResource(if (selected == ApprovalMode.FULL) R.string.studio_approval_full_warning
            else R.string.studio_approval_restricted_warning),
        Modifier.padding(horizontal = 12.dp).semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyMedium,
        color = if (selected == ApprovalMode.FULL) colors.error else colors.onSurfaceVariant,
    )
    if (editable) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            TextButton(onClick = { draft = mode; onClose() }) { Text(stringResource(R.string.studio_cancel)) }
            StudioButton(
                enabled = selected != mode,
                onClick = { onSave(selected) },
                destructive = selectingFullPermissions,
            ) {
                Text(stringResource(if (selectingFullPermissions) R.string.studio_approval_enable_full
                    else R.string.studio_approval_save))
            }
        }
    } else {
        Text(stringResource(R.string.studio_approval_locked), Modifier.padding(horizontal = 12.dp),
            style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
    }
}

internal data class StudioTestScopeApprovalTarget(val changeId: String, val attempt: Int)

internal data class StudioApprovalPrompt(
    val title: String,
    val message: String,
    val details: List<String> = emptyList(),
    val acceptsClickLabel: Boolean = false,
    val testsOnlyTarget: StudioTestScopeApprovalTarget? = null,
    val projectLabel: String? = null,
    val projectId: String? = null,
    val projectRole: String? = null,
    val gitCommit: GitCommitReview? = null,
    val calendarCreate: Boolean = false,
)

@Composable
internal fun StudioApprovalDialog(
    prompt: StudioApprovalPrompt,
    onAllow: (String?) -> Unit,
    onDeny: () -> Unit,
    onTestsOnly: (() -> Unit)? = null,
    installStarted: Boolean = false,
) = key(prompt) {
    // A following approval must start at its own title, not at the previous form's scroll position.
    var label by remember { mutableStateOf("") }
    var invalid by remember { mutableStateOf(false) }
    val review = prompt.gitCommit
    val selection = remember {
        mutableStateMapOf<String, GitCommitSource>().apply { review?.let { putAll(it.staged) } }
    }
    val dangerous = prompt.acceptsClickLabel && label.isNotBlank() && ToolApprovalPolicy.isDangerousUiLabel(label)
    val confirm = when {
        review != null -> pluralStringResource(R.plurals.studio_approval_commit_files, selection.size, selection.size)
        prompt.calendarCreate -> stringResource(R.string.studio_calendar_allow_once)
        !prompt.acceptsClickLabel -> stringResource(R.string.studio_approval_allow)
        label.isBlank() -> stringResource(R.string.studio_approval_observe_only)
        else -> stringResource(R.string.studio_approval_allow_click)
    }
    Dialog(onDismissRequest = onDeny, properties = DialogProperties(decorFitsSystemWindows = false)) {
        Surface(
            Modifier.safeDrawingPadding().widthIn(max = 560.dp).fillMaxWidth(),
            shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface,
        ) {
            val content: @Composable () -> Unit = {
                Text(if (prompt.calendarCreate) stringResource(R.string.studio_calendar_create_title) else prompt.title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                prompt.projectLabel?.takeIf { it.isNotBlank() }?.let { name ->
                    val role = when (prompt.projectRole) {
                        "主工程" -> stringResource(R.string.studio_approval_primary_project)
                        "次工程" -> stringResource(R.string.studio_approval_secondary_project)
                        else -> null
                    }
                    Text(listOfNotNull(stringResource(R.string.studio_approval_target_project), role,
                        studioTaskProjectLabel(name, prompt.projectId)).joinToString(" · "),
                        Modifier.testTag("studio-approval-project"), style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary)
                }
                Text(if (prompt.calendarCreate) stringResource(R.string.studio_calendar_create_scope) else prompt.message,
                    style = MaterialTheme.typography.bodyMedium)
                if (prompt.details.isNotEmpty()) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    SelectionContainer {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            prompt.details.forEach { detail ->
                                Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                            }
                        }
                    }
                }
                if (prompt.acceptsClickLabel) {
                    OutlinedTextField(
                        value = label,
                        onValueChange = {
                            invalid = it.length > 160 || it.any(Char::isISOControl)
                            if (!invalid) label = it
                        },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        label = { Text(stringResource(R.string.studio_approval_click_label)) },
                        supportingText = {
                            Text(stringResource(when {
                                invalid -> R.string.studio_approval_click_invalid
                                dangerous -> R.string.studio_approval_click_blocked
                                else -> R.string.studio_approval_click_hint
                            }), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                        },
                        isError = dangerous || invalid,
                    )
                }
                if (onTestsOnly != null) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    StudioTestsOnlyExplanation(installStarted)
                }
            }
            val actions: @Composable () -> Unit = {
                if (onTestsOnly != null) StudioTestsOnlyAction(onTestsOnly)
                TextButton(onClick = onDeny) {
                    Text(stringResource(if (prompt.calendarCreate) R.string.studio_calendar_decline
                        else R.string.studio_approval_deny))
                }
                StudioButton(enabled = !dangerous && !invalid && (review == null || selection.isNotEmpty()),
                    onClick = { onAllow(review?.plan?.choice(selection) ?: label.takeIf { it.isNotBlank() }) }) {
                    Text(confirm)
                }
            }
            if (review == null) StudioPromptBody(maximumHeight = 640.dp, content = content, actions = actions)
            else GitCommitPromptBody(review, selection, content, actions)
        }
    }
}
