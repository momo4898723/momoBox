package dev.efah.nextbox.ai
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class AiStreamTest {
    /** Mock provider: SSE deltas with multi-byte Chinese, chunked transfer
     * encoding splitting bytes at awkward boundaries (mid-character,
     * mid-line). Regression: char-counted chunk reading truncated replies
     * like "你好！我是 mom" after the first chunk. */
    @Test fun chunkedChineseSseNotTruncated() {
        val pieces = listOf("你好！", "我是 momoBox 的 AI 网络助手，", "可以帮你诊断节点、DNS 和分流问题。", "这是一段较长的中文回复，用来验证流式输出不会中途截断。")
        val sse = buildString {
            pieces.forEach { append("data: {\"choices\":[{\"delta\":{\"content\":\"$it\"}}]}\n\n") }
            append("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n")
            append("data: [DONE]\n\n")
        }.toByteArray(Charsets.UTF_8)
        // chunk into 7-byte pieces: splits UTF-8 sequences and SSE lines
        val wire = ByteArrayOutputStream()
        var i = 0
        while (i < sse.size) {
            val n = minOf(7, sse.size - i)
            wire.write("${n.toString(16)}\r\n".toByteArray())
            wire.write(sse, i, n); wire.write("\r\n".toByteArray()); i += n
        }
        wire.write("0\r\n\r\n".toByteArray())
        val lines = mutableListOf<String>()
        HttpChunked.readLines(ByteArrayInputStream(wire.toByteArray())) { lines += it }
        val text = lines.mapNotNull { AiClient.parseSseDelta(it) }.joinToString("")
        assertEquals(pieces.joinToString(""), text)
    }

    @Test fun chunkedLargeChunkAndExtensions() {
        val body = "data: {\"choices\":[{\"delta\":{\"content\":\"长".repeat(1) +
            "内容".repeat(2000) + "\"}}]}\n\ndata: [DONE]\n\n"
        val bytes = body.toByteArray(Charsets.UTF_8)
        val wire = ByteArrayOutputStream()
        wire.write("${bytes.size.toString(16)};ext=1\r\n".toByteArray())
        wire.write(bytes); wire.write("\r\n0\r\nX-Trailer: 1\r\n\r\n".toByteArray())
        val lines = mutableListOf<String>()
        HttpChunked.readLines(ByteArrayInputStream(wire.toByteArray())) { lines += it }
        assertEquals("长" + "内容".repeat(2000),
            lines.mapNotNull { AiClient.parseSseDelta(it) }.joinToString(""))
    }

    @Test fun parseSseShapes() {
        assertNull(AiClient.parseSseDelta("data: [DONE]"))
        assertNull(AiClient.parseSseDelta(""))
        assertNull(AiClient.parseSseDelta(": keep-alive"))
        assertEquals("hi", AiClient.parseSseDelta("data:{\"choices\":[{\"message\":{\"content\":\"hi\"}}]}"))
        assertEquals("yo", AiClient.parseSseDelta("data: {\"choices\":[{\"text\":\"yo\"}]}"))
    }

    @Test fun sseArrayContentAndMultiline() {
        assertEquals("你好世界", AiClient.parseSseDelta(
            """data: {"choices":[{"delta":{"content":[{"type":"text","text":"你好"},{"type":"text","text":"世界"}]}}]}"""))
        val parser = AiClient.SseParser()
        assertNull(parser.feed(": keep-alive"))
        assertNull(parser.feed(""))
        assertNull(parser.feed("""data: {"choices":[{"delta":"""))
        assertNull(parser.feed("""data: {"content":"多行"}}]}"""))
        assertEquals("多行", parser.feed(""))
        assertNull(parser.feed("data: [DONE]")); assertNull(parser.feed(""))
    }
    @Test fun historyLimitedKeepsSystemAndRecent() {
        val msgs = listOf(ChatMsg("system", "s")) + (1..100).map { ChatMsg("user", "m$it") }
        val limited = AiClient.limitHistory(msgs, maxMsgs = 10, maxChars = 10_000)
        assertEquals("system", limited.first().role); assertEquals(11, limited.size)
        assertEquals("m100", limited.last().content)
        val byChars = AiClient.limitHistory(
            listOf(ChatMsg("system","s")) + (1..10).map { ChatMsg("user", "x".repeat(100)) },
            maxMsgs = 40, maxChars = 250)
        assertTrue(byChars.size <= 4)
    }
}
