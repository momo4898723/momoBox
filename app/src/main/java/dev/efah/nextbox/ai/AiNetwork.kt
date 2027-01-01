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

/** Auto route (user rule: domestic direct, foreign via proxy):
 * try protected direct first; on timeout/blocked/DNS failure before any
 * HTTP response, retry unprotected so traffic goes through the TUN/proxy
 * with system DNS (fake-ip handled by the core). Never retry after a
 * response started (would duplicate content/billing). */
enum class AiRoute(val label: String) { Direct("直连"), Proxy("走代理") }

/** Request-level result: route shown in UI comes from THIS request only. */
data class AiRequestResult(val requestId: Long, val selected: AiRoute,
    val actual: AiRoute, val fellBack: Boolean, val outcome: String)

/** P0 cancel bridge: coroutine cancellation cannot interrupt blocking socket
 * IO, so each request registers its sockets; cancel() closes exactly those
 * (old request can never close a new request's sockets: separate instances).
 * Child contexts (DNS race) are cancelled with the parent. */
class AiRequestContext {
    val id: Long = ids.incrementAndGet()
    @Volatile var cancelled = false; private set
    private val sockets = java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>()
    private val children = java.util.concurrent.ConcurrentHashMap.newKeySet<AiRequestContext>()
    fun child(): AiRequestContext = AiRequestContext().also {
        children += it; if (cancelled) it.cancel() }
    fun register(socket: Socket): Socket {
        sockets += socket
        if (cancelled) { runCatching { socket.close() }; throw java.util.concurrent.CancellationException("已取消") }
        return socket
    }
    fun unregister(socket: Socket) { sockets -= socket }
    fun checkCancelled() { if (cancelled) throw java.util.concurrent.CancellationException("已取消") }
    fun cancel() {
        cancelled = true
        sockets.forEach { runCatching { it.close() } }
        children.forEach { it.cancel() }
    }
    companion object { private val ids = java.util.concurrent.atomic.AtomicLong(0) }
}
fun shouldFallback(kind: AiErrorKind, gotCode: Boolean, gotLine: Boolean, vpnRunning: Boolean) =
    vpnRunning && !gotCode && !gotLine &&
        kind in setOf(AiErrorKind.Timeout, AiErrorKind.Network, AiErrorKind.Dns, AiErrorKind.VpnBypass)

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

/** Independent DNS over protected sockets, so resolution never uses the
 * VPN's DNS and never returns VPN fake-ip answers. System DNS
 * (InetAddress.getAllByName) is deliberately NOT a fallback: with the TUN
 * up it is hijacked by the VPN core, leaking the hostname into the proxy
 * path and possibly returning fake-ip.
 *
 * China reality (device: Cloudflare 1.1.1.1/1.0.0.1 direct timed out):
 * race several DoH providers in parallel -- Cloudflare, Google, Quad9,
 * AliDNS, Tencent -- first answer wins, so one blocked provider costs
 * nothing. If every DoH fails, fall back to plain DNS over TCP/53 to
 * the same public resolvers, still on a protected socket (isolation
 * preserved; only encryption is lost, and only as last resort).
 * A first, AAAA only if A has no records; IPv6 DoH endpoint last. */
object DohResolver {
    internal data class Endpoint(val ip: String, val sni: String, val path: String = "/dns-query")
    internal val v4Endpoints = listOf(
        Endpoint("223.5.5.5", "dns.alidns.com"),      // AliDNS (China-reachable)
        Endpoint("119.29.29.29", "doh.pub"),          // Tencent (China-reachable)
        Endpoint("1.1.1.1", "cloudflare-dns.com"),
        Endpoint("1.0.0.1", "cloudflare-dns.com"),
        Endpoint("8.8.8.8", "dns.google"),
        Endpoint("9.9.9.9", "dns.quad9.net"),
    )
    private val v6Endpoints = listOf(Endpoint("2606:4700:4700::1111", "cloudflare-dns.com"))
    private val plainDnsIps = listOf("223.5.5.5", "119.29.29.29", "8.8.8.8", "9.9.9.9", "1.1.1.1")
    private const val CONNECT_MS = 4_000
    private const val READ_MS = 6_000
    private val cache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<InetAddress>>>()

