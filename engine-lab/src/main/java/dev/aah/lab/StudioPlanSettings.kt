package dev.aah.lab

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

/** Resolve one ordinary browser handler, never a service or an app claiming the OAuth deep link. */
private fun Context.openPlanBrowser(url: HttpUrl) {
    require(url.toString() == PLAN_USAGE || url.newBuilder().query(null).build().toString() == PLAN_AUTHORIZE)
    // The manifest already declares visibility for generic HTTPS VIEW. This reserved URL is only
    // used in package resolution. The browser receives only the official authorization/usage URL.
    val browser = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.invalid/")).addCategory(Intent.CATEGORY_BROWSABLE)
    val flags = PackageManager.MATCH_DEFAULT_ONLY or PackageManager.GET_RESOLVED_FILTER
    @Suppress("DEPRECATION")
    val resolved = if (Build.VERSION.SDK_INT >= 33) {
        packageManager.resolveActivity(browser, PackageManager.ResolveInfoFlags.of(flags.toLong()))
    } else {
        packageManager.resolveActivity(browser, flags)
    }
    val activity = resolved?.activityInfo
    val filter = resolved?.filter
    if (activity?.exported != true || activity.packageName.isNullOrEmpty() ||
        activity.packageName == "android" || activity.packageName == packageName ||
        filter == null || !filter.hasDataScheme("https") || filter.countDataAuthorities() != 0 ||
        filter.countDataSchemeSpecificParts() != 0 || filter.countDataPaths() != 0
    ) throw PlanFailure("请先在系统设置中设定默认浏览器，再重试")

    browser.setPackage(activity.packageName)
    browser.data = Uri.parse(url.toString())
    browser.addFlags(Intent.FLAG_ACTIVITY_REQUIRE_DEFAULT)
    // Optional: a browser without Custom Tabs support can ignore this extra and use its regular UI.
    browser.putExtras(Bundle().apply { putBinder("android.support.customtabs.extra.SESSION", null) })
    try {
        startActivity(browser)
    } catch (_: ActivityNotFoundException) {
        throw PlanFailure("无法打开系统浏览器，请检查默认浏览器设置")
    } catch (_: SecurityException) {
        throw PlanFailure("当前设备设置不允许打开默认浏览器")
    }
}

