package app.tapswoop.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PcmMixerTest {

    // --- PcmStereoRingBuffer -------------------------------------------- //

    @Test
    fun ringBufferReadsFramesInExactWriteOrder() {
        val ring = PcmStereoRingBuffer(capacityFrames = 4)
        writeFrames(ring, 10 to -10, 20 to -20, 30 to -30)
        assertEquals(3, ring.sizeFrames())

        assertEquals(
            listOf(10 to -10, 20 to -20, 30 to -30),
            readRing(ring, frameCount = 4),
        )
        assertEquals(0, ring.sizeFrames())
    }

    @Test
    fun ringBufferWrapsAroundCapacity() {
        val ring = PcmStereoRingBuffer(capacityFrames = 4)
        writeFrames(ring, 1 to -1, 2 to -2, 3 to -3, 4 to -4)
        assertEquals(listOf(1 to -1, 2 to -2), readRing(ring, frameCount = 2))

        // Three more writes wrap both indices; only the oldest frame is dropped.
        writeFrames(ring, 5 to -5, 6 to -6, 7 to -7)
        assertEquals(4, ring.sizeFrames())
        assertEquals(
            listOf(4 to -4, 5 to -5, 6 to -6, 7 to -7),
            readRing(ring, frameCount = 4),
        )
    }

    @Test
    fun ringBufferOverflowDropsOldestFramesAndKeepsNewest() {
        val ring = PcmStereoRingBuffer(capacityFrames = 3)
        writeFrames(ring, 1 to 10, 2 to 20, 3 to 30, 4 to 40, 5 to 50)
        assertEquals(3, ring.sizeFrames())
        assertEquals(
            listOf(3 to 30, 4 to 40, 5 to 50),
            readRing(ring, frameCount = 3),
        )
        assertEquals(0, ring.sizeFrames())
    }

    @Test
    fun ringBufferUnderflowReturnsOnlyAvailableFrames() {
        val ring = PcmStereoRingBuffer(capacityFrames = 4)
        writeFrames(ring, 7 to 8, 9 to 10)

        val out = ShortArray(10) // room for 5 frames, only 2 available
        assertEquals(2, ring.readStereo(out, frameCount = 5))
        assertEquals(7, out[0].toInt())
        assertEquals(8, out[1].toInt())
        assertEquals(9, out[2].toInt())
        assertEquals(10, out[3].toInt())
        assertEquals(0, out[4].toInt())
        assertEquals(0, ring.sizeFrames())
        assertEquals(0, ring.readStereo(out, frameCount = 5))

        // An undersized output array limits the read without losing queued frames.
        val smallRing = PcmStereoRingBuffer(capacityFrames = 4)
        writeFrames(smallRing, 1 to 2, 3 to 4, 5 to 6, 7 to 8)
        val oneFrame = ShortArray(2)
        assertEquals(1, smallRing.readStereo(oneFrame, frameCount = 4))
        assertEquals(1, oneFrame[0].toInt())
        assertEquals(2, oneFrame[1].toInt())
        assertEquals(3, smallRing.sizeFrames())
        assertEquals(
            listOf(3 to 4, 5 to 6, 7 to 8),
            readRing(smallRing, frameCount = 4),
        )
    }

    @Test
    fun ringBufferClearEmptiesQueuedFrames() {
        val ring = PcmStereoRingBuffer(capacityFrames = 4)
        writeFrames(ring, 1 to 2, 3 to 4, 5 to 6)
        ring.clear()
        assertEquals(0, ring.sizeFrames())
        assertEquals(emptyList<Pair<Int, Int>>(), readRing(ring, frameCount = 2))

        // Still usable after clear.
        writeFrames(ring, 42 to -42)
        assertEquals(listOf(42 to -42), readRing(ring, frameCount = 1))
    }

    // --- PcmMixer.zeroIfMuted ------------------------------------------- //

    @Test
    fun zeroIfMutedZeroesRequestedRangeOnlyWhenMuted() {
        val muted = byteArrayOf(1, 2, 3, 4, 5, 6)
        PcmMixer.zeroIfMuted(muted, byteCount = 4, muted = true)
        assertArrayEquals(byteArrayOf(0, 0, 0, 0, 5, 6), muted)

        val unmuted = byteArrayOf(1, 2, 3, 4, 5, 6)
        PcmMixer.zeroIfMuted(unmuted, byteCount = 4, muted = false)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6), unmuted)
    }

    @Test
    fun zeroIfMutedClampsByteCountToBufferBounds() {
        val oversized = byteArrayOf(1, 2, 3)
        PcmMixer.zeroIfMuted(oversized, byteCount = 100, muted = true)
        assertArrayEquals(byteArrayOf(0, 0, 0), oversized)

        val negative = byteArrayOf(1, 2, 3)
        PcmMixer.zeroIfMuted(negative, byteCount = -5, muted = true)
        assertArrayEquals(byteArrayOf(1, 2, 3), negative)
    }

    // --- PcmMixer.readLe16 / writeLe16 ---------------------------------- //

    @Test
    fun readWriteLe16RoundTripsPositiveAndNegativeSamples() {
        val values = intArrayOf(
            0, 1, -1, 1_234, -1_234, 12_345, -12_345,
            Short.MAX_VALUE.toInt(), Short.MIN_VALUE.toInt(),
        )
        val data = ByteArray(2)
        for (value in values) {
            PcmMixer.writeLe16(data, 0, value)
            assertEquals("round-trip for $value", value, PcmMixer.readLe16(data, 0))
        }
    }

    @Test
    fun writeLe16WritesLittleEndianBytes() {
        val data = ByteArray(4)
        PcmMixer.writeLe16(data, 0, 0x1234)
        assertEquals(0x34.toByte(), data[0])
        assertEquals(0x12.toByte(), data[1])
        PcmMixer.writeLe16(data, 2, -2)
        assertEquals(0xFE.toByte(), data[2])
        assertEquals(0xFF.toByte(), data[3])
        assertEquals(0x1234, PcmMixer.readLe16(data, 0))
        assertEquals(-2, PcmMixer.readLe16(data, 2))
    }

    @Test
    fun writeLe16SaturatesAtShortBounds() {
        val data = ByteArray(2)
        PcmMixer.writeLe16(data, 0, 32_768)
        assertEquals(Short.MAX_VALUE.toInt(), PcmMixer.readLe16(data, 0))
        PcmMixer.writeLe16(data, 0, 40_000)
        assertEquals(Short.MAX_VALUE.toInt(), PcmMixer.readLe16(data, 0))
        PcmMixer.writeLe16(data, 0, Int.MAX_VALUE)
        assertEquals(Short.MAX_VALUE.toInt(), PcmMixer.readLe16(data, 0))
        PcmMixer.writeLe16(data, 0, -32_769)
        assertEquals(Short.MIN_VALUE.toInt(), PcmMixer.readLe16(data, 0))
        PcmMixer.writeLe16(data, 0, -40_000)
        assertEquals(Short.MIN_VALUE.toInt(), PcmMixer.readLe16(data, 0))
        PcmMixer.writeLe16(data, 0, Int.MIN_VALUE)
        assertEquals(Short.MIN_VALUE.toInt(), PcmMixer.readLe16(data, 0))
    }

    // --- PcmMixer.mixIntoStereo ----------------------------------------- //

    @Test
    fun mixUpmixesMonoMicToStereo() {
        val mic = makeMonoPcm(100, -200)
        val out = ByteArray(2 * 4)
        PcmMixer.mixIntoStereo(
            out = out,
            frameCount = 2,
            mic = mic,
            micChannels = 1,
            micMuted = false,
            sysStereo = null,
            sysFrames = 0,
        )
        assertEquals(listOf(100 to 100, -200 to -200), decodeStereo(out, 2))
    }

    @Test
    fun mixSumsStereoMicAndSystemAudio() {
        val mic = makeStereoPcm(10 to 20, -30 to -40)
        val sys = shortArrayOf(100, 200, -300, -400)
        val out = ByteArray(2 * 4)
        PcmMixer.mixIntoStereo(
            out = out,
            frameCount = 2,
            mic = mic,
            micChannels = 2,
            micMuted = false,
            sysStereo = sys,
            sysFrames = 2,
        )
        assertEquals(listOf(110 to 220, -330 to -440), decodeStereo(out, 2))
    }

    @Test
    fun mixSaturatesInsteadOfWrappingOnSumOverflow() {
        val mic = makeMonoPcm(30_000, -30_000, Short.MAX_VALUE.toInt(), Short.MIN_VALUE.toInt())
        val sys = shortArrayOf(
            30_000, -30_000,
            -30_000, -30_000,
            Short.MAX_VALUE, Short.MIN_VALUE,
            Short.MIN_VALUE, Short.MAX_VALUE,
        )
        val out = ByteArray(4 * 4)
        PcmMixer.mixIntoStereo(
            out = out,
            frameCount = 4,
            mic = mic,
            micChannels = 1,
            micMuted = false,
            sysStereo = sys,
            sysFrames = 4,
        )
        assertEquals(
            listOf(
                32_767 to 0, // 60_000 clamps high; right channels cancel
                -32_768 to -32_768, // -60_000 clamps low on both channels
                32_767 to -1, // 65_534 clamps high; 32_767 + -32_768 = -1
                -32_768 to -1, // -65_536 clamps low; -32_768 + 32_767 = -1
            ),
            decodeStereo(out, 4),
        )
    }

    @Test
    fun mixMutedMicZeroesOnlyMicAndKeepsSystemAudio() {
        val mic = makeMonoPcm(1_000, 2_000)
        val sys = shortArrayOf(500, -500, 700, -700)
        val out = ByteArray(2 * 4)
        PcmMixer.mixIntoStereo(
            out = out,
            frameCount = 2,
            mic = mic,
            micChannels = 1,
            micMuted = true,
            sysStereo = sys,
            sysFrames = 2,
        )
        assertEquals(listOf(500 to -500, 700 to -700), decodeStereo(out, 2))

        // Muted with no system audio records silence.
        val silent = ByteArray(2 * 4)
        PcmMixer.mixIntoStereo(
            out = silent,
            frameCount = 2,
            mic = mic,
            micChannels = 1,
            micMuted = true,
            sysStereo = null,
            sysFrames = 0,
        )
        assertEquals(listOf(0 to 0, 0 to 0), decodeStereo(silent, 2))
    }

    @Test
    fun mixHandlesNullSourcesAndShortSystemAudio() {
        val allNull = ByteArray(3 * 4)
        PcmMixer.mixIntoStereo(
            out = allNull,
            frameCount = 3,
            mic = null,
            micChannels = 1,
            micMuted = false,
            sysStereo = null,
            sysFrames = 0,
        )
        assertEquals(listOf(0 to 0, 0 to 0, 0 to 0), decodeStereo(allNull, 3))

        // Fewer sysFrames than frameCount: remaining frames carry mic only.
        val mic = makeMonoPcm(100)
        val out = ByteArray(3 * 4)
        PcmMixer.mixIntoStereo(
            out = out,
            frameCount = 3,
            mic = mic,
            micChannels = 1,
            micMuted = false,
            sysStereo = shortArrayOf(50, 60, 70, 80),
            sysFrames = 1,
        )
        assertEquals(listOf(150 to 160, 0 to 0, 0 to 0), decodeStereo(out, 3))

        // sysFrames claims more frames than the array holds: stops at array end.
        val guarded = ByteArray(3 * 4)
        PcmMixer.mixIntoStereo(
            out = guarded,
            frameCount = 3,
            mic = null,
            micChannels = 1,
            micMuted = false,
            sysStereo = shortArrayOf(50, 60),
            sysFrames = 3,
        )
        assertEquals(listOf(50 to 60, 0 to 0, 0 to 0), decodeStereo(guarded, 3))
    }

    // --- PcmMixer.pushPcmToStereoRing ----------------------------------- //

    @Test
    fun pushSameRateMonoUpmixesToStereo() {
        val ring = PcmStereoRingBuffer(capacityFrames = 8)
        val pcm = makeMonoPcm(100, -200, 300)
        PcmMixer.pushPcmToStereoRing(
            ring = ring,
            pcm = pcm,
            byteCount = pcm.size,
            srcChannels = 1,
            srcRate = 48_000,
            dstRate = 48_000,
        )
        assertEquals(3, ring.sizeFrames())
        assertEquals(listOf(100 to 100, -200 to -200, 300 to 300), readRing(ring, 3))
    }

    @Test
    fun pushSameRateStereoCopiesFrames() {
        val ring = PcmStereoRingBuffer(capacityFrames = 8)
        val pcm = makeStereoPcm(10 to -20, 30 to -40)
        PcmMixer.pushPcmToStereoRing(
            ring = ring,
            pcm = pcm,
            byteCount = pcm.size,
            srcChannels = 2,
            srcRate = 44_100,
            dstRate = 44_100,
        )
        assertEquals(2, ring.sizeFrames())
        assertEquals(listOf(10 to -20, 30 to -40), readRing(ring, 2))
    }

    @Test
    fun pushResamples44100To48000FrameCountAndBounds() {
        val inFrames = 441
        val pcm = ByteArray(inFrames * 4)
        for (i in 0 until inFrames) {
            // Monotonic ramp from -11_000 to +11_000, inside 16-bit bounds.
            val left = (i - 220) * 50
            PcmMixer.writeLe16(pcm, i * 4, left)
            PcmMixer.writeLe16(pcm, i * 4 + 2, -left)
        }
        val ring = PcmStereoRingBuffer(capacityFrames = 1_024)
        PcmMixer.pushPcmToStereoRing(
            ring = ring,
            pcm = pcm,
            byteCount = pcm.size,
            srcChannels = 2,
            srcRate = 44_100,
            dstRate = 48_000,
        )
        assertEquals(480, ring.sizeFrames())
        val out = readRing(ring, 480)
        assertEquals(480, out.size)
        assertEquals(-11_000 to 11_000, out.first())
        assertEquals(11_000 to -11_000, out.last())
        for (i in 1 until out.size) {
            // Linear interpolation of a monotonic ramp stays monotonic and in bounds.
            val (left, right) = out[i]
            assertTrue(left in -11_000..11_000)
            assertEquals(-left, right)
            assertTrue("left must not decrease at $i", left >= out[i - 1].first)
        }
    }

    @Test
    fun pushResamplingUpmixesMonoSourceEquallyOnBothChannels() {
        // Regression probe for MicrophoneCapture.kt
        // `val r1 = if (srcChannels == 2) readLe16(pcm, off1 + 2) else r0`:
        // for a mono source r1 must be l1, so both channels interpolate alike
        // on fractional positions (pos 1.5 of a 3 -> 2 frame resample).
        val pcm = makeMonoPcm(-1_000, 0, 1_000)
        val ring = PcmStereoRingBuffer(capacityFrames = 16)
        PcmMixer.pushPcmToStereoRing(
            ring = ring,
            pcm = pcm,
            byteCount = pcm.size,
            srcChannels = 1,
            srcRate = 48_000,
            dstRate = 44_100,
        )
        assertEquals(2, ring.sizeFrames()) // 3 * 44_100 / 48_000 = 2
        assertEquals(
            listOf(-1_000 to -1_000, 500 to 500),
            readRing(ring, 2),
        )
    }

    @Test
    fun pushResamples48000To44100StereoFrameCountAndBounds() {
        val inFrames = 480
        val pcm = ByteArray(inFrames * 4)
        for (i in 0 until inFrames) {
            val left = i * 60 // 0..28_740
            PcmMixer.writeLe16(pcm, i * 4, left)
            PcmMixer.writeLe16(pcm, i * 4 + 2, -left)
        }
        val ring = PcmStereoRingBuffer(capacityFrames = 1_024)
        PcmMixer.pushPcmToStereoRing(
            ring = ring,
            pcm = pcm,
            byteCount = pcm.size,
            srcChannels = 2,
            srcRate = 48_000,
            dstRate = 44_100,
        )
        assertEquals(441, ring.sizeFrames())
        val out = readRing(ring, 441)
        assertEquals(441, out.size)
        assertEquals(0 to 0, out.first())
        // Last output (pos ~478.9 of 479) interpolates near the final ramp value.
        assertTrue(out.last().first in 28_680..28_740)
        assertEquals(-out.last().first, out.last().second)
        for (i in out.indices) {
            assertTrue(out[i].first in 0..28_740)
            assertEquals(-out[i].first, out[i].second)
            if (i > 0) {
                assertTrue("left must not decrease at $i", out[i].first >= out[i - 1].first)
            }
        }
    }

    @Test
    fun pushResamplingKeepsInterpolatedSamplesWithin16BitBounds() {
        val inFrames = 480
        val pcm = ByteArray(inFrames * 4)
        for (i in 0 until inFrames) {
            val left = if (i % 2 == 0) 32_767 else -32_768
            PcmMixer.writeLe16(pcm, i * 4, left)
            PcmMixer.writeLe16(pcm, i * 4 + 2, -32_768)
        }
        val ring = PcmStereoRingBuffer(capacityFrames = 1_024)
        PcmMixer.pushPcmToStereoRing(
            ring = ring,
            pcm = pcm,
            byteCount = pcm.size,
            srcChannels = 2,
            srcRate = 48_000,
            dstRate = 44_100,
        )
        assertEquals(441, ring.sizeFrames())
        val out = readRing(ring, 441)
        for ((left, right) in out) {
            assertTrue(left in -32_768..32_767)
            assertTrue(right in -32_768..32_767)
            assertEquals(-32_768, right)
        }
        // The first output frame reads the first input frame exactly.
        assertEquals(32_767, out.first().first)
    }

    // --- helpers -------------------------------------------------------- //

    private fun writeFrames(ring: PcmStereoRingBuffer, vararg frames: Pair<Int, Int>) {
        for ((left, right) in frames) {
            ring.writeStereoFrame(left.toShort(), right.toShort())
        }
    }

    private fun readRing(ring: PcmStereoRingBuffer, frameCount: Int): List<Pair<Int, Int>> {
        val out = ShortArray(frameCount * 2)
        val read = ring.readStereo(out, frameCount)
        return (0 until read).map { frame ->
            out[frame * 2].toInt() to out[frame * 2 + 1].toInt()
        }
    }

    private fun makeMonoPcm(vararg samples: Int): ByteArray {
        val out = ByteArray(samples.size * 2)
        samples.forEachIndexed { index, sample ->
            PcmMixer.writeLe16(out, index * 2, sample)
        }
        return out
    }

    private fun makeStereoPcm(vararg frames: Pair<Int, Int>): ByteArray {
        val out = ByteArray(frames.size * 4)
        frames.forEachIndexed { index, (left, right) ->
            PcmMixer.writeLe16(out, index * 4, left)
            PcmMixer.writeLe16(out, index * 4 + 2, right)
        }
        return out
    }

    private fun decodeStereo(out: ByteArray, frameCount: Int): List<Pair<Int, Int>> =
        (0 until frameCount).map { frame ->
            val offset = frame * 4
            le16(out, offset) to le16(out, offset + 2)
        }

    /** Independent little-endian decode so the tests don't rely on PcmMixer.readLe16. */
    private fun le16(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or (data[offset + 1].toInt() shl 8)
}
