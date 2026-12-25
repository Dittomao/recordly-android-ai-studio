package app.recordly.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountDeletionTest {
    @Test
    fun mapsFirebaseAuthErrorsToStableBridgeCodes() {
        assertEquals("network", AccountDeletion.failureCodeFor("ERROR_NETWORK_REQUEST_FAILED"))
        assertEquals("network", AccountDeletion.failureCodeFor("ERROR_TOO_MANY_REQUESTS"))
        assertEquals("wrongaccount", AccountDeletion.failureCodeFor("ERROR_USER_MISMATCH"))
        assertEquals("reauth-failed", AccountDeletion.failureCodeFor("ERROR_REQUIRES_RECENT_LOGIN"))
        assertEquals("reauth-failed", AccountDeletion.failureCodeFor("ERROR_USER_DISABLED"))
        assertEquals("reauth-failed", AccountDeletion.failureCodeFor("ERROR_INVALID_USER_TOKEN"))
        assertEquals("failed", AccountDeletion.failureCodeFor("ERROR_UNKNOWN"))
        assertEquals("failed", AccountDeletion.failureCodeFor(null))
    }

    @Test
    fun feedbackCleanupOnlySucceedsWhenEveryDocumentWasRemoved() {
        assertTrue(AccountDeletion.FeedbackCleanup(deleted = 3, failed = 0, performed = true).ok)
        assertTrue(AccountDeletion.FeedbackCleanup(deleted = 0, failed = 0, performed = true).ok)
        assertFalse(AccountDeletion.FeedbackCleanup(deleted = 2, failed = 1, performed = true).ok)
        assertFalse(AccountDeletion.FeedbackCleanup(deleted = 0, failed = 0, performed = false).ok)
        assertFalse(
            AccountDeletion.FeedbackCleanup(
                deleted = 1,
                failed = 0,
                performed = true,
                errorCode = "feedback-failed",
            ).ok,
        )
    }
}
