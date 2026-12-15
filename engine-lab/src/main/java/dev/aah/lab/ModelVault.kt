package dev.aah.lab

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.IOException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.json.JSONObject

private const val MODEL_PREFERENCES = "encrypted_model_settings"
private const val EXPLICIT_API_KEY = "explicit_api_key_selection"

class ModelVault(context: Context) {
    private val storage = EncryptedStudioSettings(context, MODEL_PREFERENCES, "dev.aah.model_settings.v1")
    private val selection = context.applicationContext.getSharedPreferences(MODEL_PREFERENCES, Context.MODE_PRIVATE)

    internal val plans = ChatGptAccounts(object : PlanStore {
        private val encrypted = EncryptedStudioSettings(context, "encrypted_chatgpt_accounts", "dev.aah.chatgpt.v1")
        override fun read(): JsonObject? = encrypted.load()?.let { Json.parseToJsonElement(it.toString()).jsonObject }
        override fun write(state: JsonObject) = encrypted.save(JSONObject(state.toString()))

        override val apiKeySelected get() = selection.getBoolean(EXPLICIT_API_KEY, false)

        override fun selectApiKey(settings: ProviderSettings) {
            storage.save(JSONObject().apply {
                put("base", settings.base)
                put("model", settings.model)
                put("key", settings.key)
                put("reasoningEffort", settings.reasoningEffort.name)
                put("maxOutputTokens", settings.maxOutputTokens ?: JSONObject.NULL)
            }) { putBoolean(EXPLICIT_API_KEY, true) }
        }

        override fun clearApiKeySelection() {
            check(selection.edit().remove(EXPLICIT_API_KEY).commit())
        }
    })

    fun load(): ProviderSettings? = try {
        plans.load(BuildConfig.LOCAL_CHATGPT, ::loadApiKey)
    } catch (_: Exception) {
        throw IOException("无法读取加密连接配置，请重新保存设置")
    }

    internal fun loadApiKey(): ProviderSettings? = try {
        storage.load()?.let { json ->
            val base = json.getString("base")
            val model = json.getString("model")
            val key = json.getString("key")
            val effort = ModelReasoningEffort.entries.firstOrNull { it.name == json.optString("reasoningEffort") }
                ?: ModelReasoningEffort.DEFAULT
            // Older versions omitted an unset budget. An explicit null now preserves a cleared field.
            if (effort == ModelReasoningEffort.DEFAULT && !json.has("maxOutputTokens")) {
                ProviderSettings(base, model, key)
            } else {
                ProviderSettings(base, model, key, effort,
                    if (json.isNull("maxOutputTokens")) null else json.getInt("maxOutputTokens"))
            }
        }
    } catch (_: Exception) {
        throw IOException("无法读取加密模型配置，请重新保存设置")
    }

    fun save(settings: ProviderSettings) {
        try {
            settings.chatGpt?.let {
                check(BuildConfig.LOCAL_CHATGPT)
                plans.select(it)
                return
            }
            plans.useApiKey(settings)
        } catch (_: Exception) {
            throw IOException("无法保存加密模型配置")
        }
    }
}

internal class EncryptedStudioSettings(context: Context, preferences: String, private val alias: String) {
    private val storage = context.applicationContext.getSharedPreferences(preferences, Context.MODE_PRIVATE)

    fun load(): JSONObject? = synchronized(lock) {
        val value = storage.getString(entry, null) ?: return@synchronized null
        val bytes = Base64.decode(value, Base64.NO_WRAP)
        require(bytes.size > ivSize + tagBits / 8)
        val key = checkNotNull(readKey())
        val cipher = Cipher.getInstance(transformation).apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(tagBits, bytes, 0, ivSize))
        }
        val data = cipher.doFinal(bytes, ivSize, bytes.size - ivSize)
        try {
            JSONObject(data.toString(Charsets.UTF_8))
        } finally {
            data.fill(0)
        }
    }

    fun save(settings: JSONObject) = save(settings) {}

    fun save(settings: JSONObject, extra: SharedPreferences.Editor.() -> Unit) = synchronized(lock) {
        val key = readKey() ?: generateKey()
        val cipher = Cipher.getInstance(transformation).apply { init(Cipher.ENCRYPT_MODE, key) }
        val data = settings.toString().toByteArray(Charsets.UTF_8)
        val encrypted = try {
            cipher.doFinal(data)
        } finally {
            data.fill(0)
        }
        check(cipher.iv.size == ivSize)
        val value = Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)
        check(storage.edit().putString(entry, value).apply(extra).commit())
    }

    private fun readKey(): SecretKey? = KeyStore.getInstance(provider).run {
        load(null)
        getKey(alias, null) as SecretKey?
    }

    private fun generateKey(): SecretKey = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, provider).run {
        init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build())
        generateKey()
    }

    private companion object {
        val lock = Any()
        const val provider = "AndroidKeyStore"
        const val entry = "settings_v1"
        const val transformation = "AES/GCM/NoPadding"
        const val ivSize = 12
        const val tagBits = 128
    }
}