    fun resolve(host: String, request: AiRequestContext? = null): List<InetAddress> {
        if (host.matches(Regex("[0-9.]+")) || host.contains(':'))
            return listOf(InetAddress.getByName(host))
        cache[host]?.let { (at, addrs) ->
            if (System.currentTimeMillis() - at < 300_000) return addrs
        }
        var firstFailure: Throwable? = null
        fun attempt(tasks: List<(AiRequestContext?) -> List<InetAddress>>): List<InetAddress>? {
            val (addrs, err) = race(tasks, request)
            if (addrs.isNotEmpty()) { if (cache.size > 128) cache.clear(); cache[host] = System.currentTimeMillis() to addrs; return addrs }
            if (firstFailure == null) firstFailure = err
            (err as? AiNetException)?.takeIf { it.kind == AiErrorKind.VpnBypass }?.let { throw it }
            return null
        }
        for (type in listOf(1, 28))
            attempt(v4Endpoints.map { ep -> { ctx: AiRequestContext? -> query(ep, host, type, ctx) } })?.let { return it }
        // All DoH blocked: plain DNS/TCP53, still protected (no VPN DNS).
        for (type in listOf(1, 28))
            attempt(plainDnsIps.map { ip -> { ctx: AiRequestContext? -> plainQuery(ip, host, type, ctx) } })?.let { return it }
        for (type in listOf(1, 28))
            attempt(v6Endpoints.map { ep -> { ctx: AiRequestContext? -> query(ep, host, type, ctx) } })?.let { return it }
        throw AiNetException(AiErrorKind.Dns,
            "DNS 解析失败（DoH/53 均不可达）：${AiRedact.redact(firstFailure?.message ?: "无记录")}", firstFailure)
    }

    /** Parallel race; first non-empty success wins. All-empty = NODATA.
     *  Otherwise first failure, preferring VpnBypass (never masked). */
    internal fun race(tasks: List<(AiRequestContext?) -> List<InetAddress>>,
                      parent: AiRequestContext? = null): Pair<List<InetAddress>, Throwable?> {
        // child context: when a winner returns, closing loser sockets frees
        // their threads immediately instead of lingering to timeout.
        val ctx = parent?.child() ?: AiRequestContext()
        try { return raceInner(tasks, ctx) } finally { ctx.cancel() }
    }
    private fun raceInner(tasks: List<(AiRequestContext?) -> List<InetAddress>>,
                          ctx: AiRequestContext): Pair<List<InetAddress>, Throwable?> {
        if (tasks.size == 1) return try { tasks[0](ctx) to null } catch (e: Throwable) { emptyList<InetAddress>() to e }
        val queue = java.util.concurrent.LinkedBlockingQueue<Pair<List<InetAddress>?, Throwable?>>()
        tasks.forEach { task ->
            Thread { queue.put(try { task(ctx) to null } catch (e: Throwable) { null to e }) }
                .apply { isDaemon = true; start() }
        }
        var failure: Throwable? = null; var sawEmpty = false
        val deadline = System.currentTimeMillis() + CONNECT_MS + READ_MS + 1_500
        repeat(tasks.size) {
            val wait = deadline - System.currentTimeMillis()
            val (addrs, err) = (if (wait > 0) queue.poll(wait, java.util.concurrent.TimeUnit.MILLISECONDS) else null)
                ?: return emptyList<InetAddress>() to (failure ?: AiNetException(AiErrorKind.Timeout, "DoH 超时"))
            if (!addrs.isNullOrEmpty()) return addrs to null
            if (addrs != null) sawEmpty = true
            if (err != null && (failure == null ||
                (err as? AiNetException)?.kind == AiErrorKind.VpnBypass)) failure = err
        }
        return emptyList<InetAddress>() to if (sawEmpty && failure == null) null else failure
    }

