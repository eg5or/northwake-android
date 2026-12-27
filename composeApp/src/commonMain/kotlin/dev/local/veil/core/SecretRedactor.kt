package dev.local.veil.core

/** Best-effort masking before both selection and filtered export of diagnostic text. */
object SecretRedactor {
    private const val MASK = "[REDACTED]"
    // Drop oversized records as a whole. Truncating could expose fragments of keys or links.
    private val oversized = Regex("""(?m)^[^\r\n]{8193,}""")
    private val url = Regex("""(?i)\b[a-z][a-z0-9+.-]{0,40}(?:://|%3a%2f%2f)(?:<[^<>\r\n]{1,256}>)?[^\s"]*""")
    private val request = Regex("""(?i)(\b(?:GET|HEAD|POST|PUT|PATCH|DELETE|OPTIONS)[ \t]+)/[^\s"]*""")
    private val query = Regex("""\?[^\s"?=]+=[^\s"]*""")
    private val header = Regex(
        """(?i)(\b(?:(?:proxy-)?authorization|(?:set-)?cookie|user-agent)["']?[ \t]*[:=][ \t]*)""" +
            """(?:\[REDACTED\]|(?:basic|bearer)[ \t]+[^\s,;]+|[^\r\n]+)""",
    )
    private val bearer = Regex("""(?i)(\bBearer[ \t]+)[^\s,;"]+""")
    private val field = Regex(
        """(?i)(\b(?:(?:obfs[-_]?)?password|passwd|pass|auth|uuid|user(?:name)?|""" +
            """(?:access|refresh|id)?[-_]?token|(?:client[-_]?)?secret|""" +
            """(?:private|public|api|pre[-_]?shared)?[-_]?key|psk|pbk|sid|spx|hwid|""" +
            """(?:short|device|user)?[-_]?id|subscription[-_]?url|path|sni|server[-_]?name|host(?:name)?)""" +
            """["']?[ \t]*[:=][ \t]*)""" +
            // Possessive runs keep escaped quotes inside the value without recursive backtracking.
            """(?:"(?:[^"\\\r\n]++|\\[^\r\n])*+"?|'(?:[^'\\\r\n]++|\\[^\r\n])*+'?|[^\s,;}]+)""",
    )
    private val uuid = Regex("""(?i)\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\b""")
    private val email = Regex("""(?<![\w.+%-])[\w.+%-]+@[\w.-]+""")
    private val ipv4 = Regex("""\b(?:\d{1,3}\.){3}\d{1,3}\b""")
    // Require compression (::) or a full address to avoid matching HH:mm:ss and fractional seconds.
    private val ipv6 = Regex(
        """(?i)(\b(?:tcp|udp|quic)[46]?:|(?<![\w:]))""" +
            """((?:[0-9a-f]{0,4}:){2,8}[0-9a-f]{0,4}(?:\.\d{1,3}){0,3})(?:%[\w.-]+)?(?![\w:])""",
    )
    private val host = Regex("""(?i)(?<![\w.-])(?:[\p{L}0-9_-]{1,63}\.){1,32}\p{L}[\p{L}0-9-]{1,62}(?![\w-])(?::\d+)?(?:/[^\s"]*)?""")
    private val opaque = Regex("""(?<![\w+/=-])[a-zA-Z0-9_+/=-]{24,}(?![\w])""")

    fun redact(text: String): String {
        if (text.isEmpty()) return text
        var result = oversized.replace(LogFilter.withoutAnsi(text), MASK).replace("\\/", "/")
        // A URL or request can itself contain fields like token=, so remove the full target first.
        result = url.replace(result, MASK)
        result = request.replace(result, "$1$MASK")
        result = query.replace(result, MASK)
        result = header.replace(result, "$1$MASK")
        result = bearer.replace(result, "$1$MASK")
        result = field.replace(result, "$1\"$MASK\"")
        if ('@' in result) result = email.replace(result, MASK)
        result = uuid.replace(result, MASK)
        result = ipv6.replace(result) { match ->
            val address = match.groupValues[2]
            if ("::" in address || address.count { it == ':' } >= (if ('.' in address) 6 else 7)) {
                match.groupValues[1] + MASK
            } else {
                match.value
            }
        }
        result = ipv4.replace(result, MASK)
        result = host.replace(result, MASK)
        return opaque.replace(result, MASK)
    }
}
