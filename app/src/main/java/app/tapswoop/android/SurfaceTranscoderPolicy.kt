package app.tapswoop.android

/**
 * Pure policy helpers for [SurfaceTranscoder] (kept Android-free for JVM tests).
 */
internal object SurfaceTranscoderPolicy {
    // MediaCodecInfo.CodecProfileLevel H.264 level bit flags (Annex A constants).
    const val AVC_LEVEL_4 = 0x800
    const val AVC_LEVEL_41 = 0x1000
    const val AVC_LEVEL_42 = 0x2000
    const val AVC_LEVEL_5 = 0x4000
    const val AVC_LEVEL_51 = 0x8000
    const val AVC_LEVEL_52 = 0x10000
    const val AVC_LEVEL_6 = 0x20000
    const val AVC_LEVEL_61 = 0x40000
    const val AVC_LEVEL_62 = 0x80000

    private data class LevelLimit(
        val flag: Int,
        val maxFs: Int,
        val maxMbps: Long,
        val maxHighBitrate: Int,
    )

    // H.264 Annex A Table A-1 limits with High Profile 1.25x bitrate factor.
    private val HIGH_LEVELS = listOf(
        LevelLimit(AVC_LEVEL_4, 8_192, 245_760L, 25_000_000),
        LevelLimit(AVC_LEVEL_41, 8_192, 245_760L, 62_500_000),
        LevelLimit(AVC_LEVEL_42, 8_704, 522_240L, 62_500_000),
        LevelLimit(AVC_LEVEL_5, 22_080, 589_824L, 168_750_000),
        LevelLimit(AVC_LEVEL_51, 36_864, 983_040L, 300_000_000),
        LevelLimit(AVC_LEVEL_52, 36_864, 2_073_600L, 300_000_000),
        LevelLimit(AVC_LEVEL_6, 139_264, 4_177_920L, 300_000_000),
        LevelLimit(AVC_LEVEL_61, 139_264, 8_355_840L, 300_000_000),
        LevelLimit(AVC_LEVEL_62, 139_264, 16_711_680L, 300_000_000),
    )

    data class ChunkRange(val startFrame: Int, val endFrame: Int)

    /**
     * Picks the lowest advertised AVC High level whose Annex A MaxFS, MaxMBPS,
     * and High-profile MaxBR limits cover [width]x[height]@[fps] at [bitrate].
     */
    fun selectAvcHighLevel(
        advertisedLevels: Collection<Int>,
        width: Int,
        height: Int,
        fps: Int,
        bitrate: Int,
    ): Int? {
        if (width <= 0 || height <= 0 || fps <= 0 || bitrate <= 0) return null
        val mbW = (width + 15) / 16
        val mbH = (height + 15) / 16
        val mbFs = mbW * mbH
        val mbps = mbFs.toLong() * fps.toLong()
        val advertised = advertisedLevels.toSet()
        return HIGH_LEVELS.firstOrNull { limit ->
            limit.flag in advertised &&
                mbFs <= limit.maxFs &&
                mbps <= limit.maxMbps &&
                bitrate <= limit.maxHighBitrate
        }?.flag
    }

    /** Android KEY_I_FRAME_INTERVAL integer seconds matching the requested GOP. */
    fun iFrameIntervalSeconds(keyIntervalFrames: Int, fps: Int): Int {
        if (fps <= 0) return 1
        return maxOf(1, (keyIntervalFrames + fps / 2) / fps)
    }

    /** Safe non-overflowing operating rate hint (avoids Int.MAX_VALUE bugs). */
    fun safeOperatingRate(fps: Int, maxSupportedRate: Double?): Int {
        val desired = maxOf(fps, 240)
        val upper = maxSupportedRate?.takeIf { it.isFinite() && it >= fps }?.toInt()
        return if (upper != null) minOf(desired, upper) else desired
    }

    /**
     * Splits a clip into 2 GOP-aligned chunks when long enough to outweigh
     * dual-instance warmup and spool overhead; otherwise returns 1 chunk.
     */
    fun computeChunkRanges(
        frameCount: Int,
        fps: Int,
        keyIntervalFrames: Int,
        maxChunks: Int,
        minFramesForParallel: Int = fps * 12,
    ): List<ChunkRange> {
        if (frameCount <= 0) return emptyList()
        if (maxChunks < 2 || fps <= 0 || frameCount < minFramesForParallel) {
            return listOf(ChunkRange(0, frameCount))
        }
        val gopFrames = iFrameIntervalSeconds(keyIntervalFrames, fps) * fps
        if (gopFrames <= 0 || frameCount < gopFrames * 2) {
            return listOf(ChunkRange(0, frameCount))
        }
        val rawMid = frameCount / 2
        val mid = ((rawMid + gopFrames / 2) / gopFrames) * gopFrames
        if (mid < gopFrames || frameCount - mid < gopFrames) {
            return listOf(ChunkRange(0, frameCount))
        }
        return listOf(ChunkRange(0, mid), ChunkRange(mid, frameCount))
    }

    fun framePtsUs(index: Int, fps: Int): Long =
        (index.toLong() * 2_000_000L + fps) / (2L * fps)

    fun frameBoundaryUs(currentPtsUs: Long, nextPtsUs: Long, fps: Int): Double =
        maxOf((currentPtsUs + nextPtsUs) / 2.0, nextPtsUs.toDouble() - 500_000.0 / fps)

    fun csdMatches(
        aCsd0: ByteArray?,
        aCsd1: ByteArray?,
        bCsd0: ByteArray?,
        bCsd1: ByteArray?,
    ): Boolean {
        if (aCsd0 == null || aCsd0.isEmpty() || bCsd0 == null || bCsd0.isEmpty()) return false
        if (!aCsd0.contentEquals(bCsd0)) return false
        if (aCsd1 == null && bCsd1 == null) return true
        if (aCsd1 == null || bCsd1 == null) return false
        return aCsd1.contentEquals(bCsd1)
    }
}
