package dev.nanochat.ai.tools

import dev.nanochat.ai.PromptFormat
import dev.nanochat.ai.search.BraveSearch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import java.net.URISyntaxException
import java.net.URL
import java.net.UnknownHostException
import java.nio.charset.Charset
import java.util.Locale

data class FetchedPage(
    val url: String,
    val title: String,
    val content: String,
)

/**
 * Fetches public HTTP/HTTPS web pages with SSRF protection, manual redirect validation,
 * bounded body reads, and readable text extraction.
 */
object WebPageFetcher {
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 10_000
    private const val MAX_REDIRECTS = 5
    private const val MAX_BYTES = 512 * 1024
    private const val DEFAULT_MAX_CHARS = 4_000
    private const val USER_AGENT = "NanoChat/1.0 (Android)"

    private val URL_REGEX = Regex("""(?i)https?://[^\s<>"]+""")
    private val TITLE_REGEX = Regex("""(?is)<title\b[^>]*>(.*?)</title>""")
    private val HTML_COMMENT = Regex("""(?s)<!--.*?-->""")
    private val STRIP_BLOCKS = listOf(
        Regex("""(?is)<head\b[^>]*>.*?</head>"""),
        Regex("""(?is)<title\b[^>]*>.*?</title>"""),
        Regex("""(?is)<script\b[^>]*>.*?</script>"""),
        Regex("""(?is)<style\b[^>]*>.*?</style>"""),
        Regex("""(?is)<noscript\b[^>]*>.*?</noscript>"""),
        Regex("""(?is)<svg\b[^>]*>.*?</svg>"""),
        Regex("""(?is)<nav\b[^>]*>.*?</nav>"""),
        Regex("""(?is)<footer\b[^>]*>.*?</footer>"""),
        Regex("""(?is)<header\b[^>]*>.*?</header>"""),
        Regex("""(?is)<(?:script|style)\b[^>]*>.*$"""),
    )
    private val BLOCK_BREAK_TAG = Regex(
        """(?i)</?(?:p|div|section|article|blockquote|li|tr|h[1-6]|pre|table|ul|ol)\b[^>]*>|<br\s*/?>|<hr\s*/?>""",
    )
    private val CHARSET_REGEX = Regex("""(?i)charset\s*=\s*"?([a-zA-Z0-9._-]+)"?""")
    private val DECIMAL_SEGMENT = Regex("""^(?:0|[1-9][0-9]*)$""")
    private val NUMERIC_LOOKING_SEGMENT = Regex("""^(?:[0-9]+|0[xX][0-9a-fA-F]+)$""")

    /**
     * Returns `true` only if [rawUrl] is an `http`/`https` URL pointing to a public host/IP.
     * IP literals are validated purely without DNS; DNS hostnames are also checked when resolvable.
     */
    fun isAllowedPublicUrl(rawUrl: String): Boolean {
        val uri = parseValidHttpUri(rawUrl) ?: return false
        val host = extractNormalizedHost(uri) ?: return false
        if (!isSyntaxAllowedHost(host)) return false

        if (host.contains(':')) {
            val ipv6 = parseIpv6Bytes(host) ?: return false
            return isPublicIpv6(ipv6)
        }

        val labels = host.split('.')
        if (labels.all { NUMERIC_LOOKING_SEGMENT.matches(it) }) {
            val ipv4 = parseStrictDecimalIpv4(labels) ?: return false
            return isPublicIpv4(ipv4)
        }

        // If the hostname resolves locally/via DNS, verify every resolved address is public.
        // If DNS is unavailable in an offline unit test, allow syntactic public hostnames here;
        // fetch() enforces live DNS resolution on Dispatchers.IO before opening a connection.
        return try {
            val addrs = InetAddress.getAllByName(host)
            addrs.isNotEmpty() && addrs.all { isPublicInetAddress(it) }
        } catch (_: UnknownHostException) {
            true
        } catch (_: RuntimeException) {
            true
        }
    }

    /** Extracts the first `http`/`https` URL from [text], stripping trailing sentence punctuation safely. */
    fun extractFirstHttpUrl(text: String?): String? {
        if (text.isNullOrBlank()) return null
        for (match in URL_REGEX.findAll(text)) {
            val cleaned = trimTrailingUrlPunctuation(match.value)
            val uri = parseValidHttpUri(cleaned) ?: continue
            if (extractNormalizedHost(uri) != null) return cleaned
        }
        return null
    }

