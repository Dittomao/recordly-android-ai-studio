package app.tapswoop.android

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Keeps an in-flight export alive while the user is elsewhere.
 *
 * An export is rendered by the WebView (`WebCodecs` frames POSTed to
 * [ExportStreams]). Without protection, backgrounding the app lets Android
 * freeze or kill the renderer mid-render and the export dies silently. This
 * `dataSync` foreground service (plus a bounded partial wake lock) keeps the
 * process important enough to finish, and its ongoing notification tells the
 * user why TapSwoop is still running.
 *
 * Active state has two sources, either of which keeps the service up:
 *  - [ExportStreams] stream sessions (the byte-channel MP4/GIF path), driven
 *    by [setStreamActive];
 *  - the renderer itself via `NativeBridge.setExportActive` (GIF optimisation
 *    and other non-stream exports), driven by [setBridgeActive].
 */
class ExportForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel()
        acquireWakeLock()
        try {
            startForeground(
                NOTIFICATION_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } catch (error: Throwable) {
            // Posting the foreground notification is refused e.g. when the
            // start raced a background restriction. The export must not die
            // with the service, so log and stop cleanly; the next state
            // update (stream write, bridge toggle) retries the start.
            Log.e(TAG, "cannot foreground the export service", error)
            releaseWakeLock()
            rollbackActive()
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    /**
     * Android 15+ dataSync foreground services time out while backgrounded.
     * Release our protection state and stop before the system's grace period
     * ends (otherwise it raises a RemoteServiceException and kills the app).
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "export foreground service timed out (startId=$startId, fgsType=$fgsType)")
        releaseWakeLock()
        rollbackAfterTimeout()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Export", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while TapSwoop is exporting a video"
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            },
        )
    }

    private fun buildNotification(): android.app.Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP,
            ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Exporting video — Keep TapSwoop open")
            .setContentText("Your export keeps running while TapSwoop finishes it.")
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openApp)
            .build()
    }

    /** Bounded: [WAKE_LOCK_MAX_MS] at most, re-acquired on every start/refresh. */
    private fun acquireWakeLock() {
        val manager = getSystemService(PowerManager::class.java) ?: return
        val lock = wakeLock ?: manager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "$packageName:export",
        ).also {
            it.setReferenceCounted(false)
            wakeLock = it
        }
        runCatching {
            if (lock.isHeld) lock.release()
            lock.acquire(WAKE_LOCK_MAX_MS)
        }.onFailure { Log.w(TAG, "cannot acquire the export wake lock", it) }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
    }

    companion object {
        private const val TAG = "ExportForeground"
        private const val CHANNEL_ID = "export"
        private const val NOTIFICATION_ID = 4101

        /** Two hours ceiling; refreshed by stream writes while an export runs. */
        private const val WAKE_LOCK_MAX_MS = 2L * 60 * 60 * 1000

        private val bridgeActive = AtomicBoolean(false)
        private val streamActive = AtomicBoolean(false)

        @Volatile
        private var active = false

        /**
         * Latched by [rollbackAfterTimeout] and cleared only once every
         * source goes idle. While latched, periodic protection refreshes
         * (stream writes re-assert `setStreamActive(true)` roughly every
         * 60 s) must not call `startForegroundService` again: after an
         * Android 15 dataSync timeout the app is backgrounded, a fresh
         * background FGS start is refused, and repeatedly attempting it
         * only logs failures while no protection exists. The renderer has
         * already been told protection ended (`active` false).
         * Guarded by the companion lock (`update`/`rollback*` are
         * `@Synchronized` on it).
         */
        private var timedOut = false

        private val listeners = CopyOnWriteArrayList<(Boolean) -> Unit>()

        fun isActive(): Boolean = active

        /**
         * Registers [listener] for active-state changes (invoked once with the
         * current state). `MainActivity` uses this to hold the WebView
         * renderer at IMPORTANT priority for exactly the export's lifetime.
         */
        fun addActiveListener(listener: (Boolean) -> Unit) {
            if (listeners.add(listener)) {
                runCatching { listener(active) }
                    .onFailure { Log.w(TAG, "export-active listener failed", it) }
            }
        }

        fun removeActiveListener(listener: (Boolean) -> Unit) {
            listeners.remove(listener)
        }

        /** Renderer-driven source (GIF / non-stream exports, `setExportInProgress`). */
        fun setBridgeActive(context: Context, value: Boolean) {
            bridgeActive.set(value)
            update(context.applicationContext)
        }

        /** Stream-driven source ([ExportStreams] session count > 0). */
        fun setStreamActive(context: Context, value: Boolean) {
            streamActive.set(value)
            update(context.applicationContext)
        }

        @Synchronized
        private fun update(context: Context) {
            val sourcesActive = bridgeActive.get() || streamActive.get()
            if (!sourcesActive) {
                // Every source idle: a still-running export has ended, so a
                // latched timeout no longer applies to the next export.
                timedOut = false
            }
            val desired = sourcesActive && !timedOut
            val previous = active
            active = desired
            var effective = desired
            if (sourcesActive && timedOut) {
                // Post-timeout refresh: protection has ended coherently
                // (see rollbackAfterTimeout). Do not retry a background
                // startForegroundService and do not re-stop the service on
                // every refresh; just stay inactive until sources idle.
                effective = false
                active = false
            } else if (desired) {
                val started = runCatching {
                    ContextCompat.startForegroundService(
                        context,
                        Intent(context, ExportForegroundService::class.java),
                    )
                }.onFailure {
                    Log.w(TAG, "cannot start the export foreground service", it)
                }.isSuccess
                if (!started && !previous) {
                    // No service was running: do not leave the renderer
                    // believing it is protected when no start was scheduled.
                    // When a service was already active, a failed refresh
                    // start must not stop it or drop its protection.
                    effective = false
                    active = false
                    runCatching {
                        context.stopService(Intent(context, ExportForegroundService::class.java))
                    }.onFailure { Log.w(TAG, "cannot stop the export foreground service", it) }
                }
            } else {
                runCatching {
                    context.stopService(Intent(context, ExportForegroundService::class.java))
                }.onFailure { Log.w(TAG, "cannot stop the export foreground service", it) }
            }
            if (effective != previous) notifyActive(effective)
        }

        /**
         * Drops the advertised active state after a failed foreground start
         * so listeners release renderer priority / keep-screen-on. The
         * source flags are deliberately left set: the next state update
         * (stream write, bridge toggle) retries the start, because the
         * export itself is still running and may be foreground again.
         */
        @Synchronized
        private fun rollbackActive() {
            val previous = active
            active = false
            if (previous) notifyActive(false)
        }

        /**
         * System-timeout rollback: protection has ended for good, so this
         * clears *all* state coherently — both source flags, the advertised
         * active flag (notifying listeners so the renderer releases
         * priority/keep-screen-on) — and latches [timedOut] so later
         * periodic refreshes cannot resurrect a background
         * `startForegroundService` attempt (see [timedOut]). Sources that
         * re-assert afterwards (stream writes) are absorbed by the latch
         * until every source goes idle.
         */
        @Synchronized
        private fun rollbackAfterTimeout() {
            bridgeActive.set(false)
            streamActive.set(false)
            timedOut = true
            val previous = active
            active = false
            if (previous) notifyActive(false)
        }

        private fun notifyActive(value: Boolean) {
            listeners.forEach { listener ->
                runCatching { listener(value) }
                    .onFailure { Log.w(TAG, "export-active listener failed", it) }
            }
        }
    }
}
