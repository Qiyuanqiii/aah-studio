package dev.aah.lab

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel

/** One editor per activity. Source and its conflict-check baseline stay out of saved instance state. */
internal class ProjectEditorDrafts : ViewModel() {
    private var owner: Pair<String, String?>? = null
    private var current: ProjectEditorDraft? = null

    fun bind(projectKey: String, initialPath: String? = null): ProjectEditorDraft {
        val key = projectKey to initialPath
        current?.let {
            if (owner == key) return it
            it.clear()
        }
        owner = key
        return ProjectEditorDraft().also { current = it }
    }

    fun close(draft: ProjectEditorDraft): Boolean {
        if (current !== draft) return false
        draft.clear()
        current = null
        owner = null
        return true
    }

    override fun onCleared() {
        current?.let(::close)
    }
}

internal class ProjectEditorDraft {
    class Save(val path: String, val content: String, val original: String?)

    var path by mutableStateOf("")
    var code by mutableStateOf("")
    var savedCode by mutableStateOf("")
        private set
    private var prefix by mutableStateOf<String?>(null)
    private var pending by mutableStateOf<Save?>(null)
    val creating get() = prefix != null
    val opened get() = creating || path.isNotEmpty()
    val saving get() = pending != null
    val dirty get() = opened && (code != savedCode || creating && path != prefix)

    fun isSelected(file: String) = opened && !creating && path == file

    fun open(path: String, content: String) = replace(path, content, null)
    fun create(prefix: String) = replace(prefix, "", prefix)
    fun clear() = replace("", "", null)

    private fun replace(path: String, content: String, prefix: String?) {
        pending = null
        this.prefix = prefix
        this.path = path
        code = content
        savedCode = content
    }

    fun beginSave(): Save {
        check(opened && !saving)
        return Save(path, code, savedCode.takeUnless { creating }).also { pending = it }
    }

    fun finishSave(save: Save, success: Boolean) {
        if (pending !== save) return
        pending = null
        if (success && path == save.path) {
            savedCode = save.content
            prefix = null
        }
    }
}
