package dev.aah.lab

internal enum class StudioSourceChange(val showDiff: Boolean) {
    ADDED(true), DELETED(true), MODIFIED(true), CURRENT_UNAVAILABLE(false), OTHER_UNAVAILABLE(false),
}

internal data class StudioVersionComparison(
    val changes: Map<String, StudioSourceChange>,
    val incomplete: Boolean,
)

internal fun compareVersionSources(current: StudioVersion, other: StudioVersion): StudioVersionComparison {
    // The omitted summary can be truncated. Only a complete snapshot can prove a path was absent.
    val partialCurrent = current.omitted.isNotEmpty()
    val partialOther = other.omitted.isNotEmpty()
    val changes = versionConflicts(other.source, current.source).associateWith { path ->
        when {
            path !in current.source -> if (partialCurrent) StudioSourceChange.CURRENT_UNAVAILABLE else StudioSourceChange.DELETED
            path !in other.source -> if (partialOther) StudioSourceChange.OTHER_UNAVAILABLE else StudioSourceChange.ADDED
            else -> StudioSourceChange.MODIFIED
        }
    }
    return StudioVersionComparison(changes, partialCurrent || partialOther)
}
