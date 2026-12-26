package app.tapswoop.android

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import kotlin.math.pow

/**
 * Pure classification of a negative `AudioRecord.read` result.
 *
 * `read` returns a negative error code instead of a sample count when the
 * device is gone or in a bad state (`ERROR_INVALID_OPERATION` -3,
 * `ERROR_DEAD_OBJECT` -6, `ERROR_BAD_VALUE` -2, `ERROR` -1). Naming the
 * code keeps the segment failure diagnosable, and [isFatal] is the gate the
 * encode loop uses instead of retrying a dead recorder. Raw codes are used
 * (not `AudioRecord` constants) so this stays free of Android types for JVM
 * tests; the values mirror the platform constants.
 */
object MicrophoneReadFailure {

    const val ERROR = -1
    const val ERROR_BAD_VALUE = -2
    const val ERROR_INVALID_OPERATION = -3
    const val ERROR_DEAD_OBJECT = -6

    fun isFatal(code: Int): Boolean = code < 0

    fun describe(code: Int): String = when (code) {
        ERROR_BAD_VALUE -> "Microphone read failed (ERROR_BAD_VALUE, $code)"
        ERROR_INVALID_OPERATION -> "Microphone read failed (ERROR_INVALID_OPERATION, $code)"
        ERROR_DEAD_OBJECT -> "Microphone read failed (ERROR_DEAD_OBJECT, $code)"
        ERROR -> "Microphone read failed (ERROR, $code)"
        else -> "Microphone read failed ($code)"
    }
}

/**
 * Bounded circular stereo PCM buffer (16-bit interleaved L/R) bridging the
 * non-blocking internal-audio reader and the mixer/encoder thread.
 *
 * Overflow drops the oldest frames so latency stays bounded and A/V sync
 * never drifts; underflow pads with zeros so silence never stalls encoding.
 * Free of Android types so JVM tests cover wrap-around and overflow directly.
 */
class PcmStereoRingBuffer(val capacityFrames: Int) {
    init {
        require(capacityFrames > 0) { "capacityFrames must be positive" }
    }

    private val data = ShortArray(capacityFrames * 2)
    private var readIndex = 0
    private var writeIndex = 0
    private var availableFrames = 0

    @Synchronized
    fun sizeFrames(): Int = availableFrames

    @Synchronized
    fun clear() {
        readIndex = 0
        writeIndex = 0
        availableFrames = 0
    }

    @Synchronized
    fun writeStereoFrame(left: Short, right: Short) {
        if (availableFrames == capacityFrames) {
            readIndex = (readIndex + 1) % capacityFrames
            availableFrames--
        }
        val offset = writeIndex * 2
        data[offset] = left
        data[offset + 1] = right
        writeIndex = (writeIndex + 1) % capacityFrames
        availableFrames++
    }

    /** Copies up to [frameCount] stereo frames into [out]; returns frames copied. */
    @Synchronized
    fun readStereo(out: ShortArray, frameCount: Int): Int {
        val count = minOf(frameCount, availableFrames, out.size / 2)
        for (i in 0 until count) {
            val src = readIndex * 2
            val dst = i * 2
            out[dst] = data[src]
            out[dst + 1] = data[src + 1]
            readIndex = (readIndex + 1) % capacityFrames
        }
        availableFrames -= count
        return count
    }

    /** Drops oldest queued frames until at most [targetFrames] remain. Returns dropped count. */
    @Synchronized
    fun dropOldestTo(targetFrames: Int): Int {
        val keep = targetFrames.coerceIn(0, capacityFrames)
        if (availableFrames <= keep) return 0
        val drop = availableFrames - keep
        readIndex = (readIndex + drop) % capacityFrames
        availableFrames -= drop
        return drop
    }
}

/**
 * Maps Android `STREAM_MUSIC` integer volume onto a perceptual software gain
 * curve so `AudioPlaybackCapture` tracks the user's volume rocker changes
 * naturally (matching speaker attenuation instead of flat pre-amp levels).
 * Pure Kotlin for JVM unit tests.
 */
object VolumeGainCurve {
    private const val PERCEPTUAL_EXPONENT = 1.5f

    fun gainForStreamVolume(current: Int, max: Int, muted: Boolean): Float = when {
        muted || max <= 0 || current <= 0 -> 0f
        current >= max -> 1f
        else -> (current.toFloat() / max.toFloat()).pow(PERCEPTUAL_EXPONENT)
    }
}

/**
 * Smooth per-frame linear gain ramp for 16-bit stereo PCM. Ramping over
 * ~15 ms prevents clicks/zipper noise whenever the user taps volume keys.
 * Pure Kotlin for JVM unit tests.
 */
