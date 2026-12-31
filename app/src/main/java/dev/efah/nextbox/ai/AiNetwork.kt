package dev.efah.nextbox.ai

import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** E1: AI traffic isolation. No VPN-core behaviour change: VpnBoxService only
 * registers its existing VpnService.protect() here (see bg/Services.kt). */
object SocketProtectorRegistry {
    /** One VpnService instance's registration. The token stops a stale
     *  instance's onDestroy from clearing a newer instance's protector. */
    class Entry(val protect: (Socket) -> Boolean, val tunActive: () -> Boolean)
    private val entry = AtomicReference<Entry?>(null)
    /** True only while a TUN interface actually exists (not merely while
     *  the service object lives: before establish / after stop there is
     *  no VPN route to bypass, and protect() on such a service is false). */
    val vpnRunning: Boolean get() = entry.get()?.let { runCatching { it.tunActive() }.getOrDefault(false) } == true
    fun register(p: (Socket) -> Boolean, tunActive: () -> Boolean = { true }): Entry =
        Entry(p, tunActive).also { entry.set(it) }
    fun unregister(token: Entry? = null) {
        if (token == null) entry.set(null) else entry.compareAndSet(token, null)
    }
    /** VPN on + protect fails -> explicit error, never silent reroute.
     *  VPN off (no TUN) -> plain direct socket.
     *
     *  The socket MUST be bound before protect(): a fresh Socket() has no
     *  fd allocated yet (fd == -1), and VpnService.protect(socket) reads
     *  that fd, so protect on an unbound socket returns false on device.
     *  Binding to the wildcard of the target's family allocates the fd
     *  without pinning a route; connect() then picks the real source. */
    fun protectOrThrow(socket: Socket, target: InetAddress? = null) {
        val e = entry.get() ?: return
        if (!runCatching { e.tunActive() }.getOrDefault(false)) return
        if (!socket.isBound) {
            val wildcard = if (target is java.net.Inet6Address) InetAddress.getByAddress(ByteArray(16))
                else InetAddress.getByAddress(ByteArray(4))
            try { socket.bind(InetSocketAddress(wildcard, 0)) }
            catch (ex: Exception) {
                throw AiNetException(AiErrorKind.Network, "绑定 socket 失败：${ex.message}", ex)
            }
        }
        // A reload re-establishes the TUN; protect can transiently fail in
        // that gap. Retry briefly on the same (now valid-fd) socket, then
        // fail explicitly rather than rerouting through the VPN.
        repeat(3) { attempt ->
            if (runCatching { e.protect(socket) }.getOrDefault(false)) return
            if (attempt < 2) runCatching { Thread.sleep(250) }
        }
        throw AiNetException(AiErrorKind.VpnBypass, "VPN 绕过失败：protect 返回 false")
    }
}

enum class AiErrorKind { VpnBypass, Dns, Timeout, Network, Auth, NotFound, RateLimit, Server, Unknown }
class AiNetException(val kind: AiErrorKind, message: String, cause: Throwable? = null) : Exception(message, cause)

fun classifyHttp(code: Int): AiErrorKind = when (code) {
    401, 403 -> AiErrorKind.Auth; 404 -> AiErrorKind.NotFound; 429 -> AiErrorKind.RateLimit
    in 500..599 -> AiErrorKind.Server; else -> AiErrorKind.Unknown
}

/** RFC 8484 DoH wire format (pure, unit-tested). */
object DnsWire {
    fun buildQuery(host: String, type: Int, id: Int = 0x4d42): ByteArray {
        val out = ByteArrayOutputStream()
        fun u16(v: Int) { out.write(v shr 8); out.write(v) }
        u16(id); u16(0x0100); u16(1); u16(0); u16(0); u16(0)
        host.trim('.').split('.').forEach { val b = it.toByteArray(); out.write(b.size); out.write(b) }
        out.write(0); u16(type); u16(1)
        return out.toByteArray()
    }
    /** Returns A(1)/AAAA(28) addresses; throws Dns on SERVFAIL/empty/truncated. */
    fun parseAnswers(msg: ByteArray, wantType: Int): List<InetAddress> {
        if (msg.size < 12) throw AiNetException(AiErrorKind.Dns, "DNS 响应过短")
        fun u16(o: Int) = ((msg[o].toInt() and 0xff) shl 8) or (msg[o + 1].toInt() and 0xff)
        val rcode = msg[3].toInt() and 0x0f
        if (rcode != 0) throw AiNetException(AiErrorKind.Dns, "DNS 解析失败 rcode=$rcode")
        var off = 12
        fun skipName() {
            while (true) {
                if (off >= msg.size) throw AiNetException(AiErrorKind.Dns, "DNS 响应截断")
                val len = msg[off].toInt() and 0xff
                if (len == 0) { off++; return }
                if (len and 0xc0 == 0xc0) { off += 2; return }
                off += 1 + len
            }
        }
        repeat(u16(4)) { skipName(); off += 4 }
        val result = mutableListOf<InetAddress>()
        repeat(u16(6)) {
            skipName()
            if (off + 10 > msg.size) throw AiNetException(AiErrorKind.Dns, "DNS 响应截断")
            val type = u16(off); val rdlen = u16(off + 8); off += 10
            if (off + rdlen > msg.size) throw AiNetException(AiErrorKind.Dns, "DNS 响应截断")
            if (type == wantType && (rdlen == 4 || rdlen == 16))
                result += InetAddress.getByAddress(msg.copyOfRange(off, off + rdlen))
            off += rdlen
        }
        return result
    }
}

