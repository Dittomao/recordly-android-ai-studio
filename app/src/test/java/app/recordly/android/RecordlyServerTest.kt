package app.recordly.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Socket
import java.net.URI

class RecordlyServerTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    private fun withServer(token: String = "secret-token", block: (baseUrl: String) -> Unit) {
        val webRoot = tempDir.newFolder("web")
        val mediaRoot = tempDir.newFolder("media")
        webRoot.resolve("index.html").writeText("<html><head></head><body>ok</body></html>")
        mediaRoot.resolve("clip.mp4").writeText("0123456789abcdef")

        val server = RecordlyServer(
            webRoot = webRoot,
            mediaResolver = { rel -> MediaRegistry.resolveUnder(mediaRoot, rel) },
            token = token,
        )
        server.start()
        try {
            block(server.baseUrl)
        } finally {
            server.stop()
        }
    }

    private fun sendRaw(baseUrl: String, path: String, extraHeaders: Map<String, String> = emptyMap()): Pair<String, String> {
        val uri = URI(baseUrl)
        Socket(uri.host, uri.port).use { socket ->
            socket.soTimeout = 3000
            val req = buildString {
                append("GET ").append(path).append(" HTTP/1.1\r\n")
                append("Host: ").append(uri.host).append(':').append(uri.port).append("\r\n")
                for ((k, v) in extraHeaders) append(k).append(": ").append(v).append("\r\n")
                append("Connection: close\r\n\r\n")
            }
            socket.getOutputStream().write(req.toByteArray(Charsets.ISO_8859_1))
            socket.getOutputStream().flush()
            val text = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8)).readText()
            val split = text.indexOf("\r\n\r\n")
            return if (split >= 0) text.substring(0, split) to text.substring(split + 4) else text to ""
        }
    }

    @Test
    fun rootServesHtmlWithNosniffAndNoStore() = withServer { baseUrl ->
        val (head, body) = sendRaw(baseUrl, "/")
        assertTrue(head.startsWith("HTTP/1.1 200 OK"))
        assertTrue(head.contains("X-Content-Type-Options: nosniff"))
        assertTrue(head.contains("Cache-Control: no-store"))
        assertTrue(body.contains("ok"))
    }

    @Test
    fun missingStaticAssetsReturn404InsteadOfHtml() = withServer { baseUrl ->
        assertTrue(sendRaw(baseUrl, "/assets/missing.js").first.startsWith("HTTP/1.1 404 Not Found"))
        assertTrue(sendRaw(baseUrl, "/onboarding/missing.mp4").first.startsWith("HTTP/1.1 404 Not Found"))
        assertTrue(sendRaw(baseUrl, "/foo.wasm").first.startsWith("HTTP/1.1 404 Not Found"))
    }

    @Test
    fun extensionlessRouteFallsBackToSpaShell() = withServer { baseUrl ->
        val (head, body) = sendRaw(baseUrl, "/editor")
        assertTrue(head.startsWith("HTTP/1.1 200 OK"))
        assertTrue(body.contains("ok"))
    }

    @Test
    fun nulByteAndTraversalAreBlocked() = withServer { baseUrl ->
        assertTrue(sendRaw(baseUrl, "/%00evil").first.startsWith("HTTP/1.1 400 Bad Request"))
        assertTrue(sendRaw(baseUrl, "/assets/../secret.txt").first.startsWith("HTTP/1.1 404 Not Found"))
        assertTrue(sendRaw(baseUrl, "/media/../web/index.html?token=secret-token").first.startsWith("HTTP/1.1 404 Not Found"))
    }

    @Test
    fun mediaEnforcesTokenAndSupportsByteRange() = withServer { baseUrl ->
        assertTrue(sendRaw(baseUrl, "/media/clip.mp4").first.startsWith("HTTP/1.1 403 Forbidden"))
        assertTrue(sendRaw(baseUrl, "/media/clip.mp4?token=wrong").first.startsWith("HTTP/1.1 403 Forbidden"))

        val (okHead, okBody) = sendRaw(baseUrl, "/media/clip.mp4?token=secret-token")
        assertTrue(okHead.startsWith("HTTP/1.1 200 OK"))
        assertTrue(okHead.contains("X-Content-Type-Options: nosniff"))
        assertEquals("0123456789abcdef", okBody)

        val (rangeHead, rangeBody) = sendRaw(
            baseUrl,
            "/media/clip.mp4?token=secret-token",
            mapOf("Range" to "bytes=2-5"),
        )
        assertTrue(rangeHead.startsWith("HTTP/1.1 206 Partial Content"))
        assertTrue(rangeHead.contains("Content-Range: bytes 2-5/16"))
        assertEquals("2345", rangeBody)
    }
}
