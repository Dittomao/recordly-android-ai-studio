package app.recordly.android

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.util.Log
import com.google.firebase.analytics.FirebaseAnalytics
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToLong

/**
 * Centralized Firebase Analytics + crash/compatibility telemetry for TapSwoop.
 *
 * Uses the existing Firebase project configured in [FirebaseHost] (no extra
 * Gradle plugin or backend required). All user-visible strings and error
 * messages are sanitized and length-capped so no file paths, emails, URIs, or
 * tokens ever leave the device.
 *
 * Because the project intentionally bootstraps Firebase manually without the
 * `com.google.gms.google-services` plugin, fatal JVM crashes are captured by a
 * disk-backed [Thread.UncaughtExceptionHandler], persisted synchronously with
 * `commit()`, and flushed as an `app_crash` event on the next launch.
 */
object AppAnalytics {
    private const val TAG = "AppAnalytics"
    private const val PREFS_NAME = "tapswoop_analytics"
    private const val KEY_TOTAL_EXPORTS = "total_exports"
    private const val KEY_TOTAL_RECORDINGS = "total_recordings"
    private const val KEY_TOTAL_RECORDING_MS = "total_recording_ms"
    private const val KEY_ACQUISITION_SOURCE = "acquisition_source"
    private const val KEY_PENDING_CRASH = "pending_crash"

    private const val MAX_EVENT_STRING = 96
    private const val MAX_USER_PROP_VALUE = 36

    private val EMAIL_REGEX = Regex("""[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}""")
    private val URI_REGEX = Regex("""\b(?:content|file|https?|rtsp)://\S+""", RegexOption.IGNORE_CASE)
    private val UNIX_PATH_REGEX = Regex("""(?<![A-Za-z0-9_])/(?:[A-Za-z0-9._@+\-]+/)+[A-Za-z0-9._@+\-]*""")
    private val CONTROL_REGEX = Regex("""[\u0000-\u001F\u007F]+""")
    private val WHITESPACE_REGEX = Regex("""\s+""")

    private val installed = AtomicBoolean(false)
    private val crashHandlerInstalled = AtomicBoolean(false)

    @Volatile
    private var appContext: Context? = null

    fun install(context: Context) {
        val app = context.applicationContext
        appContext = app
        if (installed.compareAndSet(false, true)) {
            installCrashHandler(app)
        }
        runCatching {
            val prefs = prefs(app)
            val analytics = FirebaseHost.analytics(app) ?: return@runCatching
            setDeviceUserProperties(app, analytics, prefs)
            flushPendingCrash(analytics, prefs)
        }.onFailure { error ->
            Log.w(TAG, "analytics install skipped", error)
        }
    }

    @Volatile
    private var lastTapFocusEnabled: Boolean? = null

    /** Updates Tap focus user property whenever accessibility state changes. */
    fun updateTapFocusStatus(context: Context?, enabled: Boolean) {
        if (lastTapFocusEnabled == enabled) return
        lastTapFocusEnabled = enabled
        val ctx = context?.applicationContext ?: appContext ?: return
        runCatching {
            FirebaseHost.analytics(ctx)?.setUserProperty("has_tap_focus", enabled.toString())
        }
    }

    fun recordAcquisition(context: Context?, source: String?, otherDetail: String?) {
        val ctx = context?.applicationContext ?: appContext ?: return
        runCatching {
            val normalizedSource = sanitize(source, 24)
                .lowercase(Locale.US)
                .replace(Regex("""[^a-z0-9_]"""), "_")
                .ifBlank { return@runCatching }
            val propValue = formatAcquisitionUserProperty(normalizedSource, otherDetail)
            prefs(ctx).edit().putString(KEY_ACQUISITION_SOURCE, propValue).apply()
            FirebaseHost.analytics(ctx)?.setUserProperty("acquisition_source", propValue)
        }
    }

