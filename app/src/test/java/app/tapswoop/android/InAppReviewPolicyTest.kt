package app.tapswoop.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/** First local-MP4-export in-app review lifecycle, driven without Android. */
class InAppReviewPolicyTest {

    private class FakeClaimStore(
        var claimed: Boolean = false,
        var result: InAppReviewPolicy.ClaimStore.Result? = null,
    ) : InAppReviewPolicy.ClaimStore {
        var attempts = 0

        override fun claimOnce(): InAppReviewPolicy.ClaimStore.Result {
            attempts++
            result?.let { return it }
            if (claimed) return InAppReviewPolicy.ClaimStore.Result.ALREADY_CLAIMED
            claimed = true
            return InAppReviewPolicy.ClaimStore.Result.CLAIMED
        }

        override fun isClaimed(): Boolean = claimed
    }

    private class TokenSequence(vararg tokens: String) {
        private val values = ArrayDeque(tokens.toList())
        var calls = 0
        fun next(): String {
            calls++
            return values.removeFirst()
        }
    }

    // --- Qualification -----------------------------------------------------

    @Test
    fun onlySuccessfulLocalMp4FinalizeQualifies() {
        assertTrue(
            InAppReviewPolicy.isQualifyingLocalMp4(
                finalized = true,
                hasExplicitOutputPath = false,
                savedPath = "/data/exports/Take.mp4",
            ),
        )
        assertTrue(
            InAppReviewPolicy.isQualifyingLocalMp4(
                finalized = true,
                hasExplicitOutputPath = false,
                savedPath = "/data/exports/Take.MP4",
            ),
        )
        // Failed saves, GIFs, smoke/explicit output paths and empty paths never qualify.
        assertFalse(
            InAppReviewPolicy.isQualifyingLocalMp4(true, false, "/data/exports/Take.gif"),
        )
        assertFalse(
            InAppReviewPolicy.isQualifyingLocalMp4(false, false, "/data/exports/Take.mp4"),
        )
        assertFalse(
            InAppReviewPolicy.isQualifyingLocalMp4(true, true, "/data/exports/Take.mp4"),
        )
        assertFalse(InAppReviewPolicy.isQualifyingLocalMp4(true, false, null))
        assertFalse(InAppReviewPolicy.isQualifyingLocalMp4(true, false, ""))
    }

    // --- First request & repeat suppression --------------------------------

    @Test
    fun firstNormalDismissal_claimsOnceBeforeRequesting() {
        val store = FakeClaimStore()
        val policy = InAppReviewPolicy(store) { "token-1" }
        val token = policy.onLocalMp4Published()
        assertEquals("token-1", token)
        assertEquals(
            InAppReviewPolicy.RequestOutcome.REQUESTED,
            policy.consumeForRequest(token!!, eligibleNow = true),
        )
        assertTrue(store.claimed)
        assertEquals(1, store.attempts)

        // A repeated/concurrent call for the consumed token cannot request again.
        assertEquals(
            InAppReviewPolicy.RequestOutcome.NO_PENDING_EXPORT,
            policy.consumeForRequest(token, eligibleNow = true),
        )
        assertEquals(1, store.attempts)
    }

    @Test
    fun repeatSavesAndLaterExportsNeverRequestTwice() {
        val store = FakeClaimStore()
        val tokens = TokenSequence("first", "second")
        val policy = InAppReviewPolicy(store) { tokens.next() }
        val first = policy.onLocalMp4Published()!!
        assertEquals(
            InAppReviewPolicy.RequestOutcome.REQUESTED,
            policy.consumeForRequest(first, eligibleNow = true),
        )

        // Once claimed, another qualifying save gets no review token at all.
        assertNull(policy.onLocalMp4Published())
        assertEquals(1, tokens.calls)
        assertEquals(1, store.attempts)
    }

    @Test
    fun alreadyClaimedInstall_neverRequestsOrMintsAgain() {
        val store = FakeClaimStore(claimed = true)
        val policy = InAppReviewPolicy(store) { "new" }
        assertNull(policy.onLocalMp4Published())
        assertEquals(0, store.attempts)
    }

    @Test
    fun claimFailure_neverRequestsAndConsumesToken() {
        val store = FakeClaimStore(
            result = InAppReviewPolicy.ClaimStore.Result.UNAVAILABLE,
        )
        val policy = InAppReviewPolicy(store) { "token" }
        val token = policy.onLocalMp4Published()!!
        assertEquals(
            InAppReviewPolicy.RequestOutcome.CLAIM_FAILED,
            policy.consumeForRequest(token, eligibleNow = true),
        )
        assertFalse(store.claimed)
        assertEquals(1, store.attempts)
        assertEquals(
            InAppReviewPolicy.RequestOutcome.NO_PENDING_EXPORT,
            policy.consumeForRequest(token, eligibleNow = true),
        )
        // A failed durable claim still settles this process: no re-arm/retry.
        assertNull(policy.onLocalMp4Published())
    }

