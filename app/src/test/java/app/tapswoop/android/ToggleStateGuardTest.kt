package app.tapswoop.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the YouTube watch-page hydration burst that
 * [ToggleStateGuard] rejects: `Like`/`Dislike` emit control-state events
 * ~0.8 s after open with zero user input. Times are uptime milliseconds.
 */
class ToggleStateGuardTest {

    private val scope = "com.google.android.youtube"

    @Test
    fun firstSightingOfLikeReturnsFalseAsBaselineOnly() {
        val guard = ToggleStateGuard()

        assertFalse(guard.shouldAcceptToggle(1_000L, scope, "Like", checked = false))
    }

    @Test
    fun firstSightingOfDislike300MsLaterReturnsFalse() {
        val guard = ToggleStateGuard()

        assertFalse(guard.shouldAcceptToggle(1_000L, scope, "Like", checked = false))
        // 300 ms later, outside the 180 ms burst window: still only a baseline.
        assertFalse(guard.shouldAcceptToggle(1_300L, scope, "Dislike", checked = false))
    }

    @Test
    fun unchangedCheckedUpdatesReturnFalse() {
        val guard = ToggleStateGuard()

        assertFalse(guard.shouldAcceptToggle(1_000L, scope, "Like", checked = false))
        // "3.1K likes" -> "3.2K likes" text refresh keeps the same checked state.
        assertFalse(guard.shouldAcceptToggle(1_200L, scope, "Like", checked = false))
        assertFalse(guard.shouldAcceptToggle(5_000L, scope, "Like", checked = false))
    }

    @Test
    fun multiControlHydrationBurstReturnsFalseEvenWithFlipAndUpdatesBaselines() {
        val guard = ToggleStateGuard()

        // Like hydrates first and becomes the baseline.
        assertFalse(guard.shouldAcceptToggle(10_000L, scope, "Like", checked = false))
        // Dislike hydrates 50 ms later: two distinct controls inside the burst window.
        assertFalse(guard.shouldAcceptToggle(10_050L, scope, "Dislike", checked = false))
        // A Like "flip" 100 ms after the first sighting is still part of the
        // burst: rejected, yet its state becomes the new Like baseline.
        assertFalse(guard.shouldAcceptToggle(10_100L, scope, "Like", checked = true))

        // Outside the burst window, a real Dislike flip is accepted against the
        // baseline captured during the burst.
        assertTrue(guard.shouldAcceptToggle(10_281L, scope, "Dislike", checked = true))
        // And Like's burst-flipped baseline (true) is live too: flipping back is real.
        assertTrue(guard.shouldAcceptToggle(10_600L, scope, "Like", checked = false))
    }

    @Test
    fun genuineSingleControlFlipOutsideBurstReturnsTrue() {
        val guard = ToggleStateGuard()

        assertFalse(guard.shouldAcceptToggle(1_000L, scope, "Like", checked = false))
        // User taps Like 500 ms later: single control, outside the burst window.
        assertTrue(guard.shouldAcceptToggle(1_500L, scope, "Like", checked = true))
        // The accepted flip becomes the new baseline; a same-state refresh is ignored.
        assertFalse(guard.shouldAcceptToggle(2_000L, scope, "Like", checked = true))
        // Tapping again (unlike) is another genuine flip.
        assertTrue(guard.shouldAcceptToggle(2_500L, scope, "Like", checked = false))
    }

    @Test
    fun clearResetsBaselinesSoNextSessionFirstEventIsNotAFlip() {
        val guard = ToggleStateGuard()

        assertFalse(guard.shouldAcceptToggle(1_000L, scope, "Like", checked = false))
        assertFalse(guard.shouldAcceptToggle(1_050L, scope, "Dislike", checked = false))

        guard.clear()

        // Next session: first sightings are baselines even when their state
        // differs from the pre-clear baseline.
        assertFalse(guard.shouldAcceptToggle(1_100L, scope, "Like", checked = true))
        // Pre-clear recent events were cleared too, so this is not a burst.
        assertFalse(guard.shouldAcceptToggle(1_120L, scope, "Dislike", checked = true))
        // Baselines were recorded fresh by those first sightings.
        assertTrue(guard.shouldAcceptToggle(1_500L, scope, "Like", checked = false))
    }

    @Test
    fun ttlEvictionRemovesStaleEntriesCleanly() {
        val guard = ToggleStateGuard()
        val ttl = ToggleStateGuard.ENTRY_TTL_MS

        // Baseline recorded at t = 0.
        assertFalse(guard.shouldAcceptToggle(0L, scope, "Like", checked = false))
        // Exactly at the TTL boundary the entry is still live: a flip is accepted.
        assertTrue(guard.shouldAcceptToggle(ttl, scope, "Like", checked = true))
        // One millisecond past TTL from the refreshed baseline, the entry is
        // evicted: a differing state is treated as a fresh baseline, never a flip.
        assertFalse(guard.shouldAcceptToggle(ttl + ttl + 1L, scope, "Like", checked = false))
        // The fresh baseline recorded above is live for a later genuine flip.
        assertTrue(guard.shouldAcceptToggle(ttl + ttl + 501L, scope, "Like", checked = true))
    }

    @Test
    fun burstWindowBoundaryIsInclusiveAndExpiresAfterWindow() {
        val guard = ToggleStateGuard()
        val burstWindow = ToggleStateGuard.BURST_WINDOW_MS

        assertFalse(guard.shouldAcceptToggle(1_000L, scope, "Like", checked = false))
        // Exactly at the burst boundary, Dislike is still part of the burst.
        assertFalse(guard.shouldAcceptToggle(1_000L + burstWindow, scope, "Dislike", checked = false))
        // One millisecond after the window, a Like flip is a real single-control change.
        assertTrue(
            guard.shouldAcceptToggle(1_000L + burstWindow + 181L, scope, "Like", checked = true),
        )
    }
}
