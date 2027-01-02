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

// A version with zero retained files can still contain evidence that files were omitted.
// Never infer file names or absence from the (possibly truncated) human-readable omission summary.
internal val StudioVersion.hasSourceEvidence: Boolean get() = source.isNotEmpty() || omitted.isNotEmpty()

internal fun StudioVersion.sourceComparisonCandidates(versions: List<StudioVersion>) =
    versions.filter { it.id != id && it.hasSourceEvidence }

internal enum class StudioSourceNotice { BROWSE_PARTIAL, NO_CONTENT, NO_CONTENT_EITHER, PARTIAL, PARTIAL_MATCH, MATCH }

internal data class StudioSourceListing(
    val paths: List<String>,
    val changes: Map<String, StudioSourceChange>,
    val notice: StudioSourceNotice?,
)

internal fun StudioVersion.sourceListing(other: StudioVersion? = null): StudioSourceListing {
    if (other == null) {
        val notice = when {
            source.isEmpty() -> StudioSourceNotice.NO_CONTENT
            omitted.isNotEmpty() -> StudioSourceNotice.BROWSE_PARTIAL
            else -> null
        }
        return StudioSourceListing(source.keys.sorted(), emptyMap(), notice)
    }
    val comparison = compareVersionSources(this, other)
    val notice = when {
        comparison.changes.isNotEmpty() -> if (comparison.incomplete) StudioSourceNotice.PARTIAL else null
        !comparison.incomplete -> StudioSourceNotice.MATCH
        source.isEmpty() && other.source.isEmpty() -> StudioSourceNotice.NO_CONTENT_EITHER
        else -> StudioSourceNotice.PARTIAL_MATCH
    }
    return StudioSourceListing(comparison.changes.keys.toList(), comparison.changes, notice)
}
