package app.tapswoop.android

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "SurfaceExport"
private const val VIDEO_MIME = MediaFormat.MIMETYPE_VIDEO_AVC
private const val AUDIO_MIME = MediaFormat.MIMETYPE_AUDIO_AAC
private const val MAX_AUDIO_SAMPLE_BYTES = 16L * 1024 * 1024
private const val MAX_VIDEO_SAMPLE_BYTES = 32 * 1024 * 1024
private const val POLL_TIMEOUT_US = 10_000L
private const val STALL_TIMEOUT_MS = 30_000L
private const val SPOOL_BUFFER_BYTES = 1 shl 20
private const val LEGACY_OUTPUT_BUFFERS_CHANGED = -3 // Deprecated MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED
private const val KEY_ALLOW_FRAME_DROP = "allow-frame-drop" // API 29; constant added in API 31
private const val KEY_HDR_STATIC_INFO = "hdr-static-info"
private const val KEY_HDR10_PLUS_INFO = "hdr10-plus-info"
private const val KEY_SAR_WIDTH = "sar-width"
private const val KEY_SAR_HEIGHT = "sar-height"
private const val QTI_LOW_LATENCY_KEY = "vendor.qti-ext-enc-low-latency.enable"
private const val MIN_PARALLEL_FREE_HEADROOM_BYTES = 128L * 1024 * 1024

/** Hardware MediaCodec compositor-to-MP4 export for continuous SDR recordings. */
internal object SurfaceTranscoder {
    /**
     * Transcodes [source] through hardware AVC decoding, [SurfaceCompositor],
     * and hardware AVC encoding into [destination]. Returns the encoder name.
     *
     * On devices with >= 2 concurrent hardware encoder instances and sufficient
     * scratch space, clips >= 12 s encode as 2 GOP-aligned chunks in parallel
     * (measured ~436 fps combined vs ~258 fps single on SM8635 with identical
     * SPS/PPS and visual quality). Any non-cancel parallel error cleanly falls
     * back to a single chunk.
     */
    fun run(
        source: File,
        destination: File,
        plan: SurfacePlan,
        cancelled: () -> Boolean,
        progress: (Int) -> Unit,
    ): String {
        require(source.isFile && source.canonicalFile != destination.canonicalFile)
        ensureNotCancelled(cancelled)

        val encoderSpec = selectEncoderSpec(plan)
        val estimatedBytes = plan.bitrate.toLong() * plan.frameCount / (8L * plan.fps)
        val usableSpace = destination.parentFile?.usableSpace ?: 0L
        val canParallel = encoderSpec.maxConcurrentInstances >= 2 &&
            usableSpace >= estimatedBytes * 2L + MIN_PARALLEL_FREE_HEADROOM_BYTES
        val chunks = SurfaceTranscoderPolicy.computeChunkRanges(
            frameCount = plan.frameCount,
            fps = plan.fps,
            keyIntervalFrames = plan.keyInterval,
            maxChunks = if (canParallel) 2 else 1,
        )
        if (chunks.size == 2) {
            try {
                return runParallelTwoChunk(source, destination, plan, encoderSpec, chunks, cancelled, progress)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                if (cancelled()) throw CancellationException("Surface export cancelled")
                Log.w(TAG, "Parallel 2-chunk export unavailable; retrying single chunk", error)
                if (destination.exists()) destination.delete()
                progress(0)
            }
        }
        return runSingleChunk(source, destination, plan, encoderSpec, cancelled, progress)
    }

