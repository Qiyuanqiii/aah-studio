package dev.aah.lab

import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.HttpUrl

internal interface PlanStore {
    fun read(): JsonObject?
    fun write(state: JsonObject)
}

internal data class PlanAccount(
    val id: String,
    val label: String,
    val active: Boolean,
    val signedIn: Boolean,
    val authorized: Boolean,
    val model: String?,
)

/** The only plan information that may travel with a task is a random, local profile reference. */
internal class ChatGptConnection(
    val profileId: String,
    val model: String,
    private val bearer: () -> String,
) {
    // A runner shares this connection with its summaries, sub-tasks and retries.
    @Volatile private var stopped: String? = null
    fun stop(message: String) { stopped = message }

    fun authorization(url: HttpUrl): String {
        require(url.toString() == "$PLAN_RESOURCE/responses")
        stopped?.let { throw PlanFailure(it) }
        val credential = bearer()
        stopped?.let { throw PlanFailure(it) }
        return credential
    }
}

private const val API_KEY = "api-key"
private const val DISCONNECTED = "disconnected"

private class Registration(
    val id: String, val client: String, val subject: String, val email: String?,
    val tokens: PlanTokens?, val model: String?,
) {
    fun update(tokens: PlanTokens? = this.tokens, model: String? = this.model) =
        Registration(id, client, subject, email, tokens, model)

    fun persist() = buildJsonObject {
        put("id", id)
        put("client", client)
        put("subject", subject)
        email?.let { put("email", it) }
        model?.let { put("model", it) }
        tokens?.let {
            put("access", it.access)
            put("refresh", it.refresh)
            put("expires", it.expires)
            put("scope", it.scopes.joinToString(" "))
        }
    }

    companion object {
        fun read(json: JsonObject) = with(json) {
            val tokens = if ("access" in this) PlanTokens(getValue("access").jsonPrimitive.content,
                getValue("refresh").jsonPrimitive.content, getValue("expires").jsonPrimitive.long,
                getValue("scope").jsonPrimitive.content.split(' ').toSet()) else null
            Registration(requireNotNull(planText("id")), requireNotNull(planText("client")),
                requireNotNull(planText("subject")), planText("email"), tokens, planText("model"))
        }
    }
}

private data class PlanState(
    val host: String, val source: String, val profiles: List<Registration>, val welcomed: Boolean,
) {
    fun profile(id: String) = profiles.singleOrNull { it.id == id } ?: throw PlanFailure("请选择已保存的 ChatGPT 账户")

    fun withProfile(profile: Registration): PlanState = copy(profiles = if (profiles.none { it.id == profile.id })
        profiles + profile else profiles.map { if (it.id == profile.id) profile else it })

    fun persist() = buildJsonObject {
        put("host", host)
        put("source", source)
        put("profiles", JsonArray(profiles.map { it.persist() }))
        put("welcomed", welcomed)
    }

    companion object {
        fun read(json: JsonObject) = with(json) {
            PlanState(requireNotNull(planText("host")), requireNotNull(planText("source")),
                getValue("profiles").jsonArray.map { Registration.read(it.jsonObject) },
                getValue("welcomed").jsonPrimitive.boolean)
        }
    }
}

/**
 * Encrypted state is separate from BYOK. A disconnected or expired plan never means "use my key".
 * The app runs its queue and settings in one process. The shared locks cover all ModelVault instances;
 * a slow refresh/revocation never holds the disk lock while it waits for the network.
 */
