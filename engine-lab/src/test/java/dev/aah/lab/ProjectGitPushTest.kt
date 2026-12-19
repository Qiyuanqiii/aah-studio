package dev.aah.lab

import org.eclipse.jgit.api.Git
import org.eclipse.jgit.transport.CredentialItem
import org.eclipse.jgit.transport.URIish
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlinx.serialization.json.JsonObject

class ProjectGitPushTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun refusesToPushWithoutASavedCredentialAndNeverReadsTheRepository() {
        val pusher = ProjectGitPush(
            cacheDirectory = temporary.newFolder(),
            list = { throw AssertionError("没有凭证时不得读取仓库") },
            open = { throw AssertionError("没有凭证时不得读取仓库") },
            checkCancelled = {},
        )
        val root = GitStatusEntry("unused", "root", true, null)

        val missing = assertThrows(GitPushException::class.java) { pusher.plan(root, null) }
        assertEquals(GitPushError.NO_CREDENTIALS, missing.error)
        assertTrue(missing.message.orEmpty(), "Git 推送凭证" in missing.message.orEmpty())

        val empty = assertThrows(GitPushException::class.java) { pusher.plan(root, GitCredential("https://example.com/owner/repo.git", "octocat", CharArray(0))) }
        assertEquals(GitPushError.NO_CREDENTIALS, empty.error)
    }

    @Test fun savedCredentialsRoundTripThroughTheVaultAndClear() {
        val vault = MemoryVault()
        val store = ProjectGitCredentials(vault)
        assertNull(store.load())

        store.save("https://example.com/owner/repo.git", "octocat", "token-value-1".toCharArray())
        val loaded = requireNotNull(store.load())
        assertEquals("octocat", loaded.username)
        assertEquals("https://example.com/owner/repo.git", loaded.repository)
        assertTrue("token-value-1".toCharArray().contentEquals(loaded.token))
        // The vault only ever receives ciphertext-ready state, and neither it nor toString() carries the token text.
        assertFalse("token-value-1" in vault.state.toString())
        assertFalse("token-value-1" in loaded.toString())

        store.clear()
        assertNull(store.load())
    }

    @Test fun rejectsBlankOrWhitespaceCredentialsWithoutSavingAnything() {
        val vault = MemoryVault()
        val store = ProjectGitCredentials(vault)
        val rejected = listOf(
            "" to "token", "   " to "token", "octocat" to "", "octocat" to "has space",
            "octocat" to "line\nbreak", "octo\u0000cat" to "token",
        )
        for ((name, token) in rejected) {
            assertThrows(IllegalArgumentException::class.java) { store.save("https://example.com/owner/repo.git", name, token.toCharArray()) }
        }
        assertNull(store.load())
        assertNull(vault.state)
    }

    @Test fun unreadableSavedCredentialsFailInsteadOfSilentlyDegrading() {
        val store = ProjectGitCredentials(MemoryVault(failure = IllegalStateException("keystore locked")))
        val error = assertThrows(GitPushException::class.java) { store.load() }
        assertEquals(GitPushError.UNREADABLE, error.error)
    }

    @Test fun resolvesOnlyTheCurrentBranchToItsConfiguredUpstream() {
        val target = resolveGitPushTarget(config, "ref: refs/heads/main\n")

        assertEquals("main", target.branch)
        assertEquals("origin", target.remote)
        assertEquals("refs/heads/main", target.destination)
        assertEquals("https://example.com/owner/repo.git", target.url)

        val renamed = resolveGitPushTarget(config.replace("merge = refs/heads/main", "merge = refs/heads/next"), "ref: refs/heads/main\n")
        assertEquals("refs/heads/next", renamed.destination)
        assertEquals("main", renamed.branch)

        val pushing = resolveGitPushTarget(config.replace("fetch = +refs/heads/*:refs/remotes/origin/*", "pushurl = https://mirror.example.com/owner/repo.git"),
            "ref: refs/heads/main\n")
        assertEquals("https://mirror.example.com/owner/repo.git", pushing.url)
    }

    @Test fun refusesDetachedHeadsMissingUpstreamsAndNonHttpsRemotes() {
        val detached = assertThrows(GitPushException::class.java) {
            resolveGitPushTarget(config, "4b825dc642cb6eb9a060e54bf8d69288fbee4904\n")
        }
        assertEquals(GitPushError.NO_BRANCH, detached.error)

        val tracking = assertThrows(GitPushException::class.java) {
            resolveGitPushTarget(config, "ref: refs/remotes/origin/main\n")
        }
        assertEquals(GitPushError.NO_BRANCH, tracking.error)

        val unconfigured = assertThrows(GitPushException::class.java) { resolveGitPushTarget("", "ref: refs/heads/main\n") }
        assertEquals(GitPushError.NO_UPSTREAM, unconfigured.error)

        // A tag or any other ref namespace is not an upstream branch.
        val tag = assertThrows(GitPushException::class.java) {
            resolveGitPushTarget(config.replace("merge = refs/heads/main", "merge = refs/tags/v1"), "ref: refs/heads/main\n")
        }
        assertEquals(GitPushError.NO_UPSTREAM, tag.error)

        val ssh = assertThrows(GitPushException::class.java) {
            resolveGitPushTarget(config.replace("https://user:secret@example.com/owner/repo.git", "ssh://user:secret@example.com/owner/repo.git"),
                "ref: refs/heads/main\n")
        }
        assertEquals(GitPushError.UNSUPPORTED_REMOTE, ssh.error)
        assertFalse(ssh.message.orEmpty(), "secret" in ssh.message.orEmpty())

        val local = assertThrows(GitPushException::class.java) {
            resolveGitPushTarget(config.replace("https://user:secret@example.com/owner/repo.git", "file:///tmp/repo.git"),
                "ref: refs/heads/main\n")
        }
        assertEquals(GitPushError.UNSUPPORTED_REMOTE, local.error)
    }

    @Test fun remoteAddressesNeverCarryEmbeddedCredentials() {
        assertEquals("https://example.com/owner/repo.git", gitRepositoryUrl("https://user:secret@EXAMPLE.com:443/owner/repo.git/", true))
        assertNull(gitRepositoryUrl("ssh://user:secret@example.com/owner/repo.git", true))
        assertFalse("secret" in resolveGitPushTarget(config, "ref: refs/heads/main\n").url)
    }

    @Test fun buildsAPrivateSnapshotAndRefusesAnUnbornBranchWithoutWritingBack() {
        val project = temporary.newFolder()
        Git.init().setDirectory(project).call().use { git ->
            project.resolve("file.txt").writeText("content\n")
            git.add().addFilepattern(".").call()
            git.commit().setMessage("initial").setAuthor("Test", "test@example.com").setCommitter("Test", "test@example.com").call()
        }
        project.resolve(".git/config").appendText(
            "\n[remote \"origin\"]\n\turl = https://user:secret@example.com/owner/repo.git\n" +
                "[branch \"empty\"]\n\tremote = origin\n\tmerge = refs/heads/empty\n",
        )
        project.resolve(".git/HEAD").writeText("ref: refs/heads/empty\n")

        val error = assertThrows(GitPushException::class.java) {
            pusher(project).plan(project.entry(), GitCredential("https://example.com/owner/repo.git", "octocat", "token-value-1".toCharArray()))
        }

        assertEquals(GitPushError.NO_BRANCH, error.error)
        assertTrue(error.message.orEmpty(), "还没有任何提交" in error.message.orEmpty())
        assertFalse("token-value-1" in error.message.orEmpty())
        // Nothing is written back into the selected project: no tracking refs and no new objects.
        assertFalse(File(project, ".git/refs/remotes").exists())
        assertEquals("ref: refs/heads/empty\n", project.resolve(".git/HEAD").readText())
    }

    @Test fun missingBlankAndAmbiguousUpstreamsCannotFallBackToTheLocalBranch() {
        val key = "merge = refs/heads/main"
        val invalid = listOf(
            config.replace(key, ""), config.replace(key, "merge = "), config.replace(key, "merge = \" \""),
            config.replace(key, "$key\n\tmerge = refs/heads/also"),
            config.replace(key, "$key\n\tremote = other"),
            config.replace("fetch = ", "pushurl = https://example.com/a\n\tpushurl = https://example.com/b\n\tfetch = "),
        )
        for (value in invalid) {
            val failure = assertThrows(GitPushException::class.java) { resolveGitPushTarget(value, "ref: refs/heads/main") }
            assertEquals(GitPushError.NO_UPSTREAM, failure.error)
        }
    }

    @Test fun credentialsAreBoundToOneRepositoryAndOldUnboundEntriesCannotBeUsed() {
        val vault = MemoryVault()
        val store = ProjectGitCredentials(vault)
        val repo = "https://example.com/owner/repo.git"
        val token = "fixture-only".toCharArray()
        for (bad in listOf("http://example.com/repo", "https://example.com", "https://user:secret@example.com/repo",
            "$repo?token=hidden", "$repo#secret", "$repo/../other", "$repo%2fother", "$repo\u202E")) {
            assertThrows(IllegalArgumentException::class.java) { store.save(bad, "octocat", token) }
            assertNull(vault.state)
        }
        store.save(repo, "octocat", token)
        val provider = RepositoryCredentials(requireNotNull(store.load()))
        val password = CredentialItem.Password()
        for (other in listOf("$repo-other", repo.replace(".com", ".com:444"),
            repo.replace("/owner/", "/OWNER/"), repo.replace("example.com", "other.example.com"))) {
            assertFalse(provider.get(URIish(other), password))
            assertNull(password.value)
        }
        assertTrue(provider.get(URIish(repo), password))
        assertTrue(token.contentEquals(password.value))
        provider.clear()
        vault.write(JsonObject(requireNotNull(vault.state) - "repository"))
        assertEquals(GitPushError.UNREADABLE, assertThrows(GitPushException::class.java) { store.load() }.error)
    }

    @Test fun approvalBindsTheDisplayedRemoteAndCommitAndDetectsChangesBeforeTransport() {
        val project = temporary.newFolder()
        val repo = "https://example.com/owner/repo.git"
        val account = GitCredential(repo, "octocat", "fixture-only".toCharArray())
        val first = Git.init().setDirectory(project).setInitialBranch("main").call().use { git ->
            project.resolve("one.txt").writeText("first")
            git.add().addFilepattern(".").call()
            git.commit().setMessage("first").setAuthor("Test", "test@example.com").setCommitter("Test", "test@example.com").call().name
        }
        val cfg = project.resolve(".git/config")
        cfg.writeText(config)
        fun preview() = pusher(project).plan(project.entry(), account)
        val plan = preview()
        assertEquals(first, plan.commit)
        val details = plan.approval("Sample").details.joinToString()
        for (shown in listOf(first, "octocat", repo, "origin", "本地分支  main", "目标分支  main")) assertTrue(shown in details)
        for (hidden in listOf("fixture-only", "user:secret", "secret@")) assertFalse(hidden in details)

        fun expectBlocked(reason: GitPushError) {
            val error = assertThrows(GitPushException::class.java) { pusher(project).push(project.entry(), account, plan) }
            assertEquals(reason, error.error)
        }
        cfg.writeText(config.replace("example.com", "other.example.com"))
        expectBlocked(GitPushError.WRONG_REPOSITORY)
        cfg.writeText(config.replace("merge = refs/heads/main", "merge = refs/heads/release"))
        expectBlocked(GitPushError.CHANGED)
        cfg.writeText(config)
        Git.open(project).use { git ->
            project.resolve("one.txt").writeText("second")
            git.add().addFilepattern(".").call()
            git.commit().setMessage("second").setAuthor("Test", "test@example.com").setCommitter("Test", "test@example.com").call()
        }
        expectBlocked(GitPushError.CHANGED)
        assertFalse(plan.operationId == preview().operationId)
        assertFalse(project.resolve(".git/refs/remotes").exists())
    }

    private fun pusher(project: File) = ProjectGitPush(
        cacheDirectory = temporary.newFolder(),
        list = { directory -> File(directory.id).listFiles()!!.map { it.entry() } },
        open = { entry -> File(entry.id).inputStream() },
        checkCancelled = {},
    )

    private fun File.entry() = GitStatusEntry(absolutePath, name, isDirectory, if (isFile) length() else null)

    private class MemoryVault(private val failure: Exception? = null) : GitCredentialsVault {
        var state: JsonObject? = null
            private set

        override fun read(): JsonObject? {
            failure?.let { throw it }
            return state
        }

        override fun write(state: JsonObject) {
            this.state = state
        }

        override fun clear() {
            state = JsonObject(emptyMap())
        }
    }

    private companion object {
        val config = "[core]\n\trepositoryformatversion = 0\n" +
            "[remote \"origin\"]\n\turl = https://user:secret@example.com/owner/repo.git\n" +
            "\tfetch = +refs/heads/*:refs/remotes/origin/*\n" +
            "[branch \"main\"]\n\tremote = origin\n\tmerge = refs/heads/main\n" +
            "[branch \"release\"]\n\tremote = origin\n\tmerge = refs/heads/release\n"
    }
}