    private fun runSingleChunk(
        source: File,
        destination: File,
        plan: SurfacePlan,
        encoderSpec: EncoderSpec,
        cancelled: () -> Boolean,
        progress: (Int) -> Unit,
    ): String {
        val startedMs = SystemClock.elapsedRealtime()
        var videoExtractor: MediaExtractor? = null
        var audio: AudioPassthrough? = null
        var encoder: HardwareEncoder? = null
        var compositor: SurfaceCompositor? = null
        var decoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        try {
            val extractor = MediaExtractor()
            videoExtractor = extractor
            extractor.setDataSource(source.path)
            val videoTrack = findVideoTrack(extractor, plan)
            extractor.selectTrack(videoTrack)
            val inputFormat = extractor.getTrackFormat(videoTrack)
            audio = if (plan.audio) AudioPassthrough.open(source, plan.audioDelayUs) else null
            ensureNotCancelled(cancelled)

            val createdEncoder = createEncoder(encoderSpec, plan)
            encoder = createdEncoder
            val createdCompositor = SurfaceCompositor(createdEncoder.surface, plan)
            compositor = createdCompositor
            val createdDecoder = createDecoder(inputFormat, createdCompositor.decoderSurface)
            decoder = createdDecoder

            val createdMuxer = MediaMuxer(destination.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = createdMuxer
            createdMuxer.setOrientationHint(0)
            val audioTrack = audio?.let { createdMuxer.addTrack(it.format) } ?: -1

            ensureNotCancelled(cancelled)
            val sink = MuxerSink(createdMuxer, audio, audioTrack, plan.fps)
            val stats = ChunkPipeline(
                label = "single",
                plan = plan,
                range = SurfaceTranscoderPolicy.ChunkRange(0, plan.frameCount),
                originPtsUs = 0L,
                videoExtractor = extractor,
                encoder = createdEncoder.codec,
                decoder = createdDecoder,
                compositor = createdCompositor,
                sink = sink,
                cancelled = cancelled,
                onFrame = progress,
            ).execute()
            sink.finish { ensureNotCancelled(cancelled) }
            createdMuxer.stop()
            if (destination.length() <= 0L) {
                throw IOException("Surface export produced an empty file")
            }
            val totalMs = (SystemClock.elapsedRealtime() - startedMs).coerceAtLeast(1L)
            Log.i(
                TAG,
                "single done: ${plan.frameCount}f ${plan.width}x${plan.height} ${totalMs}ms " +
                    "(${plan.frameCount * 1000 / totalMs} fps) enc=${createdEncoder.name} " +
                    "ll=${createdEncoder.lowLatency} opRate=${createdEncoder.operatingRate} " +
                    "prio=${createdEncoder.priority} ipf=${createdEncoder.iFrameIntervalSec}s " +
                    "decodeWait=${stats.decodeWaitMs}ms draw=${stats.drawMs}ms " +
                    "drain=${stats.drainMs}ms sink=${stats.sinkMs}ms",
            )
            return createdEncoder.name
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { compositor?.close() }
            runCatching { encoder?.codec?.stop() }
            runCatching { encoder?.codec?.release() }
            runCatching { encoder?.surface?.release() }
            runCatching { videoExtractor?.release() }
            runCatching { audio?.close() }
            runCatching { muxer?.release() }
        }
    }

    private fun runParallelTwoChunk(
        source: File,
        destination: File,
        plan: SurfacePlan,
        encoderSpec: EncoderSpec,
        chunks: List<SurfaceTranscoderPolicy.ChunkRange>,
        cancelled: () -> Boolean,
        progress: (Int) -> Unit,
    ): String {
        val startedMs = SystemClock.elapsedRealtime()
        val chunk0 = chunks[0]
        val chunk1 = chunks[1]
        val spoolFile = File(destination.parentFile ?: error("Missing export temp dir"), "${destination.name}.chunk1.spool")
        val siblingFailed = AtomicBoolean(false)
        val combinedCancelled = { cancelled() || siblingFailed.get() }
        val chunk0Frames = AtomicInteger(0)
        val chunk1Frames = AtomicInteger(0)
        val reportCombined = { progress(chunk0Frames.get() + chunk1Frames.get()) }

        // Determine the true first video PTS before seeking chunk 1.
        val originPtsUs = probeOriginPtsUs(source, plan)
        var chunk1Error: Throwable? = null
        var chunk1Format: MediaFormat? = null
        var chunk1Stats: ChunkStats? = null
        var chunk1Name = ""
        val chunk1Thread = Thread({
            var videoExtractor: MediaExtractor? = null
            var encoder: HardwareEncoder? = null
            var compositor: SurfaceCompositor? = null
            var decoder: MediaCodec? = null
            var spool: SpoolSink? = null
            try {
                val extractor = MediaExtractor()
                videoExtractor = extractor
                extractor.setDataSource(source.path)
                val videoTrack = findVideoTrack(extractor, plan)
                extractor.selectTrack(videoTrack)
                val inputFormat = extractor.getTrackFormat(videoTrack)
                val startPtsUs = SurfaceTranscoderPolicy.framePtsUs(chunk1.startFrame, plan.fps)
                extractor.seekTo(originPtsUs + startPtsUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                val landedUs = extractor.sampleTime
                if (landedUs < 0L || landedUs > originPtsUs + startPtsUs + 500_000L / plan.fps) {
                    throw IllegalStateException("Seek landed past chunk boundary ($landedUs > ${originPtsUs + startPtsUs})")
                }
                val createdEncoder = createEncoder(encoderSpec, plan)
                encoder = createdEncoder
                chunk1Name = createdEncoder.name
                val createdCompositor = SurfaceCompositor(createdEncoder.surface, plan)
                compositor = createdCompositor
                createdCompositor.seekToFrame(chunk1.startFrame)
                val createdDecoder = createDecoder(inputFormat, createdCompositor.decoderSurface)
                decoder = createdDecoder
                val createdSpool = SpoolSink(spoolFile, chunk1.startFrame, plan.fps)
                spool = createdSpool
                chunk1Stats = ChunkPipeline(
                    label = "chunk1",
                    plan = plan,
                    range = chunk1,
                    originPtsUs = originPtsUs,
                    videoExtractor = extractor,
                    encoder = createdEncoder.codec,
                    decoder = createdDecoder,
                    compositor = createdCompositor,
                    sink = createdSpool,
                    cancelled = combinedCancelled,
                    onFrame = { done ->
                        chunk1Frames.set(done)
                        reportCombined()
                    },
                ).execute()
                chunk1Format = createdSpool.encoderFormat
                    ?: throw IllegalStateException("Chunk 1 produced no encoder format")
                createdSpool.close()
                spool = null
            } catch (error: Throwable) {
                chunk1Error = error
                siblingFailed.set(true)
            } finally {
                runCatching { spool?.close() }
                runCatching { decoder?.stop() }
                runCatching { decoder?.release() }
                runCatching { compositor?.close() }
                runCatching { encoder?.codec?.stop() }
                runCatching { encoder?.codec?.release() }
                runCatching { encoder?.surface?.release() }
                runCatching { videoExtractor?.release() }
            }
        }, "tapswoop-export-chunk1")

        var videoExtractor: MediaExtractor? = null
        var audio: AudioPassthrough? = null
        var encoder: HardwareEncoder? = null
        var compositor: SurfaceCompositor? = null
        var decoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var joinStarted = false
        try {
            val extractor = MediaExtractor()
            videoExtractor = extractor
            extractor.setDataSource(source.path)
            val videoTrack = findVideoTrack(extractor, plan)
            extractor.selectTrack(videoTrack)
            val inputFormat = extractor.getTrackFormat(videoTrack)
            audio = if (plan.audio) AudioPassthrough.open(source, plan.audioDelayUs) else null
            ensureNotCancelled(cancelled)

            val createdEncoder = createEncoder(encoderSpec, plan)
            encoder = createdEncoder
            val createdCompositor = SurfaceCompositor(createdEncoder.surface, plan)
            compositor = createdCompositor
            val createdDecoder = createDecoder(inputFormat, createdCompositor.decoderSurface)
            decoder = createdDecoder

            val createdMuxer = MediaMuxer(destination.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = createdMuxer
            createdMuxer.setOrientationHint(0)
            val audioTrack = audio?.let { createdMuxer.addTrack(it.format) } ?: -1

            chunk1Thread.start()
            joinStarted = true

            val sink = MuxerSink(createdMuxer, audio, audioTrack, plan.fps)
            val chunk0Stats = ChunkPipeline(
                label = "chunk0",
                plan = plan,
                range = chunk0,
                originPtsUs = originPtsUs,
                videoExtractor = extractor,
                encoder = createdEncoder.codec,
                decoder = createdDecoder,
                compositor = createdCompositor,
                sink = sink,
                cancelled = combinedCancelled,
                onFrame = { done ->
                    chunk0Frames.set(done)
                    reportCombined()
                },
            ).execute()

            // Wait for chunk 1 to finish encoding & close its spool before appending.
            try {
                chunk1Thread.join()
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                siblingFailed.set(true)
                throw CancellationException("Surface export interrupted")
            }
            ensureNotCancelled(cancelled)
            chunk1Error?.let { throw it }

            val chunk0Format = sink.encoderFormat ?: throw IllegalStateException("Chunk 0 produced no format")
            val otherFormat = chunk1Format ?: throw IllegalStateException("Chunk 1 produced no format")
            verifyCompatibleFormats(chunk0Format, otherFormat, plan)

            val mergeStartMs = SystemClock.elapsedRealtime()
            val appended = appendSpool(spoolFile, chunk1, plan.fps, sink) {
                ensureNotCancelled(cancelled)
            }
            if (appended != chunk1.endFrame - chunk1.startFrame) {
                throw IllegalStateException("Appended $appended of ${chunk1.endFrame - chunk1.startFrame} chunk 1 frames")
            }
            sink.finish { ensureNotCancelled(cancelled) }
            createdMuxer.stop()
            val mergeMs = SystemClock.elapsedRealtime() - mergeStartMs
            if (destination.length() <= 0L) {
                throw IOException("Surface export produced an empty file")
            }
            val totalMs = (SystemClock.elapsedRealtime() - startedMs).coerceAtLeast(1L)
            Log.i(
                TAG,
                "2-chunk done: ${plan.frameCount}f split=${chunk1.startFrame} ${plan.width}x${plan.height} " +
                    "${totalMs}ms (${plan.frameCount * 1000 / totalMs} fps) enc=${createdEncoder.name}/$chunk1Name " +
                    "ll=${createdEncoder.lowLatency} opRate=${createdEncoder.operatingRate} " +
                    "prio=${createdEncoder.priority} ipf=${createdEncoder.iFrameIntervalSec}s merge=${mergeMs}ms " +
                    "c0(dec=${chunk0Stats.decodeWaitMs} draw=${chunk0Stats.drawMs} drain=${chunk0Stats.drainMs}) " +
                    "c1(seek=${chunk1Stats?.seekWarmupMs} dec=${chunk1Stats?.decodeWaitMs} draw=${chunk1Stats?.drawMs} drain=${chunk1Stats?.drainMs})",
            )
            return createdEncoder.name
        } finally {
            siblingFailed.set(true)
            if (joinStarted) {
                runCatching { chunk1Thread.join(10_000L) }
            }
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { compositor?.close() }
            runCatching { encoder?.codec?.stop() }
            runCatching { encoder?.codec?.release() }
            runCatching { encoder?.surface?.release() }
            runCatching { videoExtractor?.release() }
            runCatching { audio?.close() }
            runCatching { muxer?.release() }
            runCatching { spoolFile.delete() }
        }
    }

    private fun appendSpool(
        spoolFile: File,
        range: SurfaceTranscoderPolicy.ChunkRange,
        fps: Int,
        sink: MuxerSink,
        checkActive: () -> Unit,
    ): Int {
        val info = MediaCodec.BufferInfo()
        var buffer = ByteBuffer.allocateDirect(512 * 1024)
        var written = 0
        DataInputStream(BufferedInputStream(spoolFile.inputStream(), SPOOL_BUFFER_BYTES)).use { input ->
            while (true) {
                val size = try {
                    input.readInt()
                } catch (_: EOFException) {
                    break
                }
                val localPtsUs = input.readLong()
                val flags = input.readInt()
                if (size !in 1..MAX_VIDEO_SAMPLE_BYTES) {
                    throw IllegalStateException("Invalid spooled video sample size $size")
                }
                if (written == 0 && (flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) == 0) {
                    throw IllegalStateException("Chunk 1 did not start on an IDR keyframe")
                }
                if (size > buffer.capacity()) {
                    buffer = ByteBuffer.allocateDirect(size)
                }
                val bytes = ByteArray(size)
                input.readFully(bytes)
                buffer.clear()
                buffer.put(bytes)
                buffer.flip()
                val expectedPtsUs = SurfaceTranscoderPolicy.framePtsUs(range.startFrame + written, fps)
                val expectedLocalUs = SurfaceTranscoderPolicy.framePtsUs(written, fps)
                if (kotlin.math.abs(localPtsUs - expectedLocalUs) > 1L) {
                    throw IllegalStateException("Chunk 1 sample $written local PTS $localPtsUs != $expectedLocalUs")
                }
                checkActive()
                info.set(0, size, expectedPtsUs, flags)
                sink.writeSample(buffer, info, expectedPtsUs, checkActive)
                written++
            }
        }
        return written
    }

    private fun verifyCompatibleFormats(first: MediaFormat, second: MediaFormat, plan: SurfacePlan) {
        val csd0Match = SurfaceTranscoderPolicy.csdMatches(
            bytesOf(first, "csd-0"),
            bytesOf(first, "csd-1"),
            bytesOf(second, "csd-0"),
            bytesOf(second, "csd-1"),
        )
        if (!csd0Match) {
            throw IllegalStateException("Chunk encoders emitted mismatched SPS/PPS")
        }
        val (w2, h2) = visibleSize(second)
        if (w2 != plan.width || h2 != plan.height) {
            throw IllegalStateException("Chunk 1 output size ${w2}x$h2 != ${plan.width}x${plan.height}")
        }
        for (key in listOf(
            MediaFormat.KEY_COLOR_STANDARD,
            MediaFormat.KEY_COLOR_RANGE,
            MediaFormat.KEY_COLOR_TRANSFER,
        )) {
            if (formatIntOrNull(first, key) != formatIntOrNull(second, key)) {
                throw IllegalStateException("Chunk encoders emitted mismatched $key")
            }
        }
    }

    private fun bytesOf(format: MediaFormat, key: String): ByteArray? {
        val buffer = format.getByteBuffer(key) ?: return null
        val dup = buffer.duplicate()
        val bytes = ByteArray(dup.remaining())
        dup.get(bytes)
        return bytes
    }

    private fun probeOriginPtsUs(source: File, plan: SurfacePlan): Long {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(source.path)
            val track = findVideoTrack(extractor, plan)
            extractor.selectTrack(track)
            var minPts = Long.MAX_VALUE
            var seen = 0
            while (seen < 16) {
                val t = extractor.sampleTime
                if (t < 0L) break
                if (t < minPts) minPts = t
                if (!extractor.advance()) break
                seen++
            }
            if (minPts == Long.MAX_VALUE) throw IllegalStateException("Source video has no samples")
            minPts
        } finally {
            extractor.release()
        }
    }

    private fun ensureNotCancelled(cancelled: () -> Boolean) {
        if (cancelled()) throw CancellationException("Surface export cancelled")
    }

    private fun findVideoTrack(extractor: MediaExtractor, plan: SurfacePlan): Int {
        var videoTrack = -1
        var videoFormat: MediaFormat? = null
        for (index in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(index)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("video/")) {
                videoTrack = index
                videoFormat = format
                break
            }
        }
        if (videoTrack < 0 || videoFormat == null) {
            throw UnsupportedOperationException("Source has no video track")
        }
        val mime = videoFormat.getString(MediaFormat.KEY_MIME)
        if (!mime.equals(VIDEO_MIME, ignoreCase = true)) {
            throw UnsupportedOperationException("Source video is $mime, not H.264 AVC")
        }
        validateSdrAndOrientation(videoFormat)
        val (width, height) = visibleSize(videoFormat)
        if (width != plan.sourceWidth || height != plan.sourceHeight) {
            throw UnsupportedOperationException(
                "Source is ${width}x$height, expected ${plan.sourceWidth}x${plan.sourceHeight}",
            )
        }
        val sarWidth = formatIntOrNull(videoFormat, KEY_SAR_WIDTH)
        val sarHeight = formatIntOrNull(videoFormat, KEY_SAR_HEIGHT)
        if (sarWidth != null && sarHeight != null &&
            sarWidth > 0 && sarHeight > 0 && sarWidth != sarHeight
        ) {
            throw UnsupportedOperationException("Source has non-square pixels ($sarWidth:$sarHeight)")
        }
        return videoTrack
    }

    private data class EncoderSpec(
        val name: String,
        val level: Int,
        val maxSupportedRate: Double?,
        val maxConcurrentInstances: Int,
    )

    private fun selectEncoderSpec(plan: SurfacePlan): EncoderSpec {
        val candidates = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
            info.isEncoder && info.isHardwareAccelerated &&
                info.supportedTypes.any { it.equals(VIDEO_MIME, ignoreCase = true) }
        }
        if (candidates.isEmpty()) {
            throw UnsupportedOperationException("No hardware H.264 encoder available")
        }
        var lastError: Throwable? = null
        for (info in candidates) {
            val capabilities = try {
                info.getCapabilitiesForType(VIDEO_MIME)
            } catch (error: Throwable) {
                lastError = error
                continue
            }
            val videoCapabilities = capabilities.videoCapabilities ?: continue
            val encoderCapabilities = capabilities.encoderCapabilities ?: continue
            if (!encoderCapabilities.isBitrateModeSupported(
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
                )
            ) {
                lastError = UnsupportedOperationException("${info.name} has no VBR mode")
                continue
            }
            if (plan.bitrate !in videoCapabilities.bitrateRange ||
                !videoCapabilities.areSizeAndRateSupported(plan.width, plan.height, plan.fps.toDouble())
            ) continue
            val highLevels = capabilities.profileLevels
                .filter { it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh }
                .map { it.level }
            val level = SurfaceTranscoderPolicy.selectAvcHighLevel(
                highLevels,
                plan.width,
                plan.height,
                plan.fps,
                plan.bitrate,
            )
            if (level == null) {
                lastError = UnsupportedOperationException(
                    "${info.name} has no AVC High level covering ${plan.width}x${plan.height}@${plan.fps} ${plan.bitrate}bps",
                )
                continue
            }
            val maxRate = runCatching {
                videoCapabilities.getSupportedFrameRatesFor(plan.width, plan.height).upper
            }.getOrNull()
            return EncoderSpec(
                name = info.name,
                level = level,
                maxSupportedRate = maxRate,
                maxConcurrentInstances = capabilities.maxSupportedInstances,
            )
        }
        throw UnsupportedOperationException(
            "No compatible hardware H.264 High/VBR encoder",
            lastError,
        )
    }

