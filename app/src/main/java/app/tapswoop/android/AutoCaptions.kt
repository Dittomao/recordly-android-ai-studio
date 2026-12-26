package app.tapswoop.android

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.StatFs
import android.os.SystemClock
import android.util.Log
import dev.ffmpegkit.whisper.Whisper
import dev.ffmpegkit.whisper.WhisperConfig
import dev.ffmpegkit.whisper.WhisperModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal data class CaptionModelSpec(
    val id: String,
    val fileName: String,
    val downloadUrl: String,
    val expectedBytes: Long,
    val sha256: String,
)

internal data class CaptionWord(
    val text: String,
    val startMs: Long,
    val endMs: Long,
    val leadingSpace: Boolean = true,
)

internal data class CaptionCue(
    val id: String,
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val words: List<CaptionWord>,
)

/**
 * On-device, offline multilingual auto-caption engine powered by quantized
 * whisper.cpp models (via `dev.ffmpegkit-maintained:whisper-android`).
 *
 * Models are downloaded on demand into app-private storage so the APK stays
 * small, and all transcription runs locally with zero API or server cost.
 */
class AutoCaptions(
    context: Context,
    private val emit: (String, Any?) -> Unit,
) {
    private val appContext = context.applicationContext
    private val modelsDir = File(appContext.filesDir, "caption-models").apply { mkdirs() }
    private val scratchDir = File(appContext.cacheDir, "captions").apply { mkdirs() }

    private val modelLock = Any()
    private var loadedModel: WhisperModel? = null
    private var loadedModelPath: String? = null

    private val downloadLocks = ConcurrentHashMap<String, Any>()
    private val downloadCancels = ConcurrentHashMap<String, AtomicBoolean>()

    init {
        sweepStaleFiles()
    }

    private fun sweepStaleFiles() {
        val now = System.currentTimeMillis()
        scratchDir.listFiles()?.forEach { file ->
            if (file.isFile && (file.name.endsWith(".pcm") || file.name.endsWith(".wav"))) {
                runCatching { file.delete() }
            }
        }
        modelsDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.endsWith(".part") && now - file.lastModified() > STALE_PART_MS) {
                runCatching { file.delete() }
            }
        }
    }

    fun getModelStatus(modelId: String?): JSONObject {
        val spec = modelSpecFor(modelId)
        val file = modelFileFor(spec)
        val valid = isValidModelFile(file, spec)
        return JSONObject().apply {
            put("success", true)
            put("modelId", spec.id)
            put("exists", valid)
            put("path", if (valid) file.absolutePath else JSONObject.NULL)
            put("status", if (valid) "downloaded" else "idle")
            put("sizeBytes", if (valid) file.length() else 0L)
        }
    }

    fun downloadModel(modelId: String?): JSONObject {
        val spec = modelSpecFor(modelId)
        // Echo the caller's model id in progress events: the renderer filters
        // progress by the id it selected, and legacy selections (parakeet-v3)
        // resolve to a Whisper spec here without changing what the UI asked for.
        val progressId = modelId?.trim()?.takeIf { it.isNotEmpty() } ?: spec.id
        val lock = downloadLocks.getOrPut(spec.id) { Any() }
        synchronized(lock) {
            val target = modelFileFor(spec)
            if (isValidModelFile(target, spec)) {
                emitProgress(progressId, "downloaded", 100, target.absolutePath, null)
                return JSONObject().apply {
                    put("success", true)
                    put("path", target.absolutePath)
                }
            }

            modelsDir.mkdirs()
            val requiredBytes = spec.expectedBytes + MODEL_DOWNLOAD_HEADROOM_BYTES
            val freeBytes = runCatching { StatFs(modelsDir.absolutePath).availableBytes }.getOrNull()
            if (freeBytes != null && freeBytes < requiredBytes) {
                val msg = "Not enough storage space to download this caption model."
                emitProgress(progressId, "error", 0, null, msg)
                return failure(msg)
            }
            val part = File(modelsDir, "${spec.fileName}.part")
            val cancelFlag = AtomicBoolean(false)
            downloadCancels[spec.id] = cancelFlag

            emitProgress(progressId, "downloading", 0, null, null)

            var conn: HttpURLConnection? = null
            try {
                conn = openHttpsWithRedirects(spec.downloadUrl)
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("Download failed (HTTP $code)")
                }

                val contentLength = conn.contentLengthLong.takeIf { it > 0L } ?: spec.expectedBytes
                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(64 * 1024)
                var downloaded = 0L
                var lastPct = 0
                var lastEmitAt = System.currentTimeMillis()

                conn.inputStream.use { input ->
                    FileOutputStream(part).use { output ->
                        while (true) {
                            if (cancelFlag.get()) {
                                throw InterruptedException("Download cancelled")
                            }
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            downloaded += read

                            val pct = ((downloaded * 100L) / max(1L, contentLength)).toInt().coerceIn(0, 99)
                            val now = System.currentTimeMillis()
                            if (pct >= lastPct + 2 || now - lastEmitAt >= 250L) {
                                lastPct = pct
                                lastEmitAt = now
                                emitProgress(progressId, "downloading", pct, null, null)
                            }
                        }
                        output.fd.sync()
                    }
                }

                if (downloaded != spec.expectedBytes) {
                    throw IllegalStateException(
                        "Incomplete model download ($downloaded of ${spec.expectedBytes} bytes)"
                    )
                }
                if (sha256Hex(digest) != spec.sha256) {
                    throw IllegalStateException("Downloaded caption model failed its integrity check")
                }

                if (target.exists() && !target.delete()) {
                    throw IllegalStateException("Could not replace existing caption model")
                }
                if (!part.renameTo(target)) {
                    throw IllegalStateException("Could not finalize downloaded caption model")
                }

                emitProgress(progressId, "downloaded", 100, target.absolutePath, null)
                return JSONObject().apply {
                    put("success", true)
                    put("path", target.absolutePath)
                }
            } catch (error: Exception) {
                part.delete()
                val msg = error.message ?: "Model download failed"
                Log.w(TAG, "caption model download failed for ${spec.id}: $msg", error)
                emitProgress(progressId, "error", 0, null, msg)
                return JSONObject().apply {
                    put("success", false)
                    put("error", msg)
                }
            } finally {
                conn?.disconnect()
                downloadCancels.remove(spec.id, cancelFlag)
            }
        }
    }

    fun deleteModel(modelId: String?): JSONObject {
        val spec = modelSpecFor(modelId)
        val progressId = modelId?.trim()?.takeIf { it.isNotEmpty() } ?: spec.id
        downloadCancels[spec.id]?.set(true)
        val lock = downloadLocks.getOrPut(spec.id) { Any() }
        synchronized(lock) {
            val target = modelFileFor(spec)
            val part = File(modelsDir, "${spec.fileName}.part")
            synchronized(modelLock) {
                if (loadedModelPath == target.absolutePath) {
                    releaseLocked()
                }
            }
            val partDeleted = !part.exists() || part.delete()
            val targetDeleted = !target.exists() || target.delete()
            val ok = partDeleted && targetDeleted
            if (ok) {
                emitProgress(progressId, "idle", 0, null, null)
            }
            return JSONObject().apply {
                put("success", ok)
                if (!ok) put("error", "Could not delete caption model files")
            }
        }
    }

    fun generateCaptions(
        videoFile: File,
        modelId: String?,
        requestedModelPath: String?,
        language: String?,
        webcamFile: File? = null,
        webcamTimeOffsetMs: Long = 0L,
        webcamMuted: Boolean = false,
        webcamLoop: Boolean = false,
        webcamVisibleRanges: List<Pair<Long, Long>> = emptyList(),
    ): JSONObject {
        if (!videoFile.isFile || videoFile.length() <= 0L) {
            return failure("Recording file could not be opened.")
        }

        val spec = modelSpecFor(modelId)
        val modelFile = resolveValidModelFile(spec, requestedModelPath)
            ?: return failure("Caption model is not downloaded yet.")
        AppAnalytics.recordCaptionsStarted(appContext, spec.id, language ?: "", webcamFile != null)

        scratchDir.mkdirs()
        val stamp = System.nanoTime()
        val screenPcmFile = File(scratchDir, "caption-screen-$stamp.pcm")
        val webcamPcmFile = File(scratchDir, "caption-webcam-$stamp.pcm")
        val wavFile = File(scratchDir, "caption-$stamp.wav")
        return try {
            val screenBytes = AudioToWavDecoder.decodeTo16kMonoPcm(videoFile, screenPcmFile)
            val usableWebcam = webcamFile?.takeIf { !webcamMuted && it.isFile && it.length() > 0L }
            val webcamBytes = if (usableWebcam != null) {
                AudioToWavDecoder.decodeTo16kMonoPcm(usableWebcam, webcamPcmFile)
            } else {
                0L
            }

            if (screenBytes <= 0L && webcamBytes <= 0L) {
                val msg = if (webcamFile != null && webcamMuted) {
                    "No unmuted audio track found. Unmute your webcam clip or record with microphone audio."
                } else {
                    "No audio track found in this recording or webcam clip."
                }
                return failure(msg)
            }

            val videoDurationMs = probeDurationMs(videoFile)
            val wavBytes = buildCaptionWavFromPcmSources(
                screenPcmFile = screenPcmFile.takeIf { screenBytes > 0L },
                screenBytes = screenBytes,
                webcamPcmFile = webcamPcmFile.takeIf { webcamBytes > 0L },
                webcamBytes = webcamBytes,
                outputWavFile = wavFile,
                videoDurationMs = videoDurationMs,
                webcamTimeOffsetMs = webcamTimeOffsetMs,
                webcamLoop = webcamLoop,
                webcamVisibleRanges = webcamVisibleRanges,
            )
            if (wavBytes <= 0L) {
                return failure("No audible webcam or recording segment is visible in the timeline.")
            }

            val normalizedLang = language
                ?.trim()
                ?.lowercase(Locale.ROOT)
                ?.takeIf { it.isNotEmpty() }
                ?: "auto"

            val threadCount = (Runtime.getRuntime().availableProcessors() - 2).coerceIn(2, 6)
            Log.i(
                TAG,
                "transcribing ${spec.id} (lang=$normalizedLang, threads=$threadCount, screenBytes=$screenBytes, webcamBytes=$webcamBytes, wavBytes=$wavBytes, videoDurMs=$videoDurationMs)",
            )
            val config = WhisperConfig(
                language = normalizedLang,
                translate = false,
                threads = threadCount,
                maxSegmentLength = MAX_CUE_CHARS,
                printTimestamps = true,
            )

            val result = runBlocking(Dispatchers.Default) {
                val model = ensureModelLoaded(modelFile)
                Whisper.transcribe(model, wavFile.absolutePath, config)
            }
            Log.i(
                TAG,
                "transcribed ${spec.id}: ${result.segments.size} segments in ${result.processingTimeMs}ms",
            )

            val rawSegments = result.segments.map { Triple(it.startMs, it.endMs, it.text) }
            val cues = buildCuesFromSegments(rawSegments)
            val cuesJson = JSONArray().apply {
                for (cue in cues) {
                    val wordsJson = JSONArray().apply {
                        cue.words.forEachIndexed { wordIndex, word ->
                            put(
                                JSONObject().apply {
                                    put("text", word.text)
                                    put("startMs", word.startMs)
                                    put("endMs", word.endMs)
                                    put("leadingSpace", wordIndex > 0 && word.leadingSpace)
                                }
                            )
                        }
                    }
                    put(
                        JSONObject().apply {
                            put("id", cue.id)
                            put("startMs", cue.startMs)
                            put("endMs", cue.endMs)
                            put("text", cue.text)
                            put("words", wordsJson)
                        }
                    )
                }
            }

            val resolvedAudioSource = when {
                screenBytes > 0L && webcamBytes > 0L -> "mixed"
                webcamBytes > 0L -> "webcam"
                else -> "screen"
            }
            AppAnalytics.recordCaptionsCompleted(
                context = appContext,
                modelId = spec.id,
                audioSource = resolvedAudioSource,
                processingTimeMs = result.processingTimeMs,
                cueCount = cues.size,
            )

            JSONObject().apply {
                put("success", true)
                put("cues", cuesJson)
                put("processingTimeMs", result.processingTimeMs)
                put("audioSource", resolvedAudioSource)
            }
        } catch (error: UnsatisfiedLinkError) {
            Log.w(TAG, "whisper native library unavailable on this ABI")
            AppAnalytics.recordCaptionsFailed(appContext, spec.id, "arm64_required", error)
            failure("On-device captions require an ARM64 Android device.")
        } catch (error: OutOfMemoryError) {
            synchronized(modelLock) { releaseLocked() }
            AppAnalytics.recordCaptionsFailed(appContext, spec.id, "out_of_memory", error)
            failure("Not enough memory to run this caption model. Try Whisper Base.")
        } catch (error: Exception) {
            Log.w(TAG, "auto-caption generation failed", error)
            AppAnalytics.recordCaptionsFailed(appContext, spec.id, error.message, error)
            failure(error.message?.takeIf { it.isNotBlank() } ?: "Could not generate captions.")
        } finally {
            screenPcmFile.delete()
            webcamPcmFile.delete()
            wavFile.delete()
        }
    }

    private fun probeDurationMs(file: File): Long {
        val retriever = android.media.MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
                ?.coerceAtLeast(0L)
                ?: 0L
        } catch (_: Throwable) {
            0L
        } finally {
            runCatching { retriever.release() }
        }
    }

    fun release() {
        downloadCancels.values.forEach { it.set(true) }
        synchronized(modelLock) { releaseLocked() }
    }

    private suspend fun ensureModelLoaded(modelFile: File): WhisperModel {
        synchronized(modelLock) {
            val current = loadedModel
            if (current != null && current.isValid && loadedModelPath == modelFile.absolutePath) {
                return current
            }
            releaseLocked()
        }
        val loaded = Whisper.loadModel(appContext, modelFile.absolutePath)
        synchronized(modelLock) {
            releaseLocked()
            loadedModel = loaded
            loadedModelPath = modelFile.absolutePath
        }
        return loaded
    }

    private fun releaseLocked() {
        val current = loadedModel ?: return
        loadedModel = null
        loadedModelPath = null
        runCatching { Whisper.releaseModel(current) }
    }

    private fun modelFileFor(spec: CaptionModelSpec): File = File(modelsDir, spec.fileName)

    private fun isValidModelFile(file: File, spec: CaptionModelSpec): Boolean =
        file.isFile && file.length() == spec.expectedBytes

    /**
     * SHA-256 of [file] as lowercase hex, or null when unreadable. Streams
     * the file (models are 60–190 MB) instead of loading it into memory.
     */
    private fun sha256OfFile(file: File): String? = runCatching {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        sha256Hex(digest)
    }.getOrNull()

    /** True only for the exact pinned artifact: right name (by [spec]), right size, right SHA-256. */
    private fun isPinnedValidModelFile(file: File, spec: CaptionModelSpec): Boolean =
        file.isFile &&
            file.length() == spec.expectedBytes &&
            sha256OfFile(file) == spec.sha256

    /**
     * Resolves the model file to load for transcription. Only catalog-pinned
     * artifacts are ever loaded: a requested path must sit under the models
     * directory, carry a known pinned file name, and match that pin's exact
     * size *and* SHA-256. Unknown `.bin` names (previously accepted without
     * any hash) and size-only matches are rejected, falling back to the
     * requested spec's own pinned file — which is held to the same standard.
     * ([isValidModelFile]'s size-only check remains for cheap status
     * reporting; nothing is *executed* from a merely size-valid file.)
     */
    private fun resolveValidModelFile(spec: CaptionModelSpec, requestedModelPath: String?): File? {
        val modelsRoot = runCatching { modelsDir.canonicalFile }.getOrNull()
        if (!requestedModelPath.isNullOrBlank() && modelsRoot != null) {
            val requested = runCatching { File(requestedModelPath).canonicalFile }.getOrNull()
            if (requested != null &&
                requested.path.startsWith(modelsRoot.path + File.separator) &&
                requested.isFile &&
                requested.name.endsWith(".bin") &&
                requested.length() > 0L
            ) {
                val matchingSpec = pinnedSpecForFileName(requested.name)
                if (matchingSpec != null && isPinnedValidModelFile(requested, matchingSpec)) {
                    return requested
                }
                Log.w(TAG, "rejecting unpinned caption model file: ${requested.name}")
            }
        }
        val defaultFile = modelFileFor(spec)
        return defaultFile.takeIf { isPinnedValidModelFile(it, spec) }
    }

    private fun emitProgress(
        modelId: String,
        status: String,
        progress: Int,
        path: String?,
        error: String?,
    ) {
        val payload = JSONObject().apply {
            put("modelId", modelId)
            put("status", status)
            put("progress", progress.coerceIn(0, 100))
            put("path", path ?: JSONObject.NULL)
            if (!error.isNullOrBlank()) put("error", error)
        }
        emit("onCaptionModelDownloadProgress", payload)
    }

    private fun openHttpsWithRedirects(initialUrl: String): HttpURLConnection {
        var currentUrl = initialUrl
        repeat(MAX_REDIRECTS) {
            val url = URL(currentUrl)
            if (!url.protocol.equals("https", ignoreCase = true)) {
                throw SecurityException("Only HTTPS model downloads are allowed")
            }
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 30_000
                readTimeout = 60_000
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/octet-stream")
                setRequestProperty("Accept-Encoding", "identity")
                connect()
            }
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IllegalStateException("Redirect missing Location header")
                }
                currentUrl = URL(url, location).toString()
            } else {
                return conn
            }
        }
        throw IllegalStateException("Too many redirects while downloading caption model")
    }

    private fun failure(message: String): JSONObject = JSONObject().apply {
        put("success", false)
        put("error", message)
    }

    companion object {
        private const val TAG = "AutoCaptions"
        private const val MAX_REDIRECTS = 6
        private const val MODEL_DOWNLOAD_HEADROOM_BYTES = 32L * 1024L * 1024L
        private const val STALE_PART_MS = 60L * 60L * 1000L
        internal const val TARGET_SAMPLE_RATE = 16_000
        internal const val MAX_CUE_CHARS = 42

        // Pinned Hugging Face revision so the expected sizes/digests below can
        // never drift under a moving `main` artifact.
        internal const val MODEL_REVISION = "5359861c739e955e79d9a303bcbc70fb988958b1"

        internal val WHISPER_BASE = CaptionModelSpec(
            id = "whisper-base",
            fileName = "ggml-base-q5_1.bin",
            downloadUrl = "https://huggingface.co/ggerganov/whisper.cpp/resolve/$MODEL_REVISION/ggml-base-q5_1.bin",
            expectedBytes = 59_707_625L,
            sha256 = "422f1ae452ade6f30a004d7e5c6a43195e4433bc370bf23fac9cc591f01a8898",
        )

        internal val WHISPER_SMALL = CaptionModelSpec(
            id = "whisper-small",
            fileName = "ggml-small-q5_1.bin",
            downloadUrl = "https://huggingface.co/ggerganov/whisper.cpp/resolve/$MODEL_REVISION/ggml-small-q5_1.bin",
            expectedBytes = 190_085_487L,
            sha256 = "ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb",
        )

        internal val MODEL_CATALOG = listOf(WHISPER_BASE, WHISPER_SMALL)
    }
}

