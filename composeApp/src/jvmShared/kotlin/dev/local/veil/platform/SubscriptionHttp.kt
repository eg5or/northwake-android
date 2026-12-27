package dev.local.veil.platform

import dev.local.veil.core.RedirectFailure
import dev.local.veil.core.SubscriptionTooLarge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.IDN
import java.net.URI
import java.net.URL

actual fun subscriptionOrigin(url: String): String? = endpoint(url)?.origin

// Canonicalize the authority once. Open exactly the URI whose origin was approved.
private class Endpoint(val uri: URI, val origin: String)

// URI already validated the bracketed literal. Compress zero runs without any DNS lookup.
private fun ipv6Host(literal: String): String {
    var address = literal.substring(1, literal.lastIndex)
    if ('.' in address) {
        val bytes = address.substringAfterLast(':').split('.').map { it.toInt() }
        require(bytes.size == 4 && bytes.all { it in 0..255 })
        address = address.substringBeforeLast(':') + ":" +
            bytes.chunked(2).joinToString(":") { (hi, lo) -> (hi * 256 + lo).toString(16) }
    }
    fun words(part: String) = if (part.isEmpty()) emptyList() else
        part.split(':').map { it.toInt(16).toString(16) }
    val first = words(address.substringBefore("::"))
    val last = words(address.substringAfter("::", ""))
    val groups = first + List(8 - first.size - last.size) { "0" } + last
    var bestStart = -1
    var bestLength = 1
    var run = 0
    for ((index, group) in groups.withIndex()) {
        run = if (group == "0") run + 1 else 0
        if (run > bestLength) {
            bestStart = index - run + 1
            bestLength = run
        }
    }
    val compressed = if (bestStart < 0) groups.joinToString(":") else
        groups.take(bestStart).joinToString(":") + "::" + groups.drop(bestStart + bestLength).joinToString(":")
    return "[$compressed]"
}

private fun endpoint(raw: String, base: URI? = null): Endpoint? {
    return try {
        val reference = URI(raw)
        val uri = when {
            base == null -> reference
            // URI.resolve("?new") drops the file component on some JVMs.
            raw.startsWith('?') -> URI(base.toString().substringBefore('?') + raw)
            else -> base.resolve(reference)
        }
        val scheme = uri.scheme?.lowercase() ?: return null
        val defaultPort = when (scheme) {
            "https" -> 443
            "http" -> 80
            else -> return null
        }
        val authority = uri.rawAuthority ?: return null
        if (authority.isBlank() || '@' in authority || '%' in authority) return null
        val ipv6 = authority.startsWith('[')
        val end = if (ipv6) authority.indexOf(']') + 1
            else authority.indexOf(':').takeIf { it >= 0 } ?: authority.length
        if (end == 0) return null
        val hostPart = authority.substring(0, end)
        val host = if (ipv6) {
            if (uri.host == null || ':' !in hostPart) return null
            ipv6Host(hostPart)
        } else {
            IDN.toASCII(hostPart, IDN.USE_STD3_ASCII_RULES).lowercase()
                .takeIf { it.isNotEmpty() && it != "." && it.length <= 254 } ?: return null
        }
        val port = if (end == authority.length) defaultPort else {
            if (authority[end] != ':') return null
            val digits = authority.substring(end + 1)
            if (digits.any { it !in '0'..'9' }) return null
            digits.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        }
        val origin = "$scheme://$host" + if (port == defaultPort) "" else ":$port"
        val target = URI(origin + uri.rawPath.orEmpty() + (uri.rawQuery?.let { "?$it" } ?: ""))
        Endpoint(target, origin)
    } catch (_: Exception) {
        null
    }
}

internal object SubscriptionHttp {
    private const val MAX_REDIRECTS = 5
    private const val MAX_BODY_BYTES = 16 * 1024 * 1024

    private fun unsafe(): Nothing = throw RedirectFailure(RedirectFailure.Reason.UNSAFE)

