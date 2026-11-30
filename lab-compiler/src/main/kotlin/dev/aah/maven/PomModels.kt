package dev.aah.maven

import java.io.File
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.ext.DefaultHandler2

internal class PomModels(private val cache: MavenCentralCache) {
    private val raw = mutableMapOf<Coordinate, PomNode>()
    private val effective = mutableMapOf<Coordinate, PomModel>()
    private val resolving = linkedSetOf<Coordinate>()

    fun load(coordinate: Coordinate): PomModel {
        effective[coordinate]?.let { return it }
        check(resolving.size < 32 && resolving.add(coordinate)) { "Maven 父 POM 或 BOM 循环/过深：$coordinate" }
        try {
            return build(coordinate).also { effective[coordinate] = it }
        } finally {
            resolving.remove(coordinate)
        }
    }

    private fun build(coordinate: Coordinate): PomModel {
        val lineage = lineage(coordinate)
        val (published, project) = lineage.first()
        val parent = lineage.getOrNull(1)?.first
        val packaging = project.value("packaging") ?: "jar"
        val properties = linkedMapOf<String, String>()
        val profileProperties = mutableSetOf<String>()
        for ((owner, node) in lineage.asReversed()) {
            for (property in node.child("properties").children()) properties[property.name] = property.text()
            for (profile in node.child("profiles").children("profile")) {
                val hasRuntimeDependencies = (profile.dependencies() + profile.managedDependencies()).any { dep ->
                    dep.value("scope") !in nonRuntimeScopes
                }
                check(!hasRuntimeDependencies) { "$owner 的 Maven profile ${profile.value("id")} 修改运行时依赖，暂不支持" }
                profile.child("properties").children().mapTo(profileProperties) { it.name }
            }
        }
        val standard = mapOf("groupId" to published.group, "artifactId" to published.artifact,
            "version" to published.version, "packaging" to packaging,
            "parent.groupId" to parent?.group, "parent.artifactId" to parent?.artifact, "parent.version" to parent?.version)
        for ((name, value) in standard) if (value != null) {
            properties["project.$name"] = value
            properties["pom.$name"] = value
        }
        val values = PomValues(coordinate, properties, profileProperties)
        check((values.get(project.value("groupId")) ?: parent?.group) == coordinate.group &&
            values.get(project.value("artifactId")) == coordinate.artifact &&
            (values.get(project.value("version")) ?: parent?.version) == coordinate.version) {
            "Maven Central POM 坐标与请求不一致：$coordinate"
        }

        val declarations = inherited(lineage, values, PomNode::managedDependencies)
        val management = declarations.filterValues { values.get(it.scope) != "import" }.toMutableMap()
        for (imported in declarations.values.filter { values.get(it.scope) == "import" }) {
            check(imported.key.type == "pom" && imported.key.classifier == null) { "$coordinate 含不支持的 Maven BOM 导入" }
            val bom = load(imported.coordinate(values, coordinate))
            check(bom.packaging == "pom") { "$coordinate 引用的 Maven BOM 不是 POM" }
            for ((key, dependency) in bom.management) management.putIfAbsent(key, dependency)
        }
        val dependencies = inherited(lineage, values, PomNode::dependencies).mapNotNull { (key, declaration) ->
            val merged = declaration.inherit(management[key])
            val scope = values.get(merged.scope) ?: "compile"
            if (scope in nonRuntimeScopes) return@mapNotNull null
            check(scope in setOf("compile", "runtime")) { "$coordinate 含不支持的 Maven scope $scope（${key.group}:${key.artifact}）" }
            when (val optional = values.get(merged.optional)) {
                "true" -> return@mapNotNull null
                null, "false" -> Unit
                else -> error("$coordinate 含无效 Maven optional $optional")
            }
            check(key.type == "jar" && key.classifier == null && merged.systemPath == null) {
                "$coordinate 依赖 ${key.group}:${key.artifact} 的 type/classifier 不是普通 Java JAR"
            }
            ResolvedDependency(merged.coordinate(values, coordinate), merged.exclusions.orEmpty(), compileVisible = scope == "compile")
        }
        // BOM declarations carry values from the BOM's project context into the importing POM.
        return PomModel(values.get(packaging)!!, dependencies, management.mapValues { (_, dependency) ->
            val scope = values.get(dependency.scope)
            if (scope in nonRuntimeScopes) dependency.copy(scope = scope) else dependency.copy(
                version = values.get(dependency.version), scope = scope, optional = values.get(dependency.optional),
            )
        })
    }