@Composable
internal fun StudioPlanSettings(
    plans: ChatGptAccounts, editable: Boolean, submitAfterSettings: Boolean,
    onAccountChange: () -> Unit, save: (ProviderSettings) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var accounts by remember { mutableStateOf(emptyList<PlanAccount>()) }
    var selected by remember { mutableStateOf<String?>(null) }
    var models by remember { mutableStateOf(emptyList<PlanModel>()) }
    var model by remember { mutableStateOf<PlanModel?>(null) }
    var consent by remember(selected) { mutableStateOf(false) }
    var busy by remember { mutableStateOf<Job?>(null) }
    var signingIn by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var welcome by remember { mutableStateOf(false) }
    var revoke by remember { mutableStateOf<PlanAccount?>(null) }
    val enabled = editable && busy == null
    val account = accounts.singleOrNull { it.id == selected }

    fun readAccounts() {
        accounts = plans.accounts()
        welcome = plans.welcomeNeeded()
    }

    fun runOperation(login: Boolean = false, operation: suspend () -> Unit) {
        if (busy != null) return
        message = ""
        error = ""
        signingIn = login
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                operation()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: PlanFailure) {
                error = failure.message.orEmpty()
            } catch (_: Exception) {
                error = "无法完成操作，请检查网络和本机加密存储"
            } finally {
                try {
                    readAccounts()
                    onAccountChange()
                } catch (_: Exception) {
                    error = "无法读取加密账户设置"
                }
                busy = null
                signingIn = false
            }
        }
        busy = job
        job.start()
    }

    suspend fun loadModels(id: String) {
        selected = id
        models = emptyList()
        model = null
        readAccounts()
        val profile = accounts.single { it.id == id }
        if (profile.authorized && profile.usagePaused) {
            message = PLAN_PAUSED
        } else if (profile.authorized) {
            models = withContext(Dispatchers.IO) { plans.models(id) }
            model = models.firstOrNull { it.slug == profile.model }
        } else if (profile.signedIn) {
            message = "已验证身份，尚未授权使用 ChatGPT 方案。可重新授权或返回设置选择 API Key。"
        }
    }

    fun login(id: String?) = runOperation(login = true) {
        val profile = plans.signIn(id) { url -> withContext(Dispatchers.Main.immediate) { context.openPlanBrowser(url) } }
        signingIn = false
        consent = false
        loadModels(profile)
    }

    LaunchedEffect(plans) {
        try {
            readAccounts()
            selected = accounts.singleOrNull { it.active }?.id
        } catch (_: Exception) {
            error = "无法读取本机 ChatGPT 账户"
        }
    }

    Text("仅供个人本地调试。符合条件的请求会消耗你的 ChatGPT 方案用量或点数，失败不会改用 API Key。",
        style = MaterialTheme.typography.bodyMedium)
    Text("登录时，OpenAI 会收到此安装的随机标识。AAH 在本机加密保存账户标识、已验证邮箱（如有）及授权凭据。退出将清除凭据，保留账户关联供重新登录。",
        style = MaterialTheme.typography.bodySmall)
    Text("启用后，任务内容、会话上下文和已授权的工具结果将发送至 OpenAI。可随时在 ChatGPT 设置中断开连接。",
        style = MaterialTheme.typography.bodySmall)
    TextButton(onClick = {
        try { context.openPlanBrowser(PLAN_USAGE.toHttpUrl()) }
        catch (_: PlanFailure) { error = "请在浏览器打开 chatgpt.com/settings/usage 管理用量" }
    }) { Text("管理 ChatGPT 用量") }
    if (!editable) ToolNotice("任务结束后可切换账户。")
    if (message.isNotBlank()) ToolNotice(message)
    if (error.isNotBlank()) ToolNotice(error, error = true)
    if (busy != null) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        if (signingIn) TextButton(onClick = { busy?.cancel() }) { Text("取消登录") }
    }
    Column(Modifier.selectableGroup()) {
        for (profile in accounts) {
            val status = when {
                !profile.signedIn -> "已退出"
                !profile.authorized -> "仅身份登录"
                profile.usagePaused -> if (profile.active) "当前账户 · 用量已暂停" else "用量已暂停"
                profile.active -> "使用中 · ${profile.model}"
                else -> "选择模型"
            }
            ToolRow(profile.label, StudioSymbol.Chat, { runOperation { loadModels(profile.id) } },
                status, enabled, selected == profile.id)
        }
    }
    if (account != null) {
        if (account.authorized && account.usagePaused) {
            Text("请先核对方案用量。恢复请求不会切换计费方式，也不会自动继续已暂停的任务。",
                style = MaterialTheme.typography.bodySmall)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (account.authorized && account.usagePaused) {
                TextButton(enabled = enabled, onClick = {
                    runOperation {
                        withContext(Dispatchers.IO) { plans.resumeUsage(account.id) }
                        message = "已恢复此账户的请求。请在任务列表手动继续已暂停的任务。"
                    }
                }) { Text("恢复此账户的请求") }
            } else if (account.authorized && models.isEmpty()) {
                TextButton(enabled = enabled, onClick = { runOperation { loadModels(account.id) } }) { Text("读取可用模型") }
            }
            TextButton(enabled = enabled, onClick = { login(account.id) }) {
                Text(if (account.signedIn) "重新授权" else "重新登录")
            }
            if (account.signedIn) TextButton(enabled = enabled, onClick = { revoke = account }) { Text("退出账户") }
        }
    }
    OutlinedButton(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = enabled,
        onClick = { login(null) }) { Text(if (accounts.isEmpty()) "继续使用 ChatGPT" else "添加 ChatGPT 账户或工作区") }
    if (models.isNotEmpty() && account?.authorized == true && !account.usagePaused) {
        HorizontalDivider()
        Text("选择模型", style = MaterialTheme.typography.titleMedium)
        Column(Modifier.selectableGroup()) {
            for (choice in models) {
                ToolRow(choice.title, StudioSymbol.Layers, { model = choice }, choice.slug, enabled, choice == model)
            }
        }
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(consent, enabled = enabled,
            role = Role.Checkbox, onValueChange = { consent = it }), verticalAlignment = Alignment.CenterVertically) {
            Checkbox(consent, onCheckedChange = null, enabled = enabled)
            Spacer(Modifier.width(8.dp))
            Text("允许我提交的任务在后台继续使用此方案，包括子任务、摘要和重试。", style = MaterialTheme.typography.bodyMedium)
        }
        Button(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            enabled = enabled && consent && model?.profileId == account.id, onClick = {
                try { save(plans.provider(requireNotNull(model))) }
                catch (_: Exception) { error = "无法保存 ChatGPT 连接，请重新选择账户和模型" }
            }) { Text(if (submitAfterSettings) "使用 ChatGPT 方案并发送" else "使用 ChatGPT 方案") }
    }
    if (welcome) {
        fun accept() {
            try { plans.acknowledgeWelcome() }
            catch (_: Exception) { error = "无法保存首次使用提示" }
            welcome = false
        }
        AlertDialog(onDismissRequest = ::accept, title = { Text("已获准使用 ChatGPT 方案") },
            text = { Text("选择模型并启用后，符合条件的请求将使用你的 ChatGPT 方案。可在 ChatGPT 设置中查看和管理用量。") },
            confirmButton = { TextButton(onClick = ::accept) { Text("知道了") } })
    }
    revoke?.let { profile ->
        AlertDialog(onDismissRequest = { revoke = null }, title = { Text("退出 ${profile.label}？") },
            text = { Text("将尝试撤销授权并清除本机凭据，不会自动切换到其他账户或 API Key。") },
            confirmButton = { TextButton(onClick = {
                revoke = null
                runOperation {
                    model = null
                    models = emptyList()
                    val confirmed = withContext(Dispatchers.IO) { plans.signOut(profile.id) }
                    message = if (confirmed) "已退出此账户" else "已在本机退出，远端撤销未确认，请在 ChatGPT 设置中断开连接。"
                }
            }, enabled = enabled) { Text("退出") } },
            dismissButton = { TextButton(onClick = { revoke = null }) { Text("取消") } })
    }
}
