package dev.efah.nextbox.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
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

    /** One SSE line -> content delta, or null (keep-alive/[DONE]/usage/finish).
     * Handles delta.content, message.content and legacy text shapes. */
    fun parseSseDelta(line: String): String? {
        val data = line.trim().removePrefix("data:").trim()
        if (data.isEmpty() || data == "[DONE]") return null
        return runCatching {
            val choice = Json.parseToJsonElement(data).jsonObject["choices"]?.jsonArray
                ?.firstOrNull()?.jsonObject ?: return null
            val text = choice["delta"]?.jsonObject?.get("content")?.jsonPrimitive?.content
                ?: choice["message"]?.jsonObject?.get("content")?.jsonPrimitive?.content
                ?: choice["text"]?.jsonPrimitive?.content
            text?.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    /** SSE streaming; emits content deltas. Errors classified, never rerouted. */
    fun chatStream(baseUrl: String, apiKey: String, model: String, messages: List<ChatMsg>): Flow<String> = channelFlow {
        var code = 0; var emitted = 0
        AiHttp.postStreaming(endpoint(baseUrl), payload(model, messages, true), "application/json",
            mapOf("Authorization" to "Bearer $apiKey", "Accept" to "text/event-stream"),
            onCode = { code = it },
            onLine = { line ->
                if (code != 200) return@postStreaming // raw provider body discarded, never shown/logged
                parseSseDelta(line)?.let { emitted++; trySend(it) }
            })
        if (code != 200) throw AiNetException(classifyHttp(code), providerError(code))
        if (emitted == 0) throw AiNetException(AiErrorKind.Server, "服务商未返回内容（空响应），请检查模型名或稍后重试")
    }.flowOn(Dispatchers.IO)

    /** Minimal connectivity test; works before saving. Returns latency ms. */
    fun testConnection(baseUrl: String, apiKey: String, model: String): Long {
        val t0 = System.currentTimeMillis(); var code = 0
        AiHttp.postStreaming(endpoint(baseUrl),
            payload(model, listOf(ChatMsg("user", "ping")), false), "application/json",
            mapOf("Authorization" to "Bearer $apiKey"),
            onCode = { code = it }, onLine = { })
        if (code != 200) throw AiNetException(classifyHttp(code), providerError(code))
        return System.currentTimeMillis() - t0
    }
}