    private fun lineage(coordinate: Coordinate): List<Pair<Coordinate, PomNode>> {
        val result = mutableListOf<Pair<Coordinate, PomNode>>()
        val visited = mutableSetOf<Coordinate>()
        var next: Coordinate? = coordinate
        while (next != null) {
            val id = next
            check(result.size < 32 && visited.add(id)) { "Maven 父 POM 循环/过深：$id" }
            val node = raw.getOrPut(id) {
                check(raw.size < 192) { "Maven POM 数量超过上限 192" }
                parsePom(cache.pom(id), id)
            }
            check(node.value("modelVersion") == "4.0.0") { "$id 的 Maven POM modelVersion 不受支持" }
            check(node.child("distributionManagement")?.child("relocation") == null) { "$id 使用 Maven POM relocation，暂不支持" }
            result.add(id to node)
            next = node.child("parent")?.let { Coordinate(it.required("groupId"), it.required("artifactId"), it.required("version")) }
        }
        return result
    }

    private fun inherited(
        lineage: List<Pair<Coordinate, PomNode>>,
        values: PomValues,
        select: (PomNode) -> List<PomNode>,
    ): Map<DependencyKey, DependencyDeclaration> {
        val combined = linkedMapOf<DependencyKey, DependencyDeclaration>()
        for ((owner, project) in lineage) {
            val local = mutableSetOf<DependencyKey>()
            for (node in select(project)) {
                val key = DependencyKey(values.get(node.required("groupId"))!!, values.get(node.required("artifactId"))!!,
                    values.get(node.value("type")) ?: "jar", values.get(node.value("classifier")))
                check(local.add(key)) { "$owner 重复声明 Maven 依赖 ${key.group}:${key.artifact}" }
                val exclusions = node.child("exclusions")?.children("exclusion")?.map { rule ->
                    Exclusion(values.get(rule.required("groupId"))!!, values.get(rule.required("artifactId"))!!)
                }?.toSet()
                val declaration = DependencyDeclaration(key, node.value("version"), node.value("scope"),
                    node.value("optional"), node.value("systemPath"), exclusions)
                combined[key] = combined[key]?.inherit(declaration) ?: declaration
            }
        }
        return combined
    }

    private companion object {
        val nonRuntimeScopes = setOf("test", "provided", "system")
    }
}

internal data class PomModel(
    val packaging: String,
    val dependencies: List<ResolvedDependency>,
    val management: Map<DependencyKey, DependencyDeclaration>,
)

internal data class ResolvedDependency(val coordinate: Coordinate, val exclusions: Set<Exclusion>, val compileVisible: Boolean)

internal data class DependencyKey(val group: String, val artifact: String, val type: String, val classifier: String?)

internal data class DependencyDeclaration(
    val key: DependencyKey,
    val version: String?,
    val scope: String?,
    val optional: String?,
    val systemPath: String?,
    val exclusions: Set<Exclusion>?,
) {
    fun inherit(other: DependencyDeclaration?): DependencyDeclaration = if (other == null) this else copy(
        version = version ?: other.version,
        scope = scope ?: other.scope,
        optional = optional ?: other.optional,
        systemPath = systemPath ?: other.systemPath,
        exclusions = if (exclusions == null && other.exclusions == null) null else exclusions.orEmpty() + other.exclusions.orEmpty(),
    )

    fun coordinate(values: PomValues, requestedBy: Coordinate): Coordinate {
        val pin = values.get(version) ?: error("$requestedBy 依赖 ${key.group}:${key.artifact} 缺少固定版本")
        return Coordinate(key.group, key.artifact, pin)
    }
}