    private fun query(ep: Endpoint, host: String, type: Int, request: AiRequestContext? = null): List<InetAddress> {
        val resp = AiHttp.rawPost("https://${ep.sni}${ep.path}", DnsWire.buildQuery(host, type),
            "application/dns-message", mapOf("Accept" to "application/dns-message"),
            presetIp = InetAddress.getByName(ep.ip),
            connectTimeoutMs = CONNECT_MS, readTimeoutMs = READ_MS, request = request)
        if (resp.code != 200) throw AiNetException(AiErrorKind.Dns, "DoH(${ep.sni}) HTTP ${resp.code}")
        return DnsWire.parseAnswers(resp.body, type)
    }

    /** Plain DNS over TCP/53 on a protected socket (length-prefixed wire). */
    private fun plainQuery(ip: String, host: String, type: Int, request: AiRequestContext? = null): List<InetAddress> {
        val addr = InetAddress.getByName(ip)
        val query = DnsWire.buildQuery(host, type)
        Socket().use { socket ->
            request?.register(socket)
            try { SocketProtectorRegistry.protectOrThrow(socket, addr)
            socket.connect(InetSocketAddress(addr, 53), CONNECT_MS)
            socket.soTimeout = READ_MS
            val out = socket.getOutputStream()
            out.write(query.size shr 8); out.write(query.size); out.write(query); out.flush()
            val input = socket.getInputStream()
            fun readFully(n: Int): ByteArray {
                val buf = ByteArray(n); var off = 0
                while (off < n) { val r = input.read(buf, off, n - off); if (r < 0) throw AiNetException(AiErrorKind.Dns, "DNS/53 响应截断"); off += r }
                return buf
            }
            val lenBytes = readFully(2)
            val len = ((lenBytes[0].toInt() and 0xff) shl 8) or (lenBytes[1].toInt() and 0xff)
            return DnsWire.parseAnswers(readFully(len), type)
            } finally { request?.unregister(socket) }
        }
    }
}

data class AiResponse(val code: Int, val body: ByteArray)

/** Minimal HTTP/1.1 over protected sockets. TLS SNI + hostname verification
 * always use the original host name, never the resolved IP. */
object AiHttp {
    private const val TIMEOUT_MS = 120_000 // streaming: gap between tokens can be long

    /** IPv4 first: many networks have no IPv6 route (ENETUNREACH); never
     *  let a v6 address delay or mask a working v4 one. */
    internal fun v4First(addrs: List<InetAddress>): List<InetAddress> =
        addrs.sortedBy { if (it is java.net.Inet6Address) 1 else 0 }

    private fun connect(host: String, port: Int, tls: Boolean, presetIp: InetAddress?,
                        connectTimeoutMs: Int = 5_000, readTimeoutMs: Int = TIMEOUT_MS,
                        route: AiRoute = AiRoute.Direct, request: AiRequestContext? = null): Socket {
        val addrs = when {
            presetIp != null -> listOf(presetIp)
            route == AiRoute.Proxy -> v4First(InetAddress.getAllByName(host).toList()) // system DNS via TUN
            else -> v4First(DohResolver.resolve(host, request))
        }
        var last: Throwable? = null
        for (addr in addrs) { // fall back across families on unreachable/timeout
            val raw = Socket(); request?.register(raw)
            try {
                if (route == AiRoute.Direct) SocketProtectorRegistry.protectOrThrow(raw, addr) // bind+protect; proxy route deliberately unprotected (TUN)
                raw.connect(InetSocketAddress(addr, port), connectTimeoutMs)
                raw.soTimeout = readTimeoutMs
                if (!tls) return raw
                val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                    .createSocket(raw, host, port, true) as SSLSocket
                ssl.sslParameters = SSLParameters().apply {
                    serverNames = listOf(SNIHostName(host)); endpointIdentificationAlgorithm = "HTTPS"
                }
                ssl.startHandshake()
                return ssl
            } catch (e: AiNetException) { request?.unregister(raw); runCatching { raw.close() }; if (e.kind == AiErrorKind.VpnBypass) throw e; last = e } // bypass: explicit, no reroute; other families may still work
            catch (e: java.util.concurrent.CancellationException) { request?.unregister(raw); runCatching { raw.close() }; throw e }
            catch (e: Throwable) { request?.unregister(raw); runCatching { raw.close() }; last = e }
        }
        val kind = if (last is java.net.SocketTimeoutException) AiErrorKind.Timeout else AiErrorKind.Network
        throw AiNetException(kind, "连接失败：${AiRedact.redact(last?.message ?: "")}", last)
    }

