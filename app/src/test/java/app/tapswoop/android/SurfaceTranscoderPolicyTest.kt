package app.tapswoop.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SurfaceTranscoderPolicyTest {
    private val phoneLevels = listOf(
        SurfaceTranscoderPolicy.AVC_LEVEL_4,
        SurfaceTranscoderPolicy.AVC_LEVEL_41,
        SurfaceTranscoderPolicy.AVC_LEVEL_42,
        SurfaceTranscoderPolicy.AVC_LEVEL_5,
        SurfaceTranscoderPolicy.AVC_LEVEL_51,
        SurfaceTranscoderPolicy.AVC_LEVEL_52,
    )

    @Test
    fun selectsLevel42ForPortraitFhd60At30Mbps() {
        assertEquals(
            SurfaceTranscoderPolicy.AVC_LEVEL_42,
            SurfaceTranscoderPolicy.selectAvcHighLevel(phoneLevels, 870, 1920, 60, 30_067_200),
        )
    }

    @Test
    fun selectsLevel51ForSquare1920x1920At60fps() {
        // 120*120 = 14400 MB/frame (> 8704 L4.2), 864000 MB/s (> 522240 L4.2 / 589824 L5.0).
        assertEquals(
            SurfaceTranscoderPolicy.AVC_LEVEL_51,
            SurfaceTranscoderPolicy.selectAvcHighLevel(phoneLevels, 1920, 1920, 60, 30_000_000),
        )
    }

    @Test
    fun selectsLevel52WhenBitrateOrMbpsNeedsIt() {
        assertEquals(
            SurfaceTranscoderPolicy.AVC_LEVEL_52,
            SurfaceTranscoderPolicy.selectAvcHighLevel(phoneLevels, 1920, 1920, 120, 30_000_000),
        )
        assertEquals(
            SurfaceTranscoderPolicy.AVC_LEVEL_5,
            SurfaceTranscoderPolicy.selectAvcHighLevel(phoneLevels, 1920, 1920, 30, 30_000_000),
        )
    }

    @Test
    fun returnsNullWhenNoAdvertisedLevelCoversSize() {
        val limited = listOf(SurfaceTranscoderPolicy.AVC_LEVEL_42)
        assertNull(SurfaceTranscoderPolicy.selectAvcHighLevel(limited, 1920, 1920, 60, 30_000_000))
    }

    @Test
    fun roundsKeyFrameIntervalToPositiveIntegerSeconds() {
        assertEquals(3, SurfaceTranscoderPolicy.iFrameIntervalSeconds(150, 60)) // 2.5s -> 3s
        assertEquals(3, SurfaceTranscoderPolicy.iFrameIntervalSeconds(180, 60)) // 3.0s -> 3s
        assertEquals(4, SurfaceTranscoderPolicy.iFrameIntervalSeconds(240, 60)) // 4.0s -> 4s
        assertEquals(1, SurfaceTranscoderPolicy.iFrameIntervalSeconds(10, 60))
    }

    @Test
    fun clampsOperatingRateSafely() {
        assertEquals(240, SurfaceTranscoderPolicy.safeOperatingRate(60, 480.0))
        assertEquals(180, SurfaceTranscoderPolicy.safeOperatingRate(60, 180.0))
        assertEquals(240, SurfaceTranscoderPolicy.safeOperatingRate(60, null))
        assertEquals(240, SurfaceTranscoderPolicy.safeOperatingRate(60, Double.NaN))
    }

    @Test
    fun splitsLongClipsOnGopBoundariesAndKeepsShortClipsSingle() {
        // Short 6s clip stays single chunk.
        assertEquals(
            listOf(SurfaceTranscoderPolicy.ChunkRange(0, 360)),
            SurfaceTranscoderPolicy.computeChunkRanges(360, 60, 150, maxChunks = 2),
        )
        // 30s @ 60fps, ipf=3s (180f GOP) -> split cleanly at 900 (5*180).
        assertEquals(
            listOf(
                SurfaceTranscoderPolicy.ChunkRange(0, 900),
                SurfaceTranscoderPolicy.ChunkRange(900, 1800),
            ),
            SurfaceTranscoderPolicy.computeChunkRanges(1800, 60, 150, maxChunks = 2),
        )
        // 5-min @ 60fps, ipf=3s -> split at 9000 (50*180).
        assertEquals(
            listOf(
                SurfaceTranscoderPolicy.ChunkRange(0, 9000),
                SurfaceTranscoderPolicy.ChunkRange(9000, 18000),
            ),
            SurfaceTranscoderPolicy.computeChunkRanges(18000, 60, 150, maxChunks = 2),
        )
        // Single-chunk cap always respected.
        assertEquals(
            listOf(SurfaceTranscoderPolicy.ChunkRange(0, 1800)),
            SurfaceTranscoderPolicy.computeChunkRanges(1800, 60, 150, maxChunks = 1),
        )
    }

    @Test
    fun comparesCsdBuffersExactly() {
        val sps = byteArrayOf(0, 0, 0, 1, 0x67)
        val pps = byteArrayOf(0, 0, 0, 1, 0x68)
        assertTrue(SurfaceTranscoderPolicy.csdMatches(sps, pps, sps.copyOf(), pps.copyOf()))
        assertFalse(SurfaceTranscoderPolicy.csdMatches(sps, pps, byteArrayOf(0, 0, 0, 1, 0x66), pps))
        assertFalse(SurfaceTranscoderPolicy.csdMatches(sps, pps, sps, null))
        assertFalse(SurfaceTranscoderPolicy.csdMatches(byteArrayOf(), pps, byteArrayOf(), pps))
    }
}
