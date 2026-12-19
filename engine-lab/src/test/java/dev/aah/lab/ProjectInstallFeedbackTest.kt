package dev.aah.lab

import android.content.pm.PackageInstaller
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.Assert.assertThrows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectInstallFeedbackTest {
    @Test
    fun everySystemStatusMapsToAStableReason() {
        assertEquals("installed", projectInstallReason(PackageInstaller.STATUS_SUCCESS))
        assertEquals("blocked", projectInstallReason(PackageInstaller.STATUS_FAILURE_BLOCKED))
        assertEquals("conflict", projectInstallReason(PackageInstaller.STATUS_FAILURE_CONFLICT))
        assertEquals("incompatible", projectInstallReason(PackageInstaller.STATUS_FAILURE_INCOMPATIBLE))
        assertEquals("invalid", projectInstallReason(PackageInstaller.STATUS_FAILURE_INVALID))
        assertEquals("storage", projectInstallReason(PackageInstaller.STATUS_FAILURE_STORAGE))
        assertEquals("aborted", projectInstallReason(PackageInstaller.STATUS_FAILURE_ABORTED))
    }

    @Test
    fun statusesWithoutTheirOwnSemanticsStayUnknown() {
        assertEquals("unknown", projectInstallReason(PackageInstaller.STATUS_FAILURE))
        assertEquals("unknown", projectInstallReason(PackageInstaller.STATUS_FAILURE_TIMEOUT))
        assertEquals("unknown", projectInstallReason(PackageInstaller.STATUS_PENDING_USER_ACTION))
        assertEquals("unknown", projectInstallReason(4242))
    }

    @Test
    fun prechecksNeverFallThroughWithoutTheSourcePermission() {
        assertEquals(ProjectInstallStart.INSTALLED, projectInstallStart(installed = true, canRequestPackageInstalls = false))
        assertEquals(ProjectInstallStart.SOURCE_PERMISSION, projectInstallStart(installed = false, canRequestPackageInstalls = false))
        assertEquals(ProjectInstallStart.PROCEED, projectInstallStart(installed = false, canRequestPackageInstalls = true))
    }

    @Test
    fun aRefusalKeepsTheStableReasonAndTheRawStatusMessage() {
        val refused = ProjectInstallRefused("blocked", "INSTALL_FAILED_USER_RESTRICTED")
        assertEquals("blocked", refused.reason)
        assertEquals("INSTALL_FAILED_USER_RESTRICTED", refused.detail)
        assertTrue(refused.message.orEmpty().contains("blocked"))
        assertTrue(refused.message.orEmpty().contains("INSTALL_FAILED_USER_RESTRICTED"))
    }

    @get:Rule val temporary = TemporaryFolder()

    @Test fun setupFailureAfterCreatingOrOpeningAlwaysReleasesOwnedSession() {
        val operations = mutableListOf<String>()
        val createdOnly = ProjectInstallSessionLifetime { operations.add("abandon $it") }
        createdOnly.created(17)
        createdOnly.dispose()
        createdOnly.dispose()
        val opened = ProjectInstallSessionLifetime { operations.add("abandon $it") }
        opened.created(18)
        opened.opened { operations.add("close 18"); error("fixture close failure") }
        opened.dispose()
        val finished = ProjectInstallSessionLifetime { operations.add("unexpected abandon $it") }
        finished.created(19); finished.opened { operations.add("close 19") }; finished.terminal(); finished.dispose()
        assertEquals(listOf("abandon 17", "close 18", "abandon 18", "close 19"), operations)
    }

    @Test fun sessionAcceptsConfirmationAndTerminalResultsInOrder() = runBlocking {
        val confirmed = PackageInstaller.STATUS_PENDING_USER_ACTION
        val complete = PackageInstaller.STATUS_SUCCESS
        ProjectInstallResults.subscribe(12, "dev.example.fixture").use { status ->
            ProjectInstallResults.deliver(status.token, 12, "dev.example.fixture") { ProjectInstallEvent(confirmed) }
            ProjectInstallResults.deliver(status.token, 12, "dev.example.fixture") { ProjectInstallEvent(complete) }
            assertEquals(confirmed, withTimeout(500) { status.receive() }.status)
            assertEquals(complete, withTimeout(500) { status.receive() }.status)
        }
    }

    @Test fun onlyTheApprovedBytesMayBeHandedOff() {
        val approved = temporary.newFile("fixture.apk").apply { writeText("approved build") }
        val identity = ProjectArtifactIdentity("dev.example.fixture", approved.length(), projectApkSha256(approved), "test-only")
        val copied = ByteArrayOutputStream()
        copyProjectInstallApk(approved, copied, identity)
        assertEquals("approved build", copied.toString("UTF-8"))
        approved.writeText("replaced build")
        assertEquals(identity.bytes, approved.length())
        assertThrows(IllegalStateException::class.java) { copyProjectInstallApk(approved, ByteArrayOutputStream(), identity) }
    }
}
