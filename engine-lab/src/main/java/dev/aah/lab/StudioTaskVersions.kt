package dev.aah.lab

internal enum class StudioTaskVersionKind { APK, FILES, HISTORY }

/** A null ID means the task references an archive that can no longer be identified. */
internal data class StudioTaskVersion(
    val kind: StudioTaskVersionKind,
    val versionId: String?,
    val root: StudioProjectRoot? = null,
)

internal fun taskVersions(item: StudioTaskRecord, versions: List<StudioVersion>): List<StudioTaskVersion> {
    val roots = item.projects?.let { listOf(it.primary) + it.secondary }
    val target = item.target
    val owned = versions.filter { version ->
        val sameProject = roots?.any { it.uri == version.project } ?: (target == null || target == version.project)
        version.change == item.changeId && version.session == item.sessionId && sameProject
    }
    val links = mutableListOf<StudioTaskVersion>()
    val run = item.run
    fun link(field: String, root: StudioProjectRoot? = null) {
        fun key(name: String) = if (root == null) name else crossProjectFact(root.id, name)
        if (run == null || key(field) !in run.evidence) return
        val id = run.fact(key(field))
        val apk = field == "version"
        val version = owned.singleOrNull { it.id == id && (root == null || it.project == root.uri) }
        val match = version?.takeIf {
            val path = it.apkPath
            if (apk) {
                val digest = run.fact(key("apk"))
                path != null && (digest == null || it.files[path] == digest)
            } else path == null && it.files.isNotEmpty()
        }
        links += StudioTaskVersion(if (apk) StudioTaskVersionKind.APK else StudioTaskVersionKind.FILES, match?.id, root)
    }
    if (roots == null) {
        link("version")
        link("files")
    } else roots.forEach { link("version", it) }

    if (links.isNotEmpty()) return links

    // A source edit or rebuild can clear the same pointers that older tasks never recorded.
    // Keep the newest related archive per project available as history only.
    if (roots == null) return owned.take(1).map { StudioTaskVersion(StudioTaskVersionKind.HISTORY, it.id) }
    return roots.mapNotNull { root ->
        val archive = owned.firstOrNull { it.project == root.uri } ?: return@mapNotNull null
        StudioTaskVersion(StudioTaskVersionKind.HISTORY, archive.id, root)
    }
}
