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
    fun capabilities() = mapOf("streaming" to true, "tools" to false, "jsonMode" to false, "vision" to false)

    private fun endpoint(base: String) = base.trim().trimEnd('/') + "/chat/completions"

    private fun payload(model: String, messages: List<ChatMsg>, stream: Boolean) = buildJsonObject {
        put("model", model); put("stream", stream)
        put("messages", buildJsonArray { messages.forEach { m ->
            add(buildJsonObject { put("role", m.role); put("content", m.content) }) } })
    }.toString().toByteArray(Charsets.UTF_8)

    /** SSE streaming; emits content deltas. Errors classified, never rerouted. */
    fun chatStream(baseUrl: String, apiKey: String, model: String, messages: List<ChatMsg>): Flow<String> = channelFlow {
        var code = 0; val errBody = StringBuilder()
        AiHttp.postStreaming(endpoint(baseUrl), payload(model, messages, true), "application/json",
            mapOf("Authorization" to "Bearer $apiKey"),
            onCode = { code = it },
            onLine = { line ->
                if (code != 200) { errBody.append(line); return@postStreaming }
                val data = line.removePrefix("data:").trim()
                if (data.isEmpty() || data == "[DONE]") return@postStreaming
                runCatching {
                    val delta = Json.parseToJsonElement(data).jsonObject["choices"]?.jsonArray
                        ?.firstOrNull()?.jsonObject?.get("delta")?.jsonObject
                        ?.get("content")?.jsonPrimitive?.content
                    if (!delta.isNullOrEmpty()) trySend(delta)
                }
            })
        if (code != 200) throw AiNetException(classifyHttp(code), "HTTP $code ${errBody.take(200)}")
    }.flowOn(Dispatchers.IO)

    /** Minimal connectivity test; works before saving. Returns latency ms. */
    fun testConnection(baseUrl: String, apiKey: String, model: String): Long {
        val t0 = System.currentTimeMillis(); var code = 0; val err = StringBuilder()
        AiHttp.postStreaming(endpoint(baseUrl),
            payload(model, listOf(ChatMsg("user", "ping")), false), "application/json",
            mapOf("Authorization" to "Bearer $apiKey"),
            onCode = { code = it }, onLine = { if (code != 200) err.append(it) })
        if (code != 200) throw AiNetException(classifyHttp(code), "HTTP $code ${err.take(200)}")
        return System.currentTimeMillis() - t0
    }
}
