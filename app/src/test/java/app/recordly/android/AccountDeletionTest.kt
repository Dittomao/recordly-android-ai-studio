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
    fun feedbackDeletesAreChunkedIntoFirestoreBatchSizedGroups() {
        assertEquals(emptyList<Int>(), AccountDeletion.batchSizes(0))
        assertEquals(listOf(1), AccountDeletion.batchSizes(1))
        assertEquals(listOf(500), AccountDeletion.batchSizes(500))
        assertEquals(listOf(500, 1), AccountDeletion.batchSizes(501))
        assertEquals(listOf(500, 500, 200), AccountDeletion.batchSizes(1200))
        // No batch ever exceeds Firestore's 500-operation limit.
        assertTrue(AccountDeletion.batchSizes(10_001).all { it in 1..500 })
        assertEquals(10_001, AccountDeletion.batchSizes(10_001).sum())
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
