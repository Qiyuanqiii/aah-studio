package dev.aah.lab

import java.text.Normalizer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

enum class ApprovalMode { REQUEST, AUTO, FULL }

enum class ApprovalDecision { ALLOW, ASK, DENY }

class ToolApprovalDenied(message: String) : Exception(message)

internal fun checkFileClearing(path: String, before: String?, after: String) {
    if (!before.isNullOrBlank() && after.isBlank()) {
        throw ToolApprovalDenied("当前权限不允许清空已有文件：$path")
    }
}

internal object ToolApprovalPolicy {
    private enum class Review { None, RequestMode, Always }

    fun evaluate(mode: ApprovalMode, name: String, args: JsonObject): ApprovalDecision {
        // A remote tool can change independently of its preview. Its annotations don't grant permission.
        if (name == "mcp_call_tool" || name == "install_project_apk" || name == "git_push" || name == "git_commit" || name == CREATE_CALENDAR)
            return ApprovalDecision.ASK
        if (name == "run_project_script") {
            return if (mode == ApprovalMode.FULL) ApprovalDecision.ALLOW else ApprovalDecision.DENY
        }
        val review = when (name) {
            "read_source", "device_status", "plan_development", "ask_user_question", "read_task_progress", "update_task_progress", "request_plan_review" -> Review.None

            // The same read_file/list_files names are used by both private and granted projects.
            "read_file", "list_files", "list_project_files", "search_project", "read_project_lines",
            "git_status", "git_diff", "git_log", "gradle_list_jobs", "gradle_job_status", "gradle_job_log",
            "read_document", "find_document_text", "observe_ui", "wait_ui_text",
            "list_skills", "read_skill", "project_workflow", "present",
            "list_database_tables", "count_database_rows", "read_database_rows",
            "create_directory", "create_project", "initialize_project" -> Review.RequestMode

            "patch_source", "write_file", "replace_in_file", "apply_project_patch", "compile_test", "build_apk", "test_project",
            "gradle_start_job", "gradle_cancel_job",
            "verify_project_ui", "project_parallel_research",
            "web_search", "web_fetch", "mcp_list_tools",
            LIST_ATTACHMENT_ENTRIES, READ_ATTACHMENT_TEXT,
            "set_alarm", "cancel_alarm", "list_alarms", "cancel_calendar_event", "list_calendar_events",
            "search_browser", "launch_app", "read_current_screen", "click_screen",
            "open_display_settings", "launch_target", "click_ui" -> Review.Always

            else -> return ApprovalDecision.DENY
        }
        if (mode == ApprovalMode.FULL) return ApprovalDecision.ALLOW
        if (name == "click_ui") {
            val label = (args["label"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (label.isNullOrBlank() || label.length > 160 || '\u0000' in label || isDangerousUiLabel(label)) {
                return ApprovalDecision.DENY
            }
        }
        return if (review == Review.Always || review == Review.RequestMode && mode == ApprovalMode.REQUEST) {
            ApprovalDecision.ASK
        } else {
            ApprovalDecision.ALLOW
        }
    }

    fun isDangerousUiLabel(label: String): Boolean {
        val value = Normalizer.normalize(label, Normalizer.Form.NFKC)
            .replace(formatCharacters, "")
            .replaceFirst(androidIdPrefix, "")
            .replace(camelCaseBoundary, " ")
            .lowercase()
            .replace(nonWords, " ")
            .trim()
        if (value in genericConfirmations) return true
        val english = value.replaceFirst(englishActionPrefix, "")
        if (!englishSafeAction.matches(english) && englishDangerousAction.containsMatchIn(english)) {
            return true
        }
        val chinese = value.replace(" ", "").replaceFirst(chineseActionPrefix, "")
        return !chineseSafeAction.matches(chinese) && chineseDangerousAction.containsMatchIn(chinese)
    }

    private val formatCharacters = Regex("\\p{Cf}")
    private val androidIdPrefix = Regex("^[A-Za-z0-9_.]+:id/")
    // A generic confirmation does not identify which action the target app is about to perform.
    private val genericConfirmations = setOf("ok", "yes", "confirm", "proceed", "continue", "确定", "確認", "确认",
        "確定", "是", "同意", "继续", "繼續")
    private val camelCaseBoundary = Regex("(?<=[\\p{Ll}\\p{N}])(?=\\p{Lu})")
    private val nonWords = Regex("[^\\p{L}\\p{N}]+")

    private val englishActionPrefix = Regex(
        "^(?:(?:action|and|btn|button|confirm|continue|icon|item|menu|ok|please|yes|permanently|irreversibly) )++",
    )
    private val englishSafeAction = Regex(
        "(?:clear|remove|reset) (?:the )?(?:search(?: field| query| text)?|filters?|selection|input|zoom)(?: button| icon)?" +
            "|(?:payment|purchase|transfer|delete|reset|checkout) (?:settings|history|help|guide|policy|status|options)",
    )
    private val englishDangerousAction = Regex(
        "^(?:delete|erase|wipe|purge|destroy|uninstall|deactivate|reset|empty|remove|clear|pay|purchase|buy|checkout|refund|transfer" +
            "|factory (?:data )?reset|format (?:storage|(?:hard )?drive|disk|device|partition)" +
            "|(?:place|submit|complete) (?:the )?order|(?:send|make|submit|complete) (?:a )?(?:payment|purchase)" +
            "|(?:send|remit) (?:money|funds)|proceed to checkout)\\b",
    )
    private val chineseActionPrefix = Regex(
        "^(?:(?:确认|確認|确定|確定)(?![订訂][单單])|继续|繼續|立即|永久性?|强制|強制|我要|同意|执行|執行|现在|現在|一键|一鍵|全部|所有|是|要)++",
    )
    private val chineseSafeAction = Regex(
        "(?:清空|清除|重置|重設|移除)(?:搜索框|搜尋框|搜索词|搜尋詞|搜索|搜尋|筛选|篩選|选择|選擇|输入|輸入|缩放|縮放)" +
            "|(?:支付|付款|购买|購買|删除|刪除|重置)(?:设置|設定|方式|历史|歷史|说明|說明|帮助|幫助|须知|須知)",
    )
    private val chineseDangerousAction = Regex(
        "^(?:删除|刪除|删掉|刪掉|清空|清除|擦除|抹除|重置|重設|复位|復位|格式化" +
            "|恢复出厂|恢復出廠|恢復原廠|还原出厂|還原原廠|还原默认|還原預設|清理(?:全部|所有|数据|資料)" +
            "|注销|註銷|移除|卸载|卸載|付款|支付|购买|購買|转账|轉帳|汇款|匯款|退款" +
            "|下单|下單|提交订单|提交訂單|确认订单|確認訂單|确定订单|確定訂單)",
    )
}