    suspend fun fetch(
        url: String,
        userAgent: String,
        hwid: String?,
        deviceOS: String,
        deviceModel: String,
        deviceVersion: String,
        allowRedirect: suspend (String, String) -> Boolean,
        open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
    ): Result<SubscriptionFetch> {
        val context = currentCoroutineContext()
        context.ensureActive()
        try {
            var current = endpoint(url) ?: unsafe()
            val startOrigin = current.origin
            var sendIdentifiers = startOrigin.startsWith("https://")
            var redirects = 0
            while (true) {
                context.ensureActive()
                val connection = open(current.uri.toURL())
                val next = try {
                    connection.apply {
                        instanceFollowRedirects = false
                        useCaches = false
                        connectTimeout = 20_000
                        readTimeout = 60_000
                        setRequestProperty("Cache-Control", "no-store, no-cache")
                        setRequestProperty("Pragma", "no-cache")
                        setRequestProperty("Accept", "*/*")
                        // Override the platform default, which may contain model/OS information.
                        setRequestProperty("User-Agent", if (sendIdentifiers) userAgent else "Northwake")
                        if (sendIdentifiers) {
                            if (hwid != null) setRequestProperty("X-Hwid", hwid)
                            setRequestProperty("X-Device-OS", deviceOS)
                            setRequestProperty("X-Device-Model", deviceModel)
                            setRequestProperty("X-Ver-OS", deviceVersion)
                        }
                    }
                    context.ensureActive()
                    val code = connection.responseCode
                    context.ensureActive()
                    when (code) {
                        301, 302, 303, 307, 308 -> {
                            if (++redirects > MAX_REDIRECTS) throw RedirectFailure(RedirectFailure.Reason.TOO_MANY)
                            val location = connection.getHeaderField("Location")?.trim()?.ifEmpty { null } ?: unsafe()
                            endpoint(location, current.uri) ?: unsafe()
                        }
                        in 200..299 -> {
                            if (connection.contentLengthLong > MAX_BODY_BYTES) throw SubscriptionTooLarge()
                            val result = SubscriptionFetch(
                                body = readBody(connection.inputStream),
                                usage = parseUsage(connection.getHeaderField("subscription-userinfo")),
                                title = decodeHeader(connection.getHeaderField("profile-title")),
                                description = decodeHeader(connection.getHeaderField("announce")),
                                supportUrl = connection.getHeaderField("support-url").orEmpty(),
                                webUrl = connection.getHeaderField("profile-web-page-url").orEmpty(),
                            )
                            context.ensureActive()
                            return Result.success(result)
                        }
                        else -> return Result.failure(IllegalStateException("Подписка ответила HTTP $code"))
                    }
                } finally {
                    connection.disconnect()
                }
                if (next.origin != current.origin) {
                    if (!next.origin.startsWith("https://")) unsafe()
                    sendIdentifiers = false
                }
                if (next.origin != startOrigin) {
                    context.ensureActive()
                    val allowed = allowRedirect(startOrigin, next.origin)
                    context.ensureActive()
                    if (!allowed) throw RedirectFailure(RedirectFailure.Reason.DENIED)
                }
                current = next
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: RedirectFailure) {
            return Result.failure(failure)
        } catch (failure: SubscriptionTooLarge) {
            return Result.failure(failure)
        } catch (_: Exception) {
            context.ensureActive()
            // Network, parser and SSL exceptions may embed the private request URL.
            return Result.failure(IllegalStateException("Не удалось скачать подписку"))
        }
    }

    private suspend fun readBody(stream: InputStream): String = stream.use { input ->
        val context = currentCoroutineContext()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (true) {
            context.ensureActive()
            val n = input.read(buf)
            if (n < 0) break
            if (out.size() + n > MAX_BODY_BYTES) throw SubscriptionTooLarge()
            out.write(buf, 0, n)
        }
        out.toString(Charsets.UTF_8.name())
    }

    private fun parseUsage(header: String?): SubscriptionUsage? {
        val raw = header?.takeIf { it.isNotBlank() } ?: return null
        val values = raw.split(';')
            .mapNotNull { part ->
                val key = part.substringBefore('=').trim().lowercase()
                val value = part.substringAfter('=', "").trim().toLongOrNull()
                if (key.isEmpty() || value == null) null else key to value
            }
            .toMap()
        if (values.isEmpty()) return null
        return SubscriptionUsage(
            upload = values["upload"] ?: 0L,
            download = values["download"] ?: 0L,
            total = values["total"] ?: 0L,
            expireAt = values["expire"] ?: 0L,
        )
    }

    private fun decodeHeader(raw: String?): String {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return ""
        val prefix = "base64:"
        val hasPrefix = value.startsWith(prefix, ignoreCase = true)
        val payload = if (hasPrefix) value.substring(prefix.length).trim() else value
        if (payload.isEmpty()) return ""
        val decoded = runCatching {
            val normalized = payload
                .replace('-', '+')
                .replace('_', '/')
                .replace("\n", "")
                .replace("\r", "")
            val padded = when (normalized.length % 4) {
                2 -> normalized + "=="
                3 -> normalized + "="
                0 -> normalized
                else -> return ""
            }
            String(kotlin.io.encoding.Base64.Default.decode(padded), Charsets.UTF_8)
        }.getOrNull()

        if (decoded == null) return if (hasPrefix) "" else value
        if (decoded.isBlank()) return if (hasPrefix) "" else value
        val printable = decoded.count { it == '\n' || it == '\r' || it == '\t' || it.code in 32..126 || it.code > 127 }
        if (printable != decoded.length) return if (hasPrefix) "" else value
        return decoded
    }
}
