package dev.efah.nextbox.ai
import org.junit.Assert.*
import org.junit.Test
class AiDiagTest {
    @Test fun maskAndSanitize() {
        assertEquals("1.2.3.0/24", AiDiag.maskIp("1.2.3.4"))
        val s = AiDiag.sanitize("see https://example.com/sub?token=SECRET end")
        assertFalse(s.contains("SECRET")); assertTrue(s.contains("example.com"))
        assertFalse(AiDiag.sanitize("a\u0001b").contains("\u0001"))
    }
}
