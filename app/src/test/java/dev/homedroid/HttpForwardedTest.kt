package dev.homedroid

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream

/**
 * Cf-Connecting-Ip only splits rate-limit buckets, and only on the listener the Cloudflare tunnel
 * targets. The firewall always uses the socket address (see [LoopbackTrustCore]).
 */
class HttpForwardedTest {
    private val raw = "GET /api/status HTTP/1.1\r\nHost: phone\r\nCf-Connecting-Ip: 203.0.113.9\r\n\r\n"

    private fun parse(trust: Boolean, remote: String) =
        Http(0, trustForwarded = trust) { Response.ok() }.read(ByteArrayInputStream(raw.toByteArray()), remote)!!

    @Test
    fun tunnelListenerBucketsLoopbackByHeaderButFirewallSeesSocket() {
        val r = parse(trust = true, remote = "127.0.0.1")
        assertEquals("cf:203.0.113.9", r.client)
        assertEquals("127.0.0.1", FirewallCore.format(FirewallCore.clientIp(r.remote)!!))
    }

    @Test
    fun tailnetListenerIgnoresHeader() {
        val r = parse(trust = false, remote = "127.0.0.1")
        assertEquals("127.0.0.1", r.client)
        assertEquals("127.0.0.1", FirewallCore.format(FirewallCore.clientIp(r.remote)!!))
    }

    @Test
    fun lanClientsCannotForgeEitherWay() {
        assertEquals("192.168.1.4", parse(trust = true, remote = "192.168.1.4").client)
        assertEquals("192.168.1.4", parse(trust = false, remote = "192.168.1.4").client)
    }
}
