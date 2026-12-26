package app.tapswoop.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Covers the pure-string halves of [FeedbackService]: the bug-report
 * redaction applied natively before storage, and source normalization.
 * `org.json` is stubbed in local unit tests, so the JSON-walking parts of
 * `cleanBugReport` (parse, recursive redaction, size fitting) are exercised
 * by the string-level redactor they all funnel through.
 */
class FeedbackServiceTest {

    @Test
    fun redactsAndroidPrivatePaths() {
        assertEquals(
            "failed at [path] now",
            FeedbackService.redactBugReportText(
                "failed at /data/user/0/app.tapswoop.android/files/x.tapswoop.json now",
            ),
        )
        assertEquals(
            "see [path]",
            FeedbackService.redactBugReportText("see /data/data/app.tapswoop.android/cache/y.png"),
        )
        assertEquals(
            "saved to [path] ok",
            FeedbackService.redactBugReportText("saved to /storage/emulated/0/Movies/TapSwoop/z.mp4 ok"),
        )
        assertEquals(
            "picked [path] today",
            FeedbackService.redactBugReportText("picked /sdcard/DCIM/w.jpg today"),
        )
    }

    @Test
    fun redactsContentUris() {
        assertEquals(
            "uri [uri] here",
            FeedbackService.redactBugReportText("uri content://media/external/images/media/42 here"),
        )
        assertEquals(
            "[uri]",
            FeedbackService.redactBugReportText("content://com.android.providers.media.documents/document/image%3A42"),
        )
    }

    @Test
    fun redactsBareGoogleApiKeys() {
        val key = "AIza" + "Ab0123456789-_".repeat(3).take(35)
        assertEquals(39, key.length)
        assertEquals(
            "request failed with key [redacted-api-key] in header",
            FeedbackService.redactBugReportText("request failed with key $key in header"),
        )
        // A short AIza-prefixed fragment is not a key and stays untouched.
        assertEquals("AIzaShort", FeedbackService.redactBugReportText("AIzaShort"))
    }

    @Test
    fun leavesOrdinaryDiagnosticsTextAlone() {
        val text = "export failed stage=encode_pipeline_model=software fps=60 samples=3"
        assertEquals(text, FeedbackService.redactBugReportText(text))
        // A lone slash or a relative path is not an Android-private location.
        assertEquals("a/b/c", FeedbackService.redactBugReportText("a/b/c"))
    }

    @Test
    fun normalizeSourceAllowlistDefaultsToSettings() {
        assertEquals("settings", FeedbackService.normalizeSource("settings"))
        assertEquals("first_export_popup", FeedbackService.normalizeSource(" First_Export_Popup "))
        assertEquals("settings", FeedbackService.normalizeSource("account-menu"))
        assertEquals("settings", FeedbackService.normalizeSource(""))
        assertEquals("settings", FeedbackService.normalizeSource(null))
    }

    @Test
    fun redactionIsIdempotent() {
        val once = FeedbackService.redactBugReportText(
            "x /data/user/0/pkg/f.txt content://media/1 AIza" + "A".repeat(35),
        )
        assertEquals(once, FeedbackService.redactBugReportText(once))
        assertFalse(once.contains("/data/"))
        assertTrue(once.contains("[redacted-api-key]"))
    }
}
