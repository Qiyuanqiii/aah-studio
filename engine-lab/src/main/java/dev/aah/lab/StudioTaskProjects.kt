package dev.aah.lab

import java.security.MessageDigest
import java.util.Collections
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal const val MAX_SECONDARY_PROJECTS = 4
private const val MAX_PROJECT_GROUPS = 12
private val projectRootId = Regex("p_[0-9a-f]{24}")

internal fun String?.studioWorkProjectCode() = this?.takeIf(projectRootId::matches)?.takeLast(8)

internal fun studioTaskProjectLabel(name: String, id: String?): String =
    if (id.isNullOrBlank()) name else "$name · ${id.takeLast(8)}"

internal fun StudioProjectRoot.studioTaskLabel() = studioTaskProjectLabel(name, id)

/** Host-only authorization record. Model-visible project listings use only id/name. */
internal data class StudioProjectRoot(val id: String, val name: String, val uri: String, val grantGeneration: String) {
    fun sameGrant(other: StudioProjectRoot) =
        id == other.id && uri == other.uri && grantGeneration == other.grantGeneration

    fun matchesPersistedTime(persistedTime: Long) =
        grantGeneration.substringAfterLast('@').toLongOrNull() == persistedTime

    fun toJson(): JsonObject = buildJsonObject {
        put("id", id)
        put("name", name)
        put("uri", uri)
        put("grantGeneration", grantGeneration)
    }

    companion object {
        fun newGrant(projectKey: String, name: String, uri: String, persistedTime: Long) = StudioProjectRoot(
            studioProjectId(projectKey), name.take(100).dropLastWhile(Char::isHighSurrogate)
                .filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }.trim()
                .ifBlank { "所选工程" },
            uri.also { require(studioRootUri(it)) { "目录授权路径过长，请选择更短的目录路径" } },
            UUID.randomUUID().toString() + "@" + persistedTime.also { require(it >= 0) },
        )

        fun fromJson(value: JsonObject): StudioProjectRoot? {
            val id = value.string("id")?.takeIf(projectRootId::matches) ?: return null
            val name = value.string("name")?.takeIf { it.isNotBlank() && it.length <= 100 &&
                it.none(Char::isISOControl) } ?: return null
            val uri = value.string("uri")?.takeIf(::studioRootUri) ?: return null
            val generation = value.string("grantGeneration") ?: return null
            if (generation.length !in 38..56 || generation.indexOf('@') != 36 ||
                generation.substringAfter('@').toLongOrNull()?.let { it >= 0 } != true) return null
            val epoch = generation.substringBefore('@')
            if (runCatching { UUID.fromString(epoch).toString() }.getOrNull() != epoch) return null
            return StudioProjectRoot(id, name, uri, generation)
        }
    }
}

internal fun studioProjectId(projectKey: String): String =
    "p_" + MessageDigest.getInstance("SHA-256").digest(projectKey.toByteArray(Charsets.UTF_8)).toHexString().take(24)

internal data class StudioTaskProjects(val primary: StudioProjectRoot, val secondary: List<StudioProjectRoot>) {
    fun lookup(id: String): StudioProjectRoot? = if (primary.id == id) primary else secondary.singleOrNull { it.id == id }

    fun toJson(): JsonObject = buildJsonObject {
        put("primary", primary.toJson())
        put("secondary", JsonArray(secondary.map(StudioProjectRoot::toJson)))
    }

    companion object {
        fun fromJson(value: JsonObject, allowEmpty: Boolean = false): StudioTaskProjects? {
            val primary = (value["primary"] as? JsonObject)?.let(StudioProjectRoot::fromJson) ?: return null
            val entries = (value["secondary"] as? JsonArray)?.takeIf {
                it.size <= MAX_SECONDARY_PROJECTS && (allowEmpty || it.isNotEmpty())
            } ?: return null
            val secondary = entries.map { (it as? JsonObject)?.let(StudioProjectRoot::fromJson) ?: return null }
            val roots = listOf(primary) + secondary
            if (roots.map(StudioProjectRoot::id).distinct().size != roots.size ||
                roots.map(StudioProjectRoot::uri).distinct().size != roots.size) return null
            return StudioTaskProjects(primary, Collections.unmodifiableList(secondary))
        }
    }
}

/** Only the removed links are listed for confirmation. Other roots keep their original epochs. */
internal data class StudioProjectUnlink(
    val remaining: StudioProjectRegistry,
    val affected: List<StudioTaskProjects>,
)