    private fun createEncoder(spec: EncoderSpec, plan: SurfacePlan): HardwareEncoder {
        val iFrameSec = SurfaceTranscoderPolicy.iFrameIntervalSeconds(plan.keyInterval, plan.fps)
        val safeOpRate = SurfaceTranscoderPolicy.safeOperatingRate(plan.fps, spec.maxSupportedRate)
        val supportsVendorLowLatency = spec.name.startsWith("c2.qti.") &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            runCatching {
                val probe = MediaCodec.createByCodecName(spec.name)
                try {
                    QTI_LOW_LATENCY_KEY in probe.supportedVendorParameters
                } finally {
                    probe.release()
                }
            }.getOrDefault(false)

        // Try fastest quality-neutral QTI config first (verified 0.9996 SSIM /
        // 56.4 dB vs default on SM8635, ~1.9x single and ~3.2x 2-chunk speedup),
        // then relax optional hints cleanly on drivers that reject them.
        data class Attempt(val lowLatency: Boolean, val opRate: Int?, val priority: Int?, val maxBFrames: Boolean)
        val attempts = buildList {
            if (supportsVendorLowLatency) add(Attempt(lowLatency = true, opRate = safeOpRate, priority = 0, maxBFrames = true))
            add(Attempt(lowLatency = false, opRate = safeOpRate, priority = 0, maxBFrames = true))
            add(Attempt(lowLatency = false, opRate = null, priority = 1, maxBFrames = true))
            add(Attempt(lowLatency = false, opRate = null, priority = null, maxBFrames = false))
        }
        var lastError: Throwable? = null
        for (attempt in attempts) {
            var codec: MediaCodec? = null
            var surface: Surface? = null
            try {
                val format = MediaFormat.createVideoFormat(VIDEO_MIME, plan.width, plan.height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, plan.bitrate)
                    // Editor renders full-range RGB with Rec.709 primaries.
                    setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                    setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL)
                    setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                    setInteger(MediaFormat.KEY_FRAME_RATE, plan.fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameSec)
                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                    setInteger(MediaFormat.KEY_LEVEL, spec.level)
                    if (attempt.maxBFrames) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    attempt.opRate?.let { setInteger(MediaFormat.KEY_OPERATING_RATE, it) }
                    attempt.priority?.let { setInteger(MediaFormat.KEY_PRIORITY, it) }
                    if (attempt.lowLatency) setInteger(QTI_LOW_LATENCY_KEY, 1)
                }
                val created = MediaCodec.createByCodecName(spec.name)
                codec = created
                created.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val createdSurface = created.createInputSurface()
                surface = createdSurface
                created.start()
                return HardwareEncoder(
                    codec = created,
                    surface = createdSurface,
                    name = spec.name,
                    lowLatency = attempt.lowLatency,
                    operatingRate = attempt.opRate,
                    priority = attempt.priority,
                    iFrameIntervalSec = iFrameSec,
                )
            } catch (error: Throwable) {
                lastError = error
                runCatching { codec?.stop() }
                runCatching { codec?.release() }
                runCatching { surface?.release() }
            }
        }
        throw UnsupportedOperationException("Could not configure ${spec.name}", lastError)
    }

    private fun createDecoder(inputFormat: MediaFormat, surface: Surface): MediaCodec {
        val candidates = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
            !info.isEncoder && info.isHardwareAccelerated &&
                info.supportedTypes.any { it.equals(VIDEO_MIME, ignoreCase = true) }
        }
        if (candidates.isEmpty()) {
            throw UnsupportedOperationException("No hardware H.264 decoder available")
        }
        val maxRate = maxOf(60, 240)
        var lastError: Throwable? = null
        for (info in candidates) {
            for (withHints in listOf(true, false)) {
                var codec: MediaCodec? = null
                try {
                    val format = MediaFormat(inputFormat).apply {
                        setInteger(KEY_ALLOW_FRAME_DROP, 0)
                        if (withHints) {
                            setInteger(MediaFormat.KEY_OPERATING_RATE, maxRate)
                            setInteger(MediaFormat.KEY_PRIORITY, 0)
                        }
                    }
                    val created = MediaCodec.createByCodecName(info.name)
                    codec = created
                    created.configure(format, surface, null, 0)
                    created.start()
                    return created
                } catch (error: Throwable) {
                    lastError = error
                    runCatching { codec?.stop() }
                    runCatching { codec?.release() }
                }
            }
        }
        throw UnsupportedOperationException("No compatible hardware H.264 decoder", lastError)
    }
}

