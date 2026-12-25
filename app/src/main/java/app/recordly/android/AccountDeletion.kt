package app.recordly.android

import android.content.Context
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Source
import java.util.concurrent.TimeUnit

/**
 * In-app account deletion helpers.
 *
 * Google Play's account-deletion policy asks apps with accounts to delete the
 * account from inside the app. TapSwoop deletes the Firebase Authentication
 * user and intentionally keeps already-submitted `/feedback` documents for
 * product improvement (they hold no contact data beyond the historical UID).
 * [deleteOwnFeedback] remains available for explicit user-requested feedback
 * removal via support.
 */
object AccountDeletion {
    private const val TAG = "AccountDeletion"
    private const val COLLECTION_FEEDBACK = "feedback"
    private const val TIMEOUT_SEC = 8L

    /** Firestore's hard WriteBatch limit; batches never exceed it. */
    internal const val MAX_BATCH_OPS = 500

    /**
     * Splits [total] document deletions into WriteBatch-sized chunks, in
     * order (e.g. 1200 → [500, 500, 200]). Pure, for JVM tests.
     */
    internal fun batchSizes(total: Int, maxBatch: Int = MAX_BATCH_OPS): List<Int> {
        if (total <= 0 || maxBatch <= 0) return emptyList()
        val sizes = ArrayList<Int>((total + maxBatch - 1) / maxBatch)
        var remaining = total
        while (remaining > 0) {
            val chunk = minOf(remaining, maxBatch)
            sizes.add(chunk)
            remaining -= chunk
        }
        return sizes
    }

    internal data class FeedbackCleanup(
        val deleted: Int = 0,
        val failed: Int = 0,
        val performed: Boolean = false,
        val errorCode: String? = null,
    ) {
        val ok: Boolean get() = performed && failed == 0 && errorCode == null
    }

    /**
     * Deletes the signed-in user's own Firestore feedback documents. Call from
     * a background dispatcher: Tasks.await blocks until the query/delete
     * finishes (bounded by [TIMEOUT_SEC] per await).
     *
     * The query reads from the server ([Source.SERVER]): the default cache
     * source can return an empty snapshot for documents the persistent cache
     * has not synced, which would orphan the server copies while reporting a
     * clean cleanup. Deletes run as WriteBatches of at most [MAX_BATCH_OPS]
     * documents, one bounded await per batch, instead of a serial delete (and
     * round trip) per document. A batch commit is atomic, so a failed batch
     * counts its whole chunk as failed; later batches still run, matching the
     * previous per-document best-effort semantics.
     */
    internal fun deleteOwnFeedback(context: Context, uid: String): FeedbackCleanup {
        if (uid.isBlank()) return FeedbackCleanup(errorCode = "notsignedin")
        val firestore = runCatching { FirebaseHost.firestore(context) }.getOrNull()
            ?: return FeedbackCleanup(errorCode = "feedback-failed")
        val snapshot = try {
            Tasks.await(
                firestore.collection(COLLECTION_FEEDBACK)
                    .whereEqualTo("userId", uid)
                    .get(Source.SERVER),
                TIMEOUT_SEC,
                TimeUnit.SECONDS,
            )
        } catch (error: Exception) {
            Log.w(TAG, "feedback query failed", error)
            val code = when ((error as? FirebaseFirestoreException)?.code) {
                FirebaseFirestoreException.Code.PERMISSION_DENIED -> "feedback-failed"
                FirebaseFirestoreException.Code.UNAVAILABLE,
                FirebaseFirestoreException.Code.DEADLINE_EXCEEDED,
                -> "network"
                else -> if (error.message?.contains("PERMISSION_DENIED", ignoreCase = true) == true) {
                    "feedback-failed"
                } else {
                    "network"
                }
            }
            return FeedbackCleanup(errorCode = code)
        }
        var deleted = 0
        var failed = 0
        for (chunk in snapshot.documents.chunked(MAX_BATCH_OPS)) {
            try {
                val batch = firestore.batch()
                for (doc in chunk) batch.delete(doc.reference)
                Tasks.await(batch.commit(), TIMEOUT_SEC, TimeUnit.SECONDS)
                deleted += chunk.size
            } catch (error: Exception) {
                failed += chunk.size
                Log.w(
                    TAG,
                    "feedback batch delete failed (${chunk.size} doc(s), first=${chunk.firstOrNull()?.id})",
                    error,
                )
            }
        }
        return FeedbackCleanup(
            deleted = deleted,
            failed = failed,
            performed = true,
            errorCode = if (failed == 0) null else "feedback-failed",
        )
    }

    /** Maps a Firebase Auth error code to the bridge's stable error code. */
    internal fun failureCodeFor(errorCode: String?): String = when (errorCode) {
        "ERROR_NETWORK_REQUEST_FAILED", "ERROR_TOO_MANY_REQUESTS" -> "network"
        "ERROR_USER_MISMATCH" -> "wrongaccount"
        "ERROR_REQUIRES_RECENT_LOGIN",
        "ERROR_USER_DISABLED",
        "ERROR_USER_NOT_FOUND",
        "ERROR_INVALID_USER_TOKEN",
        "ERROR_USER_TOKEN_EXPIRED",
        "ERROR_INVALID_CREDENTIAL",
        "ERROR_INVALID_IDP_RESPONSE",
        -> "reauth-failed"
        else -> "failed"
    }

    internal fun failureCodeFor(error: Throwable): String {
        val authError = error as? FirebaseAuthException ?: return "failed"
        return failureCodeFor(authError.errorCode)
    }
}
