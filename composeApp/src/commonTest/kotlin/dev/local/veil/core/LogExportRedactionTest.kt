package dev.local.veil.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LogExportRedactionTest {
    @Test
    fun addressesAreMaskedWithoutLosingTimestampsAndErrors() {
        val safe = SecretRedactor.redact(
            """
            09:10:05.123Z [error] TLS handshake failed (timeout) edge.invalid:443 [2001:db8::8]:443
            12:34:56 [warn] failed dial tcp:2001:db8::9 from udp6:fe80::a%en0
            13:15:12 [info] ::ffff:192.0.2.10 DNS 2001:0db8:abcd:0012:0001:0002:0003:0004
            valid=true 192.0.2.111:853 example@private.invalid
            """.trimIndent(),
        )
        assertHidden(safe, "edge.invalid", "2001:", "fe80", "en0", "::ffff", "192.0.2", "example@", "private.invalid")
        assertTrue("09:10:05.123Z [error] TLS handshake failed (timeout)" in safe)
        assertTrue("12:34:56 [warn] failed dial" in safe)
        assertTrue("valid=true" in safe)
    }

    @Test
    fun masksFullRequestTargetsIncludingEscapedAndEncodedLinks() {
        val safe = SecretRedactor.redact(
            """
            HTTP 403 https://sample:pw@panel.invalid/sub/pathToken?service=account
            vless://subscriber@node.invalid:443?sid=shortID#privateTag
            "url":"https:\/\/redirect.invalid\/rawCode" fallback ?id=unknown&owner=private
            GET /privatePath?access=restricted HTTP/1.1
            url=https%3A%2F%2Ftest.invalid%2FoneTime
            https://<Server 1>.invalid/secret
            """.trimIndent(),
        )
        assertHidden(
            safe, "sample", ".invalid", "pathToken", "account", "subscriber", "shortID",
            "private", "rawCode", "unknown", "restricted", "oneTime", "secret", "Server 1",
        )
        assertTrue("HTTP 403" in safe)
        assertTrue("GET [REDACTED] HTTP/1.1" in safe)
    }

    @Test
    fun masksShortFieldsQuotedCredentialsAndHeadersEvenAfterFiltering() {
        val input = """
            [info] service started
            2026-03-19T09:10:05Z [error] Authorization: Bearer abc.xyz HTTP 401
            Proxy-Authorization: Basic dGVzdA==
            Cookie: a=cookieOne; b=cookieTwo
            {"password":"short phrase, with \"quotes\"","client_secret":"abc123","api_key":"key123"}
            pbk=publicValue sid=ab12 hwid=unit-test x-device-id: otherDevice private_key=shortKey
            sni=privateName server_name: "secondName" username=guestName
        """.trimIndent() + "\nto\u001b[33mken\u001b[0m=ansiSecret"
        val lines = LogFilter.parse(SecretRedactor.redact(input))
        val copied = LogFilter.apply(lines, query = "", minimum = LogSeverity.ERROR).joinToString("\n") { it.text }
        assertHidden(
            copied, "service started", "abc.xyz", "dGVzdA", "cookieOne", "cookieTwo", "short phrase",
            "quotes", "abc123", "key123", "publicValue", "ab12", "unit-test", "otherDevice", "shortKey",
            "privateName", "secondName", "guestName", "ansiSecret",
        )
        assertTrue("2026-03-19T09:10:05Z [error]" in copied)
        assertTrue("HTTP 401" in copied)
        assertTrue("token=" in copied)
        assertEquals(copied, SecretRedactor.redact(copied))
    }

    @Test
    fun malformedOrHugeFieldsDoNotLeakOrConsumeFollowingRecords() {
        val input = "token=\"missing quote\n" + "t".repeat(9000) + "/fragment\n[warn] timeout"
        val safe = SecretRedactor.redact(input)
        assertHidden(safe, "missing quote", "tttt", "fragment")
        assertTrue(safe.endsWith("\n[warn] timeout"))
    }

    @Test
    fun diagnosticsUseCountsOnly() {
        val server = ProxyConfig(
            id = "test-id", name = "test-alias", proto = ProxyProtocol.VLESS,
            address = "node.invalid", port = 443, uuid = "test-uuid", password = "test-password",
        )
        val summary = diagnosticSummary(listOf(server), subscriptionCount = 1)
        assertTrue("Servers: 1" in summary)
        assertTrue("Subscriptions: 1" in summary)
        assertHidden(summary, "test-id", "test-alias", "node.invalid", "test-uuid", "test-password")
    }

    private fun assertHidden(text: String, vararg fragments: String) {
        for (fragment in fragments) assertFalse(fragment in text, "Unexpected fragment: $fragment")
    }
}
