package app.recordly.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AppAnalyticsTest {

    @Test
    fun sanitize_stripsPathsEmailsUrisAndControlChars() {
        val raw = "Failed reading /data/user/0/app.tapswoop/files/a.mp4 for user@example.com from https://example.com/tok?a=1\n\tcontent://media/external/video/9"
        val cleaned = AppAnalytics.sanitize(raw, 200)
        assertFalse(cleaned.contains("/data/user/"))
        assertFalse(cleaned.contains("user@example.com"))
        assertFalse(cleaned.contains("https://"))
        assertFalse(cleaned.contains("content://"))
        assertFalse(cleaned.contains("\n"))
        assertFalse(cleaned.contains("\t"))
    }

    @Test
    fun sanitize_respectsMaxLength() {
        val longText = "a".repeat(150)
        assertEquals(36, AppAnalytics.sanitize(longText, 36).length)
    }

    @Test
    fun formatAcquisitionUserProperty_handlesStandardAndOther() {
        assertEquals("reddit", AppAnalytics.formatAcquisitionUserProperty("reddit", "ignored"))
        assertEquals("other", AppAnalytics.formatAcquisitionUserProperty("other", "   "))
        assertEquals("other:Tech newsletter", AppAnalytics.formatAcquisitionUserProperty("other", "Tech newsletter"))
        assertEquals(36, AppAnalytics.formatAcquisitionUserProperty("other", "x".repeat(80)).length)
    }

    @Test
    fun bucketCount_matchesExpectedRanges() {
        assertEquals("0", AppAnalytics.bucketCount(0))
        assertEquals("1", AppAnalytics.bucketCount(1))
        assertEquals("2-4", AppAnalytics.bucketCount(2))
        assertEquals("2-4", AppAnalytics.bucketCount(4))
        assertEquals("5-9", AppAnalytics.bucketCount(5))
        assertEquals("10-24", AppAnalytics.bucketCount(18))
        assertEquals("25-49", AppAnalytics.bucketCount(40))
        assertEquals("50+", AppAnalytics.bucketCount(50))
    }

    @Test
    fun roundToTwoDecimals_guardsNonFinite() {
        assertEquals(1.23, AppAnalytics.roundToTwoDecimals(1.234), 0.0001)
        assertEquals(0.0, AppAnalytics.roundToTwoDecimals(Double.NaN), 0.0)
        assertEquals(0.0, AppAnalytics.roundToTwoDecimals(Double.POSITIVE_INFINITY), 0.0)
    }

    @Test
    fun classifyFailureCategory_identifiesCompatibilityErrors() {
        assertEquals("codec", AppAnalytics.classifyFailureCategory("capture", "MediaCodec failed to configure"))
        assertEquals("projection", AppAnalytics.classifyFailureCategory("start", "createVirtualDisplay returned null"))
        assertEquals("storage", AppAnalytics.classifyFailureCategory("export", "ENOSPC no space left"))
        assertEquals("abi_unsupported", AppAnalytics.classifyFailureCategory("captions", "unsatisfied link", UnsatisfiedLinkError("x86")))
        assertEquals("memory", AppAnalytics.classifyFailureCategory("captions", "boom", OutOfMemoryError()))
        assertEquals("camera", AppAnalytics.classifyFailureCategory("join", "webcam recorder died"))
        assertEquals("runtime", AppAnalytics.classifyFailureCategory("other", "unexpected state"))
    }
}