    @Test
    fun concurrentDismissalsRequestAtMostOnce() {
        val store = FakeClaimStore()
        val policy = InAppReviewPolicy(store) { "token" }
        val token = policy.onLocalMp4Published()!!
        val requested = AtomicInteger(0)
        val start = CountDownLatch(1)
        val threads = (1..8).map {
            Thread {
                start.await()
                if (policy.consumeForRequest(token, eligibleNow = true) ==
                    InAppReviewPolicy.RequestOutcome.REQUESTED
                ) {
                    requested.incrementAndGet()
                }
            }.apply { start() }
        }
        start.countDown()
        threads.forEach { it.join() }
        assertEquals(1, requested.get())
        assertEquals(1, store.attempts)
    }

    // --- Pending while another export happens ------------------------------

    @Test
    fun secondPublicationBeforeDismissal_keepsFirstPendingTokenWithoutMinting() {
        val store = FakeClaimStore()
        val tokens = TokenSequence("first", "second")
        val policy = InAppReviewPolicy(store) { tokens.next() }
        val first = policy.onLocalMp4Published()
        val second = policy.onLocalMp4Published()
        assertEquals("first", first)
        assertEquals(first, second)
        assertEquals(1, tokens.calls)
        assertEquals(
            InAppReviewPolicy.RequestOutcome.REQUESTED,
            policy.consumeForRequest(first!!, eligibleNow = true),
        )
        assertEquals(1, store.attempts)
    }

    @Test
    fun tokenMismatch_doesNotConsumeOrClaim() {
        val store = FakeClaimStore()
        val policy = InAppReviewPolicy(store) { "real" }
        val token = policy.onLocalMp4Published()!!
        assertEquals(
            InAppReviewPolicy.RequestOutcome.TOKEN_MISMATCH,
            policy.consumeForRequest("stale", eligibleNow = true),
        )
        assertFalse(store.claimed)
        assertEquals(
            InAppReviewPolicy.RequestOutcome.REQUESTED,
            policy.consumeForRequest(token, eligibleNow = true),
        )
    }

    // --- Dismissed while leaving / outgoing handoff deferral ---------------

    @Test
    fun dismissalWhileLeaving_defersThenConsumesOnNextFocus() {
        val store = FakeClaimStore()
        val policy = InAppReviewPolicy(store) { "token" }
        val token = policy.onLocalMp4Published()!!
        assertEquals(
            InAppReviewPolicy.RequestOutcome.DEFERRED,
            policy.consumeForRequest(token, eligibleNow = false),
        )
        // Not claimed while backgrounded/outgoing.
        assertFalse(store.claimed)
        assertEquals(0, store.attempts)

        // Still not focused: stays deferred, still no claim.
        assertEquals(
            InAppReviewPolicy.RequestOutcome.DEFERRED,
            policy.flushDeferred(eligibleNow = false),
        )
        assertFalse(store.claimed)

        // Returning focus with no outgoing handoff consumes and claims once.
        assertEquals(
            InAppReviewPolicy.RequestOutcome.REQUESTED,
            policy.flushDeferred(eligibleNow = true),
        )
        assertTrue(store.claimed)
        assertEquals(1, store.attempts)

        // Repeat foreground events never request again.
        assertEquals(
            InAppReviewPolicy.RequestOutcome.NO_PENDING_EXPORT,
            policy.flushDeferred(eligibleNow = true),
        )
        assertEquals(1, store.attempts)
    }

    @Test
    fun outgoingHandoffKeepsFirstPending_laterDismissalRequestsOnce() {
        val store = FakeClaimStore()
        val policy = InAppReviewPolicy(store) { "token" }
        val token = policy.onLocalMp4Published()!!
        // Opening the viewer/share leaves the first result armed; while the
        // outgoing activity is active, eligibility is false.
        // The card is not dismissed yet; another export cannot mint a prompt.
        assertEquals(token, policy.onLocalMp4Published())
        assertFalse(store.claimed)
        // Returning to the app then dismissing normally requests.
        assertEquals(
            InAppReviewPolicy.RequestOutcome.REQUESTED,
            policy.consumeForRequest(token, eligibleNow = true),
        )
        assertTrue(store.claimed)
    }

