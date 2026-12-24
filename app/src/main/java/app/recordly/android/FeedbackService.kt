package app.recordly.android

import android.content.Context
import android.os.Build
import android.util.Log
import com.google.firebase.firestore.FieldValue
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Unified in-app feedback pipeline for TapSwoop.
 *
 * Dual-write design against the existing TapSwoop Firebase project:
 * - ALWAYS logs a sanitized `user_feedback_submitted` event to Firebase
 *   Analytics so ratings and short notes appear for every user (including
 *   users who have not signed in yet, with no login wall or anonymous auth).
 * - WHEN the user is signed in via Firebase Auth, ALSO persists the full
 *   feedback record (up to 2,000-char note + optional rating + sanitized
 *   diagnostic summary) to Cloud Firestore `/feedback/{feedbackId}` using
 *   a write-only security model.
 */
object FeedbackService {
    private const val TAG = "FeedbackService"
    private const val COLLECTION_FEEDBACK = "feedback"
    private const val MAX_NOTE_LEN = 2000
    private const val MAX_LABEL_LEN = 32
    private const val MAX_DIAG_LEN = 1000
    private const val FIRESTORE_TIMEOUT_SEC = 5L

    private val ALLOWED_SOURCES = setOf("first_export_popup", "settings")

    fun submit(context: Context, payload: JSONObject?): CompletableFuture<Any?> {
        val future = CompletableFuture<Any?>()
        if (payload == null) {
            future.complete(
                JSONObject()
                    .put("success", false)
                    .put("error", "Missing feedback payload"),
            )
            return future
        }

        val app = context.applicationContext
        val source = normalizeSource(payload.optString("source"))
        val rawNote = payload.optString("note", "").trim()
        val note = rawNote.take(MAX_NOTE_LEN)

        if (source == "settings" && note.isEmpty()) {
            future.complete(
                JSONObject()
                    .put("success", false)
                    .put("error", "Please enter feedback before sending."),
            )
            return future
        }

        val ratingScore: Int? = if (payload.has("ratingScore") && !payload.isNull("ratingScore")) {
            val num = payload.optDouble("ratingScore", Double.NaN)
            if (num.isFinite()) num.toInt().coerceIn(0, 100) else null
        } else {
            null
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

        val user = runCatching { FirebaseHost.auth(app)?.currentUser }.getOrNull()
        val signedIn = user != null
        val firestore = if (signedIn) runCatching { FirebaseHost.firestore(app) }.getOrNull() else null
        val willWriteFirestore = signedIn && firestore != null

        // Always log to Firebase Analytics for every user (offline-queued by SDK).
        val analyticsLogged = AppAnalytics.recordFeedbackSubmitted(
            context = app,
            source = source,
            ratingScore = ratingScore,
            ratingLabel = ratingLabel,
            note = note,
            storedInFirestore = willWriteFirestore,
        )

        if (!willWriteFirestore) {
            future.complete(
                JSONObject()
                    .put("success", true)
                    .put("analyticsLogged", analyticsLogged)
                    .put("firestoreSaved", false)
                    .put("signedIn", signedIn),
            )
            return future
        }

        val versionName = runCatching {
            app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: BuildConfig.VERSION_NAME
        }.getOrElse { BuildConfig.VERSION_NAME }

        val docData = buildFirestoreDocument(
            userId = user!!.uid,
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
        )

        val firestoreFuture = CompletableFuture<Boolean>()
        runCatching {
            firestore!!.collection(COLLECTION_FEEDBACK)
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
            val saved = runCatching {
                firestoreFuture.get(FIRESTORE_TIMEOUT_SEC, TimeUnit.SECONDS)
            }.getOrElse {
                // Timed out while offline; persistent write remains queued.
                true
            }
            future.complete(
                JSONObject()
                    .put("success", true)
                    .put("analyticsLogged", analyticsLogged)
                    .put("firestoreSaved", saved)
                    .put("signedIn", true),
            )
        }.apply {
            isDaemon = true
            name = "ts-feedback-write"
            start()
        }

        return future
    }

    internal fun normalizeSource(raw: String?): String {
        val candidate = raw?.trim()?.lowercase(Locale.US) ?: ""
        return if (candidate in ALLOWED_SOURCES) candidate else "settings"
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
            "createdAt" to FieldValue.serverTimestamp(),
        )
        return map.filterValues { it != null }.mapValues { it.value!! }
    }
}
