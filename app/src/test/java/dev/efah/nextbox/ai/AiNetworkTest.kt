package dev.efah.nextbox.ai
import org.junit.Assert.*
import org.junit.Test
import java.net.Socket
class AiNetworkTest {
    @Test fun dnsQueryAndParseA() {
        val q = DnsWire.buildQuery("example.com", 1)
        assertEquals(0x01, q[2].toInt() and 0xff)
        // synthetic response: header + question + answer A 1.2.3.4 (name pointer)
        val resp = byteArrayOf(0x4d,0x42, -127, -128, 0,1, 0,1, 0,0, 0,0) +
            q.copyOfRange(12, q.size) +
            byteArrayOf(-64,12, 0,1, 0,1, 0,0,0,60, 0,4, 1,2,3,4)
        assertEquals("1.2.3.4", DnsWire.parseAnswers(resp, 1)[0].hostAddress)
        assertTrue(DnsWire.parseAnswers(resp, 28).isEmpty())
    }
    @Test fun dnsServfailThrows() {
        val resp = byteArrayOf(0,0, -127, -126, 0,0, 0,0, 0,0, 0,0)
        assertThrows(AiNetException::class.java) { DnsWire.parseAnswers(resp, 1) }
    }
    @Test fun protectFailExplicitAndVpnOffDirect() {
        SocketProtectorRegistry.unregister()
        Socket().use { SocketProtectorRegistry.protectOrThrow(it) } // VPN off: direct, no error
        SocketProtectorRegistry.register({ false })
        val e = assertThrows(AiNetException::class.java) {
            Socket().use { SocketProtectorRegistry.protectOrThrow(it) } }
        assertEquals(AiErrorKind.VpnBypass, e.kind)
        SocketProtectorRegistry.register({ true })
        Socket().use { SocketProtectorRegistry.protectOrThrow(it) }
        SocketProtectorRegistry.unregister()
    }
    @Test fun protectBindsSocketFirstAllocatingFd() {
        // Regression: protect() on an unbound Socket reads fd=-1 on Android
        // and returns false. The registry must bind before calling protect.
        var boundAtProtect = false; var familyOk = false
        SocketProtectorRegistry.register({ sock ->
            boundAtProtect = sock.isBound
            familyOk = sock.localAddress is java.net.Inet4Address
            true
        })
        Socket().use {
            SocketProtectorRegistry.protectOrThrow(it, java.net.InetAddress.getByName("1.1.1.1"))
        }
        assertTrue(boundAtProtect); assertTrue(familyOk)
        SocketProtectorRegistry.unregister()
    }
    @Test fun noTunMeansDirectAndStaleUnregisterKeepsNew() {
        var called = false
        val stale = SocketProtectorRegistry.register({ called = true; false }, tunActive = { false })
        Socket().use { SocketProtectorRegistry.protectOrThrow(it) } // no TUN: direct, protect untouched
        assertFalse(called); assertFalse(SocketProtectorRegistry.vpnRunning)
        SocketProtectorRegistry.register({ true })
        SocketProtectorRegistry.unregister(stale) // old instance must not clear the new one
        assertTrue(SocketProtectorRegistry.vpnRunning)
        Socket().use { SocketProtectorRegistry.protectOrThrow(it) }
        SocketProtectorRegistry.unregister()
    }
    @Test fun v4FirstOrdering() {
        // Regression: no-IPv6-route networks hit ENETUNREACH on v6 first.
        val v6 = java.net.InetAddress.getByName("2606:4700:4700::1111")
        val v4 = java.net.InetAddress.getByName("1.1.1.1")
        assertEquals(listOf(v4, v6), AiHttp.v4First(listOf(v6, v4)))
    }
    @Test fun dohRaceFallsBackAndPrefersVpnBypass() {
        val v4 = java.net.InetAddress.getByName("1.2.3.4")
        // one endpoint unreachable, other answers -> answer wins
        val (addrs, err) = DohResolver.race(listOf(
            { throw java.net.ConnectException("ENETUNREACH") }, { listOf(v4) }))
        assertEquals(listOf(v4), addrs); assertNull(err)
        // all fail: VpnBypass not masked by a network error
        val (none, err2) = DohResolver.race(listOf(
            { throw java.net.ConnectException("ENETUNREACH") },
            { throw AiNetException(AiErrorKind.VpnBypass, "protect false") }))
        assertTrue(none.isEmpty())
        assertEquals(AiErrorKind.VpnBypass, (err2 as AiNetException).kind)
        // NODATA (empty success) is not an error
        val (empty, err3) = DohResolver.race(listOf({ emptyList() }, { emptyList() }))
        assertTrue(empty.isEmpty()); assertNull(err3)
    }
    @Test fun dohProvidersCoverChinaAndGlobal() {
        val ips = DohResolver.v4Endpoints.map { it.ip }
        // Cloudflare direct is blocked on some China networks: Ali/Tencent
        // must be in the race, plus Google/Quad9. All IP-literal + SNI.
        assertTrue(ips.containsAll(listOf("223.5.5.5","119.29.29.29","1.1.1.1","8.8.8.8","9.9.9.9")))
        assertTrue(DohResolver.v4Endpoints.all { it.sni.isNotBlank() && it.path.startsWith("/") })
    }
    @Test fun raceSurvivesBlockedProviders() {
        // Simulate China direct: CF/Google/Quad9 blocked (timeout/reset),
        // only Ali answers -> race must return Ali's answer, fast.
        val ali = java.net.InetAddress.getByName("142.250.1.1")
        val t0 = System.currentTimeMillis()
        val (addrs, err) = DohResolver.race(listOf(
            { Thread.sleep(50); throw java.net.SocketTimeoutException("cf blocked") },
            { throw java.net.ConnectException("reset") },
            { Thread.sleep(20); listOf(ali) },
            { Thread.sleep(5_000); throw java.net.SocketTimeoutException("slow blocked") }))
        assertEquals(listOf(ali), addrs); assertNull(err)
        assertTrue("race waited for blocked provider", System.currentTimeMillis() - t0 < 2_000)
    }
    @Test fun autoRouteFallbackRules() {
        // foreign blocked direct (timeout, no response, VPN on) -> proxy
        assertTrue(shouldFallback(AiErrorKind.Timeout, false, false, true))
        assertTrue(shouldFallback(AiErrorKind.Dns, false, false, true))
        assertTrue(shouldFallback(AiErrorKind.VpnBypass, false, false, true))
        // response already started -> never retry (duplicate content)
        assertTrue(!shouldFallback(AiErrorKind.Timeout, true, false, true))
        assertTrue(!shouldFallback(AiErrorKind.Network, false, true, true))
        // VPN off -> no proxy to fall back to; auth errors are not routing
        assertTrue(!shouldFallback(AiErrorKind.Timeout, false, false, false))
        assertTrue(!shouldFallback(AiErrorKind.Auth, false, false, true))
    }
    @Test fun httpClassify() {
        assertEquals(AiErrorKind.Auth, classifyHttp(401))
        assertEquals(AiErrorKind.RateLimit, classifyHttp(429))
        assertEquals(AiErrorKind.Server, classifyHttp(503))
    }