internal class PomValues(
    private val owner: Coordinate,
    private val properties: Map<String, String>,
    private val profileProperties: Set<String>,
) {
    private val expandedProperties = mutableMapOf<String, String>()
    fun get(text: String?): String? = text?.let { expand(it, emptySet()) }

    private fun expand(value: String, stack: Set<String>): String {
        check(value.length <= 4096) { "$owner 的 Maven POM 属性过长" }
        val result = placeholders.replace(value) { match ->
            val key = match.groupValues[1]
            check(key !in stack && stack.size < 16 && key !in profileProperties && key in properties) {
                "$owner 的 Maven POM 属性缺失、循环或由 profile 提供：$key"
            }
            expandedProperties.getOrPut(key) { expand(properties.getValue(key), stack + key) }
        }
        check(result.length <= 4096 && "\${" !in result) { "$owner 的 Maven POM 属性格式不受支持" }
        return result
    }

    private companion object { val placeholders = Regex("\\$\\{([^{}]+)\\}") }
}

private fun PomNode.dependencies() = child("dependencies").children("dependency")
private fun PomNode.managedDependencies() = child("dependencyManagement").child("dependencies").children("dependency")
private fun PomNode?.child(name: String) = children(name).let {
    check(it.size <= 1) { "Maven POM 重复元素 <$name>" }
    it.singleOrNull()
}
private fun PomNode?.children(name: String? = null) = this?.nodes.orEmpty().filter {
    it.namespace == this?.namespace && (name == null || it.name == name)
}

private class PomNode(val name: String, val namespace: String) {
    val nodes = mutableListOf<PomNode>()
    val characters = StringBuilder()
    fun text() = characters.toString().trim()
    fun value(name: String) = child(name)?.text()?.takeIf(String::isNotEmpty)
    fun required(name: String) = value(name) ?: error("Maven POM 缺少 <$name>")
}

private fun parsePom(file: File, coordinate: Coordinate): PomNode {
    val handler = PomXmlHandler()
    val reader = SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser().xmlReader
    reader.contentHandler = handler
    reader.errorHandler = handler
    reader.entityResolver = handler
    reader.setProperty("http://xml.org/sax/properties/lexical-handler", handler)
    try {
        file.inputStream().use { reader.parse(InputSource(it)) }
    } catch (error: SAXException) {
        throw IllegalArgumentException("$coordinate 的 Maven POM 无效：${error.message}", error)
    }
    return checkNotNull(handler.root).also {
        check(it.name == "project" && it.namespace in setOf("", "http://maven.apache.org/POM/4.0.0")) { "$coordinate 的 Maven POM 根元素无效" }
    }
}

private class PomXmlHandler : DefaultHandler2() {
    var root: PomNode? = null
    private val stack = ArrayDeque<PomNode>()
    private var count = 0

    override fun startElement(uri: String, localName: String, qName: String, attributes: org.xml.sax.Attributes) {
        if (stack.size >= 64 || ++count > 20_000) throw SAXException("POM XML 过深或元素过多")
        val node = PomNode(localName, uri)
        if (stack.isEmpty()) root = node else stack.last().nodes.add(node)
        stack.addLast(node)
    }

    override fun endElement(uri: String, localName: String, qName: String) { stack.removeLast() }
    override fun characters(ch: CharArray, start: Int, length: Int) { stack.lastOrNull()?.characters?.append(ch, start, length) }
    override fun startDTD(name: String?, publicId: String?, systemId: String?) { throw SAXException("POM XML 禁止 DTD") }
    override fun resolveEntity(name: String?, publicId: String?, baseURI: String?, systemId: String?): InputSource =
        throw SAXException("POM XML 禁止外部实体")
    override fun resolveEntity(publicId: String?, systemId: String?): InputSource = throw SAXException("POM XML 禁止外部实体")
}