/**
 * Canonical Android caption model ids are the two Whisper builds. Legacy
 * renderer selections such as `parakeet-v3` (the desktop default) resolve to
 * Whisper Base here; progress events still echo the requested id (see
 * [AutoCaptions.downloadModel]) so existing UI filters keep working.
 */
internal fun canonicalCaptionModelId(modelId: String?): String =
    if (modelId?.trim()?.lowercase(Locale.ROOT) == "whisper-small") "whisper-small" else "whisper-base"

internal fun modelSpecFor(modelId: String?): CaptionModelSpec = when (canonicalCaptionModelId(modelId)) {
    "whisper-small" -> AutoCaptions.WHISPER_SMALL
    else -> AutoCaptions.WHISPER_BASE
}

/**
 * The pinned catalog spec for an exact model file name, or null for any
 * other name. Unknown names are never loadable model files, however
 * plausible they look.
 */
internal fun pinnedSpecForFileName(fileName: String): CaptionModelSpec? =
    AutoCaptions.MODEL_CATALOG.firstOrNull { it.fileName == fileName }

/** Lowercase hex SHA-256 of everything fed into [digest] so far. */
internal fun sha256Hex(digest: MessageDigest): String =
    digest.digest().joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

/**
 * Converts interleaved 16-bit PCM frames to mono and resamples to [outputRate] Hz
 * using linear interpolation.
 */