private class HardwareEncoder(
    val codec: MediaCodec,
    val surface: Surface,
    val name: String,
    val lowLatency: Boolean,
    val operatingRate: Int?,
    val priority: Int?,
    val iFrameIntervalSec: Int,
)

private interface EncodedVideoSink {
    fun onFormat(format: MediaFormat)
    fun writeSample(buffer: ByteBuffer, info: MediaCodec.BufferInfo, expectedPtsUs: Long, checkActive: () -> Unit)
}

private class MuxerSink(
    private val muxer: MediaMuxer,
    private val audio: AudioPassthrough?,
    private val audioTrack: Int,
    private val fps: Int,
) : EncodedVideoSink {
    var encoderFormat: MediaFormat? = null
        private set
    private var videoTrack = -1
    private var muxerStarted = false

    override fun onFormat(format: MediaFormat) {
        if (videoTrack >= 0) throw IllegalStateException("Encoder output format changed twice")
        encoderFormat = format
        videoTrack = muxer.addTrack(format)
        if (!muxerStarted) {
            muxer.start()
            muxerStarted = true
        }
    }

    override fun writeSample(
        buffer: ByteBuffer,
        info: MediaCodec.BufferInfo,
        expectedPtsUs: Long,
        checkActive: () -> Unit,
    ) {
        if (!muxerStarted || videoTrack < 0) {
            throw IllegalStateException("Encoder produced a sample before its format")
        }
        audio?.writeDue(muxer, audioTrack, expectedPtsUs, checkActive)
        muxer.writeSampleData(videoTrack, buffer, info)
    }

    fun finish(checkActive: () -> Unit) {
        if (!muxerStarted) throw IllegalStateException("Encoder produced no video samples")
        audio?.writeDue(muxer, audioTrack, Long.MAX_VALUE, checkActive)
    }
}

