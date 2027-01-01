package dev.efah.nextbox.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

data class ChatMsg(val role: String, val content: String)

/** OpenAI-compatible adapter (official gateway + BYOK share it; Gemini via
 * its OpenAI-compat endpoint template). capabilities() reserves native paths. */
object AiClient {
    /** Generic provider error: raw body is never included (it may echo keys). */
    fun providerError(code: Int) = "服务商返回 HTTP $code（${classifyHttp(code)}），请检查 Base URL/模型/Key"
    fun capabilities() = mapOf("streaming" to true, "tools" to false, "jsonMode" to false, "vision" to false)

    /** HTTPS only (http would send the API key in cleartext); loopback http
     * allowed for local model servers. */
    fun isSafeBaseUrl(base: String): Boolean {
        val b = base.trim().lowercase()
        if (b.startsWith("https://")) return true
        return Regex("""^http://(localhost|127\.0\.0\.1|\[::1\])(:\d+)?(/.*)?$""").matches(b)
    }

    private fun endpoint(base: String): String {
        if (!isSafeBaseUrl(base)) throw AiNetException(AiErrorKind.Network,
            "Base URL 必须使用 https://（http 会明文发送 API Key，仅本机 localhost 例外）")
        return base.trim().trimEnd('/') + "/chat/completions"
    }

    private fun payload(model: String, messages: List<ChatMsg>, stream: Boolean) = buildJsonObject {
        put("model", model); put("stream", stream); put("max_tokens", 4096)
        put("messages", buildJsonArray { messages.forEach { m ->
            add(buildJsonObject { put("role", m.role); put("content", m.content) }) } })
    }.toString().toByteArray(Charsets.UTF_8)

    /** Cap context: keep system + most recent messages within limits. */
    fun limitHistory(messages: List<ChatMsg>, maxMsgs: Int = 40, maxChars: Int = 60_000): List<ChatMsg> {
        val system = messages.filter { it.role == "system" }
        val rest = messages.filter { it.role != "system" }.takeLast(maxMsgs)
        val kept = ArrayDeque<ChatMsg>(); var chars = system.sumOf { it.content.length }
        for (m in rest.asReversed()) {
            if (kept.isNotEmpty() && chars + m.content.length > maxChars) break
            kept.addFirst(m); chars += m.content.length
        }
        return system + kept
    }

    private fun contentText(el: JsonElement?): String? = when (el) {
        is JsonPrimitive -> el.content
        is kotlinx.serialization.json.JsonArray -> el.joinToString("") { part ->
            when (part) {
                is JsonPrimitive -> part.content
                else -> part.jsonObject["text"]?.let { contentText(it) }
                    ?: part.jsonObject["content"]?.let { contentText(it) } ?: ""
            }
        }.ifEmpty { null }
        else -> null
    }

    /** One SSE data payload -> content delta, or null (keep-alive/[DONE]/
     * usage/finish). Handles string AND array delta.content shapes. */
    fun parseSseDelta(line: String): String? {
        val data = line.trim().removePrefix("data:").trim()
        if (data.isEmpty() || data == "[DONE]") return null
        return runCatching {
            val choice = Json.parseToJsonElement(data).jsonObject["choices"]?.jsonArray
                ?.firstOrNull()?.jsonObject ?: return null
            val text = contentText(choice["delta"]?.jsonObject?.get("content"))
                ?: contentText(choice["message"]?.jsonObject?.get("content"))
                ?: contentText(choice["text"])
            text?.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    /** SSE event assembler: multi-line data: fields join with \n, blank
     * line dispatches, comments/empty events ignored. */
    class SseParser {
        private val data = StringBuilder()
        fun feed(line: String): String? {
            val l = line.trimEnd('\r')
            if (l.isEmpty()) return flush()
            if (l.startsWith(":")) return null
            if (l.startsWith("data:")) {
                if (data.isNotEmpty()) data.append('\n')
                data.append(l.removePrefix("data:").removePrefix(" "))
            }
            return null
        }
        fun flush(): String? {
            if (data.isEmpty()) return null
            val payload = data.toString(); data.setLength(0)
            return parseSseDelta(payload)
        }
    }

    /** SSE streaming; emits content deltas. Errors classified, never rerouted. */
    fun chatStream(baseUrl: String, apiKey: String, model: String, messages: List<ChatMsg>,
                   request: AiRequestContext = AiRequestContext(),
                   timeoutSec: Int = 120, routePreference: String = "auto",
                   onRoute: (AiRequestResult) -> Unit = {}): Flow<String> = channelFlow {
        var code = 0; var emitted = 0
        // cancel bridge: coroutine cancel -> close this request's sockets,
        // unblocking the IO thread immediately (not after 120s read timeout)
        val handle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause is kotlinx.coroutines.CancellationException) request.cancel() }
        val parser = SseParser()
        try {
        val result = AiHttp.postStreamingAuto(endpoint(baseUrl),
            payload(model, limitHistory(messages), true), "application/json",
            mapOf("Authorization" to "Bearer $apiKey", "Accept" to "text/event-stream"),
            onCode = { code = it },
            readTimeoutMs = timeoutSec.coerceIn(5, 180) * 1000, routePreference = routePreference,
            onLine = { line ->
                if (code != 200) return@postStreamingAuto // raw provider body discarded, never shown/logged
                parser.feed(line)?.let { emitted++; trySend(it) }
            }, request = request)
        parser.flush()?.let { emitted++; trySend(it) }
        onRoute(result)
        } finally { handle?.dispose() }
        if (code != 200) throw AiNetException(classifyHttp(code), providerError(code))
        if (emitted == 0) throw AiNetException(AiErrorKind.Server, "服务商未返回内容（空响应），请检查模型名或稍后重试")
    }.flowOn(Dispatchers.IO)

    /** Minimal connectivity test; works before saving. Returns latency ms. */
    fun testConnection(baseUrl: String, apiKey: String, model: String,
                       request: AiRequestContext = AiRequestContext(),
                       timeoutSec: Int = 120, routePreference: String = "auto"): Pair<Long, AiRequestResult> {
        val t0 = System.currentTimeMillis(); var code = 0
        val result = AiHttp.postStreamingAuto(endpoint(baseUrl),
            payload(model, listOf(ChatMsg("user", "ping")), false), "application/json",
            mapOf("Authorization" to "Bearer $apiKey"),
            onCode = { code = it }, onLine = { }, request = request,
            readTimeoutMs = timeoutSec.coerceIn(5, 180) * 1000, routePreference = routePreference)
        if (code != 200) throw AiNetException(classifyHttp(code), providerError(code))
        return (System.currentTimeMillis() - t0) to result
    }
}
