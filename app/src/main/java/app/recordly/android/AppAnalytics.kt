package app.recordly.android

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.google.firebase.analytics.FirebaseAnalytics
import com.google.firebase.crashlytics.FirebaseCrashlytics
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.IsoFields
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToLong

/**
 * Centralized Firebase Analytics + Crashlytics + compatibility telemetry for TapSwoop.
 *
 * Uses the existing Firebase project configured in [FirebaseHost] (the
 * google-services plugin now supplies the Firebase resource config and the
 * Crashlytics SDK handles fatal/ANR/non-fatal crash reporting with release
 * deobfuscation mappings). All user-visible strings, error messages and
 * free-text feedback notes are sanitized (see [sanitize]) and length-capped
 * so no file paths (POSIX or Windows), emails, URIs, phone numbers, handles
 * or tokens ever leave the device.
 *
 * The disk-backed [Thread.UncaughtExceptionHandler] is kept for the existing
 * `app_crash` Analytics event: it persists the crash synchronously with
 * `commit()` and forwards to the previous (Crashlytics) handler so fatal
 * crashes are reported to both destinations.
 */
object AppAnalytics {
    private const val TAG = "AppAnalytics"
    private const val PREFS_NAME = "tapswoop_analytics"
    private const val KEY_TOTAL_EXPORTS = "total_exports"
    private const val KEY_TOTAL_RECORDINGS = "total_recordings"
    private const val KEY_TOTAL_RECORDING_MS = "total_recording_ms"
    private const val KEY_ACQUISITION_SOURCE = "acquisition_source"
    private const val KEY_PENDING_CRASH = "pending_crash"
    private const val KEY_TOTAL_OPENS = "total_opens"
    private const val KEY_OPENS_WEEK_ID = "opens_week_id"
    private const val KEY_OPENS_WEEK_COUNT = "opens_week_count"
    private const val KEY_OPENS_MONTH_ID = "opens_month_id"
    private const val KEY_OPENS_MONTH_COUNT = "opens_month_count"
    private const val KEY_FIRST_OPEN_MS = "first_open_ms"
    private const val KEY_LAST_PROJECT_COUNT = "last_project_count"
    private const val KEY_LAST_EXPORT_MODE = "last_export_mode"

    private const val MAX_EVENT_STRING = 96
    private const val MAX_USER_PROP_VALUE = 36
    private const val MAX_GA4_STRING = 100
    private const val MAX_MODE_TOKEN = 24
    private const val MAX_CRASHLYTICS_BREADCRUMB = 120
    private const val MAX_CRASHLYTICS_MESSAGE = 120
    private const val MAX_CRASHLYTICS_VALUE = 64
    private const val MAX_CRASHLYTICS_TOKEN = 32
    private const val MAX_STAT_COUNT = 10_000
    private const val MAX_PROJECT_SCAN = 10_000
    private const val FOREGROUND_STOP_DEBOUNCE_MS = 20_000L
    private const val DAY_MS = 86_400_000L
    private const val PROJECT_DIR_NAME = "projects"
    private const val PROJECT_BODY_SUFFIX = ".recordly.json"

    private val EMAIL_REGEX = Regex("""[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}""")
    private val URI_REGEX = Regex("""\b(?:content|file|https?|rtsp)://\S+""", RegexOption.IGNORE_CASE)
    private val UNIX_PATH_REGEX = Regex("""(?<![A-Za-z0-9_])/(?:[A-Za-z0-9._@+\-]+/)+[A-Za-z0-9._@+\-]*""")
    // Windows drive paths (`C:\Users\...`, `C:/Users/...`) and UNC shares.
    private val WINDOWS_PATH_REGEX = Regex(
        """(?:[A-Za-z]:[\\/]|\\\\)(?:[^\s\\/:-]+[\\/])*[^\s\\/:-]*""",
    )
    private val CONTROL_REGEX = Regex("""[\u0000-\u001F\u007F]+""")
    private val WHITESPACE_REGEX = Regex("""\s+""")
    private val TOKEN_REGEX = Regex("""[^a-z0-9_\-]+""")
    // `key=value` / `key: value` secrets (api key, tokens, passwords, bearer).
    private val LABELLED_SECRET_REGEX = Regex(
        """\b(api[_-]?key|access[_-]?token|refresh[_-]?token|auth[_-]?token|token|secret|password|passwd|authorization|bearer|cookie)\b(\s*[:=]\s*)\S+""",
        RegexOption.IGNORE_CASE,
    )
    // Firebase/Google API keys (`AIza...`), JWTs and long credential-like blobs.
    private val API_KEY_REGEX = Regex("""\bAIza[0-9A-Za-z_\-]{10,}\b""")
    private val JWT_REGEX = Regex("""\beyJ[A-Za-z0-9_\-]{8,}\.[A-Za-z0-9_\-]{8,}(?:\.[A-Za-z0-9_\-]{8,})?\b""")
    // Mixed letter+digit lookaheads: a long run of one repeated character
    // (padding, or an ordinary long word) is not a credential and survives
    // to the length cap instead of becoming "[token]".
    private val LONG_HEX_REGEX = Regex("""\b(?=[0-9a-fA-F]*\d)(?=[0-9a-fA-F]*[a-fA-F])[0-9a-fA-F]{32,}\b""")
    private val LONG_TOKEN_REGEX = Regex("""\b(?=[A-Za-z0-9_\-]*\d)(?=[A-Za-z0-9_\-]*[A-Za-z])[A-Za-z0-9_\-]{24,}\b""")
    // Phone / card-like numbers: grouped international forms, then 10+ bare
    // digits. Short counts and dimensions (60 fps, 1920x1080) are untouched.
    private val PHONE_REGEX = Regex(
        """(?:\+?\d{1,3}[\s.-]?)?\(?\d{3}\)?[\s.-]\d{3,4}[\s.-]\d{4}\b|\b\d{3}[.]\d{3}[.]\d{4}\b""",
    )
    private val LONG_DIGITS_REGEX = Regex("""\b\d{10,19}\b""")
    // Standalone social/@ handles (emails are already replaced before this).
    private val HANDLE_REGEX = Regex("""(?<![A-Za-z0-9_@])@[A-Za-z0-9_][A-Za-z0-9_.\-]{1,30}""")

    private val installed = AtomicBoolean(false)
    private val crashHandlerInstalled = AtomicBoolean(false)

    /** Guards read-modify-write updates to the persisted analytics counters. */
    private val stateLock = Any()

