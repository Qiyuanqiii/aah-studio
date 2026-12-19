package dev.aah.lab

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ProjectGitCommitPlanTest {
    private val args = buildJsonObject {
        put("message", "One change")
        put("author_name", "Tester")
        put("author_email", "tester@example.com")
    }
    private val snapshot = GitCommitSnapshot("repository", "refs/heads/main", "1".repeat(40), "index",
        GitCommitRequest.from(args).digest, listOf(
            GitCommitFile("edited.txt", GitCommitChange.MODIFY, GitCommitChange.DELETE, null, false, true, false),
            GitCommitFile("new.txt", null, GitCommitChange.ADD, "new-content", true, true, false),
            GitCommitFile(".env", GitCommitChange.MODIFY, null, null, false, false, true),
        ))

    @Test fun everyModeRequiresAFreshPromptAndRejectsAbsentOldOrReusedAnswers() {
        for (mode in ApprovalMode.entries) {
            assertEquals(ApprovalDecision.ASK, ToolApprovalPolicy.evaluate(mode, "git_commit", args))
            assertEquals(ApprovalDecision.ASK, ToolApprovalPolicy.evaluate(mode, "git_push", args))
            val plan = GitCommitPlan(snapshot)
            val scope = mapOf("edited.txt" to GitCommitSource.STAGED)
            val answer = plan.choice(scope)
            assertThrows(ToolApprovalDenied::class.java) { plan.select(null) }
            assertThrows(ToolApprovalDenied::class.java) { plan.select("") }
            assertThrows(ToolApprovalDenied::class.java) { plan.select(plan.choice(emptyMap())) }
            assertThrows(ToolApprovalDenied::class.java) { plan.select(answer.dropLast(1)) }
            assertThrows(ToolApprovalDenied::class.java) { GitCommitPlan(snapshot).select(answer) }
            assertEquals(scope, plan.select(answer).selected)
            assertThrows(ToolApprovalDenied::class.java) { plan.select(answer) }
        }
    }

    @Test fun invalidVersionOrProtectedPathCannotBeAddedToAValidSelection() {
        val plan = GitCommitPlan(snapshot)
        assertThrows(ToolApprovalDenied::class.java) {
            plan.choice(mapOf("edited.txt" to GitCommitSource.STAGED, "unknown.txt" to GitCommitSource.WORKTREE))
        }
        for (path in listOf("new.txt", ".env")) {
            val choice = plan.choice(mapOf("edited.txt" to GitCommitSource.STAGED, path to GitCommitSource.STAGED))
            assertThrows(ToolApprovalDenied::class.java) { plan.select(choice) }
        }
        val scope = mapOf("edited.txt" to GitCommitSource.WORKTREE, "new.txt" to GitCommitSource.WORKTREE)
        assertEquals(scope, plan.select(plan.choice(scope)).selected)
    }

    @Test fun ledgerKeyTracksTheReviewedStateAndScopeButNotThePromptNonce() {
        fun id(state: GitCommitSnapshot, source: GitCommitSource = GitCommitSource.STAGED): String {
            val plan = GitCommitPlan(state)
            return plan.select(plan.choice(mapOf("edited.txt" to source))).operationId
        }
        val original = id(snapshot)
        assertEquals(original, id(snapshot))
        assertNotEquals(original, id(snapshot, GitCommitSource.WORKTREE))
        assertNotEquals(original, id(snapshot.copy(repository = "another")))
        assertNotEquals(original, id(snapshot.copy(branch = "refs/heads/other")))
        assertNotEquals(original, id(snapshot.copy(head = "2".repeat(40))))
        assertNotEquals(original, id(snapshot.copy(metadata = "different-index")))
        assertNotEquals(original, id(snapshot.copy(request = "different-author")))
        assertNotEquals(original, id(snapshot.copy(files = snapshot.files.map { it.copy(worktreeHash = "changed") })))
        assertFalse(original.contains("edited.txt"))
    }
}