internal class ChatGptAccounts(
    private val store: PlanStore,
    private val now: () -> Long = { System.currentTimeMillis() / 1000 },
    oauth: ChatGptOAuth? = null,
) {
    private val oauth by lazy { oauth ?: ChatGptOAuth(now = now) }
    private fun state(): PlanState? = store.read()?.let(PlanState::read)
    private fun save(state: PlanState) = store.write(state.persist())
    private fun existing() = state() ?: throw PlanFailure("请先登录 ChatGPT")

    fun accounts(): List<PlanAccount> = synchronized(lock) {
        val current = state() ?: return@synchronized emptyList()
        current.profiles.mapIndexed { index, profile ->
            val label = "账户 ${index + 1}" + (profile.email?.let { " · $it" } ?: "")
            PlanAccount(profile.id, label, current.source == profile.id, profile.tokens != null,
                profile.tokens?.authorized == true, profile.model)
        }
    }

    fun welcomeNeeded() = synchronized(lock) {
        state()?.let { s -> !s.welcomed && s.profiles.any { it.tokens?.authorized == true } } == true
    }

    fun acknowledgeWelcome() = synchronized(lock) { save(existing().copy(welcomed = true)) }

    fun load(enabled: Boolean, apiKey: () -> ProviderSettings?): ProviderSettings? = synchronized(lock) {
        val current = state()
        if (current == null || current.source == API_KEY) return@synchronized apiKey()
        if (!enabled || current.source == DISCONNECTED) return@synchronized null
        val profile = current.profile(current.source)
        if (profile.tokens?.authorized != true || profile.model == null) return@synchronized null
        connection(profile.id, profile.model)
    }

    fun useApiKey() = synchronized(lock) {
        state()?.takeIf { it.source != API_KEY }?.let { save(it.copy(source = API_KEY)) }
    }

    fun select(connection: ChatGptConnection) = synchronized(lock) {
        val current = existing()
        val profile = current.profile(connection.profileId)
        if (profile.tokens?.authorized != true) throw PlanFailure("此账户尚未授权使用 ChatGPT 方案")
        save(current.withProfile(profile.update(model = connection.model)).copy(source = profile.id))
    }

    fun provider(choice: PlanModel) = connection(choice.profileId, choice.slug)

    private fun connection(id: String, model: String) = ProviderSettings(ChatGptConnection(id, model) {
        guarded { access(id, model) }
    })

    suspend fun signIn(id: String?, openBrowser: suspend (HttpUrl) -> Unit): String = withContext(Dispatchers.IO) {
        guarded {
            val start = synchronized(lock) {
                state() ?: PlanState("urn:uuid:${UUID.randomUUID()}", API_KEY, emptyList(), false).also(::save)
            }
            val prior = id?.let(start::profile)
            val (code, identity) = authorize(start.host, prior, openBrowser)
            currentCoroutineContext().ensureActive()
            synchronized(lock) {
                val current = existing()
                val existing = current.profiles.singleOrNull { it.client == code.clientId }
                if (current.host != start.host || prior?.id != existing?.id ||
                    existing?.tokens?.access != prior?.tokens?.access ||
                    existing != null && existing.subject != identity.subject) {
                    throw PlanFailure("ChatGPT 账户或工作区不匹配，原连接保持不变")
                }
                val replacement = Registration(prior?.id ?: UUID.randomUUID().toString(), code.clientId,
                    identity.subject, identity.email, identity.tokens, prior?.model)
                val source = if (!identity.tokens.authorized && current.source == replacement.id)
                    DISCONNECTED else current.source
                save(current.withProfile(replacement).copy(source = source))
                replacement.id
            }
        }
    }

    private suspend fun authorize(
        host: String, prior: Registration?, openBrowser: suspend (HttpUrl) -> Unit,
    ): Pair<PlanCode, PlanIdentity> {
        var client = prior?.client
        repeat(2) {
            currentCoroutineContext().ensureActive()
            val code = ChatGptSignIn(host, client, prior?.tokens?.authorized == false).use { pending ->
                openBrowser(pending.url)
                pending.awaitCode()
            }
            currentCoroutineContext().ensureActive()
            try {
                return code to oauth.exchange(code)
            } catch (failure: PlanExpired) {
                if (!failure.invalidGrant) throw PlanFailure("ChatGPT 授权失败，请重新登录")
                // Never replay a consumed code or start a second dynamic registration.
                client = code.clientId
            }
        }
        throw PlanFailure("ChatGPT 授权码已失效，请重新登录")
    }

    fun models(id: String): List<PlanModel> = guarded { oauth.models(id, access(id, null)) }

    // Model discovery is explicit and may inspect an inactive account; inference must match the active one.
    private fun access(id: String, model: String?): String = withRenewal(id) {
        val profile = synchronized(lock) {
            val current = existing()
            val profile = current.profile(id)
            if (model != null && (current.source != id || model != profile.model))
                throw PlanFailure("ChatGPT 账户或模型已切换，请恢复原连接")
            profile
        }
        val tokens = profile.tokens?.takeIf { it.authorized } ?: throw PlanFailure("请重新授权使用 ChatGPT 方案")
        if (tokens.expires > now() + 60) return@withRenewal tokens.access
        val replacement = try {
            if (tokens.refresh.isEmpty()) throw PlanExpired()
            oauth.refresh(profile.client, tokens)
        } catch (_: PlanExpired) {
            null
        }
        synchronized(lock) {
            val current = existing()
            val latest = current.profile(id)
            if (latest.tokens?.refresh != tokens.refresh || latest.tokens.access != tokens.access)
                throw PlanFailure("授权信息已变更，请重新选择账户")
            val source = if (replacement?.authorized != true && current.source == id) DISCONNECTED else current.source
            save(current.withProfile(latest.update(tokens = replacement)).copy(source = source))
            if (model != null && (current.source != id || latest.model != model))
                throw PlanFailure("ChatGPT 账户或模型已切换，请恢复原连接")
        }
        replacement?.takeIf { it.authorized }?.access ?: throw PlanFailure("ChatGPT 授权已失效，请重新登录")
    }

    /** Stop new requests, attempt revocation, then clear credentials even if the server is offline. */
    fun signOut(id: String): Boolean = guarded {
        withRenewal(id) {
            val profile = synchronized(lock) {
                val current = existing()
                val profile = current.profile(id)
                if (current.source == id) save(current.copy(source = DISCONNECTED))
                profile
            }
            try {
                oauth.revoke(profile.client, profile.tokens?.refresh.orEmpty())
            } finally {
                synchronized(lock) {
                    val current = existing()
                    val latest = current.profile(id)
                    // A newly completed, explicit sign-in supersedes this request.
                    if (latest.tokens?.refresh == profile.tokens?.refresh && latest.tokens?.access == profile.tokens?.access) {
                        val source = if (current.source == id) DISCONNECTED else current.source
                        save(current.withProfile(latest.update(tokens = null)).copy(source = source))
                    }
                }
            }
        }
    }

    private inline fun <T> guarded(block: () -> T): T = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: PlanFailure) {
        throw failure
    } catch (_: IOException) {
        throw PlanFailure("ChatGPT 连接失败，请检查网络或重新登录")
    } catch (_: Exception) {
        throw PlanFailure("无法验证或保存 ChatGPT 授权，请重新登录")
    }

    private companion object {
        val lock = Any()
        // Every facade for a saved profile shares its rotation/revocation gate, but a
        // stalled HTTP request for another account must not stall a healthy active run.
        private class Gate(var users: Int = 0)
        private val gates = mutableMapOf<String, Gate>()

        private fun <T> withRenewal(id: String, action: () -> T): T {
            val gate = synchronized(gates) { gates.getOrPut(id, ::Gate).also { it.users++ } }
            try {
                return synchronized(gate) { action() }
            } finally {
                // Include queued callers in users; never replace a gate with waiters.
                synchronized(gates) { if (--gate.users == 0) gates.remove(id) }
            }
        }
    }
}
