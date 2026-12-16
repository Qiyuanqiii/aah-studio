package dev.aah.lab

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private enum class SettingsPage(val title: Int) {
    ROOT(R.string.studio_ui_settings), MODEL(R.string.studio_ui_model_connection), APPROVALS(R.string.studio_ui_approval_tools),
    THEME(R.string.studio_ui_theme), PLAN(R.string.studio_ui_chatgpt_plan), LANGUAGE(R.string.studio_ui_language),
}

@Composable
internal fun StudioSettings(
    current: ProviderSettings?, approvalMode: ApprovalMode, editable: Boolean, saveApproval: (ApprovalMode) -> Unit,
    engine: AgentEngineKind, saveEngine: (AgentEngineKind) -> Unit,
    openExtensions: () -> Unit, dismiss: () -> Unit, submitAfterSettings: Boolean = false,
    openAccessibility: () -> Unit, plans: ChatGptAccounts? = null,
    apiKeySettings: () -> ProviderSettings? = { null }, onAccountChange: () -> Unit = {},
    uiLanguage: StudioUiLanguage, canChangeUiLanguage: Boolean, onChangeUiLanguage: (StudioUiLanguage) -> Unit,
    save: (ProviderSettings) -> Unit,
) {
    var page by rememberSaveable { mutableStateOf(SettingsPage.ROOT) }
    var showLicense by rememberSaveable { mutableStateOf(false) }
    var showSigning by rememberSaveable { mutableStateOf(false) }
    val rootScroll = rememberScrollState()
    val api = remember(current, plans) {
        current?.takeIf { it.chatGpt == null } ?: try { apiKeySettings() } catch (_: java.io.IOException) { null }
    }
    var base by remember { mutableStateOf(api?.base ?: ProviderSettings.DEFAULT_BASE) }
    var model by remember { mutableStateOf(api?.model ?: ProviderSettings.DEFAULT_MODEL) }
    val address = base.trim().trimEnd('/')
    // A changed destination must never inherit a stored or freshly typed key.
    val saved = api?.takeIf { it.base.trimEnd('/') == address }
    var key by remember(address) { mutableStateOf("") }
    var missingKey by remember(address, key) { mutableStateOf(false) }
    var reasoningOverride by remember { mutableStateOf<ModelReasoningEffort?>(null) }
    var outputOverride by remember { mutableStateOf<String?>(null) }
    val reasoningEffort = reasoningOverride ?: saved?.reasoningEffort ?: ProviderSettings.defaultReasoningEffort(address)
    val savedOrDefaultTokens = if (saved == null) ProviderSettings.defaultMaxOutputTokens(address) else saved.maxOutputTokens
    val outputTokens = outputOverride ?: savedOrDefaultTokens?.toString().orEmpty()
    var error by remember(base, model, key, outputTokens, reasoningEffort) { mutableStateOf("") }
    val goBack: () -> Unit = { page = SettingsPage.ROOT }
    val back = goBack.takeUnless { page == SettingsPage.ROOT }
    val colors = MaterialTheme.colorScheme
    val fieldShape = MaterialTheme.shapes.medium
    val fieldColors = OutlinedTextFieldDefaults.colors(
        unfocusedBorderColor = colors.outline,
        unfocusedContainerColor = colors.surfaceContainerLowest,
        focusedContainerColor = colors.surfaceContainerLowest,
    )
    ToolDialogFrame(stringResource(page.title), StudioSymbol.Settings, dismiss, onBack = back, onRequestDismiss = back ?: dismiss) {
        val focus = LocalFocusManager.current
        val keyboard = LocalSoftwareKeyboardController.current
        LaunchedEffect(page) {
            // The outgoing page is still composed during the transition.
            focus.clearFocus()
            keyboard?.hide()
        }
        StudioSwitch(page, "settings", layered = true, order = { it.ordinal }) { shown ->
            val root = shown == SettingsPage.ROOT
            Column(Modifier.fillMaxSize().background(colors.surface), horizontalAlignment = Alignment.CenterHorizontally) {
                Column(
                    Modifier.widthIn(max = 600.dp).fillMaxWidth()
                        .verticalScroll(if (root) rootScroll else rememberScrollState()).padding(vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) form@{
                    if (shown == SettingsPage.LANGUAGE) {
                        Text(stringResource(R.string.studio_ui_language_note), style = MaterialTheme.typography.bodyMedium)
                        val languages = StudioUiLanguage.entries
                        StudioChoices(languages.map { stringResource(it.label) }, uiLanguage.ordinal,
                            enabled = canChangeUiLanguage, role = Role.RadioButton) { index ->
                            val selected = languages[index]
                            if (canChangeUiLanguage && selected != uiLanguage) onChangeUiLanguage(selected)
                        }
                        if (!canChangeUiLanguage) {
                            Text(stringResource(R.string.studio_ui_language_busy), style = MaterialTheme.typography.bodySmall)
                        }
                        return@form
                    }
                    if (shown == SettingsPage.THEME) {
                        StudioThemePicker()
                        return@form
                    }
                    if (shown == SettingsPage.APPROVALS) {
                        StudioApprovalSettings(approvalMode, editable,
                            onSave = { saveApproval(it); goBack() }, onClose = goBack)
                        return@form
                    }
                    if (shown == SettingsPage.PLAN) {
                        if (plans != null) StudioPlanSettings(plans, editable, submitAfterSettings, onAccountChange, save)
                        return@form
                    }
                    if (root && plans != null) {
                        ToolRow("ChatGPT 方案", StudioSymbol.Chat, { page = SettingsPage.PLAN },
                            current?.chatGpt?.let { "使用中 · ${it.model} · 管理用量" } ?: "登录或选择账户")
                        HorizontalDivider(color = colors.outlineVariant)
                        Text(if (current?.chatGpt != null) "API Key 连接（未使用）" else "API Key 连接",
                            style = MaterialTheme.typography.titleSmall)
                    }
                    if (!root) {
                        OutlinedTextField(base, { base = it }, Modifier.fillMaxWidth(), label = { Text("Base URL") },
                            singleLine = true, enabled = editable, shape = fieldShape, colors = fieldColors,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next))
                        OutlinedTextField(model, { model = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.studio_ui_model)) },
                            singleLine = true, enabled = editable, shape = fieldShape, colors = fieldColors,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next))
                    }
                    val keyFocus = remember { FocusRequester() }
                    val keyHint = when {
                        !editable -> "任务结束后可更改模型。"
                        missingKey -> "请填写 API Key"
                        key.isNotBlank() -> null
                        saved != null -> "留空沿用已保存的密钥"
                        api != null || address != ProviderSettings.DEFAULT_BASE -> "更换服务地址后，请重新填写 API Key。"
                        else -> null
                    }
                    OutlinedTextField(key, { key = it }, Modifier.fillMaxWidth().focusRequester(keyFocus),
                        label = { Text("API Key") }, isError = editable && missingKey,
                        leadingIcon = { StudioMark(StudioSymbol.Key, Modifier.size(20.dp)) },
                        supportingText = if (keyHint == null) null else {
                            { Text(keyHint, Modifier.semantics { if (missingKey) liveRegion = LiveRegionMode.Polite }) }
                        },
                        singleLine = true, enabled = editable, shape = fieldShape, colors = fieldColors,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                        visualTransformation = PasswordVisualTransformation())
                    if (root) {
                        val host = address.toHttpUrlOrNull()?.let { if (it.port == 443) it.host else "${it.host}:${it.port}" }
                        ToolRow(stringResource(R.string.studio_ui_model_connection), StudioSymbol.Layers, { page = SettingsPage.MODEL },
                            supporting = listOfNotNull(model.trim().ifEmpty { null }, host).joinToString(" · "))
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("思考强度", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                            StudioChoices(ModelReasoningEffort.entries.map { it.studioLabel }, reasoningEffort.ordinal,
                                enabled = editable, role = Role.RadioButton) { index ->
                                reasoningOverride = ModelReasoningEffort.entries[index]
                                keyboard?.hide()
                            }
                        }
                        OutlinedTextField(outputTokens, { outputOverride = it }, Modifier.fillMaxWidth(),
                            label = { Text("单次输出上限（token）") }, placeholder = { Text("留空跟随模型") },
                            singleLine = true, enabled = editable, shape = fieldShape, colors = fieldColors,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done))
                    }
                    if (error.isNotBlank()) ToolNotice(error, error = true)
                    if (editable) StudioButton(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = fieldShape, onClick = {
                        val secret = key.trim().ifBlank { saved?.key.orEmpty() }
                        if (secret.isEmpty()) {
                            missingKey = true
                            keyFocus.requestFocus()
                            return@StudioButton
                        }
                        try {
                            val tokens = outputTokens.trim().takeIf(String::isNotEmpty)?.let {
                                requireNotNull(it.toIntOrNull()?.takeIf { count -> count > 0 }) { "单次输出上限须为正整数，或留空" }
                            }
                            save(ProviderSettings(address, model.trim(), secret, reasoningEffort, tokens))
                            key = ""
                        } catch (e: Exception) { error = e.message ?: "无法保存设置" }
                    }) { Text(when {
                        submitAfterSettings -> "保存并发送"
                        current?.chatGpt != null -> "切换到 API Key"
                        else -> stringResource(R.string.studio_ui_model_save)
                    }) }
                    if (root) {
                        HorizontalDivider(Modifier.padding(vertical = 4.dp), color = colors.outlineVariant)
                        Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(stringResource(R.string.studio_ui_new_task_engine), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                            // Independent of the running task's model and approval lock.
                            StudioChoices(AgentEngineKind.entries.map { it.title }, engine.ordinal, role = Role.RadioButton) { index ->
                                val selected = AgentEngineKind.entries[index]
                                if (selected != engine) saveEngine(selected)
                                keyboard?.hide()
                            }
                        }
                        Column {
                            ToolRow(stringResource(R.string.studio_ui_approval_tools), StudioSymbol.Shield, { page = SettingsPage.APPROVALS }, approvalMode.localizedApprovalTitle())
                            ToolRow(stringResource(R.string.studio_ui_network_mcp), StudioSymbol.Link, openExtensions)
                            ToolRow(stringResource(R.string.studio_ui_signing_key), StudioSymbol.Key, { showSigning = true }, stringResource(R.string.studio_ui_signing_import_note))
                            ToolRow(stringResource(R.string.studio_ui_language), StudioSymbol.Settings,
                                { page = SettingsPage.LANGUAGE }, stringResource(uiLanguage.label))
                            ToolRow(stringResource(SettingsPage.THEME.title), StudioSymbol.Palette,
                                { page = SettingsPage.THEME }, LocalStudioVisuals.current.mode.label)
                            ToolRow(stringResource(R.string.studio_ui_accessibility), StudioSymbol.Device, openAccessibility)
                            ToolRow(stringResource(R.string.studio_ui_font_license), StudioSymbol.Palette, { showLicense = true }, "OPPO Sans 4.0")
                        }
                    }
                }
            }
        }
    }
    if (showLicense) StudioFontLicense(onDismiss = { showLicense = false })
    if (showSigning) ReleaseSigningDialog(onDismiss = { showSigning = false })
}

private val ModelReasoningEffort.studioLabel: String get() = when (this) {
    ModelReasoningEffort.DEFAULT -> "跟随模型"
    ModelReasoningEffort.OFF -> "关闭"
    ModelReasoningEffort.LOW -> "低"
    ModelReasoningEffort.HIGH -> "高"
    ModelReasoningEffort.MAX -> "最高"
}