internal fun resampleMonoPcm16(
    samples: ShortArray,
    inputRate: Int,
    channelCount: Int,
    outputRate: Int = AutoCaptions.TARGET_SAMPLE_RATE,
): ShortArray {
    if (samples.isEmpty() || inputRate <= 0 || outputRate <= 0 || channelCount <= 0) {
        return ShortArray(0)
    }
    val frameCount = samples.size / channelCount
    if (frameCount <= 0) return ShortArray(0)

    val mono = FloatArray(frameCount)
    for (f in 0 until frameCount) {
        var sum = 0f
        val base = f * channelCount
        for (c in 0 until channelCount) {
            sum += samples[base + c]
        }
        mono[f] = sum / channelCount
    }

    if (inputRate == outputRate) {
        return ShortArray(frameCount) { i ->
            mono[i].roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }

    val outLength = max(1, ((frameCount.toLong() * outputRate) / inputRate).toInt())
    val ratio = inputRate.toDouble() / outputRate.toDouble()
    val out = ShortArray(outLength)
    for (i in 0 until outLength) {
        val srcPos = i * ratio
        val idx = srcPos.toInt().coerceIn(0, frameCount - 1)
        val nextIdx = (idx + 1).coerceAtMost(frameCount - 1)
        val frac = (srcPos - idx).toFloat()
        val interpolated = mono[idx] + (mono[nextIdx] - mono[idx]) * frac
        out[i] = interpolated.roundToInt()
            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            .toShort()
    }
    return out
}

/** Builds a standard 44-byte RIFF/WAVE header for PCM audio. */
internal fun writeWavHeader(
    dataSizeBytes: Long,
    sampleRate: Int = AutoCaptions.TARGET_SAMPLE_RATE,
    channels: Int = 1,
    bitsPerSample: Int = 16,
): ByteArray {
    val byteRate = sampleRate.toLong() * channels * (bitsPerSample / 8)
    val blockAlign = (channels * (bitsPerSample / 8)).toShort()
    val safeDataSize = dataSizeBytes.coerceIn(0L, 0xFFFFFFFFL - 36L)
    val riffSize = safeDataSize + 36L

    return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
        put('R'.code.toByte())
        put('I'.code.toByte())
        put('F'.code.toByte())
        put('F'.code.toByte())
        putInt(riffSize.toInt())
        put('W'.code.toByte())
        put('A'.code.toByte())
        put('V'.code.toByte())
        put('E'.code.toByte())
        put('f'.code.toByte())
        put('m'.code.toByte())
        put('t'.code.toByte())
        put(' '.code.toByte())
        putInt(16) // PCM fmt chunk size
        putShort(1) // PCM format tag
        putShort(channels.toShort())
        putInt(sampleRate)
        putInt(byteRate.toInt())
        putShort(blockAlign)
        putShort(bitsPerSample.toShort())
        put('d'.code.toByte())
        put('a'.code.toByte())
        put('t'.code.toByte())
        put('a'.code.toByte())
        putInt(safeDataSize.toInt())
    }.array()
}