/** Independent DNS: DoH to an IP-literal endpoint over a protected socket,
 * so resolution never uses the VPN's DNS. No system-DNS fallback. */
object DohResolver {
    // Cloudflare DoH, IP literal (no bootstrap resolution), SNI/cert host = cloudflare-dns.com
    private val endpoints = listOf("1.1.1.1" to "cloudflare-dns.com", "2606:4700:4700::1111" to "cloudflare-dns.com")
    fun resolve(host: String): List<InetAddress> {
        if (host.matches(Regex("[0-9.]+")) || host.contains(':'))
            return listOf(InetAddress.getByName(host))
        var last: Throwable? = null
        for ((ip, sni) in endpoints) {
            try {
                val addrs = mutableListOf<InetAddress>()
                for (type in listOf(1, 28)) { // A + AAAA: IPv4/IPv6 both
                    runCatching { query(ip, sni, host, type) }
                        .onSuccess { addrs += it }.onFailure { last = it }
                }
                if (addrs.isNotEmpty()) return addrs
            } catch (e: Throwable) { last = e }
        }
        // protect failure during DoH keeps its VpnBypass class, not Dns
        (last as? AiNetException)?.takeIf { it.kind == AiErrorKind.VpnBypass }?.let { throw it }
        throw AiNetException(AiErrorKind.Dns, "DNS 解析失败（DoH）：${AiRedact.redact(last?.message ?: "无记录")}", last)
    }
    private fun query(ip: String, sni: String, host: String, type: Int): List<InetAddress> {
        val body = DnsWire.buildQuery(host, type)
        val resp = AiHttp.rawPost("https://$sni/dns-query", body, "application/dns-message",
            mapOf("Accept" to "application/dns-message"), presetIp = InetAddress.getByName(ip))
        if (resp.code != 200) throw AiNetException(AiErrorKind.Dns, "DoH HTTP ${resp.code}")
        return DnsWire.parseAnswers(resp.body, type)
    }
}

data class AiResponse(val code: Int, val body: ByteArray)

/** Minimal HTTP/1.1 over protected sockets. TLS SNI + hostname verification
 * always use the original host name, never the resolved IP. */
object AiHttp {
    private const val TIMEOUT_MS = 120_000 // streaming: gap between tokens can be long

    private fun connect(host: String, port: Int, tls: Boolean, presetIp: InetAddress?): Socket {
        val addrs = if (presetIp != null) listOf(presetIp) else DohResolver.resolve(host)
        var last: Throwable? = null
        for (addr in addrs) { // try each family/address in order
            val raw = Socket()
            try {
                SocketProtectorRegistry.protectOrThrow(raw, addr) // bind (allocates fd) + protect, before connect
                raw.connect(InetSocketAddress(addr, port), 10_000)
                raw.soTimeout = TIMEOUT_MS
                if (!tls) return raw
                val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                    .createSocket(raw, host, port, true) as SSLSocket
                ssl.sslParameters = SSLParameters().apply {
                    serverNames = listOf(SNIHostName(host)); endpointIdentificationAlgorithm = "HTTPS"
                }
                ssl.startHandshake()
                return ssl
            } catch (e: AiNetException) { runCatching { raw.close() }; if (e.kind == AiErrorKind.VpnBypass) throw e; last = e } // bypass: explicit, no reroute; other families may still work
            catch (e: Throwable) { runCatching { raw.close() }; last = e }
        }
        val kind = if (last is java.net.SocketTimeoutException) AiErrorKind.Timeout else AiErrorKind.Network
        throw AiNetException(kind, "连接失败：${AiRedact.redact(last?.message ?: "")}", last)
    }

    fun rawPost(url: String, body: ByteArray, contentType: String,
                headers: Map<String, String> = emptyMap(), presetIp: InetAddress? = null): AiResponse {
        val lines = mutableListOf<String>(); var code = 0; val buf = ByteArrayOutputStream()
        postStreaming(url, body, contentType, headers, presetIp,
            onCode = { code = it }, onLine = { lines += it }, rawBody = buf)
        return AiResponse(code, if (buf.size() > 0) buf.toByteArray()
            else lines.joinToString("\n").toByteArray())
    }

