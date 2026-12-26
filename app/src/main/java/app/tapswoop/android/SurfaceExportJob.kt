package app.tapswoop.android

import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ExecutorService

/** One job per WebView. Progress is polled without blocking the JS interface
 * thread. Cancellation waits for codec teardown before reporting completion. */
internal class SurfaceExportJob(private val worker: ExecutorService) {
    private class Job {
        val id = UUID.randomUUID().toString()
        @Volatile var frame = 0
        @Volatile var cancelled = false
        @Volatile var lastPoll = SystemClock.elapsedRealtime()
        var result: JSONObject? = null

        fun stopped() = cancelled || SystemClock.elapsedRealtime() - lastPoll > 60_000L
    }

    private var active: Job? = null
    private var closed = false

    @Synchronized
    fun start(video: File, planPath: String): String {
        if (closed || active != null) return ""
        val job = Job()
        active = job
        worker.execute {
            val result = try {
                val plan = ExportStreams.surfacePlan(planPath)
                check(!job.stopped())
                ExportStreams.renderSurface(video, plan, job::stopped) { job.frame = it }
            } catch (error: Throwable) {
                if (!job.cancelled) Log.w("SurfaceExport", "Falling back to WebCodecs", error)
                JSONObject().put("error", "Android surface export unavailable")
            }
            synchronized(this) {
                if (closed || job.stopped()) {
                    discard(result)
                    job.result = JSONObject().put("error", "Export stopped")
                    // Release the slot once codec teardown finished so a caller
                    // that issued a single cancel call and moved on cannot wedge
                    // all future surface exports.
                    if (active === job && job.cancelled) active = null
                } else {
                    job.result = result
                }
            }
        }
        return job.id
    }

    @Synchronized
    fun status(id: String, cancel: Boolean): JSONObject {
        val job = active?.takeIf { it.id == id }
            ?: return JSONObject().put("done", true).put("error", "Unknown job")
        job.lastPoll = SystemClock.elapsedRealtime()
        if (cancel) job.cancelled = true
        val result = job.result ?: return JSONObject().put("frame", job.frame)
        active = null
        if (cancel) {
            discard(result)
            return JSONObject().put("done", true)
        }
        return result.put("done", true)
    }

    @Synchronized
    fun close() {
        closed = true
        active?.let {
            it.cancelled = true
            it.result?.let(::discard)
        }
        active = null
    }

    private fun discard(result: JSONObject) {
        if (result.has("path")) ExportStreams.discard(result.getString("path"))
    }
}
