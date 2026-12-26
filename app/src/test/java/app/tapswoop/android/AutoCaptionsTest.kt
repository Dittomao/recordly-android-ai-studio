package app.tapswoop.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
    fun canonicalCaptionModelId_mapsParakeetUnknownAndBlankToWhisperBase() {
        assertEquals("whisper-base", canonicalCaptionModelId(null))
        assertEquals("whisper-base", canonicalCaptionModelId(""))
        assertEquals("whisper-base", canonicalCaptionModelId("  "))
        assertEquals("whisper-base", canonicalCaptionModelId("parakeet-v3"))
        assertEquals("whisper-base", canonicalCaptionModelId("whisper-base"))
        assertEquals("whisper-small", canonicalCaptionModelId("whisper-small"))
        assertEquals("whisper-small", canonicalCaptionModelId(" whisper-small "))
        assertEquals("whisper-small", canonicalCaptionModelId("WHISPER-SMALL"))
    }

    @Test
    fun modelCatalog_pinsRevisionAndSha256Digests() {
        val base = modelSpecFor("whisper-base")
        val small = modelSpecFor("whisper-small")
        assertEquals(AutoCaptions.MODEL_REVISION, "5359861c739e955e79d9a303bcbc70fb988958b1")
        assertTrue(base.downloadUrl.contains("/resolve/${AutoCaptions.MODEL_REVISION}/"))
        assertTrue(small.downloadUrl.contains("/resolve/${AutoCaptions.MODEL_REVISION}/"))
        assertEquals("422f1ae452ade6f30a004d7e5c6a43195e4433bc370bf23fac9cc591f01a8898", base.sha256)
        assertEquals("ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb", small.sha256)
        assertEquals(64, base.sha256.length)
        assertEquals(64, small.sha256.length)
    }

    @Test
    fun sha256Hex_matchesKnownVector() {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        digest.update("abc".toByteArray(Charsets.UTF_8))
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            sha256Hex(digest),
        )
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

    @Test
    fun buildCuesFromSegments_splitsLongCjkAndNoSpaceRunsWithoutInsertingSpaces() {
        val longCjk = "こんにちは世界これはとても長い日本語の字幕テストです画面からはみ出さないように分割します"
        val cues = buildCuesFromSegments(
            listOf(Triple(0L, 4_000L, longCjk)),
            maxCueChars = 16,
        )
        assertTrue("Expected CJK sentence to split into multiple cues", cues.size >= 3)
        cues.forEach { cue ->
            assertTrue("CJK cue should stay within limit: ${cue.text}", cue.text.codePointCount(0, cue.text.length) <= 16)
            assertTrue("CJK cue should not contain artificial spaces: ${cue.text}", !cue.text.contains(' '))
            assertTrue("CJK tokens should have leadingSpace=false", cue.words.all { !it.leadingSpace })
        }
        assertEquals(longCjk, cues.joinToString("") { it.text })

        // Mixed English + CJK keeps spaces between Latin words.
        val mixed = buildCuesFromSegments(listOf(Triple(0L, 2_000L, "Hello world test")))
        assertEquals(1, mixed.size)
        assertEquals("Hello world test", mixed[0].text)
        assertEquals(listOf(false, true, true), mixed[0].words.map { it.leadingSpace })
    }

    @Test
    fun decodePcmToShortArray_decodes8Bit16Bit24Bit32BitAndFloatSafely() {
        // 8-bit unsigned PCM: 128 = 0, 255 = +32512, 0 = -32768
        val pcm8 = ByteBuffer.wrap(byteArrayOf(128.toByte(), 255.toByte(), 0.toByte()))
        val out8 = AudioToWavDecoder.decodePcmToShortArray(pcm8, 3, android.media.AudioFormat.ENCODING_PCM_8BIT)
        assertEquals(0.toShort(), out8[0])
        assertEquals(32512.toShort(), out8[1])
        assertEquals((-32768).toShort(), out8[2])

        // 16-bit signed LE PCM
        val pcm16 = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putShort(1234).putShort(-5678).apply { flip() }
        val out16 = AudioToWavDecoder.decodePcmToShortArray(pcm16, 4, android.media.AudioFormat.ENCODING_PCM_16BIT)
        assertEquals(1234.toShort(), out16[0])
        assertEquals((-5678).toShort(), out16[1])

        // 24-bit signed LE packed PCM: +0x400000 -> +0x4000 (16384), -0x200000 -> -0x2000 (-8192)
        val pcm24 = ByteBuffer.wrap(byteArrayOf(0x00, 0x00, 0x40, 0x00, 0x00, 0xE0.toByte()))
        val out24 = AudioToWavDecoder.decodePcmToShortArray(pcm24, 6, android.media.AudioFormat.ENCODING_PCM_24BIT_PACKED)
        assertEquals(0x4000.toShort(), out24[0])
        assertEquals((-0x2000).toShort(), out24[1])

        // 32-bit signed LE PCM
        val pcm32 = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x12340000)
            .putInt(-0x10000000)
            .apply { flip() }
        val out32 = AudioToWavDecoder.decodePcmToShortArray(pcm32, 8, android.media.AudioFormat.ENCODING_PCM_32BIT)
        assertEquals(0x1234.toShort(), out32[0])
        assertEquals((-0x1000).toShort(), out32[1])

        // Float PCM including NaN and Infinity
        val pcmF = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putFloat(0.5f)
            .putFloat(Float.NaN)
            .putFloat(Float.POSITIVE_INFINITY)
            .putFloat(-2.0f)
            .apply { flip() }
        val outF = AudioToWavDecoder.decodePcmToShortArray(pcmF, 16, android.media.AudioFormat.ENCODING_PCM_FLOAT)
        assertEquals(16384.toShort(), outF[0])
        assertEquals(0.toShort(), outF[1])
        assertEquals(0.toShort(), outF[2])
        assertEquals((-32767).toShort(), outF[3])
    }

    @Test
    fun pinnedModelNamesResolveOnlyForCatalogArtifacts() {
        assertEquals(
            AutoCaptions.WHISPER_BASE,
            pinnedSpecForFileName("ggml-base-q5_1.bin"),
        )
        assertEquals(
            AutoCaptions.WHISPER_SMALL,
            pinnedSpecForFileName("ggml-small-q5_1.bin"),
        )
        // Unknown or look-alike .bin names are never loadable model files.
        assertNull(pinnedSpecForFileName("ggml-tiny-q5_1.bin"))
        assertNull(pinnedSpecForFileName("evil.bin"))
        assertNull(pinnedSpecForFileName("ggml-base-q5_1.bin.part"))
        assertNull(pinnedSpecForFileName("GGML-BASE-Q5_1.BIN"))
        assertNull(pinnedSpecForFileName(" ggml-base-q5_1.bin"))
        assertNull(pinnedSpecForFileName(""))
        // Every catalog pin carries both an exact size and a SHA-256.
        for (spec in AutoCaptions.MODEL_CATALOG) {
            assertTrue(spec.expectedBytes > 0L)
            assertEquals(64, spec.sha256.length)
            assertEquals(spec, pinnedSpecForFileName(spec.fileName))
        }
    }
}