    /**
     * Single-threaded worker for app-open accounting: [recordAppOpened]
     * reads prefs, scans the project library on disk and queries
     * PackageManager, none of which may run on the main thread.
     * [onActivityStarted] (called from `Activity.onStart`) only decides
     * whether an open should be recorded, then hands the work here.
     */
    private val analyticsExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "recordly-analytics").apply { isDaemon = true }
    }

    /** Guards the foreground debounce state below. */
    private val foregroundLock = Any()
    private var foregroundStarted = false
    private var pendingBackgroundTask: Runnable? = null
    private var foregroundHandler: Handler? = null

    /** True once any open has been recorded in this process (cold vs warm). */
    private val openRecordedInProcess = AtomicBoolean(false)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var cachedFirstInstallMs: Long = 0L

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
        runCatching {
            setCrashlyticsInstallState(app, prefs(app))
        }.onFailure { error ->
            Log.w(TAG, "crashlytics install skipped", error)
        }
    }

    private fun crashlytics(): FirebaseCrashlytics? =
        runCatching { FirebaseCrashlytics.getInstance() }.getOrNull()

    /** Runs Crashlytics key writes in isolation so they can never affect app flow. */
    private fun crashKeys(block: FirebaseCrashlytics.() -> Unit) {
        runCatching { crashlytics()?.block() }
    }

    private fun FirebaseCrashlytics.putKey(key: String, value: Any?) {
        if (value == null) return
        val clean = sanitize(value.toString(), MAX_CRASHLYTICS_VALUE)
        if (clean.isNotBlank()) setCustomKey(key, clean)
    }

    /** Seeds Crashlytics custom keys from the same public, non-PII state as Analytics. */
    private fun setCrashlyticsInstallState(context: Context, prefs: SharedPreferences) {
        val projectCount = prefs.getLong(KEY_LAST_PROJECT_COUNT, 0L).coerceAtLeast(0L)
        crashKeys {
            putKey("build_type", if (BuildConfig.DEBUG) "debug" else "release")
            putKey("app_version", appVersionName(context))
            putKey("android_api", Build.VERSION.SDK_INT)
            putKey("android_release", Build.VERSION.RELEASE)
            putKey("device_brand", deviceBrand())
            putKey("device_model", deviceModel())
            putKey("cpu_abi", primaryAbi())
            putKey("project_count_bucket", bucketCount(projectCount))
            putKey("total_exports", bucketCount(prefs.getLong(KEY_TOTAL_EXPORTS, 0L)))
            putKey("total_recordings", bucketCount(prefs.getLong(KEY_TOTAL_RECORDINGS, 0L)))
        }
        breadcrumb("app_install/init")
    }

    /**
     * Logs a short breadcrumb to Crashlytics and stores it as the
     * `last_action` custom key. The message is sanitized and capped at 120
     * characters so paths, e-mails, URIs and tokens never leave the device.
     */
    fun breadcrumb(message: String) {
        runCatching {
            val value = crashBreadcrumb(message)
            if (value.isBlank()) return@runCatching
            val crashlytics = crashlytics() ?: return@runCatching
            crashlytics.log(value)
            crashlytics.setCustomKey("last_action", value)
        }
    }

    /**
     * Records a non-fatal crash with its category/stage custom keys. The raw
     * [error] is never handed to Crashlytics directly — its message (and any
     * cause messages) can embed file paths, emails or tokens — so a
     * sanitized copy carrying the original stack trace is recorded instead
     * (see [sanitizedThrowable]). With no [error], a plain [Exception] is
     * synthesized from the sanitized fields.
     */
    fun recordNonFatal(
        context: Context?,
        category: String,
        stage: String,
        message: String?,
        error: Throwable? = null,
    ) {
        if (context == null && appContext == null) return
        runCatching {
            val crashlytics = crashlytics() ?: return@runCatching
            val safeCategory = crashToken(category)
            val safeStage = crashToken(stage)
            val description = nonFatalMessage(safeCategory, safeStage, message ?: error?.message)
            crashlytics.setCustomKey("last_failure_category", safeCategory)
            crashlytics.setCustomKey("last_failure_stage", safeStage)
            crashlytics.log(crashBreadcrumb("nonfatal $description"))
            crashlytics.recordException(sanitizedThrowable(error, description))
        }
    }

    /** Updates the Crashlytics `last_export_mode` key when a mode is known. */
    fun noteExportMode(mode: String?) {
        val clean = sanitize(mode, MAX_MODE_TOKEN)
        if (clean.isBlank()) return
        crashKeys { putKey("last_export_mode", clean) }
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
            breadcrumb(
                "capture_completed dur_sec=${roundToTwoDecimals(safeDurationMs / 1000.0)} " +
                    "has_mic=$hasMic has_camera=$hasCamera",
            )
            val prefs = prefs(ctx)
            val (totalRecordings, totalRecordingMs) = synchronized(stateLock) {
                val updatedRecordings = prefs.getLong(KEY_TOTAL_RECORDINGS, 0L) + 1L
                val updatedMs = prefs.getLong(KEY_TOTAL_RECORDING_MS, 0L) + safeDurationMs
                prefs.edit()
                    .putLong(KEY_TOTAL_RECORDINGS, updatedRecordings)
                    .putLong(KEY_TOTAL_RECORDING_MS, updatedMs)
                    .apply()
                updatedRecordings to updatedMs
            }

            val analytics = FirebaseHost.analytics(ctx) ?: return@runCatching
            val avgSec = averageRecordingSeconds(totalRecordingMs, totalRecordings)
            analytics.setUserProperty("total_recordings", bucketCount(totalRecordings))
            analytics.setUserProperty("avg_recording_bucket", avgRecordingBucket(avgSec))
            logEvent(
                analytics,
                recordingCompletedEvent(
                    durationMs = safeDurationMs,
                    totalRecordingMs = totalRecordingMs,
                    totalRecordings = totalRecordings,
                    sizeBytes = sizeBytes,
                    hasMic = hasMic,
                    hasCamera = hasCamera,
                ),
            )
        }
    }

    /**
     * Logs the start of a capture request alongside whether mic/camera were
     * requested and actually active, plus raw and encoder frame sizes.
     */
    fun recordCaptureStarted(
        context: Context?,
        micRequested: Boolean,
        micActive: Boolean,
        cameraRequested: Boolean,
        cameraMode: String,
        rawWidth: Int,
        rawHeight: Int,
        encodeWidth: Int,
        encodeHeight: Int,
        fps: Int,
    ) {
        val ctx = context?.applicationContext ?: appContext ?: return
        runCatching {
            val mode = sanitize(cameraMode, 24).ifBlank { "none" }
            breadcrumb(
                "capture_started mic=$micRequested/$micActive camera=$cameraRequested " +
                    "mode=$mode ${rawWidth.coerceAtLeast(0)}x${rawHeight.coerceAtLeast(0)} " +
                    "fps=${fps.coerceAtLeast(0)}",
            )
            val analytics = FirebaseHost.analytics(ctx) ?: return@runCatching
            logEvent(
                analytics,
                recordingStartedEvent(
                    micRequested = micRequested,
                    micActive = micActive,
                    cameraRequested = cameraRequested,
                    cameraMode = cameraMode,
                    rawWidth = rawWidth,
                    rawHeight = rawHeight,
                    encodeWidth = encodeWidth,
                    encodeHeight = encodeHeight,
                    fps = fps,
                ),
            )
        }
    }

    /** Logs a user-cancelled capture before recording began. */
    fun recordCaptureCanceled(context: Context?, stage: String) {
        val ctx = context?.applicationContext ?: appContext ?: return
        runCatching {
            val analytics = FirebaseHost.analytics(ctx) ?: return@runCatching
            logEvent(analytics, recordingCanceledEvent(stage))
        }
    }

    fun recordCaptureFailed(
        context: Context?,
        stage: String,
        reason: String?,
        error: Throwable? = null,
    ) {
        val ctx = context?.applicationContext ?: appContext ?: return
        val rawMessage = reason?.takeIf { it.isNotBlank() } ?: error?.message ?: "capture_failed"
        val category = classifyFailureCategory(stage, rawMessage, error)
        recordNonFatal(ctx, category, stage, rawMessage, error)
        runCatching {
            val analytics = FirebaseHost.analytics(ctx) ?: return@runCatching
            val sanitizedReason = sanitize(rawMessage, MAX_EVENT_STRING)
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
        exportMeta: JSONObject? = null,
    ) {
        val ctx = context?.applicationContext ?: appContext ?: return
        runCatching {
            val prefs = prefs(ctx)
            val totalExports = synchronized(stateLock) {
                val updated = prefs.getLong(KEY_TOTAL_EXPORTS, 0L) + 1L
                prefs.edit().putLong(KEY_TOTAL_EXPORTS, updated).apply()
                updated
            }

            val meta = parseExportMeta(exportMeta)
            meta.exportMode?.let { noteExportMode(it) }
            crashKeys {
                meta.exportFps?.let { putKey("export_fps", it.coerceAtLeast(0)) }
                meta.exportWidth?.let { putKey("export_width", it.coerceAtLeast(0)) }
                meta.exportHeight?.let { putKey("export_height", it.coerceAtLeast(0)) }
            }
            breadcrumb(
                "export_completed count=$totalExports " +
                    "mode=${meta.exportMode ?: "unknown"} " +
                    "fps=${meta.exportFps ?: 0} " +
                    "${meta.exportWidth ?: 0}x${meta.exportHeight ?: 0}",
            )
            val analytics = FirebaseHost.analytics(ctx) ?: return@runCatching
            analytics.setUserProperty("total_exports", bucketCount(totalExports))
            meta.exportMode?.takeIf { it.isNotBlank() }?.let { mode ->
                val value = sanitize(mode, MAX_USER_PROP_VALUE)
                if (value.isNotBlank()) {
                    prefs.edit().putString(KEY_LAST_EXPORT_MODE, value).apply()
                    analytics.setUserProperty("last_export_mode", value)
                }
            }
            logEvent(
                analytics,
                exportCompletedEvent(
                    totalExports = totalExports,
                    sizeBytes = sizeBytes,
                    hasCaptions = hasCaptions,
                    captionSidecarOk = captionSidecarOk,
                    meta = meta,
                ),
            )
        }
    }

    /** Logs a clip appended to the open timeline (mixed-format or joined). */
    fun recordRecordingAppended(context: Context?, durationMs: Long) {
        val ctx = context?.applicationContext ?: appContext ?: return
        runCatching {
            breadcrumb(
                "recording_appended dur_sec=${roundToTwoDecimals(durationMs.coerceAtLeast(0L) / 1000.0)}",
            )
            val analytics = FirebaseHost.analytics(ctx) ?: return@runCatching
            logEvent(analytics, recordingAppendedEvent(durationMs))
        }
    }

    /** Logs the start of on-device auto-caption generation. */
    fun recordCaptionsStarted(
        context: Context?,
        modelId: String,
        language: String?,
        hasWebcam: Boolean,
    ) {
        val ctx = context?.applicationContext ?: appContext ?: return
        runCatching {
            val cleanModel = sanitize(modelId, 24).ifBlank { "unknown" }
            val cleanLanguage = sanitize(language, 16).lowercase(Locale.US).ifBlank { "auto" }
            breadcrumb(
                "captions_started model=$cleanModel lang=$cleanLanguage webcam=$hasWebcam",
            )
            val analytics = FirebaseHost.analytics(ctx) ?: return@runCatching
            logEvent(analytics, captionsStartedEvent(modelId, language, hasWebcam))
        }
    }

    /** Logs a completed sign-out. */
    fun recordSignedOut(context: Context?) {
        val ctx = context?.applicationContext ?: appContext ?: return
        runCatching {
            breadcrumb("signed_out")
            val analytics = FirebaseHost.analytics(ctx) ?: return@runCatching
            logEvent(analytics, signedOutEvent())
        }
    }

    /** Logs a completed in-app account deletion. */
    fun recordAccountDeleted(
        context: Context?,
        feedbackDeleted: Int,
        anonymous: Boolean,
    ) {
        val ctx = context?.applicationContext ?: appContext ?: return
        runCatching {
            val removed = feedbackDeleted.coerceAtLeast(0)
            breadcrumb("account_deleted anonymous=$anonymous feedback_removed=$removed")
            val analytics = FirebaseHost.analytics(ctx) ?: return@runCatching
            analytics.logEvent(
                "account_deleted",
                Bundle().apply {
                    putString("account_kind", if (anonymous) "anonymous" else "google")
                    putLong("feedback_removed", removed.toLong())
                },
            )
        }
    }

    // ------------------------------------------------------------------ //
    // Engagement: app opens, project lifecycle, and install/recency state
    // ------------------------------------------------------------------ //

    /**
     * Called from [onActivityStarted] once per foreground entry. Counts an
     * app open and refreshes the engagement user properties. [launchType] is
     * "cold" for the first open in this process and "warm" afterwards.
     */
    fun recordAppOpened(context: Context?, launchType: String) {
        val ctx = context?.applicationContext ?: appContext ?: return
        runCatching {
            val prefs = prefs(ctx)
            val now = System.currentTimeMillis()
            val snapshot = synchronized(stateLock) {
                val totalOpens = prefs.getLong(KEY_TOTAL_OPENS, 0L) + 1L
                val firstOpenMs = prefs.getLong(KEY_FIRST_OPEN_MS, 0L).takeIf { it > 0L } ?: now
                val counters = rolloverOpenCounters(
                    storedWeekId = prefs.getString(KEY_OPENS_WEEK_ID, null),
                    storedWeekCount = prefs.getInt(KEY_OPENS_WEEK_COUNT, 0),
                    storedMonthId = prefs.getString(KEY_OPENS_MONTH_ID, null),
                    storedMonthCount = prefs.getInt(KEY_OPENS_MONTH_COUNT, 0),
                    nowMs = now,
                )
                // The on-disk library is the source of truth: existing installs
                // may already have projects before any project analytics event
                // has written KEY_LAST_PROJECT_COUNT. Fall back to the stored
                // value when the directory cannot be read.
                val storedProjectCount = prefs.getLong(KEY_LAST_PROJECT_COUNT, 0L)
                    .coerceIn(0L, Int.MAX_VALUE.toLong())
                    .toInt()
                val projectCount = currentLibraryProjectCount(ctx, storedProjectCount)
                prefs.edit()
                    .putLong(KEY_TOTAL_OPENS, totalOpens)
                    .putLong(KEY_FIRST_OPEN_MS, firstOpenMs)
                    .putString(KEY_OPENS_WEEK_ID, counters.weekId)
                    .putInt(KEY_OPENS_WEEK_COUNT, counters.weekCount)
                    .putString(KEY_OPENS_MONTH_ID, counters.monthId)
                    .putInt(KEY_OPENS_MONTH_COUNT, counters.monthCount)
                    .putLong(KEY_LAST_PROJECT_COUNT, projectCount.toLong())
                    .apply()
                OpenSnapshot(
                    totalOpens = totalOpens,
                    firstOpenMs = firstOpenMs,
                    opensWeek = counters.weekCount,
                    opensMonth = counters.monthCount,
                    totalExports = prefs.getLong(KEY_TOTAL_EXPORTS, 0L),
                    totalRecordings = prefs.getLong(KEY_TOTAL_RECORDINGS, 0L),
                    totalRecordingMs = prefs.getLong(KEY_TOTAL_RECORDING_MS, 0L),
                    projectCount = projectCount,
                    nowMs = now,
                )
            }

            val installMs = firstInstallTimeMs(ctx).takeIf { it > 0L } ?: snapshot.firstOpenMs
            val daysSinceInstall = daysSinceInstall(installMs, snapshot.nowMs)
            val avgSec = averageRecordingSeconds(snapshot.totalRecordingMs, snapshot.totalRecordings)
            val launch = sanitize(launchType, 12).ifBlank { "warm" }
            breadcrumb(
                "app_open launch=$launch, opens_week=${snapshot.opensWeek}, " +
                    "opens_month=${snapshot.opensMonth}, projects=${snapshot.projectCount}",
            )
            crashKeys {
                putKey("project_count_bucket", bucketCount(snapshot.projectCount.toLong()))
                putKey("opens_week_bucket", bucketCount(snapshot.opensWeek.toLong()))
                putKey("opens_month_bucket", bucketCount(snapshot.opensMonth.toLong()))
            }
            val analytics = FirebaseHost.analytics(ctx) ?: return@runCatching
            analytics.setUserProperty("total_exports", bucketCount(snapshot.totalExports))
            analytics.setUserProperty("total_recordings", bucketCount(snapshot.totalRecordings))
            analytics.setUserProperty("opens_week_bucket", bucketCount(snapshot.opensWeek.toLong()))
            analytics.setUserProperty("opens_month_bucket", bucketCount(snapshot.opensMonth.toLong()))
            analytics.setUserProperty("project_count_bucket", bucketCount(snapshot.projectCount.toLong()))
            analytics.setUserProperty("avg_recording_bucket", avgRecordingBucket(avgSec))
            analytics.setUserProperty("install_age_bucket", installAgeBucket(daysSinceInstall))
            logEvent(
                analytics,
                appOpenEvent(
                    opensWeek = snapshot.opensWeek,
                    opensMonth = snapshot.opensMonth,
                    daysSinceInstall = daysSinceInstall,
                    projectCount = snapshot.projectCount,
                    totalOpens = snapshot.totalOpens,
                    totalExports = snapshot.totalExports,
                    totalRecordings = snapshot.totalRecordings,
                    avgRecordingSec = avgSec,
                    launchType = launchType,
                ),
            )
        }
    }

    /**
     * Activity foreground entry. Transient stops (system permission or media
     * projection dialogs) are absorbed by [onActivityStopped]'s debounce so a
     * single user session is not counted as several app opens. The debounce
     * decision is made inline (it is just in-memory state); the actual
     * app-open accounting is handed to [analyticsExecutor].
     */
    fun onActivityStarted(context: Context?) {
        val ctx = context?.applicationContext ?: appContext ?: return
        runCatching {
            val shouldRecord = synchronized(foregroundLock) {
                pendingBackgroundTask?.let { task -> foregroundHandler?.removeCallbacks(task) }
                pendingBackgroundTask = null
                if (foregroundStarted) {
                    false
                } else {
                    foregroundStarted = true
                    true
                }
            }
            if (shouldRecord) {
                val launchType = if (openRecordedInProcess.compareAndSet(false, true)) "cold" else "warm"
                // Disk/prefs/PackageManager reads happen in recordAppOpened;
                // keep them off the main thread that called onStart.
                runCatching { analyticsExecutor.execute { recordAppOpened(ctx, launchType) } }
                    .onFailure { error -> Log.w(TAG, "app-open accounting skipped", error) }
            }
        }
    }

    /**
     * Activity foreground exit. A real background (not a configuration change)
     * marks the app as backgrounded only after 20 seconds, so briefly opening
     * a system dialog or picker and returning keeps the current session.
     */
    fun onActivityStopped(context: Context?, isChangingConfigurations: Boolean) {
        if (isChangingConfigurations) return
        context?.applicationContext ?: appContext ?: return
        runCatching {
            synchronized(foregroundLock) {
                val handler = foregroundHandler
                    ?: Handler(Looper.getMainLooper()).also { foregroundHandler = it }
                pendingBackgroundTask?.let { handler.removeCallbacks(it) }
                val task = object : Runnable {
                    override fun run() {
                        synchronized(foregroundLock) {
                            if (pendingBackgroundTask === this) {
                                pendingBackgroundTask = null
                                foregroundStarted = false
                            }
                        }
                    }
                }
                pendingBackgroundTask = task
                handler.postDelayed(task, FOREGROUND_STOP_DEBOUNCE_MS)
            }
        }
    }

    /** Logs a newly created project (including Save As copies). */
    fun recordProjectCreated(context: Context?, projectCount: Int, stats: ProjectStats) {
        val ctx = context?.applicationContext ?: appContext ?: return
        runCatching {
            val count = projectCount.coerceAtLeast(0)
            persistProjectCount(ctx, count)
            breadcrumb("project_created count=$count")
            crashKeys { putKey("project_count_bucket", bucketCount(count.toLong())) }
            val analytics = FirebaseHost.analytics(ctx) ?: return@runCatching
            analytics.setUserProperty("project_count_bucket", bucketCount(count.toLong()))
            logEvent(analytics, projectCreatedEvent(count, stats))
        }
    }

    /** Logs a save to an existing project (including in-place renames). */
    fun recordProjectSaved(context: Context?, projectCount: Int, stats: ProjectStats) {
        val ctx = context?.applicationContext ?: appContext ?: return
        runCatching {
            val count = projectCount.coerceAtLeast(0)
            persistProjectCount(ctx, count)
            breadcrumb("project_saved count=$count")
            crashKeys { putKey("project_count_bucket", bucketCount(count.toLong())) }
            val analytics = FirebaseHost.analytics(ctx) ?: return@runCatching
            analytics.setUserProperty("project_count_bucket", bucketCount(count.toLong()))
            logEvent(analytics, projectSavedEvent(count, stats))
        }
    }

    /** Logs opening an existing project from the library. */
    fun recordProjectOpened(context: Context?, projectCount: Int, stats: ProjectStats) {
        val ctx = context?.applicationContext ?: appContext ?: return
        runCatching {
            val count = projectCount.coerceAtLeast(0)
            persistProjectCount(ctx, count)
            breadcrumb("project_opened count=$count")
            crashKeys { putKey("project_count_bucket", bucketCount(count.toLong())) }
            val analytics = FirebaseHost.analytics(ctx) ?: return@runCatching
            analytics.setUserProperty("project_count_bucket", bucketCount(count.toLong()))
            logEvent(analytics, projectOpenedEvent(count, stats))
        }
    }

    /** Logs project deletion from the library. */
    fun recordProjectDeleted(context: Context?, removedCount: Int, projectCount: Int) {
        val ctx = context?.applicationContext ?: appContext ?: return
        runCatching {
            val count = projectCount.coerceAtLeast(0)
            val removed = removedCount.coerceAtLeast(0)
            persistProjectCount(ctx, count)
            breadcrumb("project_deleted removed=$removed count=$count")
            crashKeys { putKey("project_count_bucket", bucketCount(count.toLong())) }
            val analytics = FirebaseHost.analytics(ctx) ?: return@runCatching
            analytics.setUserProperty("project_count_bucket", bucketCount(count.toLong()))
            logEvent(analytics, projectDeletedEvent(removedCount, count))
        }
    }

    private fun persistProjectCount(context: Context, projectCount: Int) {
        val prefs = prefs(context)
        synchronized(stateLock) {
            prefs.edit().putLong(KEY_LAST_PROJECT_COUNT, projectCount.coerceAtLeast(0).toLong()).apply()
        }
    }

    /**
     * Counts saved project bodies directly from the on-disk library using the
     * same `isFile` + `.recordly.json` filter as ProjectStore. Falls back to
     * [fallback] when the directory is missing or unreadable. Callers hold
     * [stateLock] so the read and the persisted count stay consistent with
     * concurrent project analytics events.
     */
    private fun currentLibraryProjectCount(context: Context, fallback: Int): Int = runCatching {
        val dir = File(context.filesDir, PROJECT_DIR_NAME)
        val entries = dir.listFiles() ?: return@runCatching fallback
        countProjectBodies(entries.filter { it.isFile }.map { it.name })
    }.getOrDefault(fallback)

    private data class OpenSnapshot(
        val totalOpens: Long,
        val firstOpenMs: Long,
        val opensWeek: Int,
        val opensMonth: Int,
        val totalExports: Long,
        val totalRecordings: Long,
        val totalRecordingMs: Long,
        val projectCount: Int,
        val nowMs: Long,
    )

    fun recordExportFailed(
        context: Context?,
        stage: String,
        reason: String?,
        error: Throwable? = null,
    ) {
        val ctx = context?.applicationContext ?: appContext ?: return
        val rawMessage = reason?.takeIf { it.isNotBlank() } ?: error?.message ?: "export_failed"
        val category = classifyFailureCategory(stage, rawMessage, error)
        recordNonFatal(ctx, category, stage, rawMessage, error)
        runCatching {
            val analytics = FirebaseHost.analytics(ctx) ?: return@runCatching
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
        val rawMessage = reason?.takeIf { it.isNotBlank() } ?: error?.message ?: "captions_failed"
        val category = classifyFailureCategory("captions", rawMessage, error)
        recordNonFatal(
            ctx,
            category = "captions",
            stage = sanitize(modelId, 24).ifBlank { "unknown" },
            message = rawMessage,
            error = error,
        )
        runCatching {
            val analytics = FirebaseHost.analytics(ctx) ?: return@runCatching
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
        recordNonFatal(
            ctx,
            category = "webview_renderer_gone",
            stage = if (didCrash) "did_crash=true" else "did_crash=false",
            message = "webview_renderer_gone did_crash=$didCrash",
        )
        crashKeys { putKey("renderer_did_crash", didCrash) }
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
        val raw = message?.takeIf { it.isNotBlank() } ?: error?.message ?: code
        recordNonFatal(
            ctx,
            category = sanitize(category, 24),
            stage = sanitize(code, 32),
            message = raw,
            error = error,
        )
        runCatching {
            val analytics = FirebaseHost.analytics(ctx) ?: return@runCatching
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
        val now = System.currentTimeMillis()
        val weekId = weekKey(now)
        val monthId = monthKey(now)
        val weekCount = if (prefs.getString(KEY_OPENS_WEEK_ID, null) == weekId) {
            prefs.getInt(KEY_OPENS_WEEK_COUNT, 0)
        } else {
            0
        }
        val monthCount = if (prefs.getString(KEY_OPENS_MONTH_ID, null) == monthId) {
            prefs.getInt(KEY_OPENS_MONTH_COUNT, 0)
        } else {
            0
        }
        val projectCount = prefs.getLong(KEY_LAST_PROJECT_COUNT, 0L).coerceAtLeast(0L)
        val totalRecordings = prefs.getLong(KEY_TOTAL_RECORDINGS, 0L)
        val avgRecordingSec = averageRecordingSeconds(
            prefs.getLong(KEY_TOTAL_RECORDING_MS, 0L),
            totalRecordings,
        )
        val firstOpenMs = prefs.getLong(KEY_FIRST_OPEN_MS, 0L)
        val installMs = firstInstallTimeMs(context).takeIf { it > 0L } ?: firstOpenMs
        val installDays = if (installMs > 0L) daysSinceInstall(installMs, now) else 0
        analytics.setUserProperty("opens_week_bucket", bucketCount(weekCount.toLong()))
        analytics.setUserProperty("opens_month_bucket", bucketCount(monthCount.toLong()))
        analytics.setUserProperty("project_count_bucket", bucketCount(projectCount))
        analytics.setUserProperty("avg_recording_bucket", avgRecordingBucket(avgRecordingSec))
        analytics.setUserProperty("install_age_bucket", installAgeBucket(installDays))
        prefs.getString(KEY_LAST_EXPORT_MODE, null)?.takeIf { it.isNotBlank() }?.let {
            analytics.setUserProperty("last_export_mode", sanitize(it, MAX_USER_PROP_VALUE))
        }
        prefs.getString(KEY_ACQUISITION_SOURCE, null)?.takeIf { it.isNotBlank() }?.let {
            analytics.setUserProperty("acquisition_source", it.take(MAX_USER_PROP_VALUE))
        }
    }

    private fun firstInstallTimeMs(context: Context): Long {
        val cached = cachedFirstInstallMs
        if (cached > 0L) return cached
        val value = runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).firstInstallTime
        }.getOrDefault(0L)
        if (value > 0L) cachedFirstInstallMs = value
        return value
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

    private fun logEvent(analytics: FirebaseAnalytics, event: AnalyticsEvent) {
        val bundle = Bundle()
        for ((key, value) in event.params) {
            when (value) {
                is String -> bundle.putString(
                    key,
                    if (value.length <= MAX_GA4_STRING) value else value.take(MAX_GA4_STRING),
                )
                is Long -> bundle.putLong(key, value)
                is Int -> bundle.putLong(key, value.toLong())
                is Double -> if (value.isFinite()) bundle.putDouble(key, value)
                is Boolean -> bundle.putString(key, value.toString())
            }
        }
        analytics.logEvent(event.name, bundle)
    }

    private fun isCompatibilityCategory(category: String): Boolean =
        category == "codec" ||
            category == "projection" ||
            category == "abi_unsupported" ||
            category == "memory" ||
            category == "camera"

    // ------------------------------------------------------------------ //
    // Pure helpers (unit-tested on JVM)
    // ------------------------------------------------------------------ //

    /**
     * Privacy redaction for anything headed to Analytics/Crashlytics,
     * including free-text user feedback (`note_short`, `message_short`):
     * control chars, labelled secrets, API keys/JWTs/long token-like blobs,
     * emails, URIs, POSIX and Windows paths, phone/card-like digit runs and
     * standalone @handles never survive. Length-capped last so a redaction
     * at the boundary cannot resurrect a partial secret.
     */
    internal fun sanitize(raw: String?, maxLen: Int = MAX_EVENT_STRING): String {
        if (raw.isNullOrBlank()) return ""
        val cleaned = raw
            .replace(CONTROL_REGEX, " ")
            .replace(LABELLED_SECRET_REGEX) { match ->
                "${match.groupValues[1]}${match.groupValues[2]}[redacted]"
            }
            .replace(API_KEY_REGEX, "[token]")
            .replace(JWT_REGEX, "[token]")
            .replace(LONG_HEX_REGEX, "[token]")
            .replace(LONG_TOKEN_REGEX, "[token]")
            .replace(EMAIL_REGEX, "[email]")
            .replace(URI_REGEX, "[uri]")
            .replace(WINDOWS_PATH_REGEX, "[path]")
            .replace(UNIX_PATH_REGEX, "[path]")
            .replace(PHONE_REGEX, "[phone]")
            .replace(LONG_DIGITS_REGEX, "[phone]")
            .replace(HANDLE_REGEX, "[handle]")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
        return if (cleaned.length <= maxLen) cleaned else cleaned.take(maxLen)
    }

    /**
     * A copy of [error] safe to hand to Crashlytics: the message has been run
     * through [sanitize] (via the caller's already-sanitized [safeMessage])
     * and no cause chain is carried over, since cause messages are just as
     * likely to embed paths/tokens. The original stack trace frames are
     * preserved so the non-fatal still groups and points at the real failure
     * site. With no [error], a plain exception carrying [safeMessage].
     */
    internal fun sanitizedThrowable(error: Throwable?, safeMessage: String): Throwable {
        if (error == null) return Exception(safeMessage)
        val copy = Exception(safeMessage)
        copy.stackTrace = error.stackTrace.clone()
        return copy
    }

    /** Sanitized Crashlytics breadcrumb capped at 120 characters. */
    internal fun crashBreadcrumb(message: String?): String =
        sanitize(message, MAX_CRASHLYTICS_BREADCRUMB)

    /** Short sanitized category/stage token for Crashlytics custom keys. */
    internal fun crashToken(raw: String?): String =
        sanitize(raw, MAX_CRASHLYTICS_TOKEN).ifBlank { "unknown" }

    /** Exception message shape used for synthesized non-fatals. */
    internal fun nonFatalMessage(category: String, stage: String, message: String?): String {
        val safeCategory = crashToken(category)
        val safeStage = crashToken(stage)
        val safeMessage = sanitize(message, MAX_CRASHLYTICS_MESSAGE).ifBlank { "unknown" }
        return "$safeCategory/$safeStage: $safeMessage"
    }

    /** Lower-case, sanitized token suitable for enum-like event params. */
    internal fun normalizeToken(raw: String?, maxLen: Int = MAX_MODE_TOKEN): String {
        val cleaned = sanitize(raw, maxLen)
            .lowercase(Locale.US)
            .replace(TOKEN_REGEX, "_")
            .trim('_', '-')
        return if (cleaned.length <= maxLen) cleaned else cleaned.take(maxLen).trim('_', '-')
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

    /** ISO-8601 week key (e.g. "2025-W01"), evaluated in [zone]. */
    internal fun weekKey(epochMs: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val date = Instant.ofEpochMilli(epochMs).atZone(zone)
        return String.format(
            Locale.US,
            "%04d-W%02d",
            date.get(IsoFields.WEEK_BASED_YEAR),
            date.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR),
        )
    }

    /** Calendar month key (e.g. "2025-01"), evaluated in [zone]. */
    internal fun monthKey(epochMs: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val date = Instant.ofEpochMilli(epochMs).atZone(zone)
        return String.format(Locale.US, "%04d-%02d", date.year, date.monthValue)
    }

    /**
     * Advances the weekly/monthly open counters for one new app open, resetting
     * a counter to 1 when its week or month id changed.
     */
    internal fun rolloverOpenCounters(
        storedWeekId: String?,
        storedWeekCount: Int,
        storedMonthId: String?,
        storedMonthCount: Int,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): OpenCounterState {
        val weekId = weekKey(nowMs, zone)
        val monthId = monthKey(nowMs, zone)
        val weekCount = if (storedWeekId == weekId) nextCount(storedWeekCount) else 1
        val monthCount = if (storedMonthId == monthId) nextCount(storedMonthCount) else 1
        return OpenCounterState(
            weekId = weekId,
            weekCount = weekCount,
            monthId = monthId,
            monthCount = monthCount,
        )
    }

    private fun nextCount(previous: Int): Int = when {
        previous < 0 -> 1
        previous == Int.MAX_VALUE -> Int.MAX_VALUE
        else -> previous + 1
    }

    /** Whole days elapsed since [firstInstallMs] (0 when unknown or in the future). */
    internal fun daysSinceInstall(firstInstallMs: Long, nowMs: Long): Int {
        if (firstInstallMs <= 0L || nowMs <= firstInstallMs) return 0
        val days = (nowMs - firstInstallMs) / DAY_MS
        return days.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    }

    /** Counts file names that are saved project bodies (`.recordly.json`). */
    internal fun countProjectBodies(fileNames: List<String>?): Int =
        fileNames?.count { it.endsWith(PROJECT_BODY_SUFFIX) } ?: 0

    internal fun installAgeBucket(days: Int): String = when {
        days <= 0 -> "0"
        days <= 7 -> "1-7"
        days <= 30 -> "8-30"
        days <= 90 -> "31-90"
        else -> "91+"
    }

    internal fun averageRecordingSeconds(totalRecordingMs: Long, recordingCount: Long): Double {
        if (totalRecordingMs <= 0L || recordingCount <= 0L) return 0.0
        return roundToTwoDecimals(totalRecordingMs.toDouble() / recordingCount.toDouble() / 1000.0)
    }

    internal fun avgRecordingBucket(seconds: Double): String = when {
        !seconds.isFinite() || seconds < 10.0 -> "under_10s"
        seconds < 30.0 -> "10-29s"
        seconds < 60.0 -> "30-59s"
        seconds < 180.0 -> "1-3m"
        seconds < 300.0 -> "3-5m"
        seconds < 600.0 -> "5-10m"
        else -> "10m+"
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

    /** Pure aggregation behind [projectStatsFromDocument]; keeps JSON parsing thin. */
    internal fun projectStatsFromCounts(
        clipCount: Int,
        zoomCount: Int,
        annotationCount: Int,
        captionCount: Int,
        audioRegionCount: Int,
        clipEndsMs: List<Double>,
    ): ProjectStats {
        var maxEndMs = 0.0
        for (end in clipEndsMs) {
            if (end.isFinite() && end > maxEndMs) maxEndMs = end
        }
        return ProjectStats(
            clipCount = clipCount.coerceIn(0, MAX_STAT_COUNT),
            zoomCount = zoomCount.coerceIn(0, MAX_STAT_COUNT),
            annotationCount = annotationCount.coerceIn(0, MAX_STAT_COUNT),
            captionCount = captionCount.coerceIn(0, MAX_STAT_COUNT),
            audioRegionCount = audioRegionCount.coerceIn(0, MAX_STAT_COUNT),
            durationSec = roundToTwoDecimals((maxEndMs / 1000.0).coerceAtLeast(0.0)),
        )
    }

    /**
     * Reads counts and timeline duration from a saved project document's
     * `editor` object. Missing or malformed fields collapse to zero.
     */
    internal fun projectStatsFromDocument(project: JSONObject?): ProjectStats {
        val editor = project?.optJSONObject("editor") ?: return EMPTY_PROJECT_STATS
        fun arrayLength(name: String): Int =
            runCatching { editor.optJSONArray(name)?.length() ?: 0 }.getOrDefault(0)
                .coerceIn(0, MAX_STAT_COUNT)
        val clips = runCatching { editor.optJSONArray("clipRegions") }.getOrNull()
        val clipEnds = ArrayList<Double>()
        if (clips != null) {
            val limit = runCatching { clips.length() }.getOrDefault(0).coerceAtMost(MAX_PROJECT_SCAN)
            for (index in 0 until limit) {
                val clip = runCatching { clips.optJSONObject(index) }.getOrNull() ?: continue
                val endMs = runCatching { clip.optDouble("endMs", Double.NaN) }.getOrDefault(Double.NaN)
                clipEnds.add(endMs)
            }
        }
        return projectStatsFromCounts(
            clipCount = runCatching { clips?.length() ?: 0 }.getOrDefault(0),
            zoomCount = arrayLength("zoomRegions"),
            annotationCount = arrayLength("annotationRegions"),
            captionCount = arrayLength("autoCaptions"),
            audioRegionCount = arrayLength("audioRegions"),
            clipEndsMs = clipEnds,
        )
    }

    /**
     * Parses the renderer's optional `exportMeta` payload into the normalized
     * `export_*` parameter set. Accepts both the long (`export_width`) and the
     * renderer's short (`width`, `frame_rate`, `encoding_mode`, `elapsed_ms`)
     * names. Non-finite or non-numeric values are ignored; numeric values are
     * clamped to >= 0.
     */
    internal fun parseExportMeta(meta: JSONObject?): ExportMeta {
        if (meta == null) return ExportMeta()
        val values = HashMap<String, Any?>()
        runCatching {
            val keys = meta.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                values[key] = meta.opt(key)
            }
        }
        return parseExportMetaFromMap(values)
    }

    internal fun parseExportMetaFromMap(values: Map<String, Any?>): ExportMeta {
        fun number(vararg keys: String): Double? {
            for (key in keys) {
                val raw = values[key] ?: continue
                val parsed = when (raw) {
                    is Number -> raw.toDouble()
                    is String -> raw.trim().toDoubleOrNull()
                    else -> null
                }
                if (parsed != null && parsed.isFinite()) return parsed
            }
            return null
        }
        fun text(vararg keys: String): String? {
            for (key in keys) {
                val raw = values[key] as? String ?: continue
                if (
                    raw.isNotBlank() &&
                    !raw.equals("null", true) &&
                    !raw.equals("undefined", true)
                ) {
                    return raw
                }
            }
            return null
        }
        val width = number("export_width", "width")?.let(::nonNegativeInt)
        val height = number("export_height", "height")?.let(::nonNegativeInt)
        val fps = number("export_fps", "frame_rate", "fps")?.let(::nonNegativeInt)
        val mode = text("export_mode", "encoding_mode")?.let { normalizeToken(it, MAX_MODE_TOKEN) }
        val pipeline = text("pipeline_model")?.let { normalizeToken(it, MAX_MODE_TOKEN) }
        val duration = number("export_duration_sec", "duration_sec")
            ?.coerceAtLeast(0.0)
            ?.let { roundToTwoDecimals(it) }
        val elapsed = number("encode_elapsed_ms", "elapsed_ms")
            ?.coerceIn(0.0, Long.MAX_VALUE.toDouble())
            ?.roundToLong()
        return ExportMeta(
            exportWidth = width,
            exportHeight = height,
            exportFps = fps,
            exportMode = mode?.takeIf { it.isNotEmpty() },
            pipelineModel = pipeline?.takeIf { it.isNotEmpty() },
            exportDurationSec = duration,
            encodeElapsedMs = elapsed,
        )
    }

    private fun nonNegativeInt(value: Double): Int {
        if (!value.isFinite()) return 0
        return value.coerceIn(0.0, Int.MAX_VALUE.toDouble()).roundToLong().toInt()
    }

    // ------------------------------------------------------------------ //
    // Pure event builders (unit-tested for param counts/names/limits)
    // ------------------------------------------------------------------ //

    internal fun appOpenEvent(
        opensWeek: Int,
        opensMonth: Int,
        daysSinceInstall: Int,
        projectCount: Int,
        totalOpens: Long,
        totalExports: Long,
        totalRecordings: Long,
        avgRecordingSec: Double,
        launchType: String,
    ): AnalyticsEvent = AnalyticsEvent(
        name = "app_open",
        params = linkedMapOf(
            "opens_week" to opensWeek.coerceAtLeast(0).toLong(),
            "opens_month" to opensMonth.coerceAtLeast(0).toLong(),
            "days_since_install" to daysSinceInstall.coerceAtLeast(0).toLong(),
            "project_count" to projectCount.coerceAtLeast(0).toLong(),
            "total_opens" to totalOpens.coerceAtLeast(0L),
            "total_exports" to totalExports.coerceAtLeast(0L),
            "total_recordings" to totalRecordings.coerceAtLeast(0L),
            "avg_recording_sec" to roundToTwoDecimals(avgRecordingSec.coerceAtLeast(0.0)),
            "launch_type" to if (launchType == "cold") "cold" else "warm",
        ),
    )

    internal fun projectCreatedEvent(projectCount: Int, stats: ProjectStats): AnalyticsEvent =
        projectStatsEvent("project_created", projectCount, stats, includeAudio = true)

    internal fun projectSavedEvent(projectCount: Int, stats: ProjectStats): AnalyticsEvent =
        projectStatsEvent("project_saved", projectCount, stats, includeAudio = true)

    internal fun projectOpenedEvent(projectCount: Int, stats: ProjectStats): AnalyticsEvent =
        projectStatsEvent("project_opened", projectCount, stats, includeAudio = false)

    private fun projectStatsEvent(
        name: String,
        projectCount: Int,
        stats: ProjectStats,
        includeAudio: Boolean,
    ): AnalyticsEvent {
        val params = linkedMapOf<String, Any>(
            "project_count" to projectCount.coerceAtLeast(0).toLong(),
            "clip_count" to stats.clipCount.coerceAtLeast(0).toLong(),
            "zoom_count" to stats.zoomCount.coerceAtLeast(0).toLong(),
            "annotation_count" to stats.annotationCount.coerceAtLeast(0).toLong(),
            "caption_count" to stats.captionCount.coerceAtLeast(0).toLong(),
        )
        if (includeAudio) {
            params["audio_region_count"] = stats.audioRegionCount.coerceAtLeast(0).toLong()
        }
        params["duration_sec"] = roundToTwoDecimals(stats.durationSec.coerceAtLeast(0.0))
        return AnalyticsEvent(name, params)
    }

    internal fun projectDeletedEvent(removedCount: Int, projectCount: Int): AnalyticsEvent =
        AnalyticsEvent(
            name = "project_deleted",
            params = linkedMapOf(
                "removed_count" to removedCount.coerceAtLeast(0).toLong(),
                "project_count" to projectCount.coerceAtLeast(0).toLong(),
            ),
        )

    internal fun recordingStartedEvent(
        micRequested: Boolean,
        micActive: Boolean,
        cameraRequested: Boolean,
        cameraMode: String,
        rawWidth: Int,
        rawHeight: Int,
        encodeWidth: Int,
        encodeHeight: Int,
        fps: Int,
    ): AnalyticsEvent = AnalyticsEvent(
        name = "recording_started",
        params = linkedMapOf(
            "has_mic" to micRequested.toString(),
            "mic_active" to micActive.toString(),
            "has_camera" to cameraRequested.toString(),
            "camera_mode" to sanitize(cameraMode, 24).ifBlank { "none" },
            "width" to rawWidth.coerceAtLeast(0).toLong(),
            "height" to rawHeight.coerceAtLeast(0).toLong(),
            "encode_width" to encodeWidth.coerceAtLeast(0).toLong(),
            "encode_height" to encodeHeight.coerceAtLeast(0).toLong(),
            "fps" to fps.coerceAtLeast(0).toLong(),
        ),
    )

    internal fun recordingCompletedEvent(
        durationMs: Long,
        totalRecordingMs: Long,
        totalRecordings: Long,
        sizeBytes: Long,
        hasMic: Boolean,
        hasCamera: Boolean,
    ): AnalyticsEvent {
        val safeDurationMs = durationMs.coerceAtLeast(0L)
        val safeTotalRecordings = totalRecordings.coerceAtLeast(0L)
        val safeTotalMs = totalRecordingMs.coerceAtLeast(0L)
        val avgMs = if (safeTotalRecordings > 0L) {
            safeTotalMs.toDouble() / safeTotalRecordings.toDouble()
        } else {
            0.0
        }
        return AnalyticsEvent(
            name = "recording_completed",
            params = linkedMapOf(
                "duration_sec" to roundToTwoDecimals(safeDurationMs / 1000.0),
                "duration_min" to roundToTwoDecimals(safeDurationMs / 60_000.0),
                "avg_recording_min" to roundToTwoDecimals(avgMs / 60_000.0),
                "avg_recording_sec" to averageRecordingSeconds(safeTotalMs, safeTotalRecordings),
                "size_mb" to roundToTwoDecimals(sizeBytes.coerceAtLeast(0L) / (1024.0 * 1024.0)),
                "has_mic" to hasMic.toString(),
                "has_camera" to hasCamera.toString(),
                "recording_count" to safeTotalRecordings,
            ),
        )
    }

    internal fun recordingCanceledEvent(stage: String): AnalyticsEvent =
        AnalyticsEvent(
            name = "recording_canceled",
            params = linkedMapOf("stage" to sanitize(stage, 32).ifBlank { "unknown" }),
        )

    internal fun exportCompletedEvent(
        totalExports: Long,
        sizeBytes: Long,
        hasCaptions: Boolean,
        captionSidecarOk: Boolean,
        meta: ExportMeta,
    ): AnalyticsEvent {
        val params = linkedMapOf<String, Any>(
            "export_count" to totalExports.coerceAtLeast(0L),
            "size_mb" to roundToTwoDecimals(sizeBytes.coerceAtLeast(0L) / (1024.0 * 1024.0)),
            "has_captions" to hasCaptions.toString(),
            "caption_sidecar_ok" to captionSidecarOk.toString(),
        )
        meta.exportWidth?.let { params["export_width"] = it.coerceAtLeast(0).toLong() }
        meta.exportHeight?.let { params["export_height"] = it.coerceAtLeast(0).toLong() }
        meta.exportFps?.let { params["export_fps"] = it.coerceAtLeast(0).toLong() }
        meta.exportMode?.takeIf { it.isNotBlank() }?.let {
            params["export_mode"] = sanitize(it, MAX_MODE_TOKEN)
        }
        meta.pipelineModel?.takeIf { it.isNotBlank() }?.let {
            params["pipeline_model"] = sanitize(it, MAX_MODE_TOKEN)
        }
        meta.exportDurationSec?.let {
            params["export_duration_sec"] = roundToTwoDecimals(it.coerceAtLeast(0.0))
        }
        meta.encodeElapsedMs?.let { params["encode_elapsed_ms"] = it.coerceAtLeast(0L) }
        return AnalyticsEvent("export_completed", params)
    }

    internal fun recordingAppendedEvent(durationMs: Long): AnalyticsEvent =
        AnalyticsEvent(
            name = "recording_appended",
            params = linkedMapOf(
                "duration_sec" to roundToTwoDecimals(durationMs.coerceAtLeast(0L) / 1000.0),
            ),
        )

    internal fun captionsStartedEvent(
        modelId: String,
        language: String?,
        hasWebcam: Boolean,
    ): AnalyticsEvent = AnalyticsEvent(
        name = "auto_captions_started",
        params = linkedMapOf(
            "model_id" to sanitize(modelId, 24),
            "language" to sanitize(language, 16).lowercase(Locale.US).ifBlank { "auto" },
            "has_webcam" to hasWebcam.toString(),
        ),
    )

    internal fun signedOutEvent(): AnalyticsEvent = AnalyticsEvent("auth_signed_out", emptyMap())

    private val EMPTY_PROJECT_STATS = ProjectStats(0, 0, 0, 0, 0, 0.0)
}

/** Counts and timeline duration distilled from a saved project document. */
data class ProjectStats(
    val clipCount: Int,
    val zoomCount: Int,
    val annotationCount: Int,
    val captionCount: Int,
    val audioRegionCount: Int,
    val durationSec: Double,
)

internal data class OpenCounterState(
    val weekId: String,
    val weekCount: Int,
    val monthId: String,
    val monthCount: Int,
)

internal data class ExportMeta(
    val exportWidth: Int? = null,
    val exportHeight: Int? = null,
    val exportFps: Int? = null,
    val exportMode: String? = null,
    val pipelineModel: String? = null,
    val exportDurationSec: Double? = null,
    val encodeElapsedMs: Long? = null,
)

internal data class AnalyticsEvent(
    val name: String,
    val params: Map<String, Any>,
)