    fun recordCaptureCompleted(
        context: Context?,
        durationMs: Long,
        sizeBytes: Long,
        hasMic: Boolean,
        hasCamera: Boolean,
    ) {
        val ctx = context?.applicationContext ?: appContext ?: return
        runCatching {
            val safeDurationMs = durationMs.coerceAtLeast(0L)
            val prefs = prefs(ctx)
            val totalRecordings = prefs.getLong(KEY_TOTAL_RECORDINGS, 0L) + 1L
            val totalRecordingMs = prefs.getLong(KEY_TOTAL_RECORDING_MS, 0L) + safeDurationMs
            prefs.edit()
                .putLong(KEY_TOTAL_RECORDINGS, totalRecordings)
                .putLong(KEY_TOTAL_RECORDING_MS, totalRecordingMs)
                .apply()

            val analytics = FirebaseHost.analytics(ctx) ?: return@runCatching
            val durationSec = roundToTwoDecimals(safeDurationMs / 1000.0)
            val durationMin = roundToTwoDecimals(safeDurationMs / 60_000.0)
            val avgMin = roundToTwoDecimals((totalRecordingMs / totalRecordings.toDouble()) / 60_000.0)
            val sizeMb = roundToTwoDecimals(sizeBytes.coerceAtLeast(0L) / (1024.0 * 1024.0))

            analytics.setUserProperty("total_recordings", bucketCount(totalRecordings))
            analytics.logEvent(
                "recording_completed",
                Bundle().apply {
                    putDouble("duration_sec", durationSec)
                    putDouble("duration_min", durationMin)
                    putDouble("avg_recording_min", avgMin)
                    putDouble("size_mb", sizeMb)
                    putString("has_mic", hasMic.toString())
                    putString("has_camera", hasCamera.toString())
                    putLong("recording_count", totalRecordings)
                },
            )
        }
    }

    fun recordCaptureFailed(
        context: Context?,
        stage: String,
        reason: String?,
        error: Throwable? = null,
    ) {
        val ctx = context?.applicationContext ?: appContext ?: return
        runCatching {
            val analytics = FirebaseHost.analytics(ctx) ?: return@runCatching
            val rawMessage = reason?.takeIf { it.isNotBlank() } ?: error?.message ?: "capture_failed"
            val sanitizedReason = sanitize(rawMessage, MAX_EVENT_STRING)
            val category = classifyFailureCategory(stage, rawMessage, error)
            analytics.logEvent(
                "recording_failed",
                Bundle().apply {
                    putString("stage", sanitize(stage, 32))
                    putString("category", category)
                    putString("reason", sanitizedReason)
                    putLong("android_api", Build.VERSION.SDK_INT.toLong())
                    putString("device_model", deviceModel())
                },
            )
            if (isCompatibilityCategory(category)) {
                logCompatibilityBundle(analytics, category, stage, rawMessage, error)
            }
        }
    }

    fun recordExportCompleted(
        context: Context?,
        sizeBytes: Long,
        hasCaptions: Boolean,
        captionSidecarOk: Boolean,
    ) {
        val ctx = context?.applicationContext ?: appContext ?: return
        runCatching {
            val prefs = prefs(ctx)
            val totalExports = prefs.getLong(KEY_TOTAL_EXPORTS, 0L) + 1L
            prefs.edit().putLong(KEY_TOTAL_EXPORTS, totalExports).apply()

            val analytics = FirebaseHost.analytics(ctx) ?: return@runCatching
            val sizeMb = roundToTwoDecimals(sizeBytes.coerceAtLeast(0L) / (1024.0 * 1024.0))
            analytics.setUserProperty("total_exports", bucketCount(totalExports))
            analytics.logEvent(
                "export_completed",
                Bundle().apply {
                    putLong("export_count", totalExports)
                    putDouble("size_mb", sizeMb)
                    putString("has_captions", hasCaptions.toString())
                    putString("caption_sidecar_ok", captionSidecarOk.toString())
                },
            )
        }
    }

    fun recordExportFailed(
        context: Context?,
        stage: String,
        reason: String?,
        error: Throwable? = null,
    ) {
        val ctx = context?.applicationContext ?: appContext ?: return
        runCatching {
            val analytics = FirebaseHost.analytics(ctx) ?: return@runCatching
            val rawMessage = reason?.takeIf { it.isNotBlank() } ?: error?.message ?: "export_failed"
            val category = classifyFailureCategory(stage, rawMessage, error)
            analytics.logEvent(
                "export_failed",
                Bundle().apply {
                    putString("stage", sanitize(stage, 32))
                    putString("category", category)
                    putString("reason", sanitize(rawMessage, MAX_EVENT_STRING))
                    putLong("android_api", Build.VERSION.SDK_INT.toLong())
                    putString("device_model", deviceModel())
                },
            )
            if (isCompatibilityCategory(category)) {
                logCompatibilityBundle(analytics, category, stage, rawMessage, error)
            }
        }
    }

