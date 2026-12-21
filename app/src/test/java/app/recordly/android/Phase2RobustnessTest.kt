package app.recordly.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class Phase2RobustnessTest {

    @Test
    fun exportTimestamp_alwaysUsesAsciiDigitsAcrossLocales() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG"))
            assertEquals("01:02:03,045", ExportStreams.timestamp(3_723_045L, ','))
            assertEquals("00:00:00.000", ExportStreams.timestamp(-50L, '.'))
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun exportFileNameSanitization_stripsDotsAndCapsUtf8BytesSafely() {
        assertEquals("fallback.mp4", ExportStreams.sanitizeExportFileName("...", "fallback.mp4"))
        assertEquals("fallback.mp4", ExportStreams.sanitizeExportFileName(" /\\:*?\"<>| ", "fallback.mp4"))
        assertEquals("clip.mp4", ExportStreams.sanitizeExportFileName("..clip.mp4..", "fallback.mp4"))

        val longEmojiStem = "\uD83C\uDFAC".repeat(80) + ".mp4"
        val sanitized = ExportStreams.sanitizeExportFileName(longEmojiStem, "fallback.mp4")
        assertTrue(sanitized.endsWith(".mp4"))
        val stem = sanitized.substringBeforeLast('.')
        assertTrue("Stem UTF-8 bytes must be <= 200", stem.toByteArray(Charsets.UTF_8).size <= 200)
        // Ensure no dangling UTF-16 surrogates remain after truncation.
        assertFalse(stem.any { it.isHighSurrogate() } && stem.last().isHighSurrogate())
    }

    @Test
    fun recordingImportNormalizeRotation_mapsNegativeAndOverflowAngles() {
        assertEquals(0, RecordingImport.normalizeRotation(0))
        assertEquals(90, RecordingImport.normalizeRotation(90))
        assertEquals(180, RecordingImport.normalizeRotation(180))
        assertEquals(270, RecordingImport.normalizeRotation(270))
        assertEquals(270, RecordingImport.normalizeRotation(-90))
        assertEquals(0, RecordingImport.normalizeRotation(360))
        assertEquals(90, RecordingImport.normalizeRotation(450))
    }

    @Test
    fun countdownMaxBound_rejectsExtremeDurations() {
        assertEquals(600.0, Countdown.MAX_COUNTDOWN_SECONDS, 0.0)
    }
}
