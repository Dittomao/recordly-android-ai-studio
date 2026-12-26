package app.tapswoop.android

import org.json.JSONObject
import java.util.UUID

/**
 * Owns the first local-MP4-export Play In-App Review prompt.
 *
 * A successful native finalization of a local MP4 (MediaStore publish + move
 * completed) mints an opaque token for the first result only. The renderer
 * keeps that token in its export session and returns it once when the success
 * card closes normally. If the app is leaving for a share/viewer handoff, or
 * the card is dismissed while backgrounded/unfocused, the request is deferred
 * without claiming; the next foreground+focus in the same activity consumes
 * the one pending request and claims the durable once-per-install slot before
 * Play is called. Later qualifying exports reuse no new prompt while the
 * first result is pending or once the install has been claimed.
 *
 * Pure Kotlin so the JVM unit tests can drive every state transition without
 * Android or Play Services.
 */
internal class InAppReviewPolicy(
    private val claimStore: ClaimStore,
    private val tokenFactory: () -> String = { UUID.randomUUID().toString() },
) {
    interface ClaimStore {
        enum class Result { CLAIMED, ALREADY_CLAIMED, UNAVAILABLE }
        fun claimOnce(): Result
        fun isClaimed(): Boolean
    }

    enum class RequestOutcome {
        REQUESTED,
        DEFERRED,
        NO_PENDING_EXPORT,
        TOKEN_MISMATCH,
        ALREADY_CLAIMED,
        CLAIM_FAILED,
    }

    private val lock = Any()

    /** First qualifying local MP4 publication still waiting for a normal dismissal. */
    private var armedToken: String? = null

    /** First card dismissal that arrived while leaving/backgrounded; flush on focus. */
    private var deferredRequest: Boolean = false

    /** Once a request was attempted (or claim failed) this process never re-arms. */
    private var requestSettled: Boolean = false

    /**
     * Arms the first qualifying local MP4 publication. While that first result
     * is still pending (or a deferred request waits for focus), later exports
     * return the same pending token or null instead of minting a new prompt.
     */
    fun onLocalMp4Published(): String? {
        return synchronized(lock) {
            if (requestSettled || claimStore.isClaimed() || deferredRequest) {
                null
            } else {
                armedToken ?: tokenFactory().also { armedToken = it }
            }
        }
    }

    /**
     * Consumes [token] once when the success card closes normally. When the
     * app is foreground/focused with no outgoing handoff, the durable claim is
     * committed before returning [RequestOutcome.REQUESTED]. If the app is
     * leaving/backgrounded, the request becomes deferred and is not claimed
     * until the next focus in this activity/session.
     */
    fun consumeForRequest(token: String, eligibleNow: Boolean): RequestOutcome {
        return synchronized(lock) {
            when {
                deferredRequest -> RequestOutcome.DEFERRED
                armedToken == null -> RequestOutcome.NO_PENDING_EXPORT
                token.isBlank() || token != armedToken -> RequestOutcome.TOKEN_MISMATCH
                else -> {
                    armedToken = null
                    if (!eligibleNow) {
                        deferredRequest = true
                        RequestOutcome.DEFERRED
                    } else {
                        claimAndRequest()
                    }
                }
            }
        }
    }

    /**
     * Called when the activity regains foreground+focus. Only a deferred first
     * result can request here, and only after the outgoing handoff has ended.
     */
    fun flushDeferred(eligibleNow: Boolean): RequestOutcome {
        return synchronized(lock) {
            when {
                !deferredRequest -> RequestOutcome.NO_PENDING_EXPORT
                !eligibleNow -> RequestOutcome.DEFERRED
                else -> {
                    deferredRequest = false
                    claimAndRequest()
                }
            }
        }
    }

    private fun claimAndRequest(): RequestOutcome {
        requestSettled = true
        return when (claimStore.claimOnce()) {
            ClaimStore.Result.CLAIMED -> RequestOutcome.REQUESTED
            ClaimStore.Result.ALREADY_CLAIMED -> RequestOutcome.ALREADY_CLAIMED
            ClaimStore.Result.UNAVAILABLE -> RequestOutcome.CLAIM_FAILED
        }
    }

    companion object {
        /** Only a successful, non-explicit local `.mp4` finalize qualifies. */
        fun isQualifyingLocalMp4(
            finalized: Boolean,
            hasExplicitOutputPath: Boolean,
            savedPath: String?,
        ): Boolean {
            if (!finalized || hasExplicitOutputPath) return false
            return savedPath.orEmpty().endsWith(".mp4", ignoreCase = true)
        }

        /** Mirrors ExportStreams' normalization of the renderer's outputPath. */
        fun explicitOutputPath(payload: JSONObject): String? {
            val raw = payload.optString("outputPath", "")
            return raw.takeIf {
                it.isNotEmpty() &&
                    !it.equals("null", ignoreCase = true) &&
                    !it.equals("undefined", ignoreCase = true)
            }
        }
    }
}

