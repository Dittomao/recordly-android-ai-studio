package app.recordly.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
    fun sanitize_stripsWindowsPathsPhonesHandlesAndSecrets() {
        val raw = "call +1 (555) 123-4567 or 555.987.6543 about " +
            "C:\\Users\\neeru\\Videos\\take.mp4 and D:/media/clip.mp4 " +
            "thanks @neeru_dev api_key=AIzaSyBSEAR2ltdjeWnSvf_K7u3_V6fIoS6jXok " +
            "token=hunter2secret bare 123456789012"
        val cleaned = AppAnalytics.sanitize(raw, 400)
        assertFalse("windows path leaked: $cleaned", cleaned.contains("neeru\\Videos"))
        assertFalse("forward windows path leaked: $cleaned", cleaned.contains("D:/media"))
        assertFalse("username leaked: $cleaned", cleaned.contains("Users\\neeru"))
        assertFalse("phone leaked: $cleaned", cleaned.contains("555"))
        assertFalse("phone leaked: $cleaned", cleaned.contains("987"))
        assertFalse("bare digit run leaked: $cleaned", cleaned.contains("123456789012"))
        assertFalse("handle leaked: $cleaned", cleaned.contains("@neeru_dev"))
        assertFalse("AIza key leaked: $cleaned", cleaned.contains("AIzaSy"))
        assertFalse("labelled secret leaked: $cleaned", cleaned.contains("hunter2secret"))
        assertTrue(cleaned.contains("[path]"))
        assertTrue(cleaned.contains("[phone]"))
        assertTrue(cleaned.contains("[handle]"))
        assertTrue(cleaned.contains("[token]") || cleaned.contains("[redacted]"))
    }

    @Test
    fun sanitize_keepsShortCountsDimensionsAndOrdinaryWords() {
        val cleaned = AppAnalytics.sanitize("exported 60 fps at 1920x1080 in 12 seconds quality mode", 200)
        assertTrue(cleaned.contains("60"))
        assertTrue(cleaned.contains("1920x1080"))
        assertTrue(cleaned.contains("quality"))
    }

    @Test
    fun sanitizedThrowable_preservesStackTraceWithoutLeakingMessageOrCause() {
        val cause = IllegalStateException("cause with secret@example.com at /data/user/0/x")
        val raw = RuntimeException("boom for user@example.com at C:\\Users\\neeru\\take.mp4", cause)
        val safe = AppAnalytics.sanitizedThrowable(raw, "runtime/export: [redacted]")

        assertEquals("runtime/export: [redacted]", safe.message)
        assertFalse(safe.message!!.contains("example.com"))
        assertFalse(safe.message!!.contains("C:\\"))
        assertEquals(null, safe.cause)
        // Frames point at the real failure site, unchanged.
        assertEquals(raw.stackTrace.size, safe.stackTrace.size)
        assertEquals(raw.stackTrace.first().className, safe.stackTrace.first().className)
        assertEquals(raw.stackTrace.first().methodName, safe.stackTrace.first().methodName)
        assertEquals(raw.stackTrace.first().lineNumber, safe.stackTrace.first().lineNumber)

        val synthesized = AppAnalytics.sanitizedThrowable(null, "runtime/export: unknown")
        assertEquals("runtime/export: unknown", synthesized.message)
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
