package app.tapswoop.android

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Static layers and per-frame parameters from androidSurfaceExport.ts.
 * No paths, shader source or decoded video pixels come from the plan.
 */
internal class SurfacePlan private constructor(header: JSONObject, input: DataInputStream) {
    val width = header.getInt("width")
    val height = header.getInt("height")
    val sourceWidth = header.getInt("sourceWidth")
    val sourceHeight = header.getInt("sourceHeight")
    val fps = header.getInt("fps")
    val bitrate = header.getInt("bitrate")
    val frameCount = header.getInt("frameCount")
    val keyInterval = header.getInt("keyInterval")
    val audio = header.getBoolean("audio")
    val audioDelayUs = header.getLong("audioDelayUs")
    val mask = rect(header.getJSONArray("mask"))
    val video = rect(header.getJSONArray("video"))
    val radius = header.getDouble("radius").toFloat()
    val shadows: List<FloatArray>
    val poses: FloatArray
    val circles: FloatArray
    private val pictures: List<ByteArray>

    init {
        require(header.getInt("version") == 1)
        require(width in 2..1920 && height in 2..1920 && width % 2 == 0 && height % 2 == 0)
        require(sourceWidth in 2..1920 && sourceHeight in 2..1920 && radius in 0f..960f)
        require(fps == 24 || fps == 30 || fps == 60)
        require(bitrate in 1_000_000..80_000_000 && keyInterval in 1..fps * 5)
        require(frameCount in 1..216000 && audioDelayUs in 0..frameCount * 1_000_000L / fps)
        val positions = header.getJSONArray("shadows")
        require(positions.length() <= 2)
        shadows = List(positions.length()) { rect(positions.getJSONArray(it)) }
        poses = input.floats(frameCount * POSE_SIZE)
        for (i in poses.indices step POSE_SIZE) require(poses[i] in 0.1f..16f)
        val marks = header.getInt("circles")
        require(marks in 0..200000)
        circles = input.floats(marks * CIRCLE_SIZE)
        for (i in circles.indices step CIRCLE_SIZE) {
            require(circles[i + 3] >= 0f && circles[i + 4] >= 0f && circles[i + 6] in 0f..1f)
        }
        val lengths = header.getJSONArray("lengths")
        require(lengths.length() == shadows.size + 1)
        pictures = List(lengths.length()) {
            val length = lengths.getInt(it)
            require(length in 1..20_000_000)
            ByteArray(length).also(input::readFully)
        }
        require(input.read() == -1)
    }

    fun picture(index: Int): Bitmap {
        val bytes = pictures[index]
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val position = shadows.getOrNull(index - 1)
        require(bounds.outMimeType == "image/png")
        require(bounds.outWidth in 1..4096 && bounds.outHeight in 1..4096)
        require(bounds.outWidth == (position?.get(2)?.toInt() ?: width))
        require(bounds.outHeight == (position?.get(3)?.toInt() ?: height))
        return requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
    }

    companion object {
        const val POSE_SIZE = 9
        const val CIRCLE_SIZE = 7

        private fun rect(values: JSONArray): FloatArray {
            val result = FloatArray(4) { values.getDouble(it).toFloat() }
            require(result.all { it.isFinite() } && result[2] > 0 && result[3] > 0)
            return result
        }

        private fun DataInputStream.floats(count: Int): FloatArray {
            val bytes = ByteArray(count * 4)
            readFully(bytes)
            val values = FloatArray(count)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(values)
            require(values.all { it.isFinite() })
            return values
        }

        fun read(file: File): SurfacePlan = DataInputStream(file.inputStream().buffered()).use { input ->
            val length = Integer.reverseBytes(input.readInt())
            require(length in 1..4096)
            val header = ByteArray(length).also(input::readFully)
            SurfacePlan(JSONObject(String(header, Charsets.UTF_8)), input)
        }
    }
}