private val NOISE_TOKEN_REGEX = Regex("""\[(?:BLANK_AUDIO|MUSIC|APPLAUSE|LAUGHTER|SILENCE|SOUND|NOISE|INAUDIBLE)[^\]]*\]|\((?:music|applause|laughter|silence|noise|inaudible)[^)]*\)|[♪♫]+""", RegexOption.IGNORE_CASE)
private val WHITESPACE_REGEX = Regex("""\s+""")

/**
 * Cleans raw Whisper segment tuples `(startMs, endMs, text)`, splits long
 * segments on word boundaries so captions fit comfortably on phone screens, and
 * synthesizes monotonic weighted word-level highlight timestamps.
 */
private data class CaptionToken(
    val text: String,
    val leadingSpace: Boolean,
)

private fun isNoSpaceScriptCodePoint(cp: Int): Boolean {
    val block = Character.UnicodeBlock.of(cp) ?: return false
    return block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
        block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A ||
        block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_B ||
        block == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS ||
        block == Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION ||
        block == Character.UnicodeBlock.HIRAGANA ||
        block == Character.UnicodeBlock.KATAKANA ||
        block == Character.UnicodeBlock.BOPOMOFO ||
        block == Character.UnicodeBlock.THAI ||
        block == Character.UnicodeBlock.LAO ||
        block == Character.UnicodeBlock.KHMER ||
        block == Character.UnicodeBlock.MYANMAR ||
        block == Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS
}