    fun rawPost(url: String, body: ByteArray, contentType: String,
                headers: Map<String, String> = emptyMap(), presetIp: InetAddress? = null,
                connectTimeoutMs: Int = 5_000, readTimeoutMs: Int = TIMEOUT_MS,
                request: AiRequestContext? = null): AiResponse {
        val lines = mutableListOf<String>(); var code = 0; val buf = ByteArrayOutputStream()
        postStreaming(url, body, contentType, headers, presetIp,
            onCode = { code = it }, onLine = { lines += it }, rawBody = buf,
            connectTimeoutMs = connectTimeoutMs, readTimeoutMs = readTimeoutMs, request = request)
        return AiResponse(code, if (buf.size() > 0) buf.toByteArray()
            else lines.joinToString("\n").toByteArray())
    }

    /** Redirect target: https only (loopback http ok), Authorization stripped
     * when host changes so the key never leaks to another origin. */
    internal fun redirectTarget(current: String, location: String,
                                headers: Map<String, String>): Pair<String, Map<String, String>>? {
        val target = runCatching { URI(current).resolve(location.trim()) }.getOrNull() ?: return null
        val host = target.host ?: return null
        val loopback = host == "localhost" || host == "127.0.0.1" || host == "::1"
        if (target.scheme != "https" && !(target.scheme == "http" && loopback)) return null
        val sameHost = host.equals(URI(current).host, ignoreCase = true)
        return target.toString() to if (sameHost) headers
            else headers.filterKeys { !it.equals("Authorization", true) }
    }