    @Test fun cancelClosesOnlyOwnSockets() {
        val server = java.net.ServerSocket(0)
        val a = AiRequestContext(); val b = AiRequestContext()
        val sa = a.register(Socket("127.0.0.1", server.localPort))
        val sb = b.register(Socket("127.0.0.1", server.localPort))
        repeat(20) { a.cancel() } // repeated cancel is idempotent
        assertTrue(sa.isClosed); assertFalse(sb.isClosed) // old never closes new
        // register after cancel: socket closed immediately
        val late = Socket("127.0.0.1", server.localPort)
        assertThrows(java.util.concurrent.CancellationException::class.java) { a.register(late) }
        assertTrue(late.isClosed)
        // child cancelled with parent
        val parent = AiRequestContext(); val child = parent.child()
        val sc = child.register(Socket("127.0.0.1", server.localPort))
        parent.cancel(); assertTrue(sc.isClosed)
        b.cancel(); server.close()
    }
    @Test fun redirectTargetSafety() {
        val h = mapOf("Authorization" to "Bearer secret", "Accept" to "x")
        val same = AiHttp.redirectTarget("https://api.example.com/v1/chat", "/v2/chat", h)!!
        assertEquals("https://api.example.com/v2/chat", same.first)
        assertEquals("Bearer secret", same.second["Authorization"])
        val cross = AiHttp.redirectTarget("https://api.example.com/v1", "https://other.example.net/v1", h)!!
        assertFalse(cross.second.containsKey("Authorization")) // key never leaks cross-origin
        assertNull(AiHttp.redirectTarget("https://api.example.com/v1", "http://api.example.com/v1", h))
        assertTrue(AiHttp.redirectTarget("http://localhost:11434/v1", "http://localhost:11434/v2", h) != null)
    }
}
