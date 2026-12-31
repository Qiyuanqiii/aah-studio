package dev.aah.lab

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

@Composable
internal fun StudioSettings(
    current: ProviderSettings?, approvalMode: ApprovalMode, editable: Boolean, saveApproval: (ApprovalMode) -> Unit,
    engine: AgentEngineKind, saveEngine: (AgentEngineKind) -> Unit,
    openExtensions: () -> Unit, dismiss: () -> Unit, submitAfterSettings: Boolean = false,
    openAccessibility: () -> Unit, plans: ChatGptAccounts? = null,
    apiKeySettings: () -> ProviderSettings? = { null }, onAccountChange: () -> Unit = {},
    photo: StudioPhotoWallpaper,
    save: (ProviderSettings) -> Unit,
) {
    var page by rememberSaveable { mutableStateOf(if (submitAfterSettings) SettingsPage.MODEL else SettingsPage.ROOT) }
    var showLicense by rememberSaveable { mutableStateOf(false) }
    var showSigning by rememberSaveable { mutableStateOf(false) }
    var showGitCredentials by rememberSaveable { mutableStateOf(false) }
    val navigationScroll = rememberScrollState()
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
    val summaryModel = model.trim()
    val summaryOffered = supportsProviderSummary(address, summaryModel)
    var summaryOverride by remember(address, summaryModel) { mutableStateOf<Boolean?>(null) }
    val summaryAvailable = engine == AgentEngineKind.KOTLIN && reasoningEffort != ModelReasoningEffort.OFF
    // Persist the user's selection independently of whether this engine/effort can use it now.
    val summarySelected = summaryOffered &&
        (summaryOverride ?: (saved?.takeIf { it.model == summaryModel }?.publicReasoningSummaryRequested == true))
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
    val closeLabel = stringResource(R.string.studio_settings_close)
    val backLabel = stringResource(R.string.studio_settings_back)
    ToolDialogFrame(
        stringResource(page.title), StudioSymbol.Settings, dismiss, onBack = back, onRequestDismiss = back ?: dismiss,
        navigationBackLabel = backLabel, dismissLabel = closeLabel,
    ) {
        val focus = LocalFocusManager.current
        val keyboard = LocalSoftwareKeyboardController.current
        LaunchedEffect(page) {
            // Do not carry input focus or the keyboard from one settings page to another.
            focus.clearFocus()
            keyboard?.hide()
        }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val wide = maxWidth >= 680.dp
            Row(Modifier.fillMaxSize()) {
                if (wide) {
                    StudioSettingsNavigation(
                        page, plans != null, true,
                        Modifier.width(230.dp).fillMaxHeight().padding(vertical = 12.dp)
                            .studioGlass(StudioGlassRole.Panel).padding(horizontal = 6.dp),
                        navigationScroll,
                    ) { page = it }
                }
                if (wide && page == SettingsPage.ROOT) {
                    Box(Modifier.weight(1f).fillMaxHeight().padding(24.dp), contentAlignment = Alignment.Center) {
                        Text(stringResource(R.string.studio_settings_choose_section), color = colors.onSurfaceVariant)
                    }
                } else if (page == SettingsPage.ROOT) {
                    StudioSettingsNavigation(
                        page, plans != null, false, Modifier.fillMaxSize(), navigationScroll,
                    ) { page = it }
                } else {
                    androidx.compose.runtime.key(page) {
                        Column(
                            Modifier.weight(1f).fillMaxHeight().padding(start = if (wide) 16.dp else 0.dp)
                                .verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            when (page) {
                                SettingsPage.THEME -> {
                                    StudioThemePicker()
                                    StudioPhotoSettings(photo)
                                }
                                SettingsPage.LANGUAGE -> StudioLanguageSettings()
                                SettingsPage.APPROVALS -> StudioApprovalSettings(
                                    approvalMode, editable, onSave = { saveApproval(it); goBack() }, onClose = goBack,
                                )
                                SettingsPage.PLAN -> plans?.let {
                                    StudioPlanSettings(it, editable, submitAfterSettings, onAccountChange, save)
                                } ?: Unit
                                SettingsPage.CONNECTIONS -> SettingsPageAction(
                                    page, R.string.studio_settings_connections_open, openExtensions,
                                )
                                SettingsPage.ACCESSIBILITY -> SettingsPageAction(
                                    page, R.string.studio_settings_accessibility_open, openAccessibility,
                                )
                                SettingsPage.GIT -> SettingsPageAction(
                                    page, R.string.studio_settings_git_open, { showGitCredentials = true },
                                )
                                SettingsPage.SIGNING -> SettingsPageAction(
                                    page, R.string.studio_settings_signing_open, { showSigning = true },
                                )
                                SettingsPage.LICENSE -> SettingsPageAction(
                                    page, R.string.studio_settings_license_open, { showLicense = true },
                                )
                                SettingsPage.DEVICE_ASSISTANT -> StudioDeviceAssistantSettings()
                                SettingsPage.ENGINE -> {
                                    Text(stringResource(R.string.studio_settings_engine_description),
                                        color = colors.onSurfaceVariant)
                                    // This only changes the default for future tasks, including while a task is running.
                                    StudioChoices(AgentEngineKind.entries.map { it.title }, engine.ordinal,
                                        role = Role.RadioButton) { index ->
                                        val selected = AgentEngineKind.entries[index]
                                        if (selected != engine) saveEngine(selected)
                                    }
                                }
                                SettingsPage.MODEL -> {
                                    OutlinedTextField(base, { base = it }, Modifier.fillMaxWidth(), label = { Text("Base URL") },
                                        singleLine = true, enabled = editable, shape = fieldShape, colors = fieldColors,
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next))
                                    OutlinedTextField(model, { model = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.studio_settings_model_name)) },
                                        singleLine = true, enabled = editable, shape = fieldShape, colors = fieldColors,
                                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next))
                                    val keyFocus = remember { FocusRequester() }
                                    val keyHint = when {
                                        !editable -> stringResource(R.string.studio_settings_model_locked)
                                        missingKey -> stringResource(R.string.studio_settings_key_required)
                                        key.isNotBlank() -> null
                                        saved != null -> stringResource(R.string.studio_settings_key_saved)
                                        api != null || address != ProviderSettings.DEFAULT_BASE -> stringResource(R.string.studio_settings_key_changed)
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
                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(stringResource(R.string.studio_settings_reasoning),
                                            Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                                        StudioChoices(ModelReasoningEffort.entries.map { stringResource(it.studioLabel) },
                                            reasoningEffort.ordinal, enabled = editable, role = Role.RadioButton) { index ->
                                            reasoningOverride = ModelReasoningEffort.entries[index]
                                            keyboard?.hide()
                                        }
                                    }
                                    OutlinedTextField(
                                        outputTokens, { outputOverride = it }, Modifier.fillMaxWidth(),
                                        label = { Text(stringResource(R.string.studio_settings_tokens)) },
                                        placeholder = { Text(stringResource(R.string.studio_settings_tokens_default)) },
                                        singleLine = true, enabled = editable, shape = fieldShape, colors = fieldColors,
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                                    )
                                    if (summaryOffered) {
                                        Row(
                                            Modifier.fillMaxWidth().studioToggleRow(summarySelected,
                                                enabled = editable && summaryAvailable,
                                                role = Role.Switch) { summaryOverride = it }.padding(8.dp),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Column(Modifier.weight(1f)) {
                                                Text(stringResource(R.string.studio_provider_summary_enable),
                                                    style = MaterialTheme.typography.titleSmall)
                                                val explanation = when {
                                                    engine != AgentEngineKind.KOTLIN -> R.string.studio_provider_summary_requires_kotlin
                                                    reasoningEffort == ModelReasoningEffort.OFF -> R.string.studio_provider_summary_reasoning_off
                                                    else -> R.string.studio_provider_summary_description
                                                }
                                                Text(stringResource(explanation), style = MaterialTheme.typography.bodySmall)
                                            }
                                            Switch(summarySelected, onCheckedChange = null,
                                                enabled = editable && summaryAvailable)
                                        }
                                    }
                                    val invalidTokens = stringResource(R.string.studio_settings_invalid_tokens)
                                    val invalidEndpoint = stringResource(R.string.studio_settings_invalid_endpoint)
                                    val invalidModelKey = stringResource(R.string.studio_settings_invalid_model_key)
                                    val saveError = stringResource(R.string.studio_settings_save_error)
                                    if (error.isNotBlank()) ToolNotice(error, error = true)
                                    if (editable) StudioButton(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = fieldShape, onClick = {
                                        val secret = key.trim().ifBlank { saved?.key.orEmpty() }
                                        if (secret.isEmpty()) {
                                            missingKey = true
                                            keyFocus.requestFocus()
                                            return@StudioButton
                                        }
                                        val endpoint = address.toHttpUrlOrNull()
                                        if (endpoint == null || !endpoint.isHttps || endpoint.username.isNotEmpty() ||
                                            endpoint.password.isNotEmpty() || endpoint.query != null || endpoint.fragment != null
                                        ) {
                                            error = invalidEndpoint
                                            return@StudioButton
                                        }
                                        val modelName = model.trim()
                                        if (modelName.isEmpty() || modelName.any(Char::isISOControl) ||
                                            secret.any { it.code !in 33..126 }
                                        ) {
                                            error = invalidModelKey
                                            return@StudioButton
                                        }
                                        val requestedLimit = outputTokens.trim()
                                        val tokens = requestedLimit.toIntOrNull()?.takeIf { it > 0 }
                                        if (requestedLimit.isNotEmpty() && tokens == null) {
                                            error = invalidTokens
                                            return@StudioButton
                                        }
                                        try {
                                            save(ProviderSettings(address, modelName, secret, reasoningEffort, tokens,
                                                publicReasoningSummary = summarySelected))
                                            key = ""
                                        } catch (_: Exception) {
                                            // Do not expose exception details from the connection or credential store in the form.
                                            error = saveError
                                        }
                                    }) { Text(when {
                                        submitAfterSettings -> stringResource(R.string.studio_settings_save_send)
                                        current?.chatGpt != null -> stringResource(R.string.studio_settings_switch_key)
                                        else -> stringResource(R.string.studio_settings_save_model)
                                    }) }
                                }
                                SettingsPage.ROOT -> Unit
                            }
                        }
                    }
                }
            }
        }
    }
    if (showLicense) StudioFontLicense(onDismiss = { showLicense = false })
    if (showSigning) ReleaseSigningDialog(onDismiss = { showSigning = false })
    if (showGitCredentials) GitCredentialsDialog(onDismiss = { showGitCredentials = false })
}

@Composable
private fun SettingsPageAction(page: SettingsPage, action: Int, open: () -> Unit) {
    page.description?.let {
        Text(stringResource(it), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    StudioButton(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = open) {
        Text(stringResource(action))
    }
}

private val ModelReasoningEffort.studioLabel: Int get() = when (this) {
    ModelReasoningEffort.DEFAULT -> R.string.studio_settings_reasoning_default
    ModelReasoningEffort.OFF -> R.string.studio_settings_reasoning_off
    ModelReasoningEffort.LOW -> R.string.studio_settings_reasoning_low
    ModelReasoningEffort.HIGH -> R.string.studio_settings_reasoning_high
    ModelReasoningEffort.MAX -> R.string.studio_settings_reasoning_max
}
