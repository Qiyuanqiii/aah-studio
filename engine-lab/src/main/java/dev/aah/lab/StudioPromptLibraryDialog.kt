package dev.aah.lab

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun StudioPromptLibraryDialog(
    draft: String, onDismiss: () -> Unit, sourceMessage: StudioMessage? = null,
    onSourceBack: (() -> Unit)? = null, onInsert: (String) -> Unit,
) {
    val context = LocalContext.current
    val store = remember(context) { StudioPromptStore(context.noBackupFilesDir) }
    val scope = rememberCoroutineScope()
    var prompts by remember { mutableStateOf<List<StudioSavedPrompt>?>(null) }
    var busy by remember { mutableStateOf(false) }
    // Stored resource IDs keep an already-visible error localized after a UI-locale change.
    // Toast callbacks always resolve against the latest composition; LocalContext remains real.
    val resources by rememberUpdatedState(LocalResources.current)
    var errorRes by remember { mutableIntStateOf(0) }
    val error = when (errorRes) {
        0 -> ""
        R.string.studio_template_size_error -> stringResource(errorRes, EngineSession.MAX_TASK_TEXT)
        else -> stringResource(errorRes)
    }
    var query by rememberSaveable { mutableStateOf("") }
    var category by rememberSaveable { mutableStateOf<String?>(null) }
    var starsOnly by rememberSaveable { mutableStateOf(false) }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var fromDraft by rememberSaveable { mutableStateOf(false) }
    var filling by rememberSaveable { mutableStateOf<String?>(null) }
    var transferring by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(store) {
        try {
            prompts = withContext(Dispatchers.IO) { store.load() }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { errorRes = R.string.studio_template_read_error }
    }

    fun back() {
        if (busy) return
        if (editing == null) (onSourceBack ?: onDismiss)()
        else {
            editing = null
            errorRes = 0
        }
    }

    fun save(next: List<StudioSavedPrompt>, reveal: Boolean = false) {
        val previous = prompts ?: return
        if (busy) return
        busy = true
        errorRes = 0
        scope.launch {
            try {
                withContext(Dispatchers.IO) { store.save(previous, next) }
                if (sourceMessage != null) {
                    android.widget.Toast.makeText(context, resources.getString(R.string.studio_message_template_saved), android.widget.Toast.LENGTH_SHORT).show()
                    onDismiss()
                    return@launch
                }
                prompts = next
                editing = null
                if (transferring) {
                    android.widget.Toast.makeText(context, resources.getString(R.string.studio_template_imported, next.size - previous.size), android.widget.Toast.LENGTH_SHORT).show()
                    transferring = false
                }
                if (reveal) {
                    query = ""
                    starsOnly = false
                }
                if (reveal || next.none { it.category == category }) category = null
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { errorRes = R.string.studio_template_save_error }
            finally { busy = false }
        }
    }

    val current = prompts.orEmpty()
    if (transferring && prompts != null) {
        StudioPromptTransferDialog(current, busy, error, onBack = { transferring = false; errorRes = 0 },
            onImport = { save(it + current, reveal = true) })
        return
    }
    val template = current.find { it.id == filling }
    if (template != null) {
        StudioPromptForm(template, draft, onBack = { filling = null }, onDismiss = onDismiss, onInsert = onInsert)
        return
    }
    val selected = current.find { it.id == editing }
    ToolDialogFrame(
        when {
            sourceMessage != null -> stringResource(R.string.studio_message_template_editor)
            editing == null -> "提示词收藏夹"
            selected != null -> "编辑提示词"
            fromDraft -> "收藏当前草稿"
            else -> "新建提示词"
        },
        StudioSymbol.Bookmark, onDismiss = onDismiss, busy = busy || (prompts == null && error.isEmpty()),
        dismissEnabled = !busy, onBack = if (editing != null || onSourceBack != null) ::back else null,
        navigationBackLabel = stringResource(R.string.studio_message_save_back),
        dismissLabel = stringResource(R.string.studio_close),
        backEnabled = !busy, onRequestDismiss = ::back,
    ) {
        if (error.isNotBlank()) Text(error, Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.error)
        if (prompts == null) return@ToolDialogFrame
        val categories = current.map { it.category }.filter { it.isNotEmpty() }.distinct()
        if (editing != null || sourceMessage != null) {
            PromptEditor(selected, sourceMessage?.text ?: if (fromDraft) draft else "", categories, !busy,
                sourceMessage = sourceMessage,
                onSave = { updated -> save(listOf(updated) + current.filterNot { it.id == updated.id }, reveal = true) },
                onDelete = { save(current - it) })
            return@ToolDialogFrame
        }
        val results = remember(current, query, category, starsOnly) {
            current.matchingPrompts(query, category, starsOnly)
        }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val compact = maxHeight < 290.dp && WindowInsets.ime.getBottom(LocalDensity.current) > 0
            val focus = LocalFocusManager.current
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(query, { query = it }, modifier = Modifier.weight(1f), singleLine = true,
                        label = { Text("搜索提示词") },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                        trailingIcon = if (query.isEmpty()) null else ({
                            StudioIconButton(StudioSymbol.Close, "清空搜索", onClick = { query = "" })
                        }))
                    val transfer = { focus.clearFocus(); errorRes = 0; transferring = true }
                    val transferLabel = stringResource(R.string.studio_transfer_entry)
                    if (this@BoxWithConstraints.maxWidth >= 440.dp) {
                        StudioToolAction(StudioSymbol.Files, transferLabel, !busy, action = transfer)
                    } else {
                        StudioIconButton(StudioSymbol.Files, transferLabel, enabled = !busy, onClick = transfer)
                    }
                    StudioButton(onClick = { errorRes = 0; fromDraft = false; editing = "" }, enabled = !busy) {
                        StudioMark(StudioSymbol.Plus, Modifier.size(17.dp))
                        Spacer(Modifier.width(5.dp))
                        Text("新建")
                    }
                }
                if (!compact) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (draft.isNotBlank()) {
                        StudioToolAction(StudioSymbol.Bookmark, "收藏草稿", enabled = !busy) {
                            errorRes = 0; fromDraft = true; editing = ""
                        }
                    }
                    FilterChip(category == null && !starsOnly, { category = null; starsOnly = false }, label = { Text("全部") })
                    FilterChip(starsOnly, { starsOnly = !starsOnly }, label = { Text("星标") },
                        leadingIcon = { StudioMark(if (starsOnly) StudioSymbol.StarFilled else StudioSymbol.Star, Modifier.size(16.dp)) })
                    categories.forEach { name ->
                        FilterChip(category == name, { category = name.takeUnless { it == category } }, label = { Text(name) })
                    }
                }
                if (compact) Spacer(Modifier.height(8.dp))
                if (results.isEmpty()) {
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Text(if (current.isEmpty()) "还没有提示词，点「新建」添加第一条" else "没有匹配的提示词，请调整搜索词或筛选条件",
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else key(query, category, starsOnly) {
                    LazyVerticalGrid(GridCells.Adaptive(320.dp), modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
                        contentPadding = PaddingValues(bottom = 16.dp)) {
                        items(results, key = { it.id }) { item ->
                            val fields = remember(item.body) { StudioPromptTemplate(item.body).defaults.size }
                            PromptCard(item, !busy, compact, fields,
                                onStar = { save(current.map { if (it.id == item.id) it.copy(starred = !it.starred) else it }) },
                                onEdit = { errorRes = 0; fromDraft = false; editing = item.id },
                                onInsert = {
                                    if (fields > 0) {
                                        focus.clearFocus()
                                        errorRes = 0
                                        filling = item.id
                                    } else {
                                        val next = appendStudioPrompt(draft, item.body)
                                        if (next != null) onInsert(next)
                                        else errorRes = R.string.studio_template_size_error
                                    }
                                })
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PromptCard(
    item: StudioSavedPrompt, enabled: Boolean, compact: Boolean, fields: Int,
    onStar: () -> Unit, onEdit: () -> Unit, onInsert: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val actionIcon = if (fields > 0) StudioSymbol.Brackets else StudioSymbol.Down
    val actionLabel = if (fields > 0) "填写变量" else "插入"
    Surface(onClick = onInsert, enabled = enabled, shape = MaterialTheme.shapes.large,
        color = colors.surfaceContainerLow, border = BorderStroke(1.dp, colors.outlineVariant)) {
        if (compact) {
            Row(Modifier.padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(item.title, style = MaterialTheme.typography.titleSmall,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(item.body, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                StudioToolAction(actionIcon, actionLabel, enabled, action = onInsert)
            }
            return@Surface
        }
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(item.title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                StudioIconButton(if (item.starred) StudioSymbol.StarFilled else StudioSymbol.Star,
                    if (item.starred) "取消星标 · ${item.title}" else "加星标 · ${item.title}",
                    tint = if (item.starred) colors.primary else colors.onSurfaceVariant,
                    onClick = onStar, enabled = enabled)
            }
            Text(promptTemplateSummary(item.body, fields), Modifier.padding(end = 8.dp), style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant, minLines = 3, maxLines = 3, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(item.category.ifBlank { "未分类" }, Modifier.weight(1f), color = colors.primary,
                    style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                StudioToolAction(StudioSymbol.Edit, "编辑", enabled, action = onEdit)
                StudioToolAction(actionIcon, actionLabel, enabled, action = onInsert)
            }
        }
    }
}

@Composable
private fun PromptEditor(
    item: StudioSavedPrompt?, initialBody: String, categories: List<String>, enabled: Boolean,
    sourceMessage: StudioMessage?,
    onSave: (StudioSavedPrompt) -> Unit, onDelete: (StudioSavedPrompt) -> Unit,
) {
    var title by rememberSaveable { mutableStateOf(item?.title ?: sourceMessage?.suggestedTitle().orEmpty()) }
    // Existing categories (including user edits) are data. Localize only the initial suggestion.
    val defaultCategory = if (sourceMessage?.fromUser == false) stringResource(R.string.studio_template_reply_category) else ""
    var category by rememberSaveable { mutableStateOf(item?.category ?: defaultCategory) }
    // A selected reply can be much larger than an Android saved-state transaction.
    // Its parent message menu is transient, so keep this edit in memory with that menu.
    var body by if (sourceMessage != null) remember(sourceMessage) { mutableStateOf(initialBody) }
        else rememberSaveable { mutableStateOf(item?.body ?: initialBody) }
    var confirm by rememberSaveable { mutableStateOf(false) }
    val tooLong = body.length > EngineSession.MAX_TASK_TEXT
    val savedTitle = remember(title) { title.trim() }
    val savedCategory = remember(category) { category.trim() }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(title, { title = it }, Modifier.fillMaxWidth(), enabled = enabled,
            label = { Text(stringResource(R.string.studio_template_title)) }, singleLine = true,
            supportingText = if (savedTitle.length <= MAX_PROMPT_TRANSFER_TITLE) null else ({
                Text(stringResource(R.string.studio_transfer_title_hint, MAX_PROMPT_TRANSFER_TITLE))
            }))
        OutlinedTextField(category, { category = it }, Modifier.fillMaxWidth(), enabled = enabled,
            label = { Text(stringResource(R.string.studio_template_category)) }, singleLine = true,
            supportingText = if (savedCategory.length <= MAX_PROMPT_TRANSFER_CATEGORY) null else ({
                Text(stringResource(R.string.studio_transfer_category_hint, MAX_PROMPT_TRANSFER_CATEGORY))
            }))
        if (categories.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                categories.forEach { name ->
                    FilterChip(category == name, { category = if (category == name) "" else name },
                        label = { Text(name) }, enabled = enabled)
                }
            }
        }
        StudioPromptBodyEditor(body, enabled, onChange = { body = it }, onExample = {
            if (title.isBlank()) title = "生成应用页面"
            if (category.isBlank()) category = "开发"
            body = "请用 {{编程语言|Kotlin}} 实现{{功能名称|登录页面}}，采用 {{设计风格|Material 3}} 风格。\n\n请为{{功能名称}}适配手机竖屏和平板横屏，并给出验证步骤。"
        })
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (item != null) TextButton(onClick = { confirm = true }, enabled = enabled) {
                Text("删除", color = MaterialTheme.colorScheme.error)
            }
            Spacer(Modifier.weight(1f))
            StudioButton(enabled = enabled && title.isNotBlank() && body.isNotBlank() && !tooLong,
                onClick = {
                    onSave(StudioSavedPrompt(item?.id ?: UUID.randomUUID().toString(), savedTitle, savedCategory,
                        body, item?.starred ?: true))
                }) { Text(stringResource(R.string.studio_message_save)) }
        }
    }
    if (confirm && item != null) StudioAlertDialog(onDismissRequest = { confirm = false },
        title = { Text("删除提示词？") },
        text = { Text("将从本机删除「${item.title}」，已插入的草稿会保留。") },
        confirmButton = {
            TextButton(onClick = { confirm = false; onDelete(item) }) {
                Text("删除", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("取消") } })
}
