package app.recordly.android

import android.content.Context
import android.os.Build
import android.util.Log
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.firestore.FieldValue
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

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
 */
object FeedbackService {
    private const val TAG = "FeedbackService"
    private const val COLLECTION_FEEDBACK = "feedback"
    private const val MAX_NOTE_LEN = 2000
    private const val MAX_LABEL_LEN = 32
    private const val MAX_DIAG_LEN = 1000
    private const val MAX_BUG_REPORT_LEN = 280_000
    private const val FIRESTORE_TIMEOUT_SEC = 5L

    private val ALLOWED_SOURCES = setOf("first_export_popup", "settings")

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
        // alter the JSON whitespace and structure.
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
        // request.auth and the document's userId == uid.
        runCatching {
            auth.signInAnonymously()
                .addOnSuccessListener { result ->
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

        return future
    }

    private fun completeAnalyticsOnly(
        future: CompletableFuture<Any?>,
        context: Context,
        source: String,
        ratingScore: Int?,
        ratingLabel: String?,
        note: String,
        error: String?,
    ) {
        val analyticsLogged = AppAnalytics.recordFeedbackSubmitted(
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

        val analyticsLogged = AppAnalytics.recordFeedbackSubmitted(
            context = context,
            source = source,
            ratingScore = ratingScore,
            ratingLabel = ratingLabel,
            note = note,
            storedInFirestore = true,
        )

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

        val firestoreFuture = CompletableFuture<Boolean>()
        runCatching {
            firestore.collection(COLLECTION_FEEDBACK)
                .add(docData)
                .addOnSuccessListener {
                    firestoreFuture.complete(true)
                }
                .addOnFailureListener { error ->
                    Log.w(TAG, "Firestore feedback write failed (path=/$COLLECTION_FEEDBACK)", error)
                    firestoreFuture.complete(false)
                }
        }.onFailure { error ->
            Log.w(TAG, "Firestore feedback write threw (path=/$COLLECTION_FEEDBACK)", error)
            firestoreFuture.complete(false)
        }

        // Do not block the UI indefinitely when offline: Firestore queues the
        // write locally in its persistent cache and syncs on reconnect.
        Thread {
            val saved = try {
                firestoreFuture.get(FIRESTORE_TIMEOUT_SEC, TimeUnit.SECONDS)
            } catch (_: TimeoutException) {
                // Offline: the persistent write stays queued and will sync.
                true
            } catch (error: Throwable) {
                Log.w(TAG, "Firestore feedback wait failed", error)
                false
            }
            val result = JSONObject()
                .put("success", saved)
                .put("analyticsLogged", analyticsLogged)
                .put("firestoreSaved", saved)
                .put("signedIn", !user.isAnonymous)
                .put("anonymous", user.isAnonymous)
            if (!saved) result.put("error", "Could not save feedback. Please try again.")
            future.complete(result)
        }.apply {
            isDaemon = true
            name = "ts-feedback-write"
            start()
        }
    }

    private fun failure(message: String): JSONObject =
        JSONObject().put("success", false).put("error", message)

    internal fun normalizeSource(raw: String?): String {
        val candidate = raw?.trim()?.lowercase(Locale.US) ?: ""
        return if (candidate in ALLOWED_SOURCES) candidate else "settings"
    }

    internal fun cleanBugReport(raw: String?): String? {
        val trimmed = raw?.trim() ?: return null
        if (trimmed.isEmpty() || !trimmed.startsWith("{")) return null
        return trimmed.take(MAX_BUG_REPORT_LEN)
    }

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
}