    fun recordCaptionsCompleted(
        context: Context?,
        modelId: String,
        audioSource: String,
        processingTimeMs: Long,
        cueCount: Int,
    ) {
        val ctx = context?.applicationContext ?: appContext ?: return
        runCatching {
            FirebaseHost.analytics(ctx)?.logEvent(
                "auto_captions_completed",
                Bundle().apply {
                    putString("model_id", sanitize(modelId, 24))
                    putString("audio_source", sanitize(audioSource, 16))
                    putLong("processing_ms", processingTimeMs.coerceAtLeast(0L))
                    putLong("cue_count", cueCount.coerceAtLeast(0).toLong())
                },
            )
        }
    }

    fun recordCaptionsFailed(
        context: Context?,
        modelId: String,
        reason: String?,
        error: Throwable? = null,
    ) {
        val ctx = context?.applicationContext ?: appContext ?: return
        runCatching {
            val analytics = FirebaseHost.analytics(ctx) ?: return@runCatching
            val rawMessage = reason?.takeIf { it.isNotBlank() } ?: error?.message ?: "captions_failed"
            val category = classifyFailureCategory("captions", rawMessage, error)
            analytics.logEvent(
                "auto_captions_failed",
                Bundle().apply {
                    putString("model_id", sanitize(modelId, 24))
                    putString("category", category)
                    putString("reason", sanitize(rawMessage, MAX_EVENT_STRING))
                    putString("cpu_abi", primaryAbi())
                    putLong("android_api", Build.VERSION.SDK_INT.toLong())
                },
            )
            if (isCompatibilityCategory(category)) {
                logCompatibilityBundle(analytics, category, "captions", rawMessage, error)
            }
        }
    }

    fun recordRendererGone(context: Context?, didCrash: Boolean) {
        val ctx = context?.applicationContext ?: appContext ?: return
        runCatching {
            FirebaseHost.analytics(ctx)?.logEvent(
                "renderer_process_gone",
                Bundle().apply {
                    putString("did_crash", didCrash.toString())
                    putLong("android_api", Build.VERSION.SDK_INT.toLong())
                    putString("device_model", deviceModel())
                    putString("cpu_abi", primaryAbi())
                },
            )
        }
    }

    fun recordCompatibilityError(
        context: Context?,
        category: String,
        code: String,
        message: String?,
        error: Throwable? = null,
    ) {
        val ctx = context?.applicationContext ?: appContext ?: return
        runCatching {
            val analytics = FirebaseHost.analytics(ctx) ?: return@runCatching
            val raw = message?.takeIf { it.isNotBlank() } ?: error?.message ?: code
            logCompatibilityBundle(analytics, sanitize(category, 24), sanitize(code, 32), raw, error)
        }
    }

    /**
     * Logs every in-app feedback submission (first-export avatar popup and
     * Settings feedback) to Firebase Analytics so ratings and short notes
     * appear for every user regardless of sign-in state.
     */
    fun recordFeedbackSubmitted(
        context: Context?,
        source: String,
        ratingScore: Int?,
        ratingLabel: String?,
        note: String,
        storedInFirestore: Boolean,
    ): Boolean {
        val ctx = context?.applicationContext ?: appContext ?: return false
        return runCatching {
            val analytics = FirebaseHost.analytics(ctx) ?: return@runCatching false
            val cleanSource = sanitize(source, 24).ifBlank { "settings" }
            val cleanLabel = sanitize(ratingLabel, 32)
            val cleanNote = sanitize(note, MAX_EVENT_STRING)
            analytics.logEvent(
                "user_feedback_submitted",
                Bundle().apply {
                    putString("source", cleanSource)
                    if (ratingScore != null) {
                        putLong("rating_score", ratingScore.coerceIn(0, 100).toLong())
                    }
                    if (cleanLabel.isNotBlank()) {
                        putString("rating_label", cleanLabel)
                    }
                    putString("has_note", cleanNote.isNotEmpty().toString())
                    if (cleanNote.isNotEmpty()) {
                        putString("note_short", cleanNote)
                    }
                    putString("stored_in_firestore", storedInFirestore.toString())
                    putString("app_version", sanitize(appVersionName(ctx), 24))
                    putLong("android_api", Build.VERSION.SDK_INT.toLong())
                    putString("device_brand", deviceBrand())
                    putString("device_model", deviceModel())
                },
            )
            if (cleanSource == "first_export_popup" && cleanLabel.isNotBlank()) {
                val propVal = sanitize(cleanLabel.lowercase(Locale.US), MAX_USER_PROP_VALUE)
                if (propVal.isNotBlank()) {
                    analytics.setUserProperty("first_export_rating", propVal)
                }
            }
            true
        }.getOrElse { error ->
            Log.w(TAG, "feedback analytics log skipped", error)
            false
        }
    }

