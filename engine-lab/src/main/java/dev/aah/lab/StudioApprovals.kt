package dev.aah.lab

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
    get() = when (this) {
        ApprovalMode.REQUEST -> "请求审批"
        ApprovalMode.AUTO -> "自动审批"
        ApprovalMode.FULL -> "完全权限"
    }

@Composable
private fun ApprovalMode.details(): String = when (this) {
        ApprovalMode.REQUEST -> stringResource(R.string.studio_ui_approval_request_detail)
        ApprovalMode.AUTO -> stringResource(R.string.studio_ui_approval_auto_detail)
        ApprovalMode.FULL -> stringResource(R.string.studio_ui_approval_full_detail)
    }

@Composable
internal fun StudioApprovalSettings(mode: ApprovalMode, editable: Boolean, onSave: (ApprovalMode) -> Unit, onClose: () -> Unit) {
    // A task may take the lock while the form is open. Never display a draft as the active policy.
    var draft by rememberSaveable(mode, editable, LocalStudioActive.current) { mutableStateOf(mode) }
    val selected = if (editable) draft else mode
    val colors = MaterialTheme.colorScheme
    val selectingFullPermissions = selected == ApprovalMode.FULL && selected != mode
    Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (option in ApprovalMode.entries) {
            StudioChoiceRow(option.localizedApprovalTitle(), option.details(), selected = selected == option,
                enabled = editable, warning = option == ApprovalMode.FULL) { draft = option }
        }
    }
    Text(
        if (selected == ApprovalMode.FULL) stringResource(R.string.studio_ui_approval_full_explain)
        else stringResource(R.string.studio_ui_approval_protected_alternate),
        Modifier.padding(horizontal = 12.dp).semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyMedium,
        color = if (selected == ApprovalMode.FULL) colors.error else colors.onSurfaceVariant,
    )
    if (editable) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            TextButton(onClick = { draft = mode; onClose() }) { Text(stringResource(R.string.studio_ui_cancel)) }
            StudioButton(
                enabled = selected != mode,
                onClick = { onSave(selected) },
                destructive = selectingFullPermissions,
            ) {
                Text(if (selectingFullPermissions) stringResource(R.string.studio_ui_enable_full) else stringResource(R.string.studio_ui_save))
            }
        }
    } else {
        Text(stringResource(R.string.studio_ui_approval_change_locked), Modifier.padding(horizontal = 12.dp),
            style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
    }
}

internal data class StudioTestScopeApprovalTarget(val changeId: String, val attempt: Int)

/** Display-only metadata. The original title and fields remain the canonical task record. */
internal data class StudioApprovalUiField(@StringRes val label: Int, val value: String? = null)
internal data class StudioApprovalUiCopy(
    @StringRes val title: Int, @StringRes val message: Int, val fields: List<StudioApprovalUiField>,
)

internal data class StudioApprovalPrompt(
    val title: String,
    val message: String,
    val details: List<String> = emptyList(),
    val acceptsClickLabel: Boolean = false,
    val testsOnlyTarget: StudioTestScopeApprovalTarget? = null,
    val ui: StudioApprovalUiCopy? = null,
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
    val dangerous = prompt.acceptsClickLabel && label.isNotBlank() && ToolApprovalPolicy.isDangerousUiLabel(label)
    val confirm = when {
        !prompt.acceptsClickLabel -> stringResource(R.string.studio_ui_approval_allow)
        label.isBlank() -> stringResource(R.string.studio_ui_approval_observe)
        else -> stringResource(R.string.studio_ui_approval_click)
    }
    val copy = prompt.ui
    val title = if (copy != null) stringResource(copy.title) else prompt.title
    val message = if (copy != null) stringResource(copy.message) else prompt.message
    val details = if (copy != null) copy.fields.map { field ->
        if (field.value != null) stringResource(field.label, field.value) else stringResource(field.label)
    } else prompt.details
    Dialog(onDismissRequest = onDeny, properties = DialogProperties(decorFitsSystemWindows = false)) {
        Surface(
            Modifier.safeDrawingPadding().widthIn(max = 560.dp).fillMaxWidth(),
            shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface,
        ) {
            StudioPromptBody(maximumHeight = 640.dp, content = {
                Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                Text(message, style = MaterialTheme.typography.bodyMedium)
                if (details.isNotEmpty()) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    SelectionContainer {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            details.forEach { detail ->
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
                        label = { Text("完整控件标签") },
                        supportingText = {
                            Text(when {
                                invalid -> "请填写 160 个字符以内的单行标签。"
                                dangerous -> "当前审批模式会拦截这类点击。"
                                else -> "留空时只观察，不点击。"
                            }, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                        },
                        isError = dangerous || invalid,
                    )
                }
                if (onTestsOnly != null) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    StudioTestsOnlyExplanation(installStarted)
                }
            }, actions = {
                if (onTestsOnly != null) StudioTestsOnlyAction(onTestsOnly)
                TextButton(onClick = onDeny) { Text(stringResource(R.string.studio_ui_approval_deny)) }
                StudioButton(enabled = !dangerous && !invalid, onClick = { onAllow(label.takeIf { it.isNotBlank() }) }) {
                    Text(confirm)
                }
            })
        }
    }
}
