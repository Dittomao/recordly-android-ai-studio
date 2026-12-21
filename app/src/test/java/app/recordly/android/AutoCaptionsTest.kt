package app.recordly.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AutoCaptionsTest {

    @Test
    fun modelSpecFor_defaultsToWhisperBaseAndMapsWhisperSmall() {
        val defaultSpec = modelSpecFor(null)
        assertEquals("whisper-base", defaultSpec.id)
        assertEquals("ggml-base-q5_1.bin", defaultSpec.fileName)
        assertEquals(59_707_625L, defaultSpec.expectedBytes)

        val unknownSpec = modelSpecFor("parakeet-v3")
        assertEquals("whisper-base", unknownSpec.id)

        val smallSpec = modelSpecFor("whisper-small")
        assertEquals("whisper-small", smallSpec.id)
        assertEquals("ggml-small-q5_1.bin", smallSpec.fileName)
        assertEquals(190_085_487L, smallSpec.expectedBytes)
    }

    @Test
    fun buildCuesFromSegments_filtersNoiseAndSplitsLongLinesWithWordTimestamps() {
        val segments = listOf(
            Triple(0L, 1_000L, "[BLANK_AUDIO] ♪ [MUSIC]"),
            Triple(
                500L,
                5_500L,
                "Hello world, this is a completely offline multilingual caption test running right on your phone.",
            ),
            Triple(5_200L, 7_000L, "(applause) Works smoothly!"),
        )

        val cues = buildCuesFromSegments(segments, maxCueChars = 32)
        assertTrue("Expected multiple split cues", cues.size >= 3)

        var prevEnd = 0L
        cues.forEachIndexed { idx, cue ->
            assertEquals("cap-${idx + 1}", cue.id)
            assertTrue("Cue text should not be blank", cue.text.isNotBlank())
            assertTrue("Cue should not contain noise tags: ${cue.text}", !cue.text.contains("BLANK_AUDIO"))
            assertTrue("Cue should not contain music tags: ${cue.text}", !cue.text.contains("MUSIC"))
            assertTrue("Cue should not contain applause tags: ${cue.text}", !cue.text.contains("applause"))
            assertTrue("Cue length should respect limit: ${cue.text}", cue.text.length <= 32)
            assertTrue("Cue start must be monotonic", cue.startMs >= prevEnd)
            assertTrue("Cue end must exceed start", cue.endMs > cue.startMs)
            assertTrue("Cue must include word timestamps", cue.words.isNotEmpty())

            var wordPrev = cue.startMs
            for (word in cue.words) {
                assertTrue("Word start must be monotonic", word.startMs >= wordPrev)
                assertTrue("Word end must exceed start", word.endMs > word.startMs)
                wordPrev = word.endMs
            }
            assertEquals(cue.endMs, cue.words.last().endMs)
            assertEquals(cue.text, cue.words.joinToString(" ") { it.text })
            prevEnd = cue.endMs
        }
    }

    @Test
    fun resampleMonoPcm16_downmixesStereo48kToMono16k() {
        val frames48k = 480
        val stereo = ShortArray(frames48k * 2)
        for (i in 0 until frames48k) {
            stereo[i * 2] = 10_000
            stereo[i * 2 + 1] = 2_000
        }

        val mono16k = resampleMonoPcm16(
            samples = stereo,
            inputRate = 48_000,
            channelCount = 2,
            outputRate = 16_000,
        )

        assertEquals(160, mono16k.size)
        for (sample in mono16k) {
            assertEquals(6_000.toShort(), sample)
        }
        assertEquals(0, resampleMonoPcm16(ShortArray(0), 48_000, 2).size)
    }

    @Test
    fun writeWavHeader_writesValidRiffPcmHeader() {
        val dataBytes = 32_000L
        val header = writeWavHeader(
            dataSizeBytes = dataBytes,
            sampleRate = 16_000,
            channels = 1,
            bitsPerSample = 16,
        )

        assertEquals(44, header.size)
        assertEquals("RIFF", String(header, 0, 4))
        assertEquals("WAVE", String(header, 8, 4))
        assertEquals("fmt ", String(header, 12, 4))
        assertEquals("data", String(header, 36, 4))

        val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + dataBytes.toInt(), bb.getInt(4))
        assertEquals(16, bb.getInt(16))
        assertEquals(1.toShort(), bb.getShort(20)) // PCM format tag
        assertEquals(1.toShort(), bb.getShort(22)) // mono
        assertEquals(16_000, bb.getInt(24)) // sample rate
        assertEquals(32_000, bb.getInt(28)) // byte rate
        assertEquals(2.toShort(), bb.getShort(32)) // block align
        assertEquals(16.toShort(), bb.getShort(34)) // bits per sample
        assertEquals(dataBytes.toInt(), bb.getInt(40))
    }

    @Test
    fun mixPcm16Frame_sumsAndSaturatesWithoutOverflow() {
        assertEquals(3000.toShort(), mixPcm16Frame(1000, 2000))
        assertEquals(Short.MAX_VALUE, mixPcm16Frame(25_000, 20_000))
        assertEquals(Short.MIN_VALUE, mixPcm16Frame(-25_000, -20_000))
    }

    @Test
    fun webcamSampleIndexForOutputFrame_handlesOffsetRangesAndLoop() {
        val sr = 16_000
        val wcLen = 32_000L // 2s webcam clip

        // Positive offset (+500ms = 8000 frames): silent before 8000, frame 0 at 8000.
        assertEquals(-1L, webcamSampleIndexForOutputFrame(7_999L, sr, wcLen, 500L, false, emptyList()))
        assertEquals(0L, webcamSampleIndexForOutputFrame(8_000L, sr, wcLen, 500L, false, emptyList()))
        assertEquals(31_999L, webcamSampleIndexForOutputFrame(39_999L, sr, wcLen, 500L, false, emptyList()))
        assertEquals(-1L, webcamSampleIndexForOutputFrame(40_000L, sr, wcLen, 500L, false, emptyList()))

        // Looping wraps cleanly past webcam duration.
        assertEquals(0L, webcamSampleIndexForOutputFrame(40_000L, sr, wcLen, 500L, true, emptyList()))
        assertEquals(1_000L, webcamSampleIndexForOutputFrame(41_000L, sr, wcLen, 500L, true, emptyList()))

        // Negative offset (-500ms): starts 500ms into webcam clip.
        assertEquals(8_000L, webcamSampleIndexForOutputFrame(0L, sr, wcLen, -500L, false, emptyList()))

        // Visible ranges mask out audio outside [1000ms, 1500ms).
        val ranges = listOf(1_000L to 1_500L)
        assertEquals(-1L, webcamSampleIndexForOutputFrame(15_999L, sr, wcLen, 0L, false, ranges))
        assertEquals(16_000L, webcamSampleIndexForOutputFrame(16_000L, sr, wcLen, 0L, false, ranges))
        assertEquals(-1L, webcamSampleIndexForOutputFrame(24_000L, sr, wcLen, 0L, false, ranges))
    }

    @Test
    fun parseVisibleRanges_ignoresInvalidEntries() {
        val parsed = parseVisibleRanges(
            listOf(
                500.0 to 2500.0,
                3000.0 to 1000.0, // reversed
                Double.NaN to 1000.0,
                -100.0 to 400.0,
            ),
        )
        assertEquals(listOf(500L to 2500L, 0L to 400L), parsed)
    }

    @Test
    fun buildCaptionWavFromPcmSources_usesWebcamFallbackWhenScreenSilent() {
        val dir = java.nio.file.Files.createTempDirectory("cap-test").toFile()
        try {
            val wcPcm = java.io.File(dir, "wc.pcm")
            val wav = java.io.File(dir, "out.wav")
            val samples = ShortArray(16_000) { 1234 }
            val buf = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            buf.asShortBuffer().put(samples)
            wcPcm.writeBytes(buf.array())

            val written = buildCaptionWavFromPcmSources(
                screenPcmFile = null,
                screenBytes = 0L,
                webcamPcmFile = wcPcm,
                webcamBytes = samples.size * 2L,
                outputWavFile = wav,
                videoDurationMs = 2_000L,
                webcamTimeOffsetMs = 500L,
                webcamLoop = false,
                webcamVisibleRanges = emptyList(),
            )

            assertEquals(2_000L * 16L * 2L, written) // 2s @ 16kHz 16-bit mono
            val outBytes = wav.readBytes()
            val outShorts = ByteBuffer.wrap(outBytes, 44, outBytes.size - 44)
                .order(ByteOrder.LITTLE_ENDIAN)
                .asShortBuffer()
            assertEquals(0.toShort(), outShorts.get(0))       // before 500ms offset
            assertEquals(1234.toShort(), outShorts.get(8_000)) // at 500ms offset
            assertEquals(0.toShort(), outShorts.get(24_000))   // after 1s webcam clip ends
        } finally {
            dir.deleteRecursively()
        }
    }
}
