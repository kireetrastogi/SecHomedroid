package dev.homedroid

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.Socket
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/** On Android an uncaught throwable on any thread ends the whole app: no single connection may cause one. */
class HttpCrashTest {
    private val uncaught = AtomicReference<Throwable?>()
    private var before: Thread.UncaughtExceptionHandler? = null

    @Before fun watch() {
        before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught.set(e) }
    }

    @After fun restore() = Thread.setDefaultUncaughtExceptionHandler(before)

    private fun get(port: Int, path: String): String = Socket(InetAddress.getLoopbackAddress(), port).use { s ->
        s.soTimeout = 4000
        s.getOutputStream().write("GET $path HTTP/1.1\r\nHost: phone\r\n\r\n".toByteArray())
        s.getInputStream().bufferedReader().readLine().orEmpty()
    }

    @Test fun anErrorWhileServingDropsOnlyThatConnection() {
        val http = Http(0, bindAddress = InetAddress.getLoopbackAddress()) { r ->
            // What Android's TLS socket throws when a handshake fails, or a TODO() left in a handler.
            if (r.path == "/boom") throw Error("javax.net.ssl.SSLException: Unable to parse TLS packet header")
            Response.json(org.json.JSONObject())
        }
        http.start()
        try {
            runCatching { get(http.localPort, "/boom") }
            Thread.sleep(200)
            assertNull("reached the uncaught handler", uncaught.get())
            assertEquals("HTTP/1.1 200 OK", get(http.localPort, "/"))
        } finally { http.stop() }
    }

    @Test fun plainHttpOnTheHttpsPortDoesNotStopIt() {
        val auth = TlsCore.newAuthority("Crash test", System.currentTimeMillis())
        val k = TlsCore.newKeyPair()
        val cert = TlsCore.parse(TlsCore.issueServer(k.public, auth.intermediate, auth.key, listOf("127.0.0.1"), System.currentTimeMillis()))
        val http = Http(0, tls = TlsCore.sslContext(TlsCore.ServerKeys(arrayOf(cert, auth.intermediate), k.private)),
            bindAddress = InetAddress.getLoopbackAddress(), configureTls = TlsCore::configureBrowserServer) { Response.json(org.json.JSONObject()) }
        http.start()
        try {
            // What the browser did here: http:// to the HTTPS port; then a client that gives up mid-handshake.
            runCatching { get(http.localPort, "/") }
            Socket(InetAddress.getLoopbackAddress(), http.localPort).use { it.getOutputStream().write(byteArrayOf(0x16, 3, 1, 0)) }
            Thread.sleep(200)
            assertNull("reached the uncaught handler", uncaught.get())
            val any = object : X509TrustManager {
                override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?) {}
                override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?) {}
                override fun getAcceptedIssuers() = arrayOf<X509Certificate>()
            }
            val ctx = SSLContext.getInstance("TLS").apply { init(null, arrayOf(any), null) }
            (ctx.socketFactory.createSocket(InetAddress.getLoopbackAddress(), http.localPort) as SSLSocket).use { s ->
                s.soTimeout = 4000
                s.outputStream.write("GET / HTTP/1.1\r\nHost: phone\r\n\r\n".toByteArray())
                assertEquals("still serving HTTPS", "HTTP/1.1 200 OK", s.inputStream.bufferedReader().readLine())
            }
        } finally { http.stop() }
    }
}
