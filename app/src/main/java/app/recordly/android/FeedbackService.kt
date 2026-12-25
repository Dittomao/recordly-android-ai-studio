package app.recordly.android

import android.content.Context
import android.os.Build
import android.util.Log
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.firestore.FieldValue
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Unified in-app feedback pipeline for TapSwoop.
 *
 * Dual-write design against the existing TapSwoop Firebase project:
 * - ALWAYS logs a sanitized `user_feedback_submitted` event to Firebase
 *   Analytics so ratings and short notes appear for every user (including
 *   users who have not signed in yet, with no login wall; guests get an
 *   on-demand anonymous Firebase session).
 * - Persists the full feedback record (up to 2,000-char note + optional rating
 *   + sanitized diagnostic summary) to Cloud Firestore `/feedback/{feedbackId}`.
 *   Signed-in users write under their own uid; guests get an on-demand
 *   Firebase anonymous account so the write-only security rules still apply
 *   without forcing an account sign-in mid-feedback.
 *
 * The Analytics event is recorded exactly once per submission, after the
 * Firestore outcome is known, so its `storedInFirestore` parameter is never
 * optimistic: confirmed writes report `true`; failed writes and writes still
 * queued in Firestore's persistent cache after the bounded wait report
 * `false`. The queued (pending) outcome completes the returned future
 * immediately — the UI stays responsive and never claims the write landed —
 * while Firestore syncs the document when connectivity returns.
 */
object FeedbackService {
    private const val TAG = "FeedbackService"
    private const val COLLECTION_FEEDBACK = "feedback"
    private const val MAX_NOTE_LEN = 2000
    private const val MAX_LABEL_LEN = 32
    private const val MAX_DIAG_LEN = 1000
    private const val MAX_BUG_REPORT_LEN = 280_000
    private const val FIRESTORE_TIMEOUT_SEC = 5L
    private const val ANONYMOUS_SIGN_IN_TIMEOUT_SEC = 5L

    private val ALLOWED_SOURCES = setOf("first_export_popup", "settings")

    /**
     * Bounded daemon scheduler for feedback timeouts. Process-lifetime like
     * this singleton: submissions schedule a per-request deadline instead of
     * spawning a raw thread per write.
     */
    private val feedbackExecutor = Executors.newScheduledThreadPool(2) { runnable ->
        Thread(runnable, "ts-feedback").apply { isDaemon = true }
    }

    /** How a Firestore feedback write ended, from the caller's point of view. */
    internal enum class FirestoreOutcome {
        /** The server acknowledged the write. */
        CONFIRMED,

        /** The write failed (listener error or local throw). */
        FAILED,

        /**
         * No acknowledgement inside the bounded wait. Firestore's persistent
         * cache keeps the write queued for sync on reconnect, but nothing is
         * confirmed yet, so neither the result nor Analytics may claim the
         * document was stored.
         */
        PENDING,
    }

