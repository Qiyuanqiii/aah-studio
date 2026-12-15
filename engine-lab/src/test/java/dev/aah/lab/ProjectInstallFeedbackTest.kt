package dev.aah.lab

import android.content.pm.PackageInstaller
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
}
