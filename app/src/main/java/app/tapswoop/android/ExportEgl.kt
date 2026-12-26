package app.tapswoop.android

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Owns the export EGL/GLES3 context, the recordable RGBA8888 encoder window
 * surface, and the decoder SurfaceTexture (external OES texture).
 *
 * The owning thread must be the only thread calling [latchFrame], [present],
 * and [close]. The context stays current on that thread until [close].
 * [encoderSurface] is borrowed for the EGL window surface and is never
 * released here.
 */
internal class ExportEgl(
    encoderSurface: Surface,
    width: Int,
    height: Int,
) : AutoCloseable {
    val decoderSurface: Surface
    val videoTexture: Int
    val transform: FloatArray = FloatArray(16).also {
        it[0] = 1f
        it[5] = 1f
        it[10] = 1f
        it[15] = 1f
    }

    private val ownerThread = Thread.currentThread()
    private val lock = ReentrantLock()
    private val frameSignal = lock.newCondition()
    private var availableFrames = 0L
    private var closed = false

    private var display: EGLDisplay? = null
    private var context: EGLContext? = null
    private var windowSurface: EGLSurface? = null
    private var displayInitialized = false
    private var contextCurrent = false
    private var textureId = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var decoderSurfaceRef: Surface? = null
    private var callbackThread: HandlerThread? = null

    private val frameListener = SurfaceTexture.OnFrameAvailableListener {
        lock.withLock {
            if (!closed) {
                availableFrames++
                frameSignal.signalAll()
            }
        }
    }

    init {
        require(width > 0 && height > 0) { "Invalid export size: ${width}x$height" }
        require(encoderSurface.isValid) { "Encoder surface is not valid" }
        try {
            val eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
                ?: error("eglGetDisplay failed")
            check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay failed" }
            display = eglDisplay

            val version = IntArray(2)
            check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
                "eglInitialize failed: ${eglError()}"
            }
            displayInitialized = true
            check(EGL14.eglBindAPI(EGL14.EGL_OPENGL_ES_API)) {
                "eglBindAPI(OpenGL ES) failed: ${eglError()}"
            }
            val config = chooseConfig(eglDisplay)

            val eglContext = EGL14.eglCreateContext(
                eglDisplay,
                config,
                EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE),
                0,
            ) ?: error("eglCreateContext(GLES3) failed: ${eglError()}")
            check(eglContext != EGL14.EGL_NO_CONTEXT) {
                "eglCreateContext(GLES3) failed: ${eglError()}"
            }
            context = eglContext

            val eglSurface = EGL14.eglCreateWindowSurface(
                eglDisplay,
                config,
                encoderSurface,
                intArrayOf(EGL14.EGL_NONE),
                0,
            ) ?: error("eglCreateWindowSurface failed: ${eglError()}")
            check(eglSurface != EGL14.EGL_NO_SURFACE) {
                "eglCreateWindowSurface failed: ${eglError()}"
            }
            windowSurface = eglSurface

            check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                "eglMakeCurrent failed: ${eglError()}"
            }
            contextCurrent = true

            textureId = createVideoTexture()
            val st = SurfaceTexture(textureId)
            surfaceTexture = st
            st.setDefaultBufferSize(width, height)
            val decoder = Surface(st)
            decoderSurfaceRef = decoder

            val thread = HandlerThread("tapswoop-export-egl")
            thread.start()
            callbackThread = thread
            st.setOnFrameAvailableListener(frameListener, Handler(thread.looper))
        } catch (t: Throwable) {
            releaseResources()
            throw t
        }
        decoderSurface = checkNotNull(decoderSurfaceRef) { "Decoder surface was not created" }
        videoTexture = textureId
    }

    /** Wake any thread currently blocked in [latchFrame] for prompt cancellation. */
    fun signalCancel() {
        lock.withLock {
            frameSignal.signalAll()
        }
    }

    /**
     * Waits up to [FRAME_WAIT_TIMEOUT_MS] for one decoder frame callback, then
     * latches it into [videoTexture] and updates [transform] (column-major).
     * Throws [IllegalStateException] on timeout, interruption, or if closed,
     * or [java.util.concurrent.CancellationException] when [cancelled] is true.
     */
    fun latchFrame(cancelled: () -> Boolean = { false }) {
        requireOpenAndOwner("latchFrame")
        val deadlineNs = System.nanoTime() + FRAME_WAIT_TIMEOUT_MS * 1_000_000L
        lock.withLock {
            while (availableFrames == 0L) {
                if (cancelled()) {
                    throw java.util.concurrent.CancellationException("Surface export cancelled")
                }
                check(!closed) { "ExportEgl is closed" }
                val remainingNs = deadlineNs - System.nanoTime()
                if (remainingNs <= 0L) {
                    throw IllegalStateException(
                        "Timed out after ${FRAME_WAIT_TIMEOUT_MS} ms waiting for a decoder frame",
                    )
                }
                try {
                    frameSignal.awaitNanos(minOf(remainingNs, CANCEL_POLL_NS))
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IllegalStateException("Interrupted waiting for a decoder frame", e)
                }
            }
            availableFrames -= 1L
        }
        val st = checkNotNull(surfaceTexture) { "ExportEgl is closed" }
        st.updateTexImage()
        st.getTransformMatrix(transform)
    }

    /**
     * Timestamps the current frame at [ptsUs] microseconds (must be >= 0) and
     * swaps it into the encoder surface. Throws [IllegalStateException] on an
     * EGL error or if closed.
     */
    fun present(ptsUs: Long) {
        requireOpenAndOwner("present")
        require(ptsUs >= 0L && ptsUs <= Long.MAX_VALUE / 1_000L) {
            "Presentation timestamp out of range: $ptsUs us"
        }
        val dpy = checkNotNull(display) { "ExportEgl is closed" }
        val surf = checkNotNull(windowSurface) { "ExportEgl is closed" }
        check(EGLExt.eglPresentationTimeANDROID(dpy, surf, ptsUs * 1_000L)) {
            "eglPresentationTimeANDROID failed: ${eglError()}"
        }
        check(EGL14.eglSwapBuffers(dpy, surf)) {
            "eglSwapBuffers failed: ${eglError()}"
        }
    }

    override fun close() {
        check(Thread.currentThread() === ownerThread) {
            "ExportEgl.close() must be called on its creating thread"
        }
        if (closed) return
        releaseResources()
    }

    private fun requireOpenAndOwner(operation: String) {
        check(Thread.currentThread() === ownerThread) {
            "ExportEgl.$operation() must be called on its creating thread"
        }
        check(!closed) { "ExportEgl is closed" }
    }

    private fun chooseConfig(dpy: EGLDisplay): EGLConfig {
        val attributes = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGLExt.EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(dpy, attributes, 0, configs, 0, 1, count, 0)) {
            "eglChooseConfig failed: ${eglError()}"
        }
        check(count[0] > 0) { "No recordable RGBA8888 GLES3 EGL config" }
        return checkNotNull(configs[0]) { "eglChooseConfig returned no config" }
    }

    private fun createVideoTexture(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        val id = ids[0]
        check(id != 0) { "glGenTextures failed: 0x${Integer.toHexString(GLES20.glGetError())}" }
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        val error = GLES20.glGetError()
        if (error != GLES20.GL_NO_ERROR) {
            GLES20.glDeleteTextures(1, ids, 0)
            error("External OES texture setup failed: 0x${Integer.toHexString(error)}")
        }
        return id
    }

    private fun releaseResources() {
        lock.withLock {
            closed = true
            availableFrames = 0L
            frameSignal.signalAll()
        }

        val st = surfaceTexture
        surfaceTexture = null
        if (st != null) {
            quietly("clear SurfaceTexture listener") { st.setOnFrameAvailableListener(null) }
        }

        val thread = callbackThread
        callbackThread = null
        if (thread != null) {
            quietly("quit decoder callback thread") { thread.quit() }
            try {
                thread.join(CALLBACK_JOIN_TIMEOUT_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            if (thread.isAlive) Log.w(TAG, "Decoder callback thread did not exit in time")
        }

        val decoder = decoderSurfaceRef
        decoderSurfaceRef = null
        if (decoder != null) {
            quietly("release decoderSurface") { decoder.release() }
        }
        if (st != null) {
            quietly("release SurfaceTexture") { st.release() }
        }

        val dpy = display
        val surf = windowSurface
        val ctx = context
        val tex = textureId
        val wasCurrent = contextCurrent
        if (wasCurrent && dpy != null) {
            if (tex != 0) {
                quietly("delete video texture") { GLES20.glDeleteTextures(1, intArrayOf(tex), 0) }
            }
            quietly("clear current EGL context") {
                check(
                    EGL14.eglMakeCurrent(
                        dpy,
                        EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_CONTEXT,
                    )
                ) { "eglMakeCurrent(no context) failed: ${eglError()}" }
            }
        }
        contextCurrent = false
        textureId = 0

        if (dpy != null) {
            if (surf != null) {
                quietly("destroy EGL window surface") {
                    check(EGL14.eglDestroySurface(dpy, surf)) { "eglDestroySurface failed: ${eglError()}" }
                }
            }
            if (ctx != null) {
                quietly("destroy EGL context") {
                    check(EGL14.eglDestroyContext(dpy, ctx)) { "eglDestroyContext failed: ${eglError()}" }
                }
            }
            if (displayInitialized) {
                quietly("release EGL thread") {
                    check(EGL14.eglReleaseThread()) { "eglReleaseThread failed: ${eglError()}" }
                }
                quietly("terminate EGL display") {
                    check(EGL14.eglTerminate(dpy)) { "eglTerminate failed: ${eglError()}" }
                }
            }
        }
        windowSurface = null
        context = null
        display = null
        displayInitialized = false
    }

    private fun quietly(label: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            Log.w(TAG, "$label failed", t)
        }
    }

    private fun eglError(): String = "0x${Integer.toHexString(EGL14.eglGetError())}"

    private companion object {
        const val TAG = "ExportEgl"
        const val FRAME_WAIT_TIMEOUT_MS = 5_000L
        const val CANCEL_POLL_NS = 50_000_000L
        const val CALLBACK_JOIN_TIMEOUT_MS = 1_000L
    }
}
