package app.tapswoop.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashlyticsInstrumentationTest {

    @Test
    fun crashBreadcrumb_sanitizesAndCapsAt120Chars() {
        val raw = "export_failed /data/user/0/app.tapswoop/files/a.mp4 " +
            "user@example.com https://example.com/token " +
            "x".repeat(200)
        val cleaned = AppAnalytics.crashBreadcrumb(raw)
        assertEquals(120, cleaned.length)
        assertFalse(cleaned.contains("/data/user/"))
        assertFalse(cleaned.contains("user@example.com"))
        assertFalse(cleaned.contains("https://"))
        assertTrue(cleaned.startsWith("export_failed [path] [email] [uri]"))
    }

    @Test
    fun crashBreadcrumb_handlesNullAndBlank() {
        assertEquals("", AppAnalytics.crashBreadcrumb(null))
        assertEquals("", AppAnalytics.crashBreadcrumb("   \n\t"))
        assertEquals("app_open launch=cold", AppAnalytics.crashBreadcrumb("app_open launch=cold"))
    }

    @Test
    fun crashToken_capsAndFallsBackToUnknown() {
        assertEquals("unknown", AppAnalytics.crashToken(null))
        assertEquals("unknown", AppAnalytics.crashToken("   "))
        assertEquals(32, AppAnalytics.crashToken("c".repeat(80)).length)
        assertEquals("webview_renderer_gone", AppAnalytics.crashToken("webview_renderer_gone"))
    }

    @Test
    fun nonFatalMessage_hasCategoryStageAndCappedSanitizedMessage() {
        val message = AppAnalytics.nonFatalMessage(
            category = "webview_renderer_gone",
            stage = "did_crash=true",
            message = "webview_renderer_gone did_crash=true",
        )
        assertEquals("webview_renderer_gone/did_crash=true: webview_renderer_gone did_crash=true", message)

        val longMessage = AppAnalytics.nonFatalMessage(
            category = "c".repeat(80),
            stage = "s".repeat(80),
            message = "m".repeat(300),
        )
        // 32 (category) + 1 + 32 (stage) + 2 + 120 (message)
        assertEquals(187, longMessage.length)
        assertTrue(longMessage.startsWith("c".repeat(32) + "/" + "s".repeat(32) + ": mmm"))
    }

    @Test
    fun nonFatalMessage_stripsSensitiveDataAndDefaultsBlanks() {
        val message = AppAnalytics.nonFatalMessage(
            category = " ",
            stage = "",
            message = "failed at /data/user/0/app/a.mp4 for user@example.com",
        )
        assertEquals("unknown/unknown: failed at [path] for [email]", message)
    }
}