    private fun logCompatibilityBundle(
        analytics: FirebaseAnalytics,
        category: String,
        code: String,
        rawMessage: String,
        error: Throwable?,
    ) {
        val excType = error?.javaClass?.simpleName?.takeIf { it.isNotBlank() } ?: "none"
        analytics.logEvent(
            "compatibility_error",
            Bundle().apply {
                putString("category", sanitize(category, 24))
                putString("code", sanitize(code, 32))
                putString("exception_type", sanitize(excType, 32))
                putString("message_short", sanitize(rawMessage, MAX_EVENT_STRING))
                putLong("android_api", Build.VERSION.SDK_INT.toLong())
                putString("device_brand", deviceBrand())
                putString("device_model", deviceModel())
                putString("cpu_abi", primaryAbi())
            },
        )
    }

    private fun setDeviceUserProperties(
        context: Context,
        analytics: FirebaseAnalytics,
        prefs: SharedPreferences,
    ) {
        analytics.setUserProperty("device_brand", deviceBrand())
        analytics.setUserProperty("device_model", deviceModel())
        analytics.setUserProperty("android_release", sanitize(Build.VERSION.RELEASE, MAX_USER_PROP_VALUE))
        analytics.setUserProperty("android_api", Build.VERSION.SDK_INT.toString())
        analytics.setUserProperty("cpu_abi", primaryAbi())
        analytics.setUserProperty("app_version", sanitize(appVersionName(context), MAX_USER_PROP_VALUE))
        analytics.setUserProperty("build_type", if (BuildConfig.DEBUG) "debug" else "release")
        analytics.setUserProperty(
            "total_exports",
            bucketCount(prefs.getLong(KEY_TOTAL_EXPORTS, 0L)),
        )
        analytics.setUserProperty(
            "total_recordings",
            bucketCount(prefs.getLong(KEY_TOTAL_RECORDINGS, 0L)),
        )
        prefs.getString(KEY_ACQUISITION_SOURCE, null)?.takeIf { it.isNotBlank() }?.let {
            analytics.setUserProperty("acquisition_source", it.take(MAX_USER_PROP_VALUE))
        }
    }

