package dev.aah.lab

import android.net.Uri

/** Recheck the dialog's original selection after entering the queue's write gate on IO. */
internal fun <T> StudioQueue.withSelectedProjectWrite(target: Uri, write: () -> T): T =
    withProjectWrite(target.toString()) {
        if (project.uri != target) throw ProjectAccessException("工程已切换，请重新打开原工程")
        write()
    }

internal enum class StudioTurnProjects { CURRENT, ASK_PRIMARY, PRIMARY_ONLY }

/** A choice belongs to a single draft in a single project. It never mutates the saved roster. */
internal fun studioTurnProjects(
    target: String?, primaryOnlyFor: String?, hasSecondary: Boolean, needsSingleProject: Boolean,
): StudioTurnProjects = when {
    target == null -> StudioTurnProjects.CURRENT
    target == primaryOnlyFor -> StudioTurnProjects.PRIMARY_ONLY
    hasSecondary && needsSingleProject -> StudioTurnProjects.ASK_PRIMARY
    else -> StudioTurnProjects.CURRENT
}
