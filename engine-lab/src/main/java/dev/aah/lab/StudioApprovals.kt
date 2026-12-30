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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.testTag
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

private val ApprovalMode.details: String
    get() = when (this) {
        ApprovalMode.REQUEST -> "发送任务前确认。读取授权文件、修改、构建和联网等操作逐项询问。"
        ApprovalMode.AUTO -> "自动读取授权文件、初始化工程。列出工程附件、读取其正文，以及修改、构建、联网和操作设备仍需确认。"
        ApprovalMode.FULL -> "跳过常规审批，可直接清空文件、运行工程脚本、联网和操作设备。创建本机日程、Git 提交、推送、安装 APK 和调用 MCP 工具仍须逐次确认。"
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
            StudioChoiceRow(option.studioTitle, option.details, selected = selected == option,
                enabled = editable, warning = option == ApprovalMode.FULL) { draft = option }
        }
    }
    Text(
        if (selected == ApprovalMode.FULL) "仅限已授权范围。系统权限仍需单独授予，验收截图和外发截图仍需确认。"
        else "请求审批和自动审批都会拦截清空已有文件、点击已识别的危险控件等操作。",
        Modifier.padding(horizontal = 12.dp).semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyMedium,
        color = if (selected == ApprovalMode.FULL) colors.error else colors.onSurfaceVariant,
    )
    if (editable) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            TextButton(onClick = { draft = mode; onClose() }) { Text("取消") }
            StudioButton(
                enabled = selected != mode,
                onClick = { onSave(selected) },
                destructive = selectingFullPermissions,
            ) {
                Text(if (selectingFullPermissions) "启用完全权限" else "保存")
            }
        }
    } else {
        Text("任务结束后可更改审批模式。", Modifier.padding(horizontal = 12.dp),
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
        review != null -> "提交 ${selection.size} 个文件"
        prompt.calendarCreate -> stringResource(R.string.studio_calendar_allow_once)
        !prompt.acceptsClickLabel -> "允许"
        label.isBlank() -> "仅观察"
        else -> "允许点击"
    }
    Dialog(onDismissRequest = onDeny, properties = DialogProperties(decorFitsSystemWindows = false)) {
        Surface(
            Modifier.safeDrawingPadding().widthIn(max = 560.dp).fillMaxWidth(),
            shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface,
        ) {
            val content: @Composable () -> Unit = {
                Text(if (prompt.calendarCreate) stringResource(R.string.studio_calendar_create_title) else prompt.title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                prompt.projectLabel?.takeIf { it.isNotBlank() }?.let { name ->
                    val role = prompt.projectRole?.takeIf { it == "主工程" || it == "次工程" }
                    Text(listOfNotNull("目标工程", role, studioTaskProjectLabel(name, prompt.projectId)).joinToString(" · "),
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
            }
            val actions: @Composable () -> Unit = {
                if (onTestsOnly != null) StudioTestsOnlyAction(onTestsOnly)
                TextButton(onClick = onDeny) { Text(if (prompt.calendarCreate) stringResource(R.string.studio_calendar_decline) else "拒绝") }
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
