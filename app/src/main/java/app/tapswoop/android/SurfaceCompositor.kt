package app.tapswoop.android

import android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES
import android.opengl.GLES30.*
import android.opengl.GLUtils
import android.view.Surface
import kotlin.math.ceil
import kotlin.math.floor

/**
 * The editor supplies the actual layout, shadow rasters, poses, blur samples
 * and echo geometry. Keep decoded video on the GPU all the way to the
 * encoder. Only moving frames with a shutter need an intermediate texture.
 */
internal class SurfaceCompositor(encoderSurface: Surface, private val plan: SurfacePlan) : AutoCloseable {
    private val egl = ExportEgl(encoderSurface, plan.sourceWidth, plan.sourceHeight)
    val decoderSurface get() = egl.decoderSurface
    fun latchFrame(cancelled: () -> Boolean = { false }) = egl.latchFrame(cancelled)
    fun signalCancel() = egl.signalCancel()

    /** Advance the monotonic echo-mark cursor for parallel chunk workers. */
    fun seekToFrame(startFrame: Int) {
        val circles = plan.circles
        while (nextCircle < circles.size && circles[nextCircle].toInt() < startFrame) {
            nextCircle += SurfacePlan.CIRCLE_SIZE
        }
    }

    private val textures = IntArray(4)
    private val target = IntArray(1)
    private val screen: Program
    private val base: Program
    private val filtered: Program
    private val echo: Program
    private var nextCircle = 0

    init {
        try {
            glViewport(0, 0, plan.width, plan.height)
            glGenTextures(textures.size, textures, 0)
            // Texture 0 in this array holds the wallpaper; 1 and 2 are
            // shadow layers. The final slot is the shutter input.
            for (i in textures.indices) {
                glActiveTexture(GL_TEXTURE1 + i)
                glBindTexture(GL_TEXTURE_2D, textures[i])
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
                if (i <= plan.shadows.size) {
                    val layer = plan.picture(i)
                    try {
                        GLUtils.texImage2D(GL_TEXTURE_2D, 0, layer, 0)
                    } finally {
                        layer.recycle()
                    }
                } else {
                    val width = if (i == 3) plan.width else 1
                    val height = if (i == 3) plan.height else 1
                    glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, width, height)
                }
            }
            glGenFramebuffers(1, target, 0)
            glBindFramebuffer(GL_FRAMEBUFFER, target[0])
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, textures[3], 0)
            check(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE)
            glBindFramebuffer(GL_FRAMEBUFFER, 0)
            glActiveTexture(GL_TEXTURE0)
            glBindTexture(GL_TEXTURE_EXTERNAL_OES, egl.videoTexture)

