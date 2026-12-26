package dev.aah.lab

/** Return the exact version to open, using the library's existing newest-first order. */
internal fun matchingLibraryVersion(history: List<StudioVersion>, query: String): StudioVersion? {
    val latestDelivery = history.firstOrNull { it.files.isNotEmpty() }
    if (query.isEmpty()) return latestDelivery ?: history.firstOrNull()

    // Prefer the same project, package and delivered-file matches as before.
    val deliveryMatch = history.firstOrNull { version ->
        (latestDelivery == null || version.files.isNotEmpty()) &&
            (version.name.contains(query, true) || version.packageName.contains(query, true) ||
                version.files.keys.any { it.contains(query, true) })
    }
    // Source-only backups have no delivered files. Their manifest paths are still searchable.
    return deliveryMatch ?: history.firstOrNull { version -> version.source.keys.any { it.contains(query, true) } }
}