private class SpoolSink(
    private val file: File,
    private val startFrame: Int,
    private val fps: Int,
) : EncodedVideoSink, AutoCloseable {
    var encoderFormat: MediaFormat? = null
        private set
    private var out: DataOutputStream? = DataOutputStream(BufferedOutputStream(file.outputStream(), SPOOL_BUFFER_BYTES))
    private var scratch = ByteArray(256 * 1024)

    override fun onFormat(format: MediaFormat) {
        if (encoderFormat != null) throw IllegalStateException("Chunk 1 encoder format changed twice")
        encoderFormat = format
    }

    override fun writeSample(
        buffer: ByteBuffer,
        info: MediaCodec.BufferInfo,
        expectedPtsUs: Long,
        checkActive: () -> Unit,
    ) {
        val stream = out ?: throw IllegalStateException("Spool sink closed")
        val size = info.size
        if (size !in 1..MAX_VIDEO_SAMPLE_BYTES) {
            throw IllegalStateException("Invalid encoded video sample size $size")
        }
        if (size > scratch.size) scratch = ByteArray(size)
        buffer.get(scratch, 0, size)
        val localPtsUs = expectedPtsUs - SurfaceTranscoderPolicy.framePtsUs(startFrame, fps)
        stream.writeInt(size)
        stream.writeLong(localPtsUs)
        stream.writeInt(info.flags)
        stream.write(scratch, 0, size)
    }

    override fun close() {
        val stream = out ?: return
        out = null
        stream.flush()
        stream.close()
    }
}

private class ChunkStats(
    val seekWarmupMs: Long,
    val decodeWaitMs: Long,
    val drawMs: Long,
    val drainMs: Long,
    val sinkMs: Long,
)

