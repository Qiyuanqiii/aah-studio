package dev.aah.maven

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

data class MavenArtifact(val coordinate: String, val jar: File, val compileVisible: Boolean)

/** Resolves fixed release versions of Java JARs published to Maven Central. */
class MavenCentralResolver(private val cacheDirectory: File, repositoryUrl: String? = null) {
    private val repository = when (repositoryUrl) {
        null -> MavenCentralRepository.OFFICIAL
        ALIYUN_CENTRAL -> MavenCentralRepository.ALIYUN
        else -> throw IllegalArgumentException("Maven Central 镜像必须是 $ALIYUN_CENTRAL")
    }

    suspend fun resolve(
        coordinates: List<String>,
        providedVersions: Map<String, String> = emptyMap(),
    ): List<MavenArtifact> = resolveGroups(mapOf("工程" to coordinates), providedVersions).getValue("工程")

    /** Each group keeps its own classpath. All groups must agree on a version when sharing a dependency. */
    suspend fun resolveGroups(
        groups: Map<String, List<String>>,
        providedVersions: Map<String, String> = emptyMap(),
    ): Map<String, List<MavenArtifact>> = withContext(Dispatchers.IO) {
        require(groups.values.sumOf { it.size } <= 64) { "Maven 直接依赖过多（上限 64）" }
        val requested = groups.mapValues { (_, values) -> values.map(Coordinate::parse) }
        val cache = MavenCentralCache(cacheDirectory, currentCoroutineContext(), repository)
        val session = Resolution(cache, providedVersions)
        val graphs = requested.mapValues { (group, coordinates) -> session.graph(group, coordinates) }
        // Resolve the full version graph before downloading JARs into the cache.
        graphs.mapValues { (_, graph) -> graph.map { (id, compile) -> MavenArtifact(id.toString(), cache.jar(id), compile) } }
    }

    private class Resolution(private val cache: MavenCentralCache, private val provided: Map<String, String>) {
        private val pom = PomModels(cache)
        private val versions = linkedMapOf<String, Visit>()

        suspend fun graph(group: String, roots: List<Coordinate>): Map<Coordinate, Boolean> {
            val jars = linkedMapOf<Coordinate, Boolean>()
            val queue = ArrayDeque(roots.map { Visit(it, group, emptySet(), compileVisible = true) })
            val visited = mutableSetOf<Triple<Coordinate, Set<Exclusion>, Boolean>>()
            while (queue.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                val visit = queue.removeFirst()
                val coordinate = visit.coordinate
                if (!visited.add(Triple(coordinate, visit.exclusions, visit.compileVisible))) continue
                check(visited.size <= 512) { "Maven 传递依赖路径过多（上限 512）" }
                val bundled = provided[coordinate.module]
                if (bundled != null) {
                    check(bundled == coordinate.version) {
                        "Maven 版本冲突：${visit.origin} 需要 $coordinate，内置 SDK 提供 ${coordinate.module}:$bundled"
                    }
                    continue
                }
                val previous = versions.putIfAbsent(coordinate.module, visit)
                check(previous == null || previous.coordinate == coordinate) {
                    "Maven 版本冲突：${previous?.origin} 需要 ${previous?.coordinate}，${visit.origin} 需要 $coordinate"
                }
                check(versions.size <= 128) { "Maven JAR 数量超过上限 128" }
                val model = pom.load(coordinate)
                check(model.packaging in setOf("jar", "bundle")) {
                    "$coordinate 的 Maven packaging 为 ${model.packaging}，仅支持 Java JAR"
                }
                jars[coordinate] = jars[coordinate] == true || visit.compileVisible
                for (dependency in model.dependencies) {
                    if (visit.exclusions.any { it.matches(dependency.coordinate) }) continue
                    check(queue.size < 512) { "Maven 传递依赖队列超过上限 512" }
                    queue.add(Visit(dependency.coordinate, coordinate.toString(), visit.exclusions + dependency.exclusions,
                        visit.compileVisible && dependency.compileVisible))
                }
            }
            return jars
        }
    }

    private data class Visit(val coordinate: Coordinate, val origin: String, val exclusions: Set<Exclusion>, val compileVisible: Boolean)

    companion object {
        const val ALIYUN_CENTRAL = "https://maven.aliyun.com/repository/central"
    }
}

internal enum class MavenCentralRepository(val baseUrl: String, val cacheVersion: String) {
    OFFICIAL("https://repo.maven.apache.org/maven2", "v1"),
    ALIYUN(MavenCentralResolver.ALIYUN_CENTRAL, "v1-aliyun"),
}

internal data class Coordinate(val group: String, val artifact: String, val version: String) {
    val module get() = "$group:$artifact"
    val path get() = "${group.replace('.', '/')}/$artifact/$version/$artifact-$version"

    init {
        require(validGroup(group) && token.matches(artifact) && token.matches(version) &&
            !version.endsWith("-SNAPSHOT", ignoreCase = true) && !version.equals("latest", ignoreCase = true) &&
            !version.equals("release", ignoreCase = true)) {
            "Maven 依赖需要固定的发布版本和有效的 group:artifact:version：$this"
        }
    }

    override fun toString() = "$module:$version"

    companion object {
        private val token = Regex("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}")
        private val groupPart = Regex("[A-Za-z0-9_][A-Za-z0-9_-]{0,63}")
        fun validGroup(value: String) = value.length <= 200 && value.split('.').all(groupPart::matches)
        fun validArtifact(value: String) = token.matches(value)

        fun parse(value: String): Coordinate {
            val parts = value.split(':', limit = 4)
            require(parts.size == 3) { "Maven 依赖需要 group:artifact:version：$value" }
            return Coordinate(parts[0], parts[1], parts[2])
        }
    }
}

internal data class Exclusion(val group: String, val artifact: String) {
    init {
        require((group == "*" || Coordinate.validGroup(group)) && (artifact == "*" || Coordinate.validArtifact(artifact))) {
            "无效 Maven exclusion：$group:$artifact"
        }
    }

    fun matches(coordinate: Coordinate) =
        (group == "*" || group == coordinate.group) && (artifact == "*" || artifact == coordinate.artifact)
}
