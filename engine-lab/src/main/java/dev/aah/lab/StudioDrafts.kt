package dev.aah.lab

import android.content.SharedPreferences
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import java.security.MessageDigest
import kotlinx.serialization.json.*

// Keep provider URLs and project URIs out of preference keys. A new conversation has
// its own slot until it receives a session id. Renames and later turns keep that id.
internal fun StudioTaskScope.draftNamespace(): String {
    val scope = buildJsonArray {
        add(mode.name)
        add(JsonPrimitive(target))
        add(endpoint)
        add(model)
        add(JsonPrimitive(planProfile))
    }
    return MessageDigest.getInstance("SHA-256").digest(scope.toString().toByteArray()).toHexString()
}

internal fun draftKey(namespace: String, sessionId: String?) =
    namespace + if (sessionId == null) ":new" else ":session:$sessionId"

internal data class StudioDraft(val text: String = "", val quote: StudioMessage? = null) {
    val empty get() = text.isEmpty() && quote == null

    fun encode() = buildJsonObject {
        put("text", text)
        quote?.let {
            put("quote", it.text)
            put("fromUser", it.fromUser)
            it.sourceTurn?.let { id -> put("quoteTurn", id) }
            if (it.isSelection) put("quoteSelection", true)
        }
    }.toString()

    companion object {
        // JsonPrimitive.content also renders numbers, booleans and JSON null as text.
        private fun JsonElement.storedString() = jsonPrimitive.let { require(it.isString); it.content }

        fun decode(raw: String): StudioDraft? = try {
            val json = Json.parseToJsonElement(raw).jsonObject
            StudioDraft(json.getValue("text").storedString(), json["quote"]?.let {
                val fromUser = requireNotNull(json.getValue("fromUser").jsonPrimitive.booleanOrNull)
                StudioMessage(it.storedString(), fromUser,
                    json["quoteTurn"]?.takeUnless { turn -> turn == JsonNull }?.storedString(), json["quoteSelection"]?.jsonPrimitive?.booleanOrNull == true)
            })
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: NoSuchElementException) {
            null
        }
    }
}

// Main-thread edits are immediately visible to both history views. Only touched
// entries are written, and SharedPreferences.apply queues disk I/O off the UI thread.
internal class StudioDrafts(
    private val read: (String) -> String?,
    private val exists: (String) -> Boolean,
    private val write: (String, String?) -> Unit,
) {
    constructor(prefs: SharedPreferences) : this({ prefs.getString(it, null) }, prefs::contains, { key, value ->
        prefs.edit().putString(key, value).apply()
    })

    private val pending = mutableStateMapOf<String, StudioDraft>()
    private val edits = mutableIntStateOf(0)
    val revision get() = edits.intValue

    operator fun get(key: String) = pending[key] ?: read(key)?.let(StudioDraft::decode) ?: StudioDraft()

    fun has(key: String) = pending[key]?.let { !it.empty } ?: exists(key)

    operator fun set(key: String, draft: StudioDraft) {
        pending[key] = draft
        if (draft.empty) flush()
        edits.intValue++
    }

    fun flush() {
        pending.forEach { (key, draft) -> write(key, if (draft.empty) null else draft.encode()) }
        pending.clear()
    }
}