private class ChunkPipeline(
    private val label: String,
    private val plan: SurfacePlan,
    private val range: SurfaceTranscoderPolicy.ChunkRange,
    private val originPtsUs: Long,
    private val videoExtractor: MediaExtractor,
    private val encoder: MediaCodec,
    private val decoder: MediaCodec,
    private val compositor: SurfaceCompositor,
    private val sink: EncodedVideoSink,
    private val cancelled: () -> Boolean,
    private val onFrame: (Int) -> Unit,
) {
    private val encoderInfo = MediaCodec.BufferInfo()
    private val decoderInfo = MediaCodec.BufferInfo()
    private val totalFrames = range.endFrame - range.startFrame
    private var encodedFrames = 0
    private var outputIndex = range.startFrame
    private var encoderEos = false

    private var inputEosQueued = false
    private var decoderEnded = false
    private var firstRawPtsUs: Long? = if (range.startFrame > 0) originPtsUs else null
    private var lastDecodedPtsUs = Long.MIN_VALUE

    // Unrendered current buffer is only held while seeking chunk 1 to startFrame.
    private var currentPtsUs: Long? = null
    private var heldCurrentIndex = -1
    private var pendingIndex = -1
    private var pendingPtsUs = 0L
    private var pendingHasEos = false

    private var lastProgressMs = SystemClock.elapsedRealtime()
    private var seekWarmupNs = 0L
    private var decodeWaitNs = 0L
    private var drawNs = 0L
    private var drainNs = 0L
    private var sinkNs = 0L

    fun execute(): ChunkStats {
        try {
            if (range.startFrame > 0) {
                val seekStart = System.nanoTime()
                seekToChunkStart()
                seekWarmupNs = System.nanoTime() - seekStart
            }
            encodeFrames()
            finishEncoder()
            return ChunkStats(
                seekWarmupMs = seekWarmupNs / 1_000_000L,
                decodeWaitMs = decodeWaitNs / 1_000_000L,
                drawMs = drawNs / 1_000_000L,
                drainMs = drainNs / 1_000_000L,
                sinkMs = sinkNs / 1_000_000L,
            )
        } finally {
            releaseBuffers()
        }
    }

    private fun seekToChunkStart() {
        val targetUs = range.startFrame * 1_000_000.0 / plan.fps
        while (true) {
            ensureActive()
            val current = currentPtsUs
            if (current == null) {
                if (pendingIndex < 0) {
                    if (decoderEnded) throw IllegalStateException("$label seek produced no frames")
                    pumpDecoder()
                    continue
                }
                // Hold the decoded frame without rendering until we know whether
                // it covers range.startFrame.
                heldCurrentIndex = pendingIndex
                currentPtsUs = pendingPtsUs
                pendingIndex = -1
                if (pendingHasEos) decoderEnded = true
                markProgress()
                continue
            }
            if (pendingIndex >= 0) {
                val next = pendingPtsUs
                if (next <= current) throw IllegalStateException("$label decoder timestamps are not monotonic")
                val boundaryUs = SurfaceTranscoderPolicy.frameBoundaryUs(current, next, plan.fps)
                if (targetUs <= boundaryUs) {
                    // This held frame covers range.startFrame; render it to GPU.
                    val renderIndex = heldCurrentIndex
                    heldCurrentIndex = -1
                    decoder.releaseOutputBuffer(renderIndex, true)
                    compositor.latchFrame(cancelled)
                    markProgress()
                    return
                }
                // Still before range.startFrame; discard without GPU render.
                val dropIndex = heldCurrentIndex
                heldCurrentIndex = -1
                decoder.releaseOutputBuffer(dropIndex, false)
                heldCurrentIndex = pendingIndex
                currentPtsUs = pendingPtsUs
                pendingIndex = -1
                if (pendingHasEos) decoderEnded = true
                markProgress()
                continue
            }
            if (decoderEnded) {
                val renderIndex = heldCurrentIndex
                heldCurrentIndex = -1
                decoder.releaseOutputBuffer(renderIndex, true)
                compositor.latchFrame(cancelled)
                markProgress()
                return
            }
            pumpDecoder()
        }
    }

    private fun encodeFrames() {
        while (outputIndex < range.endFrame) {
            ensureActive()
            val current = currentPtsUs
            if (current == null) {
                if (pendingIndex < 0) {
                    if (decoderEnded) throw IllegalStateException("$label source video produced no frames")
                    pumpDecoder()
                    continue
                }
                latchPending()
                continue
            }
            if (pendingIndex >= 0) {
                val next = pendingPtsUs
                if (next <= current) {
                    throw IllegalStateException("$label decoder timestamps are not monotonic")
                }
                val boundaryUs = SurfaceTranscoderPolicy.frameBoundaryUs(current, next, plan.fps)
                drawThrough(boundaryUs)
                if (outputIndex >= range.endFrame) break
                latchPending()
                continue
            }
            if (decoderEnded) {
                drawThrough(Double.POSITIVE_INFINITY)
                break
            }
            pumpDecoder()
        }
        releaseBuffers()
        if (outputIndex != range.endFrame) {
            throw IllegalStateException("$label rendered ${outputIndex - range.startFrame} of $totalFrames frames")
        }
        ensureActive()
    }

    private fun pumpDecoder() {
        val start = System.nanoTime()
        try {
            while (pendingIndex < 0 && !decoderEnded) {
                ensureActive()
                while (!inputEosQueued && feedDecoderInput()) ensureActive()
                when (val result = decoder.dequeueOutputBuffer(decoderInfo, POLL_TIMEOUT_US)) {
                    MediaCodec.INFO_TRY_AGAIN_LATER -> checkStall()
                    LEGACY_OUTPUT_BUFFERS_CHANGED -> Unit
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> markProgress()
                    else -> if (result >= 0) {
                        handleDecoderOutput(result, decoderInfo)
                    } else {
                        throw IllegalStateException("$label unexpected decoder dequeue result $result")
                    }
                }
            }
        } finally {
            decodeWaitNs += System.nanoTime() - start
        }
    }

    private fun feedDecoderInput(): Boolean {
        val inputIndex = decoder.dequeueInputBuffer(0L)
        if (inputIndex < 0) return false
        val sampleTimeUs = videoExtractor.sampleTime
        if (sampleTimeUs < 0L) {
            decoder.queueInputBuffer(inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            inputEosQueued = true
            markProgress()
            return false
        }
        val flags = videoExtractor.sampleFlags
        if (flags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED != 0) {
            throw UnsupportedOperationException("Protected video cannot be decoded")
        }
        if (flags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME != 0) {
            throw UnsupportedOperationException("Partial video samples cannot be decoded")
        }
        val buffer = decoder.getInputBuffer(inputIndex)
            ?: throw IllegalStateException("Decoder input buffer unavailable")
        buffer.clear()
        val size = videoExtractor.readSampleData(buffer, 0)
        if (size < 0) throw IllegalStateException("Could not read video sample at $sampleTimeUs")
        decoder.queueInputBuffer(inputIndex, 0, size, sampleTimeUs, 0)
        videoExtractor.advance()
        markProgress()
        return true
    }

    private fun handleDecoderOutput(index: Int, info: MediaCodec.BufferInfo) {
        val flags = info.flags
        val eos = flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
        if (info.size <= 0 || flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
            decoder.releaseOutputBuffer(index, false)
            if (eos) decoderEnded = true
            markProgress()
            return
        }
        val rawPtsUs = info.presentationTimeUs
        val first = firstRawPtsUs
        val relativePtsUs = if (first == null) {
            firstRawPtsUs = rawPtsUs
            0L
        } else {
            rawPtsUs - first
        }
        if (relativePtsUs < 0L || relativePtsUs <= lastDecodedPtsUs) {
            decoder.releaseOutputBuffer(index, false)
            throw IllegalStateException("$label decoder timestamps are not monotonic ($relativePtsUs <= $lastDecodedPtsUs)")
        }
        lastDecodedPtsUs = relativePtsUs
        pendingIndex = index
        pendingPtsUs = relativePtsUs
        pendingHasEos = eos
        markProgress()
    }

    private fun latchPending() {
        ensureActive()
        val index = pendingIndex
        val ptsUs = pendingPtsUs
        val eos = pendingHasEos
        val current = currentPtsUs
        if (current != null && ptsUs <= current) {
            throw IllegalStateException("$label decoder timestamps are not monotonic")
        }
        pendingIndex = -1
        decoder.releaseOutputBuffer(index, true)
        compositor.latchFrame(cancelled)
        currentPtsUs = ptsUs
        if (eos) decoderEnded = true
        markProgress()
    }

    private fun drawThrough(boundaryUs: Double) {
        while (outputIndex < range.endFrame) {
            val localIndex = outputIndex - range.startFrame
            val localPtsUs = SurfaceTranscoderPolicy.framePtsUs(localIndex, plan.fps)
            if (outputIndex * 1_000_000.0 / plan.fps > boundaryUs) break
            ensureActive()
            val index = outputIndex
            drainEncoder(0L)
            val drawStart = System.nanoTime()
            compositor.draw(index, localPtsUs)
            drawNs += System.nanoTime() - drawStart
            outputIndex = index + 1
            markProgress()
            onFrame(localIndex + 1)
        }
    }

    private fun releaseBuffers() {
        if (heldCurrentIndex >= 0) {
            val index = heldCurrentIndex
            heldCurrentIndex = -1
            runCatching { decoder.releaseOutputBuffer(index, false) }
        }
        if (pendingIndex >= 0) {
            val index = pendingIndex
            pendingIndex = -1
            runCatching { decoder.releaseOutputBuffer(index, false) }
        }
    }

    private fun drainEncoder(firstTimeoutUs: Long) {
        val start = System.nanoTime()
        try {
            var timeoutUs = firstTimeoutUs
            while (true) {
                ensureActive()
                val result = encoder.dequeueOutputBuffer(encoderInfo, timeoutUs)
                timeoutUs = 0L
                when {
                    result == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                    result == LEGACY_OUTPUT_BUFFERS_CHANGED -> Unit
                    result == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        handleEncoderFormat()
                        markProgress()
                    }
                    result >= 0 -> {
                        handleEncoderOutput(result, encoderInfo)
                        if (encoderEos) return
                    }
                    else -> throw IllegalStateException("$label unexpected encoder dequeue result $result")
                }
            }
        } finally {
            drainNs += System.nanoTime() - start
        }
    }

    private fun handleEncoderFormat() {
        val format = encoder.outputFormat
        val mime = format.getString(MediaFormat.KEY_MIME)
        if (!mime.equals(VIDEO_MIME, ignoreCase = true)) {
            throw UnsupportedOperationException("Encoder produced $mime instead of H.264")
        }
        val (width, height) = visibleSize(format)
        if (width != plan.width || height != plan.height) {
            throw IllegalStateException(
                "Encoder produced ${width}x$height instead of ${plan.width}x${plan.height}",
            )
        }
        sink.onFormat(format)
    }

    private fun handleEncoderOutput(index: Int, info: MediaCodec.BufferInfo) {
        val flags = info.flags
        val eos = flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
        if (flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
            encoder.releaseOutputBuffer(index, false)
            if (eos) finishEncoderOutput()
            return
        }
        if (info.size > 0) {
            if (encodedFrames >= totalFrames) {
                throw IllegalStateException("$label encoder produced more than $totalFrames frames")
            }
            val expectedLocalPtsUs = SurfaceTranscoderPolicy.framePtsUs(encodedFrames, plan.fps)
            if (info.presentationTimeUs != expectedLocalPtsUs) {
                throw IllegalStateException(
                    "$label encoder frame $encodedFrames PTS ${info.presentationTimeUs} does not match $expectedLocalPtsUs",
                )
            }
            val buffer = encoder.getOutputBuffer(index)
                ?: throw IllegalStateException("Encoder output buffer unavailable")
            buffer.position(info.offset)
            buffer.limit(info.offset + info.size)
            val rebasedPtsUs = SurfaceTranscoderPolicy.framePtsUs(range.startFrame + encodedFrames, plan.fps)
            val sinkStart = System.nanoTime()
            sink.writeSample(buffer, info, rebasedPtsUs, ::ensureActive)
            sinkNs += System.nanoTime() - sinkStart
            encodedFrames++
            markProgress()
        }
        encoder.releaseOutputBuffer(index, false)
        if (eos) finishEncoderOutput()
    }

    private fun finishEncoderOutput() {
        encoderEos = true
        if (encodedFrames != totalFrames) {
            throw IllegalStateException("$label encoder ended after $encodedFrames of $totalFrames frames")
        }
    }

    private fun finishEncoder() {
        ensureActive()
        if (!encoderEos) encoder.signalEndOfInputStream()
        while (!encoderEos) {
            ensureActive()
            drainEncoder(POLL_TIMEOUT_US)
            if (!encoderEos) checkStall()
        }
        if (encodedFrames != totalFrames) {
            throw IllegalStateException("$label encoded $encodedFrames of $totalFrames frames")
        }
    }

    private fun markProgress() {
        lastProgressMs = SystemClock.elapsedRealtime()
    }

    private fun checkStall() {
        if (SystemClock.elapsedRealtime() - lastProgressMs > STALL_TIMEOUT_MS) {
            throw IllegalStateException(
                "$label made no progress for ${STALL_TIMEOUT_MS / 1000} seconds",
            )
        }
    }

    private fun ensureActive() {
        if (cancelled()) throw CancellationException("Surface export cancelled")
        checkStall()
    }
}

