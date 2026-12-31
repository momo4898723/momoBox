package dev.efah.nextbox.ai

/** Central secret redaction for anything that can reach UI, logs, chat
 * history, diagnosis snapshots or error messages. API keys must never
 * appear in those surfaces, even if an upstream error body echoes them. */
object AiRedact {
    private const val R = "[REDACTED]"

    // JSON / quoted forms first: "api_key": "...", 'authorization': '...'
    private val quotedField = Regex(
        """(?i)(["'](?:authorization|api[_-]?key|x-api-key|x-goog-api-key|password|passwd|uuid)["']\s*:\s*["'])[^"']*(["'])"""
    )
    // URL query secrets: ?key=xxx &token=xxx &access_token=xxx
    private val querySecret = Regex(
        """(?i)([?&](?:key|token|access_token|api[_-]?key)=)[^&\s"',;}\]]+"""
    )
    // Authorization: Bearer xxx / Authorization=xxx
    private val authHeader = Regex(
        """(?i)\b(authorization\s*[:=]\s*)(?:bearer\s+)?[^\s"',;}\]]+"""
    )
    // api_key=xxx / api-key: xxx / x-api-key=xxx
    private val keyField = Regex(
        """(?i)\b(api[_-]?key|x-api-key|x-goog-api-key|password|passwd|uuid)(\s*[:=]\s*)[^\s"',;}\]]+"""
    )
    private val uuid = Regex("""(?i)\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\b""")
    private val bearer = Regex("""(?i)\bbearer\s+[A-Za-z0-9._~+/=-]+""")
    // OpenAI-style keys, incl. sk-proj-... / sk-ant-...
    private val skKey = Regex("""\bsk-[A-Za-z0-9][A-Za-z0-9_-]{7,}""")

    /** [secrets] are exact known values (e.g. the configured API key) and
     * are removed verbatim regardless of their format. */
    fun redact(text: String, vararg secrets: String): String {
        var s = text
        for (secret in secrets) {
            if (secret.length >= 4) s = s.replace(secret, R)
        }
        s = quotedField.replace(s, "$1$R$2")
        s = querySecret.replace(s, "$1$R")
        s = authHeader.replace(s, "$1$R")
        s = keyField.replace(s, "$1$2$R")
        s = uuid.replace(s, R)
        s = bearer.replace(s, "Bearer $R")
        s = skKey.replace(s, "sk-$R")
        return s
    }
}