    fun submit(context: Context, payload: JSONObject?): CompletableFuture<Any?> {
        val future = CompletableFuture<Any?>()
        if (payload == null) {
            future.complete(failure("Missing feedback payload"))
            return future
        }

        val app = context.applicationContext
        val source = normalizeSource(payload.optString("source"))
        val rawNote = payload.optString("note", "").trim()
        val note = rawNote.take(MAX_NOTE_LEN)

        val ratingScore: Int? = if (payload.has("ratingScore") && !payload.isNull("ratingScore")) {
            val num = payload.optDouble("ratingScore", Double.NaN)
            if (num.isFinite()) num.toInt().coerceIn(0, 100) else null
        } else {
            null
        }

        // The shared slider sheet lets a rating stand on its own (the note is
        // optional); reject only submissions that carry neither.
        if (note.isEmpty() && ratingScore == null) {
            future.complete(failure("Please enter feedback before sending."))
            return future
        }

        val ratingLabel: String? = payload.optString("ratingLabel", "")
            .trim()
            .takeIf { it.isNotEmpty() }
            ?.let { AppAnalytics.sanitize(it, MAX_LABEL_LEN) }
            ?.takeIf { it.isNotEmpty() }

        val includeDiagnostics = payload.optBoolean("includeDiagnostics", false)
        val rawDiag = if (includeDiagnostics) payload.optString("diagnosticsSummary", "") else ""
        val diagnosticsSummary: String? = rawDiag
            .trim()
            .takeIf { it.isNotEmpty() }
            ?.let { AppAnalytics.sanitize(it, MAX_DIAG_LEN) }
            ?.takeIf { it.isNotEmpty() }

        // The redacted JSON bug report is built by the renderer's diagnostics
        // collector (paths/emails already stripped). Keep it optional and
        // bounded; do not run it through AppAnalytics.sanitize, which would
        // alter the JSON whitespace and structure. cleanBugReport validates
        // the JSON natively and re-redacts Android paths and API keys.
        val rawBug = if (includeDiagnostics) payload.optString("bugReport", "") else ""
        val bugReport: String? = cleanBugReport(rawBug)

        val auth = runCatching { FirebaseHost.auth(app) }.getOrNull()
        val existingUser = runCatching { auth?.currentUser }.getOrNull()
        if (existingUser != null) {
            completeSubmission(
                future = future,
                context = app,
                user = existingUser,
                source = source,
                ratingScore = ratingScore,
                ratingLabel = ratingLabel,
                note = note,
                diagnosticsSummary = diagnosticsSummary,
                bugReport = bugReport,
            )
            return future
        }

        if (auth == null || !FirebaseHost.configured) {
            completeAnalyticsOnly(
                future = future,
                context = app,
                source = source,
                ratingScore = ratingScore,
                ratingLabel = ratingLabel,
                note = note,
                error = "Feedback storage is not configured.",
            )
            return future
        }

        // Guest feedback happens before any account sign-in (for example the
        // first-export popup on a fresh install). Create an anonymous Firebase
        // account on demand so Firestore's write-only rules can still verify
        // request.auth and the document's userId == uid. The sign-in is
        // bounded: a hung network must not leave the sheet spinning, and a
        // late success after the deadline must not double-complete (or
        // double-write) the submission.
        val claimed = AtomicBoolean(false)
        val timeoutRef = AtomicReference<ScheduledFuture<*>?>()
        fun claim(): Boolean = claimed.compareAndSet(false, true)
        val anonTimeout: ScheduledFuture<*>? = runCatching {
            feedbackExecutor.schedule(
                {
                    if (claim()) {
                        Log.w(TAG, "Anonymous sign-in timed out; feedback falls back to analytics only")
                        completeAnalyticsOnly(
                            future = future,
                            context = app,
                            source = source,
                            ratingScore = ratingScore,
                            ratingLabel = ratingLabel,
                            note = note,
                            error = "Could not save feedback. Please try again.",
                        )
                    }
                },
                ANONYMOUS_SIGN_IN_TIMEOUT_SEC,
                TimeUnit.SECONDS,
            )
        }.onFailure { error ->
            Log.w(TAG, "Anonymous sign-in deadline could not be scheduled", error)
        }.getOrNull()
        timeoutRef.set(anonTimeout)

        runCatching {
            auth.signInAnonymously()
                .addOnSuccessListener { result ->
                    if (!claim()) return@addOnSuccessListener
                    timeoutRef.get()?.cancel(false)
                    val user = result.user
                    if (user != null) {
                        completeSubmission(
                            future = future,
                            context = app,
                            user = user,
                            source = source,
                            ratingScore = ratingScore,
                            ratingLabel = ratingLabel,
                            note = note,
                            diagnosticsSummary = diagnosticsSummary,
                            bugReport = bugReport,
                        )
                    } else {
                        Log.w(TAG, "Anonymous sign-in returned no user")
                        completeAnalyticsOnly(
                            future = future,
                            context = app,
                            source = source,
                            ratingScore = ratingScore,
                            ratingLabel = ratingLabel,
                            note = note,
                            error = "Could not save feedback. Please try again.",
                        )
                    }
                }
                .addOnFailureListener { error ->
                    if (!claim()) return@addOnFailureListener
                    timeoutRef.get()?.cancel(false)
                    Log.w(TAG, "Anonymous sign-in failed; feedback falls back to analytics only", error)
                    completeAnalyticsOnly(
                        future = future,
                        context = app,
                        source = source,
                        ratingScore = ratingScore,
                        ratingLabel = ratingLabel,
                        note = note,
                        error = "Could not save feedback. Please try again.",
                    )
                }
        }.onFailure { error ->
            if (claim()) {
                timeoutRef.get()?.cancel(false)
                Log.w(TAG, "Anonymous sign-in threw; feedback falls back to analytics only", error)
                completeAnalyticsOnly(
                    future = future,
                    context = app,
                    source = source,
                    ratingScore = ratingScore,
                    ratingLabel = ratingLabel,
                    note = note,
                    error = "Could not save feedback. Please try again.",
                )
            }
        }

        return future
    }