    private fun installCrashHandler(context: Context) {
        if (!crashHandlerInstalled.compareAndSet(false, true)) return
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val topFrame = throwable.stackTrace.firstOrNull { frame ->
                    frame.className.startsWith("app.recordly.android")
                } ?: throwable.stackTrace.firstOrNull()
                val topFrameText = topFrame?.let {
                    "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}"
                } ?: "unknown"
                val payload = JSONObject().apply {
                    put("exception_type", sanitize(throwable.javaClass.simpleName, 40))
                    put("message_short", sanitize(throwable.message, MAX_EVENT_STRING))
                    put("top_frame", sanitize(topFrameText, MAX_EVENT_STRING))
                    put("thread_name", sanitize(thread.name, 32))
                    put("android_api", Build.VERSION.SDK_INT)
                    put("device_brand", deviceBrand())
                    put("device_model", deviceModel())
                    put("cpu_abi", primaryAbi())
                    put("app_version", sanitize(appVersionName(context), 24))
                }
                prefs(context).edit().putString(KEY_PENDING_CRASH, payload.toString()).commit()
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    private fun flushPendingCrash(analytics: FirebaseAnalytics, prefs: SharedPreferences) {
        val raw = prefs.getString(KEY_PENDING_CRASH, null) ?: return
        prefs.edit().remove(KEY_PENDING_CRASH).apply()
        runCatching {
            val json = JSONObject(raw)
            analytics.logEvent(
                "app_crash",
                Bundle().apply {
                    putString("exception_type", sanitize(json.optString("exception_type"), 40))
                    putString("message_short", sanitize(json.optString("message_short"), MAX_EVENT_STRING))
                    putString("top_frame", sanitize(json.optString("top_frame"), MAX_EVENT_STRING))
                    putString("thread_name", sanitize(json.optString("thread_name"), 32))
                    putLong("android_api", json.optLong("android_api", Build.VERSION.SDK_INT.toLong()))
                    putString("device_brand", sanitize(json.optString("device_brand"), 32))
                    putString("device_model", sanitize(json.optString("device_model"), 32))
                    putString("cpu_abi", sanitize(json.optString("cpu_abi"), 24))
                    putString("app_version", sanitize(json.optString("app_version"), 24))
                },
            )
        }
    }

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun deviceBrand(): String =
        sanitize(Build.BRAND, MAX_USER_PROP_VALUE).lowercase(Locale.US).ifBlank { "unknown" }

    private fun deviceModel(): String =
        sanitize(Build.MODEL, MAX_USER_PROP_VALUE).ifBlank { "unknown" }

    private fun primaryAbi(): String =
        sanitize(Build.SUPPORTED_ABIS.firstOrNull(), 24).ifBlank { "unknown" }

    private fun appVersionName(context: Context): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: BuildConfig.VERSION_NAME
    }.getOrElse { BuildConfig.VERSION_NAME }

    // ------------------------------------------------------------------ //
    // Pure helpers (unit-tested on JVM)
    // ------------------------------------------------------------------ //

    internal fun sanitize(raw: String?, maxLen: Int = MAX_EVENT_STRING): String {
        if (raw.isNullOrBlank()) return ""
        val cleaned = raw
            .replace(CONTROL_REGEX, " ")
            .replace(EMAIL_REGEX, "[email]")
            .replace(URI_REGEX, "[uri]")
            .replace(UNIX_PATH_REGEX, "[path]")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
        return if (cleaned.length <= maxLen) cleaned else cleaned.take(maxLen)
    }

    internal fun formatAcquisitionUserProperty(source: String, otherDetail: String?): String {
        val cleanSource = sanitize(source, 24).lowercase(Locale.US).ifBlank { "unknown" }
        if (cleanSource != "other") return cleanSource.take(MAX_USER_PROP_VALUE)
        val detail = sanitize(otherDetail, 30)
        return if (detail.isBlank()) "other" else "other:$detail".take(MAX_USER_PROP_VALUE)
    }

    internal fun bucketCount(count: Long): String = when {
        count <= 0L -> "0"
        count == 1L -> "1"
        count <= 4L -> "2-4"
        count <= 9L -> "5-9"
        count <= 24L -> "10-24"
        count <= 49L -> "25-49"
        else -> "50+"
    }

    internal fun roundToTwoDecimals(value: Double): Double {
        if (!value.isFinite()) return 0.0
        return (value * 100.0).roundToLong() / 100.0
    }

    internal fun classifyFailureCategory(
        stage: String,
        message: String,
        error: Throwable? = null,
    ): String {
        val lower = "$stage $message ${error?.javaClass?.simpleName ?: ""}".lowercase(Locale.US)
        return when {
            error is OutOfMemoryError || "out of memory" in lower || "oom" in lower -> "memory"
            error is UnsatisfiedLinkError || "arm64" in lower || "abi" in lower || "unsatisfiedlink" in lower -> "abi_unsupported"
            "enospc" in lower || "storage" in lower || "no space" in lower || "disk full" in lower -> "storage"
            "mediaprojection" in lower || "virtualdisplay" in lower || "projection" in lower -> "projection"
            "encoder" in lower || "mediacodec" in lower || "codec" in lower || "muxer" in lower -> "codec"
            "camera" in lower || "webcam" in lower -> "camera"
            "mic" in lower || "audio" in lower -> "audio"
            "permission" in lower || "denied" in lower -> "permission"
            "network" in lower || "timeout" in lower -> "network"
            else -> "runtime"
        }
    }

    private fun isCompatibilityCategory(category: String): Boolean =
        category == "codec" ||
            category == "projection" ||
            category == "abi_unsupported" ||
            category == "memory" ||
            category == "camera"
}