private fun tokenizeForCaptions(cleaned: String, maxCueChars: Int): List<CaptionToken> {
    val rawTokens = cleaned.split(" ").filter { it.isNotBlank() }
    val out = ArrayList<CaptionToken>(rawTokens.size)
    val unitLimit = maxCueChars.coerceAtLeast(16)
    for (raw in rawTokens) {
        val codePointCount = raw.codePointCount(0, raw.length)
        var hasNoSpaceScript = false
        var scan = 0
        while (scan < raw.length) {
            val cp = raw.codePointAt(scan)
            if (isNoSpaceScriptCodePoint(cp)) {
                hasNoSpaceScript = true
                break
            }
            scan += Character.charCount(cp)
        }
        val shouldSplit = codePointCount > unitLimit || (hasNoSpaceScript && codePointCount > 6)
        if (!shouldSplit) {
            out += CaptionToken(raw, leadingSpace = out.isNotEmpty())
            continue
        }
        // Group no-space script runs into compact code-point units (1 char for CJK/no-space
        // words longer than 6 chars, or maxCueChars chunks for ultra-long Latin tokens).
        val groupSize = if (hasNoSpaceScript) 2 else unitLimit
        var idx = 0
        var firstPiece = true
        while (idx < raw.length) {
            var end = idx
            var count = 0
            while (end < raw.length && count < groupSize) {
                end += Character.charCount(raw.codePointAt(end))
                count++
            }
            val piece = raw.substring(idx, end)
            out += CaptionToken(piece, leadingSpace = firstPiece && out.isNotEmpty())
            firstPiece = false
            idx = end
        }
    }
    return out
}

private fun joinCaptionTokens(tokens: List<CaptionToken>): String {
    val sb = StringBuilder()
    tokens.forEachIndexed { idx, token ->
        if (idx > 0 && token.leadingSpace) sb.append(' ')
        sb.append(token.text)
    }
    return sb.toString()
}

internal fun buildCuesFromSegments(
    segments: List<Triple<Long, Long, String>>,
    maxCueChars: Int = AutoCaptions.MAX_CUE_CHARS,
): List<CaptionCue> {
    val cues = mutableListOf<CaptionCue>()
    var previousEndMs = 0L

    for ((rawStart, rawEnd, rawText) in segments) {
        val cleaned = rawText
            .replace(NOISE_TOKEN_REGEX, " ")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
        if (cleaned.isEmpty()) continue

        val tokens = tokenizeForCaptions(cleaned, maxCueChars)
        if (tokens.isEmpty()) continue

        val startMs = max(rawStart, previousEndMs)
        val endMs = max(rawEnd, startMs + max(tokens.size * 60L, 250L))
        val chunks = splitTokensIntoCueChunks(tokens, maxCueChars)
        val chunkWeights = chunks.map { words ->
            words.sumOf { wordWeight(it.text) }.coerceAtLeast(1.0)
        }
        val totalWeight = chunkWeights.sum().coerceAtLeast(1.0)

        var cursorMs = startMs
        chunks.forEachIndexed { chunkIdx, chunkWords ->
            val chunkEndMs = if (chunkIdx == chunks.lastIndex) {
                endMs
            } else {
                val share = ((endMs - startMs) * (chunkWeights[chunkIdx] / totalWeight)).roundToLong()
                (cursorMs + max(chunkWords.size * 40L, share)).coerceAtMost(endMs - (chunks.size - chunkIdx - 1) * 40L)
            }
            val safeEndMs = max(chunkEndMs, cursorMs + chunkWords.size.toLong())
            val words = allocateWordTimestamps(chunkWords, cursorMs, safeEndMs)
            cues += CaptionCue(
                id = "cap-${cues.size + 1}",
                startMs = cursorMs,
                endMs = safeEndMs,
                text = joinCaptionTokens(chunkWords),
                words = words,
            )
            cursorMs = safeEndMs
        }
        previousEndMs = cursorMs
    }

    return cues
}

private fun splitTokensIntoCueChunks(tokens: List<CaptionToken>, maxChars: Int): List<List<CaptionToken>> {
    val limit = maxChars.coerceAtLeast(16)
    val chunks = mutableListOf<List<CaptionToken>>()
    var current = mutableListOf<CaptionToken>()
    var currentLen = 0
    for (token in tokens) {
        val cpLen = token.text.codePointCount(0, token.text.length)
        val gap = if (current.isNotEmpty() && token.leadingSpace) 1 else 0
        val nextLen = currentLen + gap + cpLen
        if (current.isNotEmpty() && nextLen > limit) {
            chunks += current
            current = mutableListOf(token)
            currentLen = cpLen
        } else {
            current += token
            currentLen = nextLen
        }
    }
    if (current.isNotEmpty()) chunks += current
    return chunks
}