    private fun logFeedbackAnalytics(
        context: Context,
        source: String,
        ratingScore: Int?,
        ratingLabel: String?,
        note: String,
        storedInFirestore: Boolean,
    ): Boolean = AppAnalytics.recordFeedbackSubmitted(
        context = context,
        source = source,
        ratingScore = ratingScore,
        ratingLabel = ratingLabel,
        note = note,
        storedInFirestore = storedInFirestore,
    )

    private fun completeAnalyticsOnly(
        future: CompletableFuture<Any?>,
        context: Context,
        source: String,
        ratingScore: Int?,
        ratingLabel: String?,
        note: String,
        error: String?,
    ) {
        val analyticsLogged = logFeedbackAnalytics(
            context = context,
            source = source,
            ratingScore = ratingScore,
            ratingLabel = ratingLabel,
            note = note,
            storedInFirestore = false,
        )
        val result = JSONObject()
            .put("success", false)
            .put("analyticsLogged", analyticsLogged)
            .put("firestoreSaved", false)
            .put("signedIn", false)
        if (error != null) result.put("error", error)
        future.complete(result)
    }

    private fun completeSubmission(
        future: CompletableFuture<Any?>,
        context: Context,
        user: FirebaseUser,
        source: String,
        ratingScore: Int?,
        ratingLabel: String?,
        note: String,
        diagnosticsSummary: String?,
        bugReport: String?,
    ) {
        val firestore = runCatching { FirebaseHost.firestore(context) }.getOrNull()
        if (firestore == null) {
            completeAnalyticsOnly(
                future = future,
                context = context,
                source = source,
                ratingScore = ratingScore,
                ratingLabel = ratingLabel,
                note = note,
                error = "Feedback storage is not configured.",
            )
            return
        }

        val versionName = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: BuildConfig.VERSION_NAME
        }.getOrElse { BuildConfig.VERSION_NAME }

        val docData = buildFirestoreDocument(
            userId = user.uid,
            source = source,
            ratingScore = ratingScore,
            ratingLabel = ratingLabel,
            note = note,
            appVersion = AppAnalytics.sanitize(versionName, 32).ifBlank { "unknown" },
            buildType = if (BuildConfig.DEBUG) "debug" else "release",
            androidApi = Build.VERSION.SDK_INT,
            deviceBrand = AppAnalytics.sanitize(Build.BRAND, 36).lowercase(Locale.US).ifBlank { "unknown" },
            deviceModel = AppAnalytics.sanitize(Build.MODEL, 36).ifBlank { "unknown" },
            diagnosticsSummary = diagnosticsSummary,
            bugReport = bugReport,
        )

        // Exactly one outcome wins: the Firestore listener, or the bounded
        // deadline. The Analytics event fires inside the winning branch, so
        // `storedInFirestore` reflects what actually happened — a confirmed
        // write, a failed write, or a write still queued locally (offline)
        // whose acknowledgement never arrived in time.
        val claimed = AtomicBoolean(false)
        val timeoutRef = AtomicReference<ScheduledFuture<*>?>()
        fun finish(outcome: FirestoreOutcome) {
            if (!claimed.compareAndSet(false, true)) return
            timeoutRef.get()?.cancel(false)
            val analyticsLogged = logFeedbackAnalytics(
                context = context,
                source = source,
                ratingScore = ratingScore,
                ratingLabel = ratingLabel,
                note = note,
                storedInFirestore = outcome == FirestoreOutcome.CONFIRMED,
            )
            future.complete(
                feedbackResultJson(
                    outcome = outcome,
                    analyticsLogged = analyticsLogged,
                    signedIn = !user.isAnonymous,
                    anonymous = user.isAnonymous,
                ),
            )
        }