private class AudioPassthrough private constructor(
    private val extractor: MediaExtractor,
    private val trackIndex: Int,
    val format: MediaFormat,
    private val audioDelayUs: Long,
) : AutoCloseable {
    private var buffer = ByteBuffer.allocateDirect(64 * 1024)
    private val sample = MediaCodec.BufferInfo()
    private val originUs: Long
    private var lastWrittenUs = -1L

    init {
        extractor.selectTrack(trackIndex)
        originUs = extractor.sampleTime
        require(originUs >= 0L) { "Missing first AAC sample" }
    }

    fun writeDue(muxer: MediaMuxer, track: Int, throughUs: Long, checkActive: () -> Unit) {
        while (extractor.sampleTime >= 0L) {
            val ptsUs = extractor.sampleTime - originUs + audioDelayUs
            if (ptsUs > throughUs) return
            checkActive()
            require(ptsUs > lastWrittenUs) { "Non-monotonic AAC timestamps" }
            val flags = extractor.sampleFlags
            require(flags and (MediaExtractor.SAMPLE_FLAG_ENCRYPTED or MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) == 0)
            val bytes = extractor.sampleSize
            require(bytes in 1..MAX_AUDIO_SAMPLE_BYTES) { "Invalid AAC sample size" }
            if (bytes > buffer.capacity()) buffer = ByteBuffer.allocateDirect(bytes.toInt())
            buffer.clear()
            check(extractor.readSampleData(buffer, 0) == bytes.toInt()) { "Truncated AAC sample" }
            val sync = flags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
            sample.set(0, bytes.toInt(), ptsUs, if (sync) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
            muxer.writeSampleData(track, buffer, sample)
            lastWrittenUs = ptsUs
            extractor.advance()
        }
    }

    override fun close() = extractor.release()

    companion object {
        fun open(file: File, audioDelayUs: Long): AudioPassthrough {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(file.path)
                val tracks = (0 until extractor.trackCount).filter {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                }
                val track = tracks.single()
                val format = extractor.getTrackFormat(track)
                require(format.getString(MediaFormat.KEY_MIME) == AUDIO_MIME)
                return AudioPassthrough(extractor, track, format, audioDelayUs)
            } catch (error: Throwable) {
                extractor.release()
                throw error
            }
        }
    }
}