/** Local registration, independent of the active screen or any frozen task. */
internal data class StudioProjectRegistry(
    val groups: List<StudioTaskProjects> = emptyList(),
    /** Only permission bits persistently acquired by this feature. */
    val ownedPermissions: Map<String, Int> = emptyMap(),
) {
    fun group(primaryUri: String?): StudioTaskProjects? = groups.singleOrNull { it.primary.uri == primaryUri }

    fun withoutProject(id: String) = withoutRoots { it.id == id }

    fun withoutWorkspace(grant: String, grantOf: (String) -> String?) = withoutRoots { grantOf(it.uri) == grant }

    fun withoutSecondary(primaryUri: String, id: String): StudioProjectRegistry {
        val group = group(primaryUri) ?: return this
        val kept = group.secondary.filterNot { it.id == id }
        if (kept.size == group.secondary.size) return this
        return updated(group.copy(secondary = Collections.unmodifiableList(kept)))
    }

    private fun withoutRoots(remove: (StudioProjectRoot) -> Boolean): StudioProjectUnlink {
        val affected = mutableListOf<StudioTaskProjects>()
        val remaining = groups.mapNotNull { group ->
            if (remove(group.primary)) {
                affected += group
                return@mapNotNull null
            }
            val (removed, retained) = group.secondary.partition(remove)
            if (removed.isEmpty()) return@mapNotNull group
            affected += group.copy(secondary = removed)
            group.copy(secondary = Collections.unmodifiableList(retained))
        }
        return StudioProjectUnlink(copy(groups = remaining), affected)
    }

    fun updated(group: StudioTaskProjects, acquiredUri: String = "", acquired: Int = 0): StudioProjectRegistry {
        val rest = groups.filterNot { it.primary.uri == group.primary.uri }
        val retained = if (rest.size >= MAX_PROJECT_GROUPS) {
            // Empty groups keep a primary epoch for existing tasks until capacity is needed.
            val old = rest.indexOfLast { it.secondary.isEmpty() }
            if (old < 0) throw ProjectAccessException("已达跨工程授权上限，请先移除不用的副工程")
            rest.filterIndexed { index, _ -> index != old }
        } else rest
        val owned = if (acquired == 0) ownedPermissions else ownedPermissions +
            (acquiredUri to ((ownedPermissions[acquiredUri] ?: 0) or acquired))
        return StudioProjectRegistry(listOf(group) + retained, owned)
    }

    fun expected(snapshot: StudioTaskProjects, projectId: String): StudioProjectRoot {
        val frozen = snapshot.lookup(projectId) ?: throw ProjectAccessException("此工程未加入当前任务")
        val current = group(snapshot.primary.uri)
        if (current == null || !current.primary.sameGrant(snapshot.primary) ||
            current.lookup(frozen.id)?.sameGrant(frozen) != true) {
            throw ProjectAccessException("此任务的工程授权已变更，请重新发起任务")
        }
        return frozen
    }

    fun toJson(): String = buildJsonObject {
        put("groups", JsonArray(groups.map(StudioTaskProjects::toJson)))
        put("owned", buildJsonObject { ownedPermissions.forEach { (uri, flags) -> put(uri, flags) } })
    }.toString()

    companion object {
        fun fromJson(raw: String?): StudioProjectRegistry {
            if (raw == null || raw.length > 256 * 1024) return StudioProjectRegistry()
            val json = try { Json.parseToJsonElement(raw) as? JsonObject }
                catch (_: IllegalArgumentException) { null } ?: return StudioProjectRegistry()
            val saved = (json["groups"] as? JsonArray)?.takeIf { it.size <= MAX_PROJECT_GROUPS }
                ?: return StudioProjectRegistry()
            val groups = saved.map { item ->
                (item as? JsonObject)?.let { StudioTaskProjects.fromJson(it, allowEmpty = true) } ?: return StudioProjectRegistry()
            }
            if (groups.map { it.primary.uri }.distinct().size != groups.size) return StudioProjectRegistry()
            val held = json["owned"] as? JsonObject ?: return StudioProjectRegistry()
            if (held.size > MAX_PROJECT_GROUPS * (MAX_SECONDARY_PROJECTS + 1)) return StudioProjectRegistry()
            val owned = mutableMapOf<String, Int>()
            for ((uri, value) in held) {
                val modes = (value as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
                if (!studioRootUri(uri) || modes == null || modes !in 1..3) return StudioProjectRegistry()
                owned[uri] = modes
            }
            return StudioProjectRegistry(groups, owned)
        }
    }
}

private fun studioRootUri(value: String) =
    value.length in 1..2048 && value.startsWith("content://") && value.none(Char::isISOControl)

private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

/** A lack of canonical provider evidence must not be mistaken for independent roots. */
internal fun <T> studioProjectRootsOverlap(first: T, second: T, contains: (T, T) -> Boolean): Boolean {
    if (!contains(first, first) || !contains(second, second)) {
        throw ProjectAccessException("系统无法确认两个工程目录是否独立")
    }
    return contains(first, second) || contains(second, first)
}

internal fun validStudioPersistedAccess(read: Boolean, write: Boolean, active: Boolean, persistedTime: Long): Boolean =
    read && write && active && persistedTime >= 0L
