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
        SocketProtectorRegistry.protectOrThrow(Socket()) // VPN off: direct, no error
        SocketProtectorRegistry.register { false }
        val e = assertThrows(AiNetException::class.java) { SocketProtectorRegistry.protectOrThrow(Socket()) }
        assertEquals(AiErrorKind.VpnBypass, e.kind)
        SocketProtectorRegistry.register { true }
        SocketProtectorRegistry.protectOrThrow(Socket())
        SocketProtectorRegistry.unregister()
    }
    @Test fun httpClassify() {
        assertEquals(AiErrorKind.Auth, classifyHttp(401))
        assertEquals(AiErrorKind.RateLimit, classifyHttp(429))
        assertEquals(AiErrorKind.Server, classifyHttp(503))
    }
}