private fun validateSdrAndOrientation(format: MediaFormat) {
    val rotation = formatInt(format, MediaFormat.KEY_ROTATION)
    if (((rotation % 360) + 360) % 360 != 0) {
        throw UnsupportedOperationException("Source video is rotated ($rotation degrees)")
    }
    val transfer = formatIntOrNull(format, MediaFormat.KEY_COLOR_TRANSFER)
    if (transfer == MediaFormat.COLOR_TRANSFER_ST2084 || transfer == MediaFormat.COLOR_TRANSFER_HLG) {
        throw UnsupportedOperationException("Source video has an HDR transfer function")
    }
    val standard = formatIntOrNull(format, MediaFormat.KEY_COLOR_STANDARD)
    if (standard == MediaFormat.COLOR_STANDARD_BT2020) {
        throw UnsupportedOperationException("Source video uses BT.2020 color primaries")
    }
    if (format.containsKey(KEY_HDR_STATIC_INFO) ||
        format.containsKey(KEY_HDR10_PLUS_INFO) ||
        format.containsKey("dolby-vision-profile") ||
        format.containsKey("dolby-vision-level")
    ) {
        throw UnsupportedOperationException("Source video carries HDR metadata")
    }
}

private fun visibleSize(format: MediaFormat): Pair<Int, Int> {
    val width = formatInt(format, MediaFormat.KEY_WIDTH)
    val height = formatInt(format, MediaFormat.KEY_HEIGHT)
    val left = formatIntOrNull(format, MediaFormat.KEY_CROP_LEFT) ?: return width to height
    val top = formatIntOrNull(format, MediaFormat.KEY_CROP_TOP) ?: return width to height
    val right = formatIntOrNull(format, MediaFormat.KEY_CROP_RIGHT) ?: return width to height
    val bottom = formatIntOrNull(format, MediaFormat.KEY_CROP_BOTTOM) ?: return width to height
    val croppedWidth = right - left + 1
    val croppedHeight = bottom - top + 1
    if (left < 0 || top < 0 || croppedWidth <= 0 || croppedHeight <= 0 ||
        croppedWidth > width || croppedHeight > height
    ) {
        return width to height
    }
    return croppedWidth to croppedHeight
}

private fun formatInt(format: MediaFormat, key: String): Int =
    formatIntOrNull(format, key) ?: 0

private fun formatIntOrNull(format: MediaFormat, key: String): Int? =
    if (format.containsKey(key)) format.getInteger(key) else null