private fun wordWeight(word: String): Double {
    val base = word.codePointCount(0, word.length).coerceAtLeast(1).toDouble()
    val last = word.lastOrNull() ?: return base
    val pauseBonus = when (last) {
        '.', '!', '?', '。', '！', '？' -> 2.0
        ',', ';', ':', '，', '；', '：' -> 1.2
        else -> 0.0
    }
    return base + pauseBonus
}

private fun allocateWordTimestamps(
    words: List<CaptionToken>,
    startMs: Long,
    endMs: Long,
): List<CaptionWord> {
    if (words.isEmpty()) return emptyList()
    val totalSpan = max(words.size.toLong(), endMs - startMs)
    val weights = words.map { wordWeight(it.text) }
    val totalWeight = weights.sum().coerceAtLeast(1.0)

    val out = ArrayList<CaptionWord>(words.size)
    var cursor = startMs
    words.forEachIndexed { idx, token ->
        val wordEnd = if (idx == words.lastIndex) {
            startMs + totalSpan
        } else {
            val remainingWords = (words.size - idx - 1).toLong()
            val maxAllowed = (startMs + totalSpan) - remainingWords
            val proportional = (totalSpan * (weights[idx] / totalWeight)).roundToLong().coerceAtLeast(1L)
            (cursor + proportional).coerceAtMost(maxAllowed)
        }
        val safeEnd = max(wordEnd, cursor + 1L)
        out += CaptionWord(
            text = token.text,
            startMs = cursor,
            endMs = safeEnd,
            leadingSpace = idx > 0 && token.leadingSpace,
        )
        cursor = safeEnd
    }
    return out
}

/** Normalizes optional `(startMs, endMs)` pairs, filtering non-finite or empty ranges. */
internal fun parseVisibleRanges(raw: List<Pair<Double, Double>>): List<Pair<Long, Long>> =
    raw.mapNotNull { (start, end) ->
        if (start.isFinite() && end.isFinite() && end > start) {
            start.roundToLong().coerceAtLeast(0L) to end.roundToLong()
        } else {
            null
        }
    }

/** Parses optional `[{ startMs, endMs }]` ranges from the JS bridge payload. */
internal fun parseVisibleRangesJson(array: JSONArray?): List<Pair<Long, Long>> {
    if (array == null || array.length() == 0) return emptyList()
    val raw = ArrayList<Pair<Double, Double>>(array.length())
    for (i in 0 until array.length()) {
        val obj = array.optJSONObject(i) ?: continue
        raw += obj.optDouble("startMs", Double.NaN) to obj.optDouble("endMs", Double.NaN)
    }
    return parseVisibleRanges(raw)
}

/** Sums two 16-bit PCM samples with saturation to prevent wrap-around clipping. */
internal fun mixPcm16Frame(screenSample: Short, webcamSample: Short): Short =
    (screenSample.toInt() + webcamSample.toInt())
        .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        .toShort()

/**
 * Returns the webcam source frame index corresponding to [outputFrame] on the
 * timeline, or `-1L` when the webcam is hidden by [visibleRanges], not yet
 * started by [timeOffsetMs], or past its end without [loop].
 */
internal fun webcamSampleIndexForOutputFrame(
    outputFrame: Long,
    sampleRate: Int,
    webcamFrameCount: Long,
    timeOffsetMs: Long,
    loop: Boolean,
    visibleRanges: List<Pair<Long, Long>>,
): Long {
    if (sampleRate <= 0 || webcamFrameCount <= 0L || outputFrame < 0L) return -1L
    if (visibleRanges.isNotEmpty()) {
        val timelineMs = (outputFrame * 1000L) / sampleRate
        if (visibleRanges.none { (s, e) -> timelineMs >= s && timelineMs < e }) return -1L
    }
    val offsetFrames = (timeOffsetMs * sampleRate) / 1000L
    val wcFrame = outputFrame - offsetFrames
    if (wcFrame < 0L) return -1L
    return if (loop) {
        wcFrame % webcamFrameCount
    } else if (wcFrame < webcamFrameCount) {
        wcFrame
    } else {
        -1L
    }
}

/**
 * Builds a single 16 kHz mono 16-bit PCM WAV file from the decoded screen
 * and/or webcam PCM tracks, aligning webcam samples with timeline offset,
 * visibility ranges, and looping.
 */