    /** Extracts a readable title and text content from [html], clamped to [maxChars]. */
    fun extractReadablePage(url: String, html: String, maxChars: Int = DEFAULT_MAX_CHARS): FetchedPage {
        val rawTitle = TITLE_REGEX.find(html)?.groupValues?.get(1).orEmpty()
        val title = BraveSearch.stripHtml(rawTitle).ifBlank { url }

        var cleaned = HTML_COMMENT.replace(html, " ")
        for (pattern in STRIP_BLOCKS) {
            cleaned = pattern.replace(cleaned, "\n")
        }
        cleaned = BLOCK_BREAK_TAG.replace(cleaned, "\n")

        val lines = cleaned.split('\n')
            .map { BraveSearch.stripHtml(it) }
            .filter { it.isNotEmpty() }
        val joined = lines.joinToString("\n")
        val content = if (maxChars > 0) PromptFormat.clamp(joined, maxChars).first else ""
        return FetchedPage(url = url, title = title, content = content)
    }

    /** Fetches [url] over HTTP/HTTPS with SSRF guards, up to 5 validated redirects, and bounded reads. */
    suspend fun fetch(url: String): FetchedPage = withContext(Dispatchers.IO) {
        var currentUrl = url.trim()
        var redirects = 0
        while (redirects <= MAX_REDIRECTS) {
            if (!isAllowedPublicUrl(currentUrl)) {
                throw IllegalArgumentException("Blocked or invalid URL: only public http/https URLs are allowed.")
            }
            val uri = parseValidHttpUri(currentUrl)
                ?: throw IllegalArgumentException("Invalid URL.")
            val host = extractNormalizedHost(uri)
                ?: throw IllegalArgumentException("Missing host in URL.")
            verifyResolvedHostPublic(host)

            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                requestMethod = "GET"
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "text/html,application/xhtml+xml,text/plain;q=0.9,*/*;q=0.5")
            }
            try {
                val code = conn.responseCode
                if (code in REDIRECT_CODES) {
                    if (redirects >= MAX_REDIRECTS) {
                        throw IOException("Too many redirects (more than $MAX_REDIRECTS).")
                    }
                    val location = conn.getHeaderField("Location")?.trim()
                    if (location.isNullOrEmpty()) {
                        throw IOException("Redirect (HTTP $code) missing Location header.")
                    }
                    currentUrl = try {
                        uri.resolve(location).toString()
                    } catch (_: IllegalArgumentException) {
                        throw IOException("Invalid redirect target.")
                    }
                    redirects++
                    continue
                }
                if (code !in 200..299) {
                    throw IOException("HTTP $code while fetching page.")
                }

                val contentType = conn.contentType?.lowercase(Locale.ROOT)
                if (contentType != null && !isReadableContentType(contentType)) {
                    throw IOException("Unsupported content type: ${contentType.substringBefore(';').trim()}")
                }
                val charset = parseCharset(conn.contentType)
                val body = readBoundedText(conn, charset)
                val isPlainText = contentType != null &&
                    (contentType.startsWith("text/plain") ||
                        contentType.startsWith("application/json") ||
                        contentType.startsWith("text/markdown"))
                if (isPlainText) {
                    val trimmed = body.trim()
                    val clamped = PromptFormat.clamp(trimmed, DEFAULT_MAX_CHARS).first
                    return@withContext FetchedPage(url = currentUrl, title = currentUrl, content = clamped)
                }
                return@withContext extractReadablePage(currentUrl, body, DEFAULT_MAX_CHARS)
            } finally {
                conn.disconnect()
            }
        }
        throw IOException("Too many redirects (more than $MAX_REDIRECTS).")
    }

    private fun verifyResolvedHostPublic(host: String) {
        if (host.contains(':')) {
            val bytes = parseIpv6Bytes(host)
                ?: throw IllegalArgumentException("Invalid IPv6 host.")
            if (!isPublicIpv6(bytes)) {
                throw IllegalArgumentException("Blocked non-public IPv6 address.")
            }
            return
        }
        val labels = host.split('.')
        if (labels.all { NUMERIC_LOOKING_SEGMENT.matches(it) }) {
            val bytes = parseStrictDecimalIpv4(labels)
                ?: throw IllegalArgumentException("Invalid IPv4 host.")
            if (!isPublicIpv4(bytes)) {
                throw IllegalArgumentException("Blocked non-public IPv4 address.")
            }
            return
        }
        val addrs = InetAddress.getAllByName(host)
        if (addrs.isEmpty() || !addrs.all { isPublicInetAddress(it) }) {
            throw IllegalArgumentException("URL host resolves to a non-public IP address.")
        }
    }

    private fun readBoundedText(conn: HttpURLConnection, charset: Charset): String {
        val stream = conn.inputStream ?: return ""
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        stream.use { input ->
            while (total < MAX_BYTES) {
                val read = input.read(buf, 0, minOf(buf.size, MAX_BYTES - total))
                if (read == -1) break
                out.write(buf, 0, read)
                total += read
            }
        }
        return out.toString(charset.name())
    }

    private fun parseCharset(contentType: String?): Charset {
        val raw = contentType?.let { CHARSET_REGEX.find(it)?.groupValues?.get(1) } ?: return Charsets.UTF_8
        return runCatching { Charset.forName(raw) }.getOrDefault(Charsets.UTF_8)
    }

    private fun isReadableContentType(contentType: String): Boolean {
        val mime = contentType.substringBefore(';').trim()
        return mime.startsWith("text/") ||
            mime == "application/xhtml+xml" ||
            mime == "application/xml" ||
            mime == "application/json" ||
            mime.endsWith("+xml") ||
            mime.endsWith("+json")
    }

    private fun trimTrailingUrlPunctuation(raw: String): String {
        val sb = StringBuilder(raw)
        while (sb.isNotEmpty()) {
            val last = sb[sb.length - 1]
            when (last) {
                '.', ',', ';', ':', '!', '?', '\'', '"' -> sb.deleteCharAt(sb.length - 1)
                ')' -> {
                    val openCount = sb.count { it == '(' }
                    val closeCount = sb.count { it == ')' }
                    if (closeCount > openCount) sb.deleteCharAt(sb.length - 1) else break
                }
                ']' -> {
                    val openCount = sb.count { it == '[' }
                    val closeCount = sb.count { it == ']' }
                    if (closeCount > openCount) sb.deleteCharAt(sb.length - 1) else break
                }
                else -> break
            }
        }
        return sb.toString()
    }

    private fun parseValidHttpUri(rawUrl: String): URI? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || it.code < 0x20 }) return null
        val uri = try {
            URI(trimmed)
        } catch (_: URISyntaxException) {
            return null
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "http" && scheme != "https") return null
        val authority = uri.rawAuthority ?: return null
        if (authority.contains('@') || authority.contains('\\')) return null
        if (uri.rawUserInfo != null || uri.userInfo != null) return null
        if (uri.port != -1 && uri.port !in 1..65535) return null
        return uri
    }

    private fun extractNormalizedHost(uri: URI): String? {
        val rawHost = uri.host?.takeIf { it.isNotBlank() } ?: return null
        val unbracketed = if (rawHost.startsWith("[") && rawHost.endsWith("]") && rawHost.length > 2) {
            rawHost.substring(1, rawHost.length - 1)
        } else {
            rawHost
        }
        val lower = unbracketed.lowercase(Locale.ROOT)
        if (lower.contains('%')) return null
        val normalized = if (lower.contains(':')) lower else lower.trimEnd('.')
        return normalized.takeIf { it.isNotEmpty() }
    }

    private fun isSyntaxAllowedHost(host: String): Boolean {
        if (host == "localhost" ||
            host.endsWith(".localhost") ||
            host.endsWith(".local") ||
            host.endsWith(".internal")
        ) {
            return false
        }
        return true
    }

    private fun isPublicInetAddress(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress ||
            addr.isLoopbackAddress ||
            addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress ||
            addr.isMulticastAddress
        ) {
            return false
        }
        val bytes = addr.address
        return when (bytes.size) {
            4 -> isPublicIpv4(bytes)
            16 -> isPublicIpv6(bytes)
            else -> false
        }
    }

    private fun parseStrictDecimalIpv4(labels: List<String>): ByteArray? {
        if (labels.size != 4) return null
        val out = ByteArray(4)
        for (i in 0 until 4) {
            val part = labels[i]
            if (!DECIMAL_SEGMENT.matches(part)) return null
            val num = part.toIntOrNull() ?: return null
            if (num !in 0..255) return null
            out[i] = num.toByte()
        }
        return out
    }

    private fun isPublicIpv4(bytes: ByteArray): Boolean {
        if (bytes.size != 4) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        return when {
            b0 == 0 -> false // 0.0.0.0/8 (unspecified / current network)
            b0 == 10 -> false // 10.0.0.0/8 (private)
            b0 == 100 && (b1 and 0xC0) == 64 -> false // 100.64.0.0/10 (CGNAT)
            b0 == 127 -> false // 127.0.0.0/8 (loopback)
            b0 == 169 && b1 == 254 -> false // 169.254.0.0/16 (link-local / metadata)
            b0 == 172 && b1 in 16..31 -> false // 172.16.0.0/12 (private)
            b0 == 192 && b1 == 168 -> false // 192.168.0.0/16 (private)
            b0 >= 224 -> false // 224.0.0.0/4 multicast + 240.0.0.0/4 reserved/broadcast
            else -> true
        }
    }

    private fun parseIpv6Bytes(raw: String): ByteArray? {
        if (raw.isEmpty()) return null
        val compressionParts = raw.split("::")
        if (compressionParts.size > 2) return null

        val hasCompression = compressionParts.size == 2
        val leftPart = compressionParts[0]
        val rightPart = if (hasCompression) compressionParts[1] else ""

        val leftGroups = if (leftPart.isEmpty()) emptyList() else leftPart.split(':')
        val rightGroups = if (rightPart.isEmpty()) emptyList() else rightPart.split(':')

        val bytes = ByteArray(16)
        val parsedLeft = mutableListOf<Int>()
        for (i in leftGroups.indices) {
            val g = leftGroups[i]
            if (g.contains('.')) {
                if (hasCompression || i != leftGroups.lastIndex) return null
                val ipv4 = parseStrictDecimalIpv4(g.split('.')) ?: return null
                parsedLeft += ((ipv4[0].toInt() and 0xFF) shl 8) or (ipv4[1].toInt() and 0xFF)
                parsedLeft += ((ipv4[2].toInt() and 0xFF) shl 8) or (ipv4[3].toInt() and 0xFF)
            } else {
                parsedLeft += parseHexGroup(g) ?: return null
            }
        }

        val parsedRight = mutableListOf<Int>()
        for (i in rightGroups.indices) {
            val g = rightGroups[i]
            if (g.contains('.')) {
                if (i != rightGroups.lastIndex) return null
                val ipv4 = parseStrictDecimalIpv4(g.split('.')) ?: return null
                parsedRight += ((ipv4[0].toInt() and 0xFF) shl 8) or (ipv4[1].toInt() and 0xFF)
                parsedRight += ((ipv4[2].toInt() and 0xFF) shl 8) or (ipv4[3].toInt() and 0xFF)
            } else {
                parsedRight += parseHexGroup(g) ?: return null
            }
        }

        val totalGroups = parsedLeft.size + parsedRight.size
        if (hasCompression) {
            if (totalGroups >= 8) return null
        } else {
            if (totalGroups != 8) return null
        }

        val zeroFill = 8 - totalGroups
        var idx = 0
        for (g in parsedLeft) {
            bytes[idx++] = (g ushr 8).toByte()
            bytes[idx++] = (g and 0xFF).toByte()
        }
        idx += zeroFill * 2
        for (g in parsedRight) {
            bytes[idx++] = (g ushr 8).toByte()
            bytes[idx++] = (g and 0xFF).toByte()
        }
        return bytes
    }

    private fun parseHexGroup(group: String): Int? {
        if (group.isEmpty() || group.length > 4) return null
        for (ch in group) {
            val ok = ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'
            if (!ok) return null
        }
        return group.toIntOrNull(16)
    }

    private fun isPublicIpv6(bytes: ByteArray): Boolean {
        if (bytes.size != 16) return false
        val allZero = bytes.all { it.toInt() == 0 }
        if (allZero) return false // :: (unspecified)

        val isLoopback = (0 until 15).all { bytes[it].toInt() == 0 } && bytes[15].toInt() == 1
        if (isLoopback) return false // ::1

        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        if ((b0 and 0xFE) == 0xFC) return false // fc00::/7 (ULA)
        if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return false // fe80::/10 (link-local)
        if (b0 == 0xFE && (b1 and 0xC0) == 0xC0) return false // fec0::/10 (deprecated site-local)
        if (b0 == 0xFF) return false // ff00::/8 (multicast)

        val isZeroPrefix10 = (0 until 10).all { bytes[it].toInt() == 0 }
        // ::ffff:0:0/96 (IPv4-mapped)
        if (isZeroPrefix10 && (bytes[10].toInt() and 0xFF) == 0xFF && (bytes[11].toInt() and 0xFF) == 0xFF) {
            return isPublicIpv4(bytes.copyOfRange(12, 16))
        }
        // ::/96 (IPv4-compatible)
        if (isZeroPrefix10 && bytes[10].toInt() == 0 && bytes[11].toInt() == 0) {
            return isPublicIpv4(bytes.copyOfRange(12, 16))
        }
        // 64:ff9b::/96 (NAT64 well-known prefix)
        if (b0 == 0 && b1 == 0x64 && (bytes[2].toInt() and 0xFF) == 0xFF && (bytes[3].toInt() and 0xFF) == 0x9B &&
            (4 until 12).all { bytes[it].toInt() == 0 }
        ) {
            return isPublicIpv4(bytes.copyOfRange(12, 16))
        }
        return true
    }

    private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
}