            screen = Program(VIDEO + "void main(){ color = sampleScreen(gl_FragCoord.xy); }")
            base = Program(VIDEO + BACKGROUND + """
                void main() {
                    vec2 p = vec2(gl_FragCoord.x, viewport.y - gl_FragCoord.y);
                    vec4 s = sampleScreen(p);
                    color = s + (1.0 - s.a) * backdrop(p);
                }
            """)
            filtered = Program(HEADER + BACKGROUND + SHUTTER)
            echo = Program(HEADER + ECHO)
            for (shader in listOf(screen, base, filtered, echo)) {
                glUseProgram(shader.id)
                glUniform2f(shader["viewport"], plan.width.toFloat(), plan.height.toFloat())
                glUniform1i(shader["video"], 0)
                glUniform1i(shader["wallpaper"], 1)
                glUniform1i(shader["ambient"], 2)
                glUniform1i(shader["contact"], 3)
                glUniform1i(shader["layer"], 4)
                glUniform1i(shader["shadowCount"], plan.shadows.size)
                for ((index, shadow) in plan.shadows.withIndex()) {
                    glUniform4fv(shader["shade$index"], 1, shadow, 0)
                }
                glUniform4fv(shader["mask"], 1, plan.mask, 0)
                glUniform4fv(shader["bounds"], 1, plan.video, 0)
                glUniform1f(shader["radius"], plan.radius)
            }
            glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA)
            checkGl()
        } catch (error: Throwable) {
            egl.close()
            throw error
        }
    }

    fun draw(frameIndex: Int, ptsUs: Long) {
        val offset = frameIndex * SurfacePlan.POSE_SIZE
        val poses = plan.poses
        val moving = poses[offset + 3] != 0f || poses[offset + 4] != 0f || poses[offset + 6] != 0f
        val shader = if (moving) screen else base
        if (moving) glBindFramebuffer(GL_FRAMEBUFFER, target[0])
        glUseProgram(shader.id)
        glUniform3fv(shader["camera"], 1, poses, offset)
        glUniformMatrix4fv(shader["st"], 1, false, egl.transform, 0)
        glDrawArrays(GL_TRIANGLES, 0, 3)
        if (moving) {
            glBindFramebuffer(GL_FRAMEBUFFER, 0)
            glUseProgram(filtered.id)
            glUniform3fv(filtered["camera"], 1, poses, offset)
            glUniform3fv(filtered["move"], 1, poses, offset + 3)
            glUniform3fv(filtered["zoom"], 1, poses, offset + 6)
            glDrawArrays(GL_TRIANGLES, 0, 3)
        }
        val circles = plan.circles
        if (nextCircle < circles.size && circles[nextCircle].toInt() == frameIndex) {
            glUseProgram(echo.id)
            glEnable(GL_BLEND)
            glEnable(GL_SCISSOR_TEST)
            val scale = poses[offset]
            while (nextCircle < circles.size && circles[nextCircle].toInt() == frameIndex) {
                val i = nextCircle
                val x = circles[i + 1] * scale + poses[offset + 1]
                val y = plan.height - (circles[i + 2] * scale + poses[offset + 2])
                val r = circles[i + 3] * scale
                val stroke = circles[i + 4] * scale
                val pad = r + stroke * .5f + 2f
                val side = ceil(pad * 2).toInt()
                glScissor(floor(x - pad).toInt(), floor(y - pad).toInt(), side, side)
                glUniform4f(echo["circle"], x, y, r, stroke)
                val rgb = circles[i + 5].toInt()
                glUniform4f(echo["ink"], (rgb shr 16 and 255) / 255f, (rgb shr 8 and 255) / 255f,
                    (rgb and 255) / 255f, circles[i + 6])
                glDrawArrays(GL_TRIANGLES, 0, 3)
                nextCircle += SurfacePlan.CIRCLE_SIZE
            }
            glDisable(GL_SCISSOR_TEST)
            glDisable(GL_BLEND)
        }
        if (frameIndex == 0) checkGl()
        egl.present(ptsUs)
    }

    // This EGL context is private. Destroying it releases programs, textures and FBOs.
    override fun close() = egl.close()

    private class Program(fragment: String) {
        val id = glCreateProgram()
        private val locations = mutableMapOf<String, Int>()
        operator fun get(name: String) = locations.getOrPut(name) { glGetUniformLocation(id, name) }

        init {
            for ((type, source) in listOf(GL_VERTEX_SHADER to VERTEX, GL_FRAGMENT_SHADER to fragment)) {
                val shader = glCreateShader(type)
                glShaderSource(shader, source)
                glCompileShader(shader)
                val ok = IntArray(1)
                glGetShaderiv(shader, GL_COMPILE_STATUS, ok, 0)
                check(ok[0] != 0) { glGetShaderInfoLog(shader) }
                glAttachShader(id, shader)
                glDeleteShader(shader)
            }
            glLinkProgram(id)
            val ok = IntArray(1)
            glGetProgramiv(id, GL_LINK_STATUS, ok, 0)
            check(ok[0] != 0) { glGetProgramInfoLog(id) }
        }
    }

    companion object {
        private fun checkGl() {
            val error = glGetError()
            check(error == GL_NO_ERROR) { "Export GL error $error" }
        }

        private const val VERTEX = """#version 300 es
            void main() {
                vec2 p = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
                gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
            }
        """
        private const val HEADER = """#version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision highp float;
            uniform vec2 viewport;
            uniform vec3 camera;
            out vec4 color;
            vec2 localPoint(vec2 p) { return (p-camera.yz)/camera.x; }
        """
        private const val VIDEO = HEADER + """
            uniform highp samplerExternalOES video;
            uniform mat4 st;
            uniform vec4 bounds, mask;
            uniform float radius;
            vec4 sampleScreen(vec2 p) {
                vec2 q = localPoint(p);
                vec2 uv = (q-bounds.xy)/bounds.zw;
                vec2 tc = (st * vec4(uv.x,1.0-uv.y,0,1)).xy;
                vec2 d = abs(q - mask.xy - mask.zw*0.5) - mask.zw*0.5;
                // Fourth-power superellipse, like getSquirclePathPoints.
                vec2 corner = max(d+radius, vec2(0));
                vec2 squared = corner*corner;
                float distanceToEdge = sqrt(sqrt(dot(squared,squared))) - radius;
                float coverage = clamp(0.5-distanceToEdge*camera.x,0.0,1.0);
                if (min(corner.x,corner.y) == 0.0)
                    coverage = clamp(0.5-max(d.x,d.y)*camera.x,0.0,1.0);
                return vec4(texture(video,tc).rgb,1.0)*coverage;
            }
        """
        private const val BACKGROUND = """
            uniform sampler2D wallpaper, ambient, contact;
            uniform vec4 shade0, shade1;
            uniform int shadowCount;
            vec4 backdrop(vec2 p) {
                vec3 rgb = texture(wallpaper,p/viewport).rgb;
                vec2 q = localPoint(p);
                if (shadowCount >= 1) rgb *= 1.0-texture(ambient,(q-shade0.xy)/shade0.zw).a;
                if (shadowCount >= 2) rgb *= 1.0-texture(contact,(q-shade1.xy)/shade1.zw).a;
                return vec4(rgb,1);
            }
        """
        // Same shutter samples as the two Pixi filters. CameraStepAnalysis
        // selects exactly one, and the touch overlay is always drawn after it.
        private const val SHUTTER = """
            uniform sampler2D layer;
            uniform vec3 move, zoom;
            void main() {
                vec2 p = vec2(gl_FragCoord.x,viewport.y-gl_FragCoord.y);
                vec2 uv = p/viewport;
                vec4 s = vec4(0);
                if (zoom.x != 0.0) {
                    vec2 dir = (zoom.yz/viewport-uv)*zoom.x;
                    vec2 pixiUV = p/exp2(ceil(log2(viewport)));
                    float jitter = fract(sin(mod(dot(pixiUV,vec2(12.9898,78.233)),3.14159))*43758.5453);
                    float sum = 0.0;
                    for (int j=0;j<13;j++) {
                        float t = (float(j)+jitter)/13.0;
                        float weight = t*(1.0-t);
                        s += weight*texture(layer,uv+dir*t);
                        sum += weight;
                    }
                    s /= sum;
                } else {
                    vec2 v = move.xy/viewport;
                    float bias = -0.5-move.z/length(move.xy);
                    s = texture(layer,uv);
                    for (int j=0;j<12;j++)
                        s += texture(layer,uv+v*(float(j)/12.0+bias));
                    s /= 13.0;
                }
                color = s + (1.0-s.a)*backdrop(p);
            }
        """
        private const val ECHO = """
            uniform vec4 circle, ink;
            void main() {
                float edge = length(gl_FragCoord.xy-circle.xy)-circle.z;
                if (circle.w>0.0) edge = abs(edge)-circle.w*0.5;
                float a = ink.a*clamp(0.5-edge,0.0,1.0);
                color = vec4(ink.rgb*a,a);
            }
        """
    }
}