internal fun buildCaptionWavFromPcmSources(
    screenPcmFile: File?,
    screenBytes: Long,
    webcamPcmFile: File?,
    webcamBytes: Long,
    outputWavFile: File,
    videoDurationMs: Long,
    webcamTimeOffsetMs: Long,
    webcamLoop: Boolean,
    webcamVisibleRanges: List<Pair<Long, Long>>,
    sampleRate: Int = AutoCaptions.TARGET_SAMPLE_RATE,
): Long {
    val screenFrames = if (screenPcmFile != null && screenBytes > 0L) screenBytes / 2L else 0L
    val webcamFrames = if (webcamPcmFile != null && webcamBytes > 0L) webcamBytes / 2L else 0L
    if (screenFrames <= 0L && webcamFrames <= 0L) return 0L

    val targetFrames = when {
        screenFrames > 0L -> screenFrames
        videoDurationMs > 0L -> ((videoDurationMs * sampleRate) / 1000L).coerceAtLeast(1L)
        else -> {
            val offsetFrames = (webcamTimeOffsetMs * sampleRate) / 1000L
            (webcamFrames + max(0L, offsetFrames)).coerceAtLeast(webcamFrames)
        }
    }

    // Fast path: screen audio only (no alignment or mixing needed).
    if (screenFrames > 0L && webcamFrames <= 0L && screenPcmFile != null) {
        val dataBytes = screenFrames * 2L
        FileOutputStream(outputWavFile).use { out ->
            out.write(writeWavHeader(dataBytes, sampleRate))
            screenPcmFile.inputStream().use { input ->
                val buf = ByteArray(64 * 1024)
                var remaining = dataBytes
                while (remaining > 0L) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val read = input.read(buf, 0, toRead)
                    if (read <= 0) break
                    out.write(buf, 0, read)
                    remaining -= read
                }
            }
        }
        return dataBytes
    }

    val chunkFrames = 4096
    val screenBuf = ByteArray(chunkFrames * 2)
    val webcamBuf = ByteArray(chunkFrames * 2)
    val outBuf = ByteArray(chunkFrames * 2)
    val outBytesTotal = targetFrames * 2L
    var anyAudibleWebcam = false

    val screenStream = screenPcmFile?.takeIf { screenFrames > 0L }?.inputStream()
    val webcamRaf = webcamPcmFile?.takeIf { webcamFrames > 0L }?.let { RandomAccessFile(it, "r") }
    var wcCacheStart = -1L
    var wcCacheLen = 0
    val wcCacheSamples = ShortArray(chunkFrames)

    fun readWebcamSample(wcFrame: Long): Short {
        if (webcamRaf == null || wcFrame < 0L || wcFrame >= webcamFrames) return 0
        if (wcFrame < wcCacheStart || wcFrame >= wcCacheStart + wcCacheLen) {
            val readCount = minOf(chunkFrames.toLong(), webcamFrames - wcFrame).toInt()
            webcamRaf.seek(wcFrame * 2L)
            var filled = 0
            val bytesNeeded = readCount * 2
            while (filled < bytesNeeded) {
                val n = webcamRaf.read(webcamBuf, filled, bytesNeeded - filled)
                if (n <= 0) break
                filled += n
            }
            val samplesRead = filled / 2
            ByteBuffer.wrap(webcamBuf, 0, samplesRead * 2)
                .order(ByteOrder.LITTLE_ENDIAN)
                .asShortBuffer()
                .get(wcCacheSamples, 0, samplesRead)
            wcCacheStart = wcFrame
            wcCacheLen = samplesRead
        }
        val offset = (wcFrame - wcCacheStart).toInt()
        return if (offset in 0 until wcCacheLen) wcCacheSamples[offset] else 0
    }

    try {
        FileOutputStream(outputWavFile).use { out ->
            out.write(writeWavHeader(outBytesTotal, sampleRate))
            var frameCursor = 0L
            while (frameCursor < targetFrames) {
                val count = minOf(chunkFrames.toLong(), targetFrames - frameCursor).toInt()
                val byteCount = count * 2

                val screenReadSamples = if (screenStream != null) {
                    var filled = 0
                    while (filled < byteCount) {
                        val n = screenStream.read(screenBuf, filled, byteCount - filled)
                        if (n <= 0) break
                        filled += n
                    }
                    filled / 2
                } else {
                    0
                }
                val screenShortBuf = ByteBuffer.wrap(screenBuf, 0, byteCount)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .asShortBuffer()
                val outShortBuf = ByteBuffer.wrap(outBuf, 0, byteCount)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .asShortBuffer()

                for (i in 0 until count) {
                    val outputFrame = frameCursor + i
                    val sSample: Short = if (i < screenReadSamples) screenShortBuf.get(i) else 0
                    val wcIdx = webcamSampleIndexForOutputFrame(
                        outputFrame = outputFrame,
                        sampleRate = sampleRate,
                        webcamFrameCount = webcamFrames,
                        timeOffsetMs = webcamTimeOffsetMs,
                        loop = webcamLoop,
                        visibleRanges = webcamVisibleRanges,
                    )
                    val wSample: Short = if (wcIdx >= 0L) {
                        anyAudibleWebcam = true
                        readWebcamSample(wcIdx)
                    } else {
                        0
                    }
                    outShortBuf.put(i, mixPcm16Frame(sSample, wSample))
                }
                out.write(outBuf, 0, byteCount)
                frameCursor += count
            }
        }
        if (screenFrames <= 0L && !anyAudibleWebcam) {
            outputWavFile.delete()
            return 0L
        }
        return outBytesTotal
    } finally {
        runCatching { screenStream?.close() }
        runCatching { webcamRaf?.close() }
    }
}

/**
 * Decodes the first audio track of a video file into raw 16 kHz mono 16-bit
 * little-endian PCM suitable for timeline mixing and `whisper.cpp` inference.
 */
internal object AudioToWavDecoder {
    private const val TIMEOUT_US = 10_000L

    /**
     * Wall-clock bound on decoder progress: the loop must queue a sample,
     * receive an output buffer, or change format at least this often. The
     * post-EOS idle-poll cap below only covers a decoder that stalls *after*
     * input ended; a decoder that wedges mid-stream (no input accepted, no
     * output produced) previously spun here forever, hanging caption
     * generation. 30 s of zero progress is far beyond any legitimate
     * per-buffer latency at this dequeue timeout.
     */
    private const val DECODE_STALL_TIMEOUT_MS = 30_000L

