package es.makensi.android.walcott.update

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
        assertEquals(refused, reportedUpdateError(UpdateCheckOutcome.UNREACHABLE, refused))
        assertEquals(refused, reportedUpdateError(UpdateCheckOutcome.TRANSIENT_FAILURE, refused))
    }

    @Test
    fun `and is replaced by anything conclusive`() {
        assertEquals("", reportedUpdateError(UpdateCheckOutcome.UP_TO_DATE, refused))
        assertEquals(UpdateErrors.NO_SPACE, reportedUpdateError(UpdateCheckOutcome.NO_SPACE, refused))
        assertEquals(UpdateErrors.INSTALL_FAILED, reportedUpdateError(UpdateCheckOutcome.INSTALL_FAILURE, refused))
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

    @Test
    fun `an older parent is sent the codes it already has words for`() {
        val old = 169
        assertEquals("", UpdateErrors.forParent(UpdateErrors.INSTALLING, old))
        assertEquals("", UpdateErrors.forParent(UpdateErrors.PENDING_CONFIRMATION, old))
        assertEquals(UpdateErrors.DOWNLOAD_FAILED, UpdateErrors.forParent(UpdateErrors.BACKING_OFF, old))
        assertEquals(UpdateErrors.DOWNLOAD_FAILED, UpdateErrors.forParent(UpdateErrors.UNREACHABLE, 0))
        assertEquals(UpdateErrors.INSTALL_FAILED, UpdateErrors.forParent(refused, old))
        assertEquals(UpdateErrors.WAITING_WIFI, UpdateErrors.forParent(UpdateErrors.WAITING_WIFI, old))
        // From 170 every code goes as it is.
        assertEquals(refused, UpdateErrors.forParent(refused, 170))
        assertEquals(UpdateErrors.INSTALLING, UpdateErrors.forParent(UpdateErrors.INSTALLING, 171))
    }
}
