package dev.aah.lab

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Main-thread state. A URI string alone can't distinguish A → B → A or a late provider reply. */
internal class StudioSafDraft<T : Any>(
    restored: Boolean = false,
    private val discard: (T) -> Unit = {},
    private val savePresence: (Boolean) -> Unit = {},
) {
    class Request(val target: String)
    private data class Undo<T>(val ticket: Any, val file: T?, val missing: Boolean)

    private var owner: String? = null
    private var undo: Undo<T>? = null
    var selected by mutableStateOf<T?>(null)
        private set
    var missing by mutableStateOf(restored)
        private set
    val visible get() = selected != null || missing
    var pending by mutableStateOf<Request?>(null)
        private set
    var preview by mutableStateOf<T?>(null)
        private set

    fun bind(target: String?): Boolean {
        if (target == owner && (owner != null || !visible)) return false
        // A restored marker is not a file. Make the user reselect or explicitly remove it.
        val dropped = visible && (owner != null || target == null)
        if (owner != null || target == null) clear()
        owner = target
        return dropped
    }

    fun begin(target: String): Request? {
        if (owner != target || pending != null) return null
        return Request(target).also { pending = it }
    }

    fun stage(request: Request, file: T) {
        if (pending === request && preview == null) preview = file
        else if (file !== selected && file !== preview && file !== undo?.file) discard(file)
    }

    fun accept(request: Request, target: String?): Boolean {
        if (pending !== request || owner != target) return false
        val file = preview ?: return false
        replace(file, false)
        return true
    }

    fun cancel(request: Request) {
        if (pending === request) {
            pending = null
            preview?.let(discard)
            preview = null
        }
    }

    fun submissionIssue(target: String?, composed: T?): String? = when {
        missing -> "本次附件已失效，请重新选择或移除后再发送"
        pending != null -> "请先确认或取消附件"
        selected !== composed || (selected != null && owner != target) -> "附件或工程已更改，请检查后再发送"
        else -> null
    }

    fun clear() = replace(null, false)

    /** Clear the UI's ownership, leaving the selected copy alive for the queue or undo. */
    fun handOff() = replace(null, false, retain = selected)

    private fun replace(file: T?, lost: Boolean, retain: T? = file) {
        // A stale UI closure may still hold the wrapper; discard its bytes deterministically.
        selected?.takeUnless { it === retain }?.let(discard)
        preview?.takeUnless { it === retain }?.let(discard)
        undo?.file?.takeUnless { it === retain }?.let(discard)
        pending = null
        preview = null
        undo = null
        selected = file
        missing = lost
        savePresence(visible)
    }

    /** The snackbar keeps only a ticket, not the old snapshot. A target change revokes it. */
    fun holdForUndo(): Any? {
        val ticket = if (visible) Undo(Any(), selected, missing) else null
        handOff()
        undo = ticket
        return ticket?.ticket
    }

    fun restore(ticket: Any, target: String?): Boolean {
        val saved = undo ?: return false
        if (saved.ticket !== ticket || owner != target || pending != null || visible) return false
        replace(saved.file, saved.missing)
        return true
    }

    fun forget(ticket: Any?) {
        if (undo?.ticket === ticket) {
            undo?.file?.let(discard)
            undo = null
        }
    }
}

internal fun safSelectionFailure(error: Exception): String = when (error) {
    is StudioAttachmentException -> error.message ?: "请重新选择附件"
    is SecurityException -> "读取授权已失效，请重新选择文件或重新打开工程"
    is java.io.FileNotFoundException -> "找不到所选文件，请重新选择"
    else -> "无法读取附件，请重新选择本地 UTF-8 文本或 ZIP"
}