    /** Streams response lines (SSE). Chunked + content-length handled.
     * Follows up to 3 redirects (301/302/307/308, method preserved: API
     * endpoints move, they do not become GET). */
    fun postStreaming(url: String, body: ByteArray, contentType: String,
                      headers: Map<String, String> = emptyMap(), presetIp: InetAddress? = null,
                      onCode: (Int) -> Unit = {}, onLine: (String) -> Unit,
                      rawBody: ByteArrayOutputStream? = null,
                      connectTimeoutMs: Int = 5_000, readTimeoutMs: Int = TIMEOUT_MS,
                      route: AiRoute = AiRoute.Direct, request: AiRequestContext? = null) {
        var currentUrl = url; var currentHeaders = headers; var preset = presetIp
        repeat(4) { hop ->
            request?.checkCancelled()
            val uri = URI(currentUrl)
            val tls = uri.scheme == "https"
            val port = if (uri.port > 0) uri.port else if (tls) 443 else 80
            val path = (uri.rawPath.ifEmpty { "/" }) + (uri.rawQuery?.let { "?$it" } ?: "")
            var redirect: Pair<String, Map<String, String>>? = null
            val socket = connect(uri.host, port, tls, preset, connectTimeoutMs, readTimeoutMs, route, request)
            try {
                val out = socket.getOutputStream()
                val head = buildString {
                    append("POST $path HTTP/1.1\r\nHost: ${uri.host}\r\n")
                    append("Content-Type: $contentType\r\nContent-Length: ${body.size}\r\n")
                    append("Accept: text/event-stream, application/json\r\nConnection: close\r\n")
                    currentHeaders.forEach { (k, v) -> append("$k: $v\r\n") }
                    append("\r\n")
                }
                out.write(head.toByteArray()); out.write(body); out.flush()
                val input = socket.getInputStream()
                fun readLineBytes(): String {
                    val b = ByteArrayOutputStream()
                    while (true) { val c = input.read(); if (c < 0 || c == '\n'.code) break; if (c != '\r'.code) b.write(c) }
                    return b.toString(Charsets.UTF_8.name())
                }
                val status = readLineBytes().ifEmpty { throw AiNetException(AiErrorKind.Network, "无响应") }
                val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
                var chunked = false; var length = -1L; var location: String? = null
                while (true) {
                    val line = readLineBytes(); if (line.isEmpty()) break
                    val lower = line.lowercase()
                    if (lower.startsWith("transfer-encoding:") && lower.contains("chunked")) chunked = true
                    if (lower.startsWith("content-length:")) length = lower.substringAfter(':').trim().toLongOrNull() ?: -1
                    if (lower.startsWith("location:")) location = line.substringAfter(':').trim()
                }
                if (code in setOf(301, 302, 307, 308) && location != null && hop < 3) {
                    redirect = redirectTarget(currentUrl, location, currentHeaders)
                        ?: throw AiNetException(AiErrorKind.Network, "重定向目标不安全（非 https），已拒绝")
                } else {
                    onCode(code)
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
                    } else if (chunked) HttpChunked.readLines(input, onLine) else {
                        val reader = BufferedReader(InputStreamReader(input, Charsets.UTF_8))
                        while (true) { val line = reader.readLine() ?: break; onLine(line) }
                    }
                    return
                }
            } catch (e: java.io.IOException) {
                if (request?.cancelled == true) throw java.util.concurrent.CancellationException("已取消")
                throw e
            } finally {
                request?.unregister(socket); runCatching { socket.close() }
            }
            val (next, nextHeaders) = redirect ?: return
            currentUrl = next; currentHeaders = nextHeaders; preset = null
        }
    }

    /** Direct first, proxy fallback on pre-response network failure.
     * Returns this request's own route result (no global state). */
    fun postStreamingAuto(url: String, body: ByteArray, contentType: String,
                          headers: Map<String, String> = emptyMap(),
                          onCode: (Int) -> Unit = {}, onLine: (String) -> Unit,
                          request: AiRequestContext = AiRequestContext(),
                          readTimeoutMs: Int = TIMEOUT_MS,
                          routePreference: String = "auto"): AiRequestResult {
        if (routePreference == "proxy") {
            if (!SocketProtectorRegistry.vpnRunning)
                throw AiNetException(AiErrorKind.VpnBypass, "线路偏好为走代理，但 VPN 未连接")
            postStreaming(url, body, contentType, headers, onCode = onCode, onLine = onLine,
                readTimeoutMs = readTimeoutMs, route = AiRoute.Proxy, request = request)
            return AiRequestResult(request.id, AiRoute.Proxy, AiRoute.Proxy, false, "ok")
        }
        var gotCode = false; var gotLine = false
        try {
            postStreaming(url, body, contentType, headers,
                onCode = { gotCode = true; onCode(it) },
                onLine = { gotLine = true; onLine(it) }, readTimeoutMs = readTimeoutMs,
                route = AiRoute.Direct, request = request)
            return AiRequestResult(request.id, AiRoute.Direct, AiRoute.Direct, false, "ok")
        } catch (e: AiNetException) {
            if (routePreference == "direct" ||
                !shouldFallback(e.kind, gotCode, gotLine, SocketProtectorRegistry.vpnRunning)) throw e
            try {
                postStreaming(url, body, contentType, headers, onCode = onCode, onLine = onLine,
                    readTimeoutMs = readTimeoutMs, route = AiRoute.Proxy, request = request)
                return AiRequestResult(request.id, AiRoute.Direct, AiRoute.Proxy, true, "ok")
            } catch (e2: AiNetException) {
                throw AiNetException(e2.kind,
                    "直连失败（${e.kind}：${e.message}）；走代理也失败：${e2.message}", e2)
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