class PcmVolumeScaler(
    private val rampFrames: Int = DEFAULT_RAMP_FRAMES,
    initialGain: Float = 1f,
) {
    private var currentGain = initialGain.coerceIn(0f, 1f)
    private var targetGain = currentGain

    fun getCurrentGain(): Float = currentGain

    fun setTargetGain(gain: Float) {
        targetGain = gain.coerceIn(0f, 1f)
    }

    fun snapTo(gain: Float) {
        val clamped = gain.coerceIn(0f, 1f)
        currentGain = clamped
        targetGain = clamped
    }

    fun applyInPlaceStereoLe16(pcm: ByteArray, byteCount: Int) {
        val frames = (byteCount.coerceAtMost(pcm.size)) / 4
        if (frames <= 0) return
        if (currentGain == 1f && targetGain == 1f) return
        if (currentGain == 0f && targetGain == 0f) {
            PcmMixer.zeroIfMuted(pcm, frames * 4, true)
            return
        }
        val maxStep = if (rampFrames > 0) 1f / rampFrames else 1f
        for (i in 0 until frames) {
            val g = stepGain(maxStep)
            val off = i * 4
            val l = (PcmMixer.readLe16(pcm, off) * g).toInt()
            val r = (PcmMixer.readLe16(pcm, off + 2) * g).toInt()
            PcmMixer.writeLe16(pcm, off, l)
            PcmMixer.writeLe16(pcm, off + 2, r)
        }
    }

    fun applyInPlaceStereoShorts(samples: ShortArray, frameCount: Int) {
        val frames = minOf(frameCount, samples.size / 2)
        if (frames <= 0) return
        if (currentGain == 1f && targetGain == 1f) return
        if (currentGain == 0f && targetGain == 0f) {
            for (i in 0 until frames * 2) samples[i] = 0
            return
        }
        val maxStep = if (rampFrames > 0) 1f / rampFrames else 1f
        for (i in 0 until frames) {
            val g = stepGain(maxStep)
            val off = i * 2
            samples[off] = (samples[off] * g).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            samples[off + 1] = (samples[off + 1] * g).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }

    private fun stepGain(maxStep: Float): Float {
        val diff = targetGain - currentGain
        currentGain = if (kotlin.math.abs(diff) <= maxStep) {
            targetGain
        } else if (diff > 0f) {
            currentGain + maxStep
        } else {
            currentGain - maxStep
        }
        return currentGain
    }

    companion object {
        const val DEFAULT_RAMP_FRAMES = 720 // 15 ms at 48 kHz
    }
}

/**
 * Pure 16-bit little-endian PCM helpers for live mic mute and dual-source
 * (microphone + internal device audio) mixing. Zero Android dependencies.
 */
object PcmMixer {

    fun zeroIfMuted(pcm: ByteArray, byteCount: Int, muted: Boolean) {
        if (!muted) return
        val limit = byteCount.coerceIn(0, pcm.size)
        for (i in 0 until limit) pcm[i] = 0
    }

    fun readLe16(data: ByteArray, offset: Int): Int {
        val lo = data[offset].toInt() and 0xFF
        val hi = data[offset + 1].toInt()
        return (hi shl 8) or lo
    }

    fun writeLe16(data: ByteArray, offset: Int, sample: Int) {
        val clamped = sample.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        data[offset] = (clamped and 0xFF).toByte()
        data[offset + 1] = ((clamped ushr 8) and 0xFF).toByte()
    }

    /**
     * Smoothly fades the tail of [samples] from the last valid stereo frame
     * down to zero across [fadeFrames] frames when a secondary ring underflows,
     * avoiding a hard step click.
     */
    fun applyUnderflowFadeOut(
        samples: ShortArray,
        validFrames: Int,
        totalFrames: Int,
        fadeFrames: Int = 96,
    ) {
        if (validFrames <= 0 || validFrames >= totalFrames) return
        val maxEnd = minOf(totalFrames, samples.size / 2)
        val lastIdx = (validFrames - 1) * 2
        if (lastIdx + 1 >= samples.size) return
        val lastL = samples[lastIdx].toInt()
        val lastR = samples[lastIdx + 1].toInt()
        if (lastL == 0 && lastR == 0) return
        val span = minOf(fadeFrames, maxEnd - validFrames).coerceAtLeast(1)
        for (i in 0 until span) {
            val factor = (span - i).toFloat() / (span + 1).toFloat()
            val dst = (validFrames + i) * 2
            samples[dst] = (lastL * factor).toInt().toShort()
            samples[dst + 1] = (lastR * factor).toInt().toShort()
        }
    }

    /**
     * Mixes [frameCount] frames of optional [mic] (16-bit LE mono or stereo)
     * and optional [sysStereo] (interleaved stereo shorts) into 16-bit LE
     * stereo [out] with saturating clamping. Muting zeroes only the mic
     * contribution so device playback audio keeps recording uninterrupted.
     */
    fun mixIntoStereo(
        out: ByteArray,
        frameCount: Int,
        mic: ByteArray?,
        micChannels: Int,
        micMuted: Boolean,
        sysStereo: ShortArray?,
        sysFrames: Int,
    ) {
        val micStride = if (micChannels == 2) 4 else 2
        val useMic = mic != null && !micMuted
        for (i in 0 until frameCount) {
            var left = 0
            var right = 0
            if (useMic) {
                val micOffset = i * micStride
                if (micOffset + micStride <= mic.size) {
                    val mL = readLe16(mic, micOffset)
                    val mR = if (micChannels == 2) readLe16(mic, micOffset + 2) else mL
                    left += mL
                    right += mR
                }
            }
            if (sysStereo != null && i < sysFrames) {
                val sysOffset = i * 2
                if (sysOffset + 1 < sysStereo.size) {
                    left += sysStereo[sysOffset].toInt()
                    right += sysStereo[sysOffset + 1].toInt()
                }
            }
            val dst = i * 4
            writeLe16(out, dst, left)
            writeLe16(out, dst + 2, right)
        }
    }

    /**
     * Converts 16-bit LE PCM ([srcChannels] = 1 or 2) into stereo frames and
     * pushes them into [ring], linearly resampling if [srcRate] != [dstRate].
     */
    fun pushPcmToStereoRing(
        ring: PcmStereoRingBuffer,
        pcm: ByteArray,
        byteCount: Int,
        srcChannels: Int,
        srcRate: Int,
        dstRate: Int,
    ) {
        val stride = if (srcChannels == 2) 4 else 2
        val inFrames = byteCount / stride
        if (inFrames <= 0) return
        if (srcRate <= 0 || dstRate <= 0 || srcRate == dstRate) {
            for (i in 0 until inFrames) {
                val offset = i * stride
                val l = readLe16(pcm, offset).toShort()
                val r = if (srcChannels == 2) readLe16(pcm, offset + 2).toShort() else l
                ring.writeStereoFrame(l, r)
            }
            return
        }
        val outFrames = ((inFrames.toLong() * dstRate) / srcRate).toInt().coerceAtLeast(1)
        val step = inFrames.toDouble() / outFrames
        for (i in 0 until outFrames) {
            val pos = (i * step).coerceIn(0.0, (inFrames - 1).toDouble())
            val idx0 = pos.toInt()
            val idx1 = minOf(idx0 + 1, inFrames - 1)
            val frac = pos - idx0
            val off0 = idx0 * stride
            val off1 = idx1 * stride
            val l0 = readLe16(pcm, off0)
            val l1 = readLe16(pcm, off1)
            val r0 = if (srcChannels == 2) readLe16(pcm, off0 + 2) else l0
            val r1 = if (srcChannels == 2) readLe16(pcm, off1 + 2) else l1
            val l = (l0 + (l1 - l0) * frac).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            val r = (r0 + (r1 - r0) * frac).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            ring.writeStereoFrame(l, r)
        }
    }
}

/**
 * One segment's audio stream: microphone, internal device playback audio
 * (`AudioPlaybackCapture`), or both mixed into one continuous AAC track on
 * the same monotonic clock as screen frames.
 */
internal class MicrophoneCapture private constructor(
    val file: File,
    private val primary: AudioRecord,
    private val primaryIsSystemAudio: Boolean,
    private val secondarySystem: AudioRecord?,
    private val secondarySampleRate: Int,
    private val codec: MediaCodec,
    private val muxer: MediaMuxer,
    private val sampleRate: Int,
    private val outputChannels: Int,
    val hasMicrophone: Boolean,
    val hasSystemAudio: Boolean,
    initialMuted: Boolean,
    initialSystemFailure: Throwable?,
    private val systemVolumeProvider: (() -> Float)?,
) {
    val finished = CountDownLatch(1)

    @Volatile
    var sampleCount = 0
        private set

    /** Kept separately because an MP4 reader may normalize a track's first timestamp. */
    @Volatile
    var firstSamplePtsUs = -1L
        private set

    @Volatile
    var failure: Throwable? = null
        private set

    /** Non-fatal secondary AudioPlaybackCapture error (primary mic keeps recording). */
    @Volatile
    var systemAudioFailure: Throwable? = initialSystemFailure
        private set

    @Volatile
    private var muted = initialMuted

    @Volatile
    private var stopping = false

    @Volatile
    private var stopAtUs = Long.MAX_VALUE

    private val info = MediaCodec.BufferInfo()
    private var trackIndex = -1
    private var muxerStarted = false
    private var secondaryThread: Thread? = null

    fun setMuted(value: Boolean) {
        muted = value
    }

    fun isMuted(): Boolean = muted

    /** Stops the source(s) immediately and lets the worker finish the AAC stream. */
    fun requestStop(atUs: Long = System.nanoTime() / 1000L) {
        stopAtUs = atUs
        stopping = true
        // Unblocks reads without releasing resources underneath the worker.
        runCatching { primary.stop() }
        runCatching { secondarySystem?.stop() }
    }

    private fun encode() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        val sysRing = secondarySystem?.let { PcmStereoRingBuffer(RING_CAPACITY_FRAMES) }
        if (secondarySystem != null && sysRing != null) {
            secondaryThread = Thread(
                { readSecondarySystemAudio(secondarySystem, sysRing) },
                "tapswoop-sysaudio",
            ).apply {
                isDaemon = true
                start()
            }
        }
        try {
            if (primaryIsSystemAudio) {
                encodeSystemOnly()
            } else {
                encodeWithMicClock(sysRing)
            }
            drainEndOfStream()
        } catch (error: Throwable) {
            failure = error
            Log.e(TAG, "audio segment failed", error)
        } finally {
            stopping = true
            runCatching { secondarySystem?.stop() }
            runCatching { secondaryThread?.join(SECONDARY_JOIN_TIMEOUT_MS) }
            runCatching { secondarySystem?.release() }
            runCatching { primary.stop() }
            runCatching { primary.release() }
            runCatching { codec.stop() }
            runCatching { codec.release() }
            if (muxerStarted) {
                // Keep the first failure: a read error is the root cause,
                // and a cleanup error overwriting it would hide why audio
                // actually stopped.
                runCatching { muxer.stop() }.onFailure { if (failure == null) failure = it }
            }
            runCatching { muxer.release() }
            finished.countDown()
            Log.i(
                TAG,
                "audio segment finished: $sampleCount samples (mic=$hasMicrophone sys=$hasSystemAudio muted=$muted)",
            )
        }
    }

    private var endPtsUs = 0L

    private fun newSystemVolumeScaler(): PcmVolumeScaler {
        val rampFrames = (sampleRate * VOLUME_RAMP_MS / 1000).coerceAtLeast(1)
        val initial = systemVolumeProvider?.let { runCatching(it).getOrDefault(1f) } ?: 1f
        return PcmVolumeScaler(rampFrames = rampFrames, initialGain = initial)
    }

    private fun pollSystemVolumeIfDue(scaler: PcmVolumeScaler, nowUs: Long, lastPollUs: Long): Long {
        val provider = systemVolumeProvider ?: return lastPollUs
        if (lastPollUs >= 0L && nowUs - lastPollUs < VOLUME_POLL_INTERVAL_US) return lastPollUs
        val gain = runCatching(provider).getOrDefault(scaler.getCurrentGain())
        if (lastPollUs < 0L) scaler.snapTo(gain) else scaler.setTargetGain(gain)
        return nowUs
    }

    private fun encodeWithMicClock(sysRing: PcmStereoRingBuffer?) {
        val micPcm = ByteArray(FRAMES_PER_READ * MONO_BYTES_PER_FRAME)
        val outStereo = if (outputChannels == 2) ByteArray(FRAMES_PER_READ * STEREO_BYTES_PER_FRAME) else null
        val sysShorts = if (outputChannels == 2) ShortArray(FRAMES_PER_READ * 2) else null
        val volumeScaler = if (outputChannels == 2) newSystemVolumeScaler() else null
        var lastVolumePollUs = -1L
        val prebufferFrames = sampleRate * DUAL_PREBUFFER_MS / 1000
        val maxDriftFrames = sampleRate * DUAL_MAX_DRIFT_MS / 1000
        var sysPrimed = false
        val timestamp = AudioTimestamp()
        var framesRead = 0L
        var originUs = -1L
        var consecutiveEmptyReads = 0

        while (!stopping) {
            val count = primary.read(micPcm, 0, micPcm.size, AudioRecord.READ_BLOCKING)
            if (count < 0) {
                if (stopping) break
                throw IOException(MicrophoneReadFailure.describe(count))
            }
            if (count == 0) {
                if (stopping) break
                consecutiveEmptyReads++
                if (primary.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    throw IOException("Microphone stopped unexpectedly during recording")
                }
                if (consecutiveEmptyReads >= MAX_CONSECUTIVE_EMPTY_READS) {
                    throw IOException("Microphone read returned no audio")
                }
                continue
            }
            consecutiveEmptyReads = 0
            val frames = count / MONO_BYTES_PER_FRAME
            if (originUs < 0L) {
                originUs = if (
                    primary.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_MONOTONIC) ==
                    AudioRecord.SUCCESS
                ) {
                    timestamp.nanoTime / 1000L - timestamp.framePosition * 1_000_000L / sampleRate
                } else {
                    System.nanoTime() / 1000L - frames * 1_000_000L / sampleRate
                }
            }
            val ptsUs = originUs + framesRead * 1_000_000L / sampleRate
            framesRead += frames
            val stopBoundary = stopAtUs
            val usableFrames = if (stopBoundary == Long.MAX_VALUE) frames else minOf(
                frames.toLong(),
                (stopBoundary - ptsUs).coerceAtLeast(0L) * sampleRate / 1_000_000L,
            ).toInt()
            if (usableFrames > 0) {
                val isMuted = muted
                if (outStereo != null && sysShorts != null && volumeScaler != null) {
                    lastVolumePollUs = pollSystemVolumeIfDue(volumeScaler, ptsUs, lastVolumePollUs)
                    val sysFrames = if (sysRing != null) {
                        val queued = sysRing.sizeFrames()
                        if (!sysPrimed && queued >= prebufferFrames) sysPrimed = true
                        if (queued > maxDriftFrames) sysRing.dropOldestTo(prebufferFrames)
                        if (sysPrimed) {
                            val read = sysRing.readStereo(sysShorts, usableFrames)
                            if (read < usableFrames) {
                                // Smooth tail fade prevents click; re-prime only on complete drain.
                                if (read > 0) {
                                    PcmMixer.applyUnderflowFadeOut(sysShorts, read, usableFrames)
                                } else {
                                    sysPrimed = false
                                }
                            }
                            read
                        } else {
                            0
                        }
                    } else {
                        0
                    }
                    if (sysFrames > 0) {
                        volumeScaler.applyInPlaceStereoShorts(sysShorts, sysFrames)
                    }
                    PcmMixer.mixIntoStereo(
                        out = outStereo,
                        frameCount = usableFrames,
                        mic = micPcm,
                        micChannels = 1,
                        micMuted = isMuted,
                        sysStereo = sysShorts,
                        sysFrames = sysFrames,
                    )
                    queuePcm(outStereo, usableFrames * STEREO_BYTES_PER_FRAME, ptsUs)
                } else {
                    val usableBytes = usableFrames * MONO_BYTES_PER_FRAME
                    PcmMixer.zeroIfMuted(micPcm, usableBytes, isMuted)
                    queuePcm(micPcm, usableBytes, ptsUs)
                }
                endPtsUs = ptsUs + usableFrames * 1_000_000L / sampleRate
            }
            drainOutput()
        }
    }

    private fun encodeSystemOnly() {
        val sysPcm = ByteArray(FRAMES_PER_READ * STEREO_BYTES_PER_FRAME + STEREO_BYTES_PER_FRAME)
        val silence = ByteArray(FRAMES_PER_READ * STEREO_BYTES_PER_FRAME)
        val volumeScaler = newSystemVolumeScaler()
        var lastVolumePollUs = -1L
        var carryBytes = 0
        val timestamp = AudioTimestamp()
        var framesRead = 0L
        var originUs = System.nanoTime() / 1000L
        var timestampAnchored = false

        while (!stopping) {
            val readSpace = (FRAMES_PER_READ * STEREO_BYTES_PER_FRAME).coerceAtMost(sysPcm.size - carryBytes)
            val count = primary.read(sysPcm, carryBytes, readSpace, AudioRecord.READ_NON_BLOCKING)
            if (count < 0) {
                if (stopping) break
                throw IOException("Device audio capture failed (${MicrophoneReadFailure.describe(count)})")
            }
            if (count == 0) {
                if (stopping) break
                if (primary.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    throw IOException("Device audio capture stopped unexpectedly")
                }
                val nowUs = System.nanoTime() / 1000L
                val elapsedFrames = ((nowUs - originUs) * sampleRate / 1_000_000L).coerceAtLeast(0L)
                if (elapsedFrames - framesRead >= sampleRate / 4L) {
                    val ptsUs = originUs + framesRead * 1_000_000L / sampleRate
                    lastVolumePollUs = pollSystemVolumeIfDue(volumeScaler, ptsUs, lastVolumePollUs)
                    val stopBoundary = stopAtUs
                    val usableFrames = if (stopBoundary == Long.MAX_VALUE) FRAMES_PER_READ else minOf(
                        FRAMES_PER_READ.toLong(),
                        (stopBoundary - ptsUs).coerceAtLeast(0L) * sampleRate / 1_000_000L,
                    ).toInt()
                    framesRead += usableFrames
                    if (usableFrames > 0) {
                        queuePcm(silence, usableFrames * STEREO_BYTES_PER_FRAME, ptsUs)
                        endPtsUs = ptsUs + usableFrames * 1_000_000L / sampleRate
                    }
                    drainOutput()
                } else {
                    try {
                        Thread.sleep(NON_BLOCKING_SLEEP_MS)
                    } catch (_: InterruptedException) {
                        if (stopping) break
                    }
                }
                continue
            }
            val totalBytes = carryBytes + count
            val frames = totalBytes / STEREO_BYTES_PER_FRAME
            val alignedBytes = frames * STEREO_BYTES_PER_FRAME
            carryBytes = totalBytes - alignedBytes
            if (frames <= 0) continue
            if (!timestampAnchored && framesRead == 0L) {
                if (
                    primary.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_MONOTONIC) ==
                    AudioRecord.SUCCESS
                ) {
                    originUs = timestamp.nanoTime / 1000L - timestamp.framePosition * 1_000_000L / sampleRate
                } else {
                    originUs = System.nanoTime() / 1000L - frames * 1_000_000L / sampleRate
                }
                timestampAnchored = true
            }
            val ptsUs = originUs + framesRead * 1_000_000L / sampleRate
            framesRead += frames
            lastVolumePollUs = pollSystemVolumeIfDue(volumeScaler, ptsUs, lastVolumePollUs)
            val stopBoundary = stopAtUs
            val usableFrames = if (stopBoundary == Long.MAX_VALUE) frames else minOf(
                frames.toLong(),
                (stopBoundary - ptsUs).coerceAtLeast(0L) * sampleRate / 1_000_000L,
            ).toInt()
            if (usableFrames > 0) {
                val usableBytes = usableFrames * STEREO_BYTES_PER_FRAME
                volumeScaler.applyInPlaceStereoLe16(sysPcm, usableBytes)
                queuePcm(sysPcm, usableBytes, ptsUs)
                endPtsUs = ptsUs + usableFrames * 1_000_000L / sampleRate
            }
            if (carryBytes > 0) {
                System.arraycopy(sysPcm, alignedBytes, sysPcm, 0, carryBytes)
            }
            drainOutput()
        }
    }

    private fun readSecondarySystemAudio(sysRecord: AudioRecord, ring: PcmStereoRingBuffer) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        val sysPcm = ByteArray(FRAMES_PER_READ * STEREO_BYTES_PER_FRAME + STEREO_BYTES_PER_FRAME)
        var carryBytes = 0
        try {
            while (!stopping) {
                val readSpace = (FRAMES_PER_READ * STEREO_BYTES_PER_FRAME).coerceAtMost(sysPcm.size - carryBytes)
                val count = sysRecord.read(sysPcm, carryBytes, readSpace, AudioRecord.READ_NON_BLOCKING)
                if (count < 0) {
                    if (stopping) break
                    throw IOException("Device audio capture failed (${MicrophoneReadFailure.describe(count)})")
                }
                if (count == 0) {
                    if (stopping) break
                    if (sysRecord.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                        throw IOException("Device audio capture stopped unexpectedly")
                    }
                    try {
                        Thread.sleep(SECONDARY_IDLE_SLEEP_MS)
                    } catch (_: InterruptedException) {
                        if (stopping) break
                    }
                    continue
                }
                val totalBytes = carryBytes + count
                val alignedBytes = (totalBytes / STEREO_BYTES_PER_FRAME) * STEREO_BYTES_PER_FRAME
                carryBytes = totalBytes - alignedBytes
                if (alignedBytes > 0) {
                    PcmMixer.pushPcmToStereoRing(
                        ring = ring,
                        pcm = sysPcm,
                        byteCount = alignedBytes,
                        srcChannels = 2,
                        srcRate = secondarySampleRate,
                        dstRate = sampleRate,
                    )
                }
                if (carryBytes > 0) {
                    System.arraycopy(sysPcm, alignedBytes, sysPcm, 0, carryBytes)
                }
            }
        } catch (error: Throwable) {
            systemAudioFailure = error
            Log.w(TAG, "secondary device audio stopped; microphone continues", error)
        }
    }

    private fun drainEndOfStream() {
        val deadline = SystemClock.elapsedRealtime() + DRAIN_TIMEOUT_MS
        var eosQueued = false
        var eosReceived = false
        while (!eosReceived && SystemClock.elapsedRealtime() < deadline) {
            if (!eosQueued) {
                val index = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                if (index >= 0) {
                    codec.queueInputBuffer(index, 0, 0, endPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    eosQueued = true
                }
            }
            eosReceived = drainOutput(DEQUEUE_TIMEOUT_US)
        }
        if (!eosReceived) throw IOException("Audio encoder did not finish")
    }

    private fun queuePcm(pcm: ByteArray, count: Int, ptsUs: Long) {
        val deadline = SystemClock.elapsedRealtime() + DRAIN_TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            val index = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
            if (index >= 0) {
                val input = codec.getInputBuffer(index) ?: throw IOException("Missing AAC input buffer")
                input.clear()
                if (input.remaining() < count) throw IOException("AAC input buffer is too small")
                input.put(pcm, 0, count)
                codec.queueInputBuffer(index, 0, count, ptsUs, 0)
                return
            }
            drainOutput()
        }
        throw IOException("Audio encoder stopped accepting audio")
    }

    /** Only this worker touches the muxer. Returns true after codec EOS. */
    private fun drainOutput(timeoutUs: Long = 0L): Boolean {
        while (true) {
            when (val index = codec.dequeueOutputBuffer(info, timeoutUs)) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> return false
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (muxerStarted) throw IOException("AAC format changed during recording")
                    trackIndex = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                    muxerStarted = true
                }
                else -> if (index >= 0) {
                    try {
                        val buffer = codec.getOutputBuffer(index)
                        if (info.size > 0 && buffer != null && muxerStarted &&
                            info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                        ) {
                            if (firstSamplePtsUs < 0L) firstSamplePtsUs = info.presentationTimeUs
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            muxer.writeSampleData(trackIndex, buffer, info)
                            sampleCount++
                        }
                    } finally {
                        codec.releaseOutputBuffer(index, false)
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
                }
            }
        }
    }

    companion object {
        private const val TAG = "MicrophoneCapture"
        private val CANDIDATE_SAMPLE_RATES = intArrayOf(48_000, 44_100)
        private const val MONO_BYTES_PER_FRAME = 2
        private const val STEREO_BYTES_PER_FRAME = 4
        private const val FRAMES_PER_READ = 1024
        private const val RING_CAPACITY_FRAMES = 16_384 // ~340 ms at 48 kHz
        private const val MONO_BIT_RATE = 128_000
        private const val STEREO_BIT_RATE = 160_000
        private const val DEQUEUE_TIMEOUT_US = 10_000L
        private const val DRAIN_TIMEOUT_MS = 3_000L
        private const val SECONDARY_JOIN_TIMEOUT_MS = 500L
        private const val NON_BLOCKING_SLEEP_MS = 2L
        private const val SECONDARY_IDLE_SLEEP_MS = 2L
        private const val DUAL_PREBUFFER_MS = 60
        private const val DUAL_MAX_DRIFT_MS = 180
        private const val VOLUME_RAMP_MS = 15
        private const val VOLUME_POLL_INTERVAL_US = 50_000L

        /** Blocking reads return 0 only from a stopped/wedged recorder; bound the spin. */
        const val MAX_CONSECUTIVE_EMPTY_READS = 50

        /**
         * Starts a microphone-only segment (existing signature preserved).
         */
        fun start(file: File, initialMuted: Boolean = false): MicrophoneCapture =
            start(
                file = file,
                capturesMicrophone = true,
                capturesSystemAudio = false,
                projection = null,
                initialMuted = initialMuted,
            )

        /**
         * Starts an audio segment capturing microphone, internal device playback
         * audio (`AudioPlaybackCapture`), or both mixed into one AAC track.
         *
         * [ScreenCaptureService] checks RECORD_AUDIO before calling this and
         * passes no Context here; AudioRecord.Builder.build()/startRecording()
         * surface a SecurityException if the grant vanished, and the catch
         * below releases every partially created resource and deletes [file].
         */
        @SuppressLint("MissingPermission")
        fun start(
            file: File,
            capturesMicrophone: Boolean,
            capturesSystemAudio: Boolean,
            projection: MediaProjection?,
            initialMuted: Boolean = false,
            systemVolumeProvider: (() -> Float)? = null,
        ): MicrophoneCapture {
            val wantSys = capturesSystemAudio && projection != null
            require(capturesMicrophone || wantSys) { "At least one audio source must be enabled" }

            var primary: AudioRecord? = null
            var secondary: AudioRecord? = null
            var codec: MediaCodec? = null
            var muxer: MediaMuxer? = null
            var initialSystemFailure: Throwable? = null
            try {
                val openedRate: Int
                val primaryIsSystem: Boolean
                var secondaryRate = 0
                var actualSys = false

                if (capturesMicrophone) {
                    val (micRecord, micRate) = openMicRecorder()
                    primary = micRecord
                    openedRate = micRate
                    primaryIsSystem = false
                    if (wantSys) {
                        try {
                            val (sysRecord, sysRate) = openSystemRecorder(projection, preferredRate = micRate)
                            secondary = sysRecord
                            secondaryRate = sysRate
                            actualSys = true
                        } catch (error: Throwable) {
                            initialSystemFailure = error
                            Log.w(TAG, "could not start device audio alongside microphone", error)
                        }
                    }
                } else {
                    val (sysRecord, sysRate) = openSystemRecorder(projection!!, preferredRate = CANDIDATE_SAMPLE_RATES.first())
                    primary = sysRecord
                    openedRate = sysRate
                    primaryIsSystem = true
                    actualSys = true
                }

                val outputChannels = if (actualSys) 2 else 1
                val bitRate = if (actualSys) STEREO_BIT_RATE else MONO_BIT_RATE
                val maxInputBytes = FRAMES_PER_READ * outputChannels * MONO_BYTES_PER_FRAME

                codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                val format = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_AAC,
                    openedRate,
                    outputChannels,
                ).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxInputBytes)
                }
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                codec.start()

                primary.startRecording()
                if (primary.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    throw IOException(
                        if (primaryIsSystem) "Could not start device audio capture"
                        else "Could not start the microphone",
                    )
                }
                if (secondary != null) {
                    try {
                        secondary.startRecording()
                        if (secondary.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                            throw IOException("Could not start device audio capture")
                        }
                    } catch (error: Throwable) {
                        initialSystemFailure = error
                        Log.w(TAG, "device audio did not enter recording state; continuing with mic", error)
                        runCatching { secondary.stop() }
                        runCatching { secondary.release() }
                        secondary = null
                        actualSys = false
                    }
                }

                val capture = MicrophoneCapture(
                    file = file,
                    primary = primary,
                    primaryIsSystemAudio = primaryIsSystem,
                    secondarySystem = secondary,
                    secondarySampleRate = secondaryRate,
                    codec = codec,
                    muxer = muxer,
                    sampleRate = openedRate,
                    outputChannels = outputChannels,
                    hasMicrophone = capturesMicrophone,
                    hasSystemAudio = actualSys,
                    initialMuted = initialMuted,
                    initialSystemFailure = initialSystemFailure,
                    systemVolumeProvider = systemVolumeProvider,
                )
                Thread({ capture.encode() }, "tapswoop-microphone").apply { isDaemon = true }.start()
                return capture
            } catch (error: Throwable) {
                runCatching { secondary?.stop() }
                runCatching { secondary?.release() }
                runCatching { primary?.stop() }
                runCatching { primary?.release() }
                runCatching { codec?.stop() }
                runCatching { codec?.release() }
                runCatching { muxer?.release() }
                file.delete()
                throw error
            }
        }

        @SuppressLint("MissingPermission")
        private fun openMicRecorder(): Pair<AudioRecord, Int> {
            for (rate in CANDIDATE_SAMPLE_RATES) {
                val minSize = AudioRecord.getMinBufferSize(
                    rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                )
                if (minSize <= 0) continue
                val candidate = runCatching {
                    AudioRecord.Builder()
                        .setAudioSource(MediaRecorder.AudioSource.MIC)
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setSampleRate(rate)
                                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .build(),
                        )
                        .setBufferSizeInBytes(maxOf(minSize * 4, FRAMES_PER_READ * MONO_BYTES_PER_FRAME * 8))
                        .build()
                }.getOrNull()
                if (candidate != null && candidate.state == AudioRecord.STATE_INITIALIZED) {
                    return candidate to rate
                }
                runCatching { candidate?.release() }
            }
            throw IOException("Could not initialize the microphone")
        }

        @SuppressLint("MissingPermission")
        private fun openSystemRecorder(
            projection: MediaProjection,
            preferredRate: Int,
        ): Pair<AudioRecord, Int> {
            val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val rates = buildList {
                add(preferredRate)
                for (rate in CANDIDATE_SAMPLE_RATES) if (rate != preferredRate) add(rate)
            }
            for (rate in rates) {
                val minSize = AudioRecord.getMinBufferSize(
                    rate, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT,
                )
                if (minSize <= 0) continue
                val candidate = runCatching {
                    AudioRecord.Builder()
                        .setAudioPlaybackCaptureConfig(config)
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setSampleRate(rate)
                                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .build(),
                        )
                        .setBufferSizeInBytes(maxOf(minSize * 4, rate * STEREO_BYTES_PER_FRAME / 2))
                        .build()
                }.getOrNull()
                if (candidate != null && candidate.state == AudioRecord.STATE_INITIALIZED) {
                    return candidate to rate
                }
                runCatching { candidate?.release() }
            }
            throw IOException("Could not initialize device audio capture")
        }
    }
}
