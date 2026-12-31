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
    @Test fun httpClassify() {
        assertEquals(AiErrorKind.Auth, classifyHttp(401))
        assertEquals(AiErrorKind.RateLimit, classifyHttp(429))
        assertEquals(AiErrorKind.Server, classifyHttp(503))
    }
}