    /** Streams response lines (SSE). Chunked + content-length handled. */
    fun postStreaming(url: String, body: ByteArray, contentType: String,
                      headers: Map<String, String> = emptyMap(), presetIp: InetAddress? = null,
                      onCode: (Int) -> Unit = {}, onLine: (String) -> Unit,
                      rawBody: ByteArrayOutputStream? = null) {
        val uri = URI(url)
        val tls = uri.scheme == "https"
        val port = if (uri.port > 0) uri.port else if (tls) 443 else 80
        val path = (uri.rawPath.ifEmpty { "/" }) + (uri.rawQuery?.let { "?$it" } ?: "")
        connect(uri.host, port, tls, presetIp).use { socket ->
            val out = socket.getOutputStream()
            val head = buildString {
                append("POST $path HTTP/1.1\r\nHost: ${uri.host}\r\n")
                append("Content-Type: $contentType\r\nContent-Length: ${body.size}\r\n")
                append("Accept: text/event-stream, application/json\r\nConnection: close\r\n")
                headers.forEach { (k, v) -> append("$k: $v\r\n") }
                append("\r\n")
            }
            out.write(head.toByteArray()); out.write(body); out.flush()
            val input = socket.getInputStream()
            // headers bytewise so binary (DoH) bodies are not consumed by a text reader
            fun readLineBytes(): String {
                val b = ByteArrayOutputStream()
                while (true) { val c = input.read(); if (c < 0 || c == '\n'.code) break; if (c != '\r'.code) b.write(c) }
                return b.toString(Charsets.UTF_8.name())
            }
            val status = readLineBytes().ifEmpty { throw AiNetException(AiErrorKind.Network, "无响应") }
            val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
            onCode(code)
            var chunked = false; var length = -1L
            while (true) {
                val line = readLineBytes(); if (line.isEmpty()) break
                val lower = line.lowercase()
                if (lower.startsWith("transfer-encoding:") && lower.contains("chunked")) chunked = true
                if (lower.startsWith("content-length:")) length = lower.substringAfter(':').trim().toLongOrNull() ?: -1
            }
            if (rawBody != null) {
                if (chunked) {
                    while (true) {
                        val size = readLineBytes().trim().substringBefore(';').toIntOrNull(16) ?: break
                        if (size == 0) break
                        var remain = size; val tmp = ByteArray(8192)
                        while (remain > 0) { val n = input.read(tmp, 0, minOf(tmp.size, remain)); if (n < 0) break; rawBody.write(tmp, 0, n); remain -= n }
                        readLineBytes()
                    }
                } else {
                    val tmp = ByteArray(8192); var remain = if (length >= 0) length else Long.MAX_VALUE
                    while (remain > 0) { val n = input.read(tmp, 0, minOf(tmp.size.toLong(), remain).toInt()); if (n < 0) break; rawBody.write(tmp, 0, n); remain -= n }
                }
                return
            }
            if (chunked) HttpChunked.readLines(input, onLine) else {
                val reader = BufferedReader(InputStreamReader(input, Charsets.UTF_8))
                while (true) { val line = reader.readLine() ?: break; onLine(line) }
            }
        }
    }

}

/** HTTP chunked transfer decoding at the BYTE level.
 * Chunk sizes count bytes; decoding to chars first (the old bug) over-reads
 * past each chunk whenever text is multi-byte UTF-8 (e.g. Chinese), eating
 * the next chunk header and truncating the stream mid-sentence.
 * Lines split on the \n byte, which never occurs inside a UTF-8 sequence. */
object HttpChunked {
    fun readLines(input: InputStream, onLine: (String) -> Unit) {
        fun readAsciiLine(): String? {
            val b = ByteArrayOutputStream()
            while (true) {
                val c = input.read()
                if (c < 0) return if (b.size() == 0) null else b.toString(Charsets.UTF_8.name())
                if (c == '\n'.code) break
                if (c != '\r'.code) b.write(c)
            }
            return b.toString(Charsets.UTF_8.name())
        }
        val pending = ByteArrayOutputStream()
        fun drainLines() {
            val bytes = pending.toByteArray(); var start = 0
            for (i in bytes.indices) if (bytes[i] == '\n'.code.toByte()) {
                onLine(String(bytes, start, i - start, Charsets.UTF_8).trimEnd('\r')); start = i + 1
            }
            pending.reset(); if (start < bytes.size) pending.write(bytes, start, bytes.size - start)
        }
        while (true) {
            val sizeLine = readAsciiLine() ?: break
            val size = sizeLine.trim().substringBefore(';').toIntOrNull(16) ?: break
            if (size == 0) { while (true) { val t = readAsciiLine(); if (t.isNullOrEmpty()) break }; break }
            var remain = size; val buf = ByteArray(8192)
            while (remain > 0) {
                val n = input.read(buf, 0, minOf(buf.size, remain))
                if (n < 0) { drainLines(); return }
                pending.write(buf, 0, n); remain -= n; drainLines()
            }
            readAsciiLine() // chunk trailing CRLF
        }
        drainLines()
        if (pending.size() > 0) onLine(pending.toString(Charsets.UTF_8.name()))
    }
}
