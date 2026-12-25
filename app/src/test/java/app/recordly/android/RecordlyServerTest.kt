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

    private fun sendRaw(
        baseUrl: String,
        path: String,
        extraHeaders: Map<String, String> = emptyMap(),
        method: String = "GET",
        hostHeader: String? = null,
        body: String = "",
    ): Pair<String, String> {
        val uri = URI(baseUrl)
        Socket(uri.host, uri.port).use { socket ->
            socket.soTimeout = 3000
            val req = buildString {
                append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
                // hostHeader=null keeps the canonical loopback Host; pass ""
                // to omit Host entirely, or any string to send it verbatim.
                if (hostHeader == null) {
                    append("Host: ").append(uri.host).append(':').append(uri.port).append("\r\n")
                } else if (hostHeader.isNotEmpty()) {
                    append("Host: ").append(hostHeader).append("\r\n")
                }
                for ((k, v) in extraHeaders) append(k).append(": ").append(v).append("\r\n")
                if (body.isNotEmpty()) {
                    append("Content-Length: ").append(body.toByteArray(Charsets.UTF_8).size).append("\r\n")
                }
                append("Connection: close\r\n\r\n")
                append(body)
            }
            socket.getOutputStream().write(req.toByteArray(Charsets.ISO_8859_1))
            socket.getOutputStream().flush()
            val text = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8)).readText()
            val split = text.indexOf("\r\n\r\n")
            return if (split >= 0) text.substring(0, split) to text.substring(split + 4) else text to ""
        }
    }

    private fun loopbackAuthority(baseUrl: String): String {
        val uri = URI(baseUrl)
        return "${uri.host}:${uri.port}"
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

    @Test
    fun allResponsesCarryReferrerPolicyAndNosniff() = withServer { baseUrl ->
        val (okHead, _) = sendRaw(baseUrl, "/")
        assertTrue(okHead.contains("Referrer-Policy: no-referrer"))
        assertTrue(okHead.contains("X-Content-Type-Options: nosniff"))

        val (mediaHead, _) = sendRaw(baseUrl, "/media/clip.mp4?token=secret-token")
        assertTrue(mediaHead.contains("Referrer-Policy: no-referrer"))
        assertTrue(mediaHead.contains("X-Content-Type-Options: nosniff"))

        // Error statuses built via writeStatus carry them too.
        val (missingHead, _) = sendRaw(baseUrl, "/assets/missing.js")
        assertTrue(missingHead.startsWith("HTTP/1.1 404 Not Found"))
        assertTrue(missingHead.contains("Referrer-Policy: no-referrer"))
        assertTrue(missingHead.contains("X-Content-Type-Options: nosniff"))

        val (forbiddenHead, _) = sendRaw(baseUrl, "/media/clip.mp4")
        assertTrue(forbiddenHead.startsWith("HTTP/1.1 403 Forbidden"))
        assertTrue(forbiddenHead.contains("Referrer-Policy: no-referrer"))
    }

    @Test
    fun nonLoopbackOrWrongPortHostIsRejected421() = withServer { baseUrl ->
        val authority = loopbackAuthority(baseUrl)
        val port = authority.substringAfter(':')

        // Rebinding / lookalike hosts, wrong or missing port, missing Host.
        assertTrue(
            sendRaw(baseUrl, "/", hostHeader = "evil.example.com:$port").first
                .startsWith("HTTP/1.1 421 Misdirected Request"),
        )
        assertTrue(
            sendRaw(baseUrl, "/", hostHeader = "127.0.0.1:$port.evil.com").first
                .startsWith("HTTP/1.1 421 Misdirected Request"),
        )
        assertTrue(
            sendRaw(baseUrl, "/", hostHeader = "127.0.0.1:1").first
                .startsWith("HTTP/1.1 421 Misdirected Request"),
        )
        assertTrue(
            sendRaw(baseUrl, "/", hostHeader = "127.0.0.1").first
                .startsWith("HTTP/1.1 421 Misdirected Request"),
        )
        assertTrue(
            sendRaw(baseUrl, "/", hostHeader = "").first
                .startsWith("HTTP/1.1 421 Misdirected Request"),
        )

        // Canonical loopback hosts (hostname case-insensitive) are allowed.
        assertTrue(
            sendRaw(baseUrl, "/", hostHeader = authority).first
                .startsWith("HTTP/1.1 200 OK"),
        )
        assertTrue(
            sendRaw(baseUrl, "/", hostHeader = "LOCALHOST:$port").first
                .startsWith("HTTP/1.1 200 OK"),
        )
        assertTrue(
            sendRaw(baseUrl, "/", hostHeader = "localhost:$port").first
                .startsWith("HTTP/1.1 200 OK"),
        )
    }

    @Test
    fun crossOriginPostIsRejectedButSameOriginPostPassesOriginCheck() = withServer { baseUrl ->
        val authority = loopbackAuthority(baseUrl)
        val exportPath = "/__recordly/export?stream=s1&offset=0&token=secret-token"

        assertTrue(
            sendRaw(
                baseUrl, exportPath, method = "POST", body = "x",
                extraHeaders = mapOf("Origin" to "https://evil.example.com"),
            ).first.startsWith("HTTP/1.1 403 Forbidden"),
        )
        assertTrue(
            sendRaw(
                baseUrl, exportPath, method = "POST", body = "x",
                extraHeaders = mapOf("Origin" to "http://127.0.0.1:1"),
            ).first.startsWith("HTTP/1.1 403 Forbidden"),
        )
        assertTrue(
            sendRaw(
                baseUrl, exportPath, method = "POST", body = "x",
                extraHeaders = mapOf("Origin" to "null"),
            ).first.startsWith("HTTP/1.1 403 Forbidden"),
        )

        // Same-origin pass-through is asserted on a media POST instead of
        // the export path: a POST that clears Host+Origin+token reaches the
        // method gate and gets 405, while a cross-origin POST gets 403.
        // (The export handler's replies are JSONObject-built, and
        // android.jar's org.json is a stub that throws under JVM tests.)
        val mediaPost = "/media/clip.mp4?token=secret-token"
        fun assertPostPassesOriginCheck(origin: String?) {
            val headers = origin?.let { mapOf("Origin" to it) } ?: emptyMap()
            val head = sendRaw(baseUrl, mediaPost, method = "POST", body = "x", extraHeaders = headers).first
            assertTrue(
                "POST with Origin=$origin should pass the Origin check (405), head: $head",
                head.startsWith("HTTP/1.1 405 Method Not Allowed"),
            )
        }
        assertPostPassesOriginCheck("http://$authority")
        assertPostPassesOriginCheck("http://LOCALHOST:${authority.substringAfter(':')}")
        // No Origin (non-browser client): the token check still applies.
        assertPostPassesOriginCheck(null)
        assertTrue(
            sendRaw(
                baseUrl, mediaPost.replace("secret-token", "wrong"),
                method = "POST", body = "x",
                extraHeaders = mapOf("Origin" to "http://$authority"),
            ).first.startsWith("HTTP/1.1 403 Forbidden"),
        )
        assertTrue(
            sendRaw(
                baseUrl,
                "/__recordly/export?stream=s1&offset=0&token=wrong",
                method = "POST", body = "x",
            ).first.startsWith("HTTP/1.1 403 Forbidden"),
        )
    }

    @Test
    fun crossOriginGetIsNotBlockedByOriginCheck() = withServer { baseUrl ->
        // Only state-changing methods are Origin-checked; reads keep working.
        val (head, _) = sendRaw(
            baseUrl, "/",
            extraHeaders = mapOf("Origin" to "https://evil.example.com"),
        )
        assertTrue(head.startsWith("HTTP/1.1 200 OK"))
    }
}