/**
 * Tracks a native share/viewer launch from the export success card. The
 * outgoing handoff finishes when the activity resumes or regains window focus
 * after losing it; a stale timer covers a start that never took focus/pause.
 * Pure Kotlin so the lifecycle transitions are JVM-testable.
 */
internal class OutgoingHandoffGate {
    private val lock = Any()

    @Volatile
    private var pending = false
    private var paused = false
    private var focusLost = false
    private var generation = 0L

    fun isPending(): Boolean = pending

    fun note(): Long {
        return synchronized(lock) {
            pending = true
            paused = false
            focusLost = false
            ++generation
            generation
        }
    }

    fun cancel() {
        synchronized(lock) {
            pending = false
            paused = false
            focusLost = false
            generation++
        }
    }

    fun onPause() {
        synchronized(lock) {
            if (pending) paused = true
        }
    }

    /** Our activity is foreground again: any outgoing activity has finished. */
    fun onResume(): Boolean {
        return synchronized(lock) {
            if (!pending) {
                false
            } else {
                pending = false
                paused = false
                focusLost = false
                generation++
                true
            }
        }
    }

    /** Clears when window focus returns after actually being lost. */
    fun onWindowFocus(hasFocus: Boolean): Boolean {
        return synchronized(lock) {
            if (!pending) {
                false
            } else if (!hasFocus) {
                focusLost = true
                false
            } else if (focusLost) {
                pending = false
                paused = false
                focusLost = false
                generation++
                true
            } else {
                false
            }
        }
    }

    /** Safety net for an outgoing start that never caused pause/focus loss. */
    fun expireIfStale(noteGeneration: Long): Boolean {
        return synchronized(lock) {
            if (pending && generation == noteGeneration && !paused && !focusLost) {
                pending = false
                generation++
                true
            } else {
                false
            }
        }
    }
}

/**
 * Android glue for the Play In-App Review flow. Every failure (sideloaded
 * build, missing Play Store, quota, Play services error) is swallowed and
 * leaves the app's normal flow untouched.
 */
internal object PlayInAppReviewLauncher {
    /**
     * Schedules requestReviewFlow + launchReviewFlow on the main thread.
     * Returns whether the work was posted; the flow's outcome is intentionally
     * opaque and never reported to the renderer or the user.
     */
    fun launch(activity: MainActivity): Boolean {
        if (activity.isFinishing || activity.isDestroyed) return false
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        return handler.post {
            try {
                if (activity.isFinishing || activity.isDestroyed || !activity.canShowInAppReview()) {
                    return@post
                }
                // Request occurrence only, with no file/user/path data.
                runCatching {
                    FirebaseHost.analytics(activity.applicationContext)?.logEvent(
                        "in_app_review_requested",
                        android.os.Bundle(),
                    )
                }
                val manager =
                    com.google.android.play.core.review.ReviewManagerFactory.create(activity)
                manager.requestReviewFlow().addOnCompleteListener { requestTask ->
                    try {
                        if (!requestTask.isSuccessful) return@addOnCompleteListener
                        val reviewInfo = requestTask.result ?: return@addOnCompleteListener
                        if (activity.isFinishing || activity.isDestroyed || !activity.canShowInAppReview()) {
                            return@addOnCompleteListener
                        }
                        manager.launchReviewFlow(activity, reviewInfo).addOnCompleteListener {
                            // Play does not report whether the dialog appeared; continue silently.
                        }
                    } catch (_: Throwable) {
                        // Quota, sideload and Play Services failures stay silent.
                    }
                }
            } catch (_: Throwable) {
                // Quota, sideload and Play Services failures stay silent.
            }
        }
    }
}
