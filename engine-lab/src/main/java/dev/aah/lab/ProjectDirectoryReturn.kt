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

/** Consume one fresh, ordered listing. Page budgets reset even when every scanned entry was filtered. */
internal fun <T> readProjectDirectoryPages(
    count: Int,
    current: ProjectFilePage = ProjectFilePage(emptyList()),
    limit: Int = 96,
    entries: (after: String) -> Sequence<Pair<String, T>>,
    onNextPage: () -> Unit = {},
    toFile: (String, T) -> ProjectFile?,
): ProjectFilePage {
    if (count <= 0) return current
    val files = current.files.toMutableList()
    var pageStart = files.size
    var scanned = 0
    var outputChars = 0
    var last = current.after.orEmpty()
    var after: String? = null
    var remaining = count
    for ((path, entry) in entries(last)) {
        // Seeing another entry proves there is a next page. It belongs to that page.
        if (files.size - pageStart == limit || scanned == 192 || outputChars + path.length + 1 > 12_000) {
            if (--remaining == 0) {
                after = last
                break
            }
            onNextPage()
            pageStart = files.size
            scanned = 0
            outputChars = 0
        }
        toFile(path, entry)?.let {
            files += it
            outputChars += path.length + 1
        }
        scanned++
        last = path
    }
    return ProjectFilePage(files.distinctBy(ProjectFile::path), after)
}