    @Test
    fun dismissalWhileOutgoing_doesNotPermanentlyDisqualifyExport() {
        val store = FakeClaimStore()
        val policy = InAppReviewPolicy(store) { "token" }
        val token = policy.onLocalMp4Published()!!
        assertEquals(
            InAppReviewPolicy.RequestOutcome.DEFERRED,
            policy.consumeForRequest(token, eligibleNow = false),
        )
        assertFalse(store.claimed)
        assertEquals(
            InAppReviewPolicy.RequestOutcome.REQUESTED,
            policy.flushDeferred(eligibleNow = true),
        )
        assertTrue(store.claimed)
    }

    @Test
    fun deferredRequestBlocksReArmingUntilConsumedOrFailed() {
        val store = FakeClaimStore()
        val tokens = TokenSequence("first", "second")
        val policy = InAppReviewPolicy(store) { tokens.next() }
        val first = policy.onLocalMp4Published()!!
        assertEquals(
            InAppReviewPolicy.RequestOutcome.DEFERRED,
            policy.consumeForRequest(first, eligibleNow = false),
        )
        // Another qualifying export while deferred does not mint/re-arm.
        assertNull(policy.onLocalMp4Published())
        assertEquals(1, tokens.calls)
        // Duplicate dismissal call is ignored while deferred.
        assertEquals(
            InAppReviewPolicy.RequestOutcome.DEFERRED,
            policy.consumeForRequest(first, eligibleNow = true),
        )
        assertFalse(store.claimed)
        assertEquals(
            InAppReviewPolicy.RequestOutcome.REQUESTED,
            policy.flushDeferred(eligibleNow = true),
        )
    }

    @Test
    fun firstDeferredResultSurvivesSecondPublication_andSecondTokenIsNotMinted() {
        val store = FakeClaimStore()
        val tokens = TokenSequence("first", "second")
        val policy = InAppReviewPolicy(store) { tokens.next() }
        val first = policy.onLocalMp4Published()!!
        assertNotEquals("", first)
        // User leaves; no focus yet. The first result is still armed (no
        // dismissal happened), another export occurs.
        assertEquals(first, policy.onLocalMp4Published())
        assertEquals(1, tokens.calls)
        // First card eventually dismissed normally -> single request.
        assertEquals(
            InAppReviewPolicy.RequestOutcome.REQUESTED,
            policy.consumeForRequest(first, eligibleNow = true),
        )
        assertEquals(1, store.attempts)
    }

    // --- Outgoing share/viewer handoff gate --------------------------------

    @Test
    fun outgoingHandoff_resumesThenAllowsFirstResultReview() {
        val gate = OutgoingHandoffGate()
        assertFalse(gate.isPending())
        gate.note()
        assertTrue(gate.isPending())
        // Viewer opens: activity loses focus/pauses.
        assertFalse(gate.onWindowFocus(false))
        gate.onPause()
        assertTrue(gate.isPending())
        // Returning foreground finishes the handoff.
        assertTrue(gate.onResume())
        assertFalse(gate.isPending())

        // The first result stayed armed during the handoff, so dismissing
        // the success card now requests exactly once.
        val store = FakeClaimStore()
        val policy = InAppReviewPolicy(store) { "token" }
        val token = policy.onLocalMp4Published()!!
        assertEquals(
            InAppReviewPolicy.RequestOutcome.REQUESTED,
            policy.consumeForRequest(token, eligibleNow = true),
        )
        assertEquals(1, store.attempts)
    }

    @Test
    fun outgoingHandoff_focusOnlyDialogFinishesOnFocusReturn() {
        val gate = OutgoingHandoffGate()
        gate.note()
        // Share chooser overlays without pausing; focus returns when it closes.
        assertFalse(gate.onWindowFocus(false))
        assertTrue(gate.onWindowFocus(true))
        assertFalse(gate.isPending())
    }

    @Test
    fun outgoingHandoff_staleStartDoesNotBlockReviewForever() {
        val gate = OutgoingHandoffGate()
        val first = gate.note()
        // A newer handoff's generation cannot be expired by the older timer.
        val second = gate.note()
        assertFalse(gate.expireIfStale(first))
        assertTrue(gate.isPending())
        assertTrue(gate.expireIfStale(second))
        assertFalse(gate.isPending())
    }

    @Test
    fun outgoingHandoff_cancelClearsFailedLaunch() {
        val gate = OutgoingHandoffGate()
        gate.note()
        gate.cancel()
        assertFalse(gate.isPending())
    }
}