        // Do not block the UI indefinitely when offline: Firestore queues the
        // write locally in its persistent cache and syncs on reconnect. The
        // deadline only decides what we may claim — PENDING never reports
        // `firestoreSaved`.
        val deadline: ScheduledFuture<*>? = try {
            feedbackExecutor.schedule(
                { finish(FirestoreOutcome.PENDING) },
                FIRESTORE_TIMEOUT_SEC,
                TimeUnit.SECONDS,
            )
        } catch (error: RejectedExecutionException) {
            Log.w(TAG, "Firestore feedback deadline could not be scheduled", error)
            null
        }
        timeoutRef.set(deadline)
        if (deadline == null) {
            finish(FirestoreOutcome.FAILED)
            return
        }

        runCatching {
            firestore.collection(COLLECTION_FEEDBACK)
                .add(docData)
                .addOnSuccessListener {
                    finish(FirestoreOutcome.CONFIRMED)
                }
                .addOnFailureListener { error ->
                    Log.w(TAG, "Firestore feedback write failed (path=/$COLLECTION_FEEDBACK)", error)
                    finish(FirestoreOutcome.FAILED)
                }
        }.onFailure { error ->
            Log.w(TAG, "Firestore feedback write threw (path=/$COLLECTION_FEEDBACK)", error)
            finish(FirestoreOutcome.FAILED)
        }
    }

    /**
     * The bridge result for a finished submission. `PENDING` is deliberately
     * `success: true` with `firestoreSaved: false` plus `pending`/`queued`:
     * the write is safely in Firestore's persistent local queue and the sheet
     * should thank the user instead of showing an error they cannot act on
     * (a retry would only duplicate the queued document), while no caller is
     * misled into believing the server confirmed the write.
     */
    internal fun feedbackResultJson(
        outcome: FirestoreOutcome,
        analyticsLogged: Boolean,
        signedIn: Boolean,
        anonymous: Boolean,
    ): JSONObject {
        val result = JSONObject()
            .put("analyticsLogged", analyticsLogged)
            .put("signedIn", signedIn)
            .put("anonymous", anonymous)
        return when (outcome) {
            FirestoreOutcome.CONFIRMED -> result
                .put("success", true)
                .put("firestoreSaved", true)

            FirestoreOutcome.FAILED -> result
                .put("success", false)
                .put("firestoreSaved", false)
                .put("error", "Could not save feedback. Please try again.")

            FirestoreOutcome.PENDING -> result
                .put("success", true)
                .put("firestoreSaved", false)
                .put("pending", true)
                .put("queued", true)
        }
    }

    private fun failure(message: String): JSONObject =
        JSONObject().put("success", false).put("error", message)

    internal fun normalizeSource(raw: String?): String {
        val candidate = raw?.trim()?.lowercase(Locale.US) ?: ""
        return if (candidate in ALLOWED_SOURCES) candidate else "settings"
    }

    /**
     * Validates and bounds the renderer-built bug report before it is stored
     * in Firestore:
     *
     * - must parse as a JSON object (anything else is dropped, never stored
     *   truncated mid-string);
     * - Android-private paths (`/data/user/0/…`, `/data/data/…`,
     *   `/storage/emulated/0/…`, `/sdcard/…`, `content://…`) and bare Google
     *   API keys (`AIza…`) are redacted natively, in values and keys alike,
     *   on top of the renderer's own redaction;
     * - the result is valid JSON of at most [MAX_BUG_REPORT_LEN] chars:
     *   oversized string fields are truncated (progressively, then the
     *   largest top-level fields are dropped) rather than slicing the
     *   serialized text, which would corrupt the JSON.
     *
     * Returns `null` when there is nothing valid to store.
     */
    internal fun cleanBugReport(raw: String?): String? {
        val trimmed = raw?.trim() ?: return null
        if (trimmed.isEmpty() || !trimmed.startsWith("{")) return null
        val parsed = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
        val redacted = redactBugReportValue(parsed) as? JSONObject ?: return null
        if (serializedLength(redacted) <= MAX_BUG_REPORT_LEN) return redacted.toString()
        return fitBugReport(redacted)?.toString()
    }

    /** Applies [fitBugReport]'s budget to an already-redacted report object. */
    private fun fitBugReport(report: JSONObject): JSONObject? {
        // Progressively cap every string field; the serialized form is
        // rechecked after each pass so typical reports keep most of their
        // diagnostics and only pathological ones lose whole fields.
        for (cap in intArrayOf(8_000, 2_000, 500, 128)) {
            truncateBugReportStrings(report, cap)
            if (serializedLength(report) <= MAX_BUG_REPORT_LEN) return report
        }
        // Still oversized (thousands of fields): drop the largest top-level
        // fields until it fits. Keys are the renderer's fixed section names,
        // so this only fires on a hostile or broken payload.
        while (serializedLength(report) > MAX_BUG_REPORT_LEN) {
            val largestKey = report.keys().asSequence()
                .maxByOrNull { report.opt(it)?.toString()?.length ?: 0 }
                ?: return null
            report.remove(largestKey)
            if (report.length() == 0) return null
        }
        return report
    }

    private fun serializedLength(value: Any?): Int = value.toString().length

    private fun truncateBugReportStrings(value: Any?, cap: Int) {
        when (value) {
            is JSONObject -> {
                val keys = value.keys().asSequence().toList()
                for (key in keys) {
                    when (val child = value.opt(key)) {
                        is String -> if (child.length > cap) {
                            value.put(key, child.substring(0, cap) + "\u2026[truncated]")
                        }
                        is JSONObject, is JSONArray -> truncateBugReportStrings(child, cap)
                        else -> Unit
                    }
                }
            }

            is JSONArray -> {
                for (index in 0 until value.length()) {
                    when (val child = value.opt(index)) {
                        is String -> if (child.length > cap) {
                            value.put(index, child.substring(0, cap) + "\u2026[truncated]")
                        }
                        is JSONObject, is JSONArray -> truncateBugReportStrings(child, cap)
                        else -> Unit
                    }
                }
            }

            else -> Unit
        }
    }

    private fun redactBugReportValue(value: Any?): Any? = when (value) {
        is JSONObject -> {
            val copy = JSONObject()
            val keys = value.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                copy.put(redactBugReportText(key), redactBugReportValue(value.opt(key)))
            }
            copy
        }

        is JSONArray -> {
            val copy = JSONArray()
            for (index in 0 until value.length()) {
                copy.put(redactBugReportValue(value.opt(index)))
            }
            copy
        }

        is String -> redactBugReportText(value)

        else -> value
    }

    internal fun redactBugReportText(text: String): String =
        ANDROID_PATH_REGEX.replace(text, "[path]")
            .replace(CONTENT_URI_REGEX, "[uri]")
            .replace(GOOGLE_API_KEY_REGEX, "[redacted-api-key]")

    internal fun buildFirestoreDocument(
        userId: String,
        source: String,
        ratingScore: Int?,
        ratingLabel: String?,
        note: String,
        appVersion: String,
        buildType: String,
        androidApi: Int,
        deviceBrand: String,
        deviceModel: String,
        diagnosticsSummary: String?,
        bugReport: String? = null,
    ): Map<String, Any> {
        val map = mutableMapOf<String, Any?>(
            "userId" to userId,
            "source" to source,
            "ratingScore" to ratingScore,
            "ratingLabel" to ratingLabel,
            "note" to note,
            "appVersion" to appVersion,
            "buildType" to buildType,
            "androidApi" to androidApi.toLong(),
            "deviceBrand" to deviceBrand,
            "deviceModel" to deviceModel,
            "diagnosticsSummary" to diagnosticsSummary,
            "bugReport" to bugReport,
            "createdAt" to FieldValue.serverTimestamp(),
        )
        return map.filterValues { it != null }.mapValues { it.value!! }
    }

    // Android-private locations that must never leave the device inside a
    // diagnostics string, even if a renderer-side path slipped through.
    private val ANDROID_PATH_REGEX =
        Regex("""/(?:data/user/0|data/data|storage/emulated/0|sdcard)(?:/\S*)?""")
    private val CONTENT_URI_REGEX = Regex("""content://\S+""", RegexOption.IGNORE_CASE)
    // Bare Google API keys: "AIza" followed by 35 URL-safe characters.
    private val GOOGLE_API_KEY_REGEX = Regex("""AIza[0-9A-Za-z_\-]{35}""")
}
