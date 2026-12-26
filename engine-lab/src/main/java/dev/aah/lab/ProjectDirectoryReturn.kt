package dev.aah.lab

/** Navigation metadata only. Always reload entries using the selected project's current grant. */
internal data class ProjectDirectoryPosition(
    val pages: Int,
    val index: Int,
    val offset: Int,
    val row: String?,
) {
    fun indexIn(files: List<ProjectFile>, headerItems: Int): Int {
        val found = if (row == null) -1 else files.indexOfFirst { it.path == row }
        return if (found >= 0) found + headerItems else index.coerceIn(0, (headerItems + files.size - 1).coerceAtLeast(0))
    }
}

internal class ProjectDirectoryTrail {
    private val ancestors = mutableMapOf<String, ProjectDirectoryPosition>()

    fun descend(directory: String, position: ProjectDirectoryPosition) {
        ancestors[directory] = position
    }

    fun position(directory: String): ProjectDirectoryPosition? = ancestors[directory]

    /** Drop departed branches (including their descendants), retaining only ancestors of the new location. */
    fun arrived(directory: String) {
        ancestors.keys.retainAll { it != directory && (it.isEmpty() || directory.startsWith("$it/")) }
    }
}

/** Reload at most the number of pages previously opened; stop early if the directory has since shrunk. */
internal fun readProjectDirectoryPages(
    target: String, count: Int, current: ProjectFilePage = ProjectFilePage(emptyList()),
    list: (String, String) -> ProjectFilePage,
): ProjectFilePage {
    if (count <= 0) return current
    val entries = current.files.toMutableList()
    var after = current.after
    var remaining = count
    while (remaining-- > 0) {
        val page = list(target, after.orEmpty())
        entries.addAll(page.files)
        after = page.after
        if (after == null) break
    }
    return ProjectFilePage(entries.distinctBy(ProjectFile::path), after)
}