    fun decodeTo16kMonoPcm(inputFile: File, outputPcmFile: File): Long {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var output: FileOutputStream? = null
        var totalDataBytes = 0L

        try {
            extractor.setDataSource(inputFile.absolutePath)
            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null
            var mime = ""
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val trackMime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (trackMime.startsWith("audio/")) {
                    audioTrackIndex = i
                    audioFormat = fmt
                    mime = trackMime
                    break
                }
            }
            if (audioTrackIndex < 0 || audioFormat == null) {
                return 0L
            }

            extractor.selectTrack(audioTrackIndex)
            val decoder = MediaCodec.createDecoderByType(mime)
            codec = decoder
            decoder.configure(audioFormat, null, null, 0)
            decoder.start()

            var sampleRate = audioFormat.getIntegerOrDefault(MediaFormat.KEY_SAMPLE_RATE, 44_100)
            var channelCount = audioFormat.getIntegerOrDefault(MediaFormat.KEY_CHANNEL_COUNT, 1)
            var pcmEncoding = audioFormat.getIntegerOrDefault(
                MediaFormat.KEY_PCM_ENCODING,
                AudioFormat.ENCODING_PCM_16BIT,
            )

            output = FileOutputStream(outputPcmFile)

            val info = MediaCodec.BufferInfo()
            var sawInputEos = false
            var sawOutputEos = false
            var eosIdlePolls = 0
            var writeBuf = ByteArray(0)
            var lastProgressUptimeMs = SystemClock.uptimeMillis()

            while (!sawOutputEos) {
                if (SystemClock.uptimeMillis() - lastProgressUptimeMs > DECODE_STALL_TIMEOUT_MS) {
                    Log.w(
                        "AutoCaptions",
                        "audio decoder stalled before EOS; finishing with $totalDataBytes bytes",
                    )
                    break
                }
                if (!sawInputEos) {
                    val inputIndex = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inputIndex >= 0) {
                        val inputBuffer = decoder.getInputBuffer(inputIndex)
                        if (inputBuffer != null) {
                            val sampleSize = extractor.readSampleData(inputBuffer, 0)
                            if (sampleSize < 0) {
                                decoder.queueInputBuffer(
                                    inputIndex,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                                sawInputEos = true
                                lastProgressUptimeMs = SystemClock.uptimeMillis()
                            } else {
                                decoder.queueInputBuffer(
                                    inputIndex,
                                    0,
                                    sampleSize,
                                    extractor.sampleTime.coerceAtLeast(0L),
                                    0,
                                )
                                extractor.advance()
                                lastProgressUptimeMs = SystemClock.uptimeMillis()
                            }
                        }
                    }
                }

                val outputIndex = decoder.dequeueOutputBuffer(info, TIMEOUT_US)
                when {
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        eosIdlePolls = 0
                        lastProgressUptimeMs = SystemClock.uptimeMillis()
                        val outFmt = decoder.outputFormat
                        sampleRate = outFmt.getIntegerOrDefault(MediaFormat.KEY_SAMPLE_RATE, sampleRate)
                        channelCount = outFmt.getIntegerOrDefault(MediaFormat.KEY_CHANNEL_COUNT, channelCount)
                        pcmEncoding = outFmt.getIntegerOrDefault(MediaFormat.KEY_PCM_ENCODING, pcmEncoding)
                    }
                    outputIndex >= 0 -> {
                        eosIdlePolls = 0
                        lastProgressUptimeMs = SystemClock.uptimeMillis()
                        val outputBuffer = decoder.getOutputBuffer(outputIndex)
                        if (outputBuffer != null && info.size > 0) {
                            outputBuffer.position(info.offset)
                            outputBuffer.limit(info.offset + info.size)
                            val pcm16 = extractInterleavedPcm16(outputBuffer, info.size, pcmEncoding)
                            val resampled = resampleMonoPcm16(pcm16, sampleRate, channelCount)
                            if (resampled.isNotEmpty()) {
                                val byteCount = resampled.size * 2
                                if (writeBuf.size < byteCount) writeBuf = ByteArray(byteCount)
                                ByteBuffer.wrap(writeBuf, 0, byteCount)
                                    .order(ByteOrder.LITTLE_ENDIAN)
                                    .asShortBuffer()
                                    .put(resampled)
                                output.write(writeBuf, 0, byteCount)
                                totalDataBytes += byteCount
                            }
                        }
                        decoder.releaseOutputBuffer(outputIndex, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            sawOutputEos = true
                        }
                    }
                    sawInputEos -> {
                        eosIdlePolls++
                        if (eosIdlePolls >= 200) {
                            Log.w("AutoCaptions", "audio decoder stalled after EOS; finishing with $totalDataBytes bytes")
                            break
                        }
                    }
                }
            }

            return totalDataBytes
        } finally {
            runCatching { output?.close() }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
            if (totalDataBytes <= 0L) {
                outputPcmFile.delete()
            }
        }
    }

    private fun extractInterleavedPcm16(
        buffer: ByteBuffer,
        sizeBytes: Int,
        pcmEncoding: Int,
    ): ShortArray {
        val le = buffer.slice().order(ByteOrder.LITTLE_ENDIAN)
        val safeSize = sizeBytes.coerceIn(0, le.remaining())
        return decodePcmToShortArray(le, safeSize, pcmEncoding)
    }

    internal fun decodePcmToShortArray(
        buffer: ByteBuffer,
        sizeBytes: Int,
        pcmEncoding: Int,
    ): ShortArray {
        val le = buffer.slice().order(ByteOrder.LITTLE_ENDIAN)
        val safeSize = sizeBytes.coerceIn(0, le.remaining())
        return when (pcmEncoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val count = safeSize / 4
                val floatBuf = le.asFloatBuffer()
                ShortArray(count) { i ->
                    val raw = floatBuf.get(i)
                    val sample = if (raw.isFinite()) raw.coerceIn(-1f, 1f) else 0f
                    (sample * Short.MAX_VALUE).roundToInt()
                        .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                        .toShort()
                }
            }
            AudioFormat.ENCODING_PCM_8BIT -> {
                ShortArray(safeSize) { i ->
                    (((le.get(i).toInt() and 0xFF) - 128) shl 8).toShort()
                }
            }
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                val count = safeSize / 3
                ShortArray(count) { i ->
                    val b1 = le.get(i * 3 + 1).toInt() and 0xFF
                    val b2 = le.get(i * 3 + 2).toInt()
                    ((b2 shl 8) or b1).toShort()
                }
            }
            AudioFormat.ENCODING_PCM_32BIT -> {
                val count = safeSize / 4
                ShortArray(count) { i ->
                    (le.getInt(i * 4) shr 16).toShort()
                }
            }
            else -> {
                val count = safeSize / 2
                val out = ShortArray(count)
                le.asShortBuffer().get(out)
                out
            }
        }
    }

    private fun MediaFormat.getIntegerOrDefault(key: String, defaultValue: Int): Int =
        if (containsKey(key)) getInteger(key) else defaultValue
}
