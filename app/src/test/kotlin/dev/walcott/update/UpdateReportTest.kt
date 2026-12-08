package dev.walcott.update

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** What a child tells its parent about its updates (see [reportedUpdateError]). */
class UpdateReportTest {

    private val refused = UpdateErrors.installRefused(2, "INSTALL_FAILED_USER_RESTRICTED: no_install_apps")

    @Test
    fun `a commit reads as installing, not as nothing`() {
        // It used to clear the error, and a refusal that followed was never heard of.
        assertEquals(UpdateErrors.INSTALLING, reportedUpdateError(UpdateCheckOutcome.INSTALL_STARTED, ""))
        assertEquals(UpdateErrors.INSTALLING, reportedUpdateError(UpdateCheckOutcome.INSTALL_STARTED, "download_failed"))
    }

    @Test
    fun `the wait after a failure and an unreachable server are said as themselves`() {
        assertEquals(UpdateErrors.BACKING_OFF, reportedUpdateError(UpdateCheckOutcome.BACKING_OFF, "installing"))
        assertEquals(UpdateErrors.UNREACHABLE, reportedUpdateError(UpdateCheckOutcome.UNREACHABLE, ""))
        assertEquals(UpdateErrors.DOWNLOAD_FAILED, reportedUpdateError(UpdateCheckOutcome.TRANSIENT_FAILURE, ""))
    }

    @Test
    fun `a refusal outlives the quieter checks after it`() {
        assertEquals(refused, reportedUpdateError(UpdateCheckOutcome.BACKING_OFF, refused))
        assertEquals(refused, reportedUpdateError(UpdateCheckOutcome.INSTALL_STARTED, refused))
        assertEquals(refused, reportedUpdateError(UpdateCheckOutcome.BUSY, refused))
    }

    @Test
    fun `and is replaced by anything conclusive`() {
        assertEquals("", reportedUpdateError(UpdateCheckOutcome.UP_TO_DATE, refused))
        assertEquals(UpdateErrors.NO_SPACE, reportedUpdateError(UpdateCheckOutcome.NO_SPACE, refused))
        assertEquals(UpdateErrors.WAITING_PARENT, reportedUpdateError(UpdateCheckOutcome.WAITING_FOR_PARENT, refused))
    }

    @Test
    fun `a confirmation the receiver asked for is not overwritten by the commit that caused it`() {
        // The receiver and the check that committed the session report in no fixed order.
        assertEquals(
            UpdateErrors.PENDING_CONFIRMATION,
            reportedUpdateError(UpdateCheckOutcome.INSTALL_STARTED, UpdateErrors.PENDING_CONFIRMATION),
        )
    }

    @Test
    fun `a refusal carries the status and the platform's message`() {
        assertTrue(UpdateErrors.isInstallRefused(refused))
        assertEquals("INSTALL_FAILED_USER_RESTRICTED: no_install_apps", UpdateErrors.refusalDetail(refused))
        val bare = UpdateErrors.installRefused(7, null)
        assertEquals("install_refused:7", bare)
        assertEquals("7", UpdateErrors.refusalDetail(bare))
        assertFalse(UpdateErrors.isInstallRefused("install_failed"))
    }

    @Test
    fun `a long message is cut to one short line`() {
        val code = UpdateErrors.installRefused(1, "x".repeat(500) + "\nsecond line")
        assertTrue(code.length < 200)
        assertFalse(code.contains('\n'))
    }
}
