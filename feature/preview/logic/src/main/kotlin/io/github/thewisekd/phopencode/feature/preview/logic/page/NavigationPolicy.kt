package io.github.thewisekd.phopencode.feature.preview.logic.page

import io.github.thewisekd.phopencode.feature.preview.logic.contract.ExternalLink
import io.github.thewisekd.phopencode.feature.preview.logic.contract.NavigationDecision
import io.github.thewisekd.phopencode.feature.preview.logic.contract.PreviewOrigin
import io.github.thewisekd.phopencode.feature.preview.logic.transport.BridgeSecret
import java.net.URI
import java.net.URISyntaxException

/**
 * Where the preview's WebView may go (P13.11).
 *
 * - An `http` address on the preview origin ([PreviewOrigin.HOST] on the bridge's port, with no
 *   user info) is followed.
 * - Any other `http` or `https` address is handed to another app, but only after the user has seen
 *   it in full and confirmed it.
 * - Every other scheme (`file:`, `content:`, `intent:`, `javascript:`, `data:`, `blob:`, `about:`
 *   and the rest), a relative address and anything [URI] cannot parse as a hierarchical address
 *   with a host is refused. So are addresses with whitespace or control characters, which the
 *   WebView never hands over itself.
 *
 * Pure: it never blocks, logs or changes anything, so the WebView's callbacks may call it.
 */
internal object NavigationPolicy {
    /** Largest accepted URL length, before and after ASCII percent-encoding (P16.2). */
    const val MAX_URL_LENGTH = 4096

    private val SCHEME = Regex("^[A-Za-z][A-Za-z0-9+.\\-]*:")

    fun decide(origin: PreviewOrigin?, url: String): NavigationDecision {
        val uri = parseRawHttp(url, maxLength = MAX_URL_LENGTH) ?: return NavigationDecision.Refuse
        if (origin != null && isOn(origin, uri)) {
            return if (fitsEncodedLimit(url)) NavigationDecision.Allow else NavigationDecision.Refuse
        }
        val external = canonicalHttp(uri) ?: return NavigationDecision.Refuse
        return NavigationDecision.AskExternal(ExternalLink(external.toString()))
    }

    /**
     * The path, query and fragment of [url] when it is on [origin], with the bridge's secret
     * parameter dropped from the query; null when it is not on [origin] or exceeds [MAX_URL_LENGTH]
     * before or after ASCII percent-encoding. Returns [pathOf] from the un-normalized [URI] so
     * decomposed Unicode paths keep their exact characters.
     */
    fun pathOn(origin: PreviewOrigin, url: String): String? {
        val uri = parseRawHttp(url, maxLength = MAX_URL_LENGTH)?.takeIf { isOn(origin, it) } ?: return null
        if (!fitsEncodedLimit(url)) return null
        return pathOf(uri)
    }

    /** Unlike [URI.toASCIIString], measure the original Unicode that the WebView follows and reloads. */
    private fun fitsEncodedLimit(url: String): Boolean {
        val bytes = url.encodeToByteArray()
        // Each non-ASCII byte becomes three characters (%XX); existing ASCII escapes stay intact.
        return bytes.size + 2 * bytes.count { it < 0 } <= MAX_URL_LENGTH
    }

    /**
     * Whether [url] is a valid `http` address on [origin], regardless of length: used when a page
     * finishes loading an overlong URL on the preview origin that should not be stored in the
     * address bar.
     */
    fun isOnOrigin(origin: PreviewOrigin, url: String): Boolean {
        val uri = parseRawHttp(url, maxLength = null) ?: return false
        return isOn(origin, uri)
    }

    /** [uri]'s raw path (`/` when empty), query without the secret and fragment, each only when non-empty. */
    private fun pathOf(uri: URI): String {
        val path = uri.rawPath.orEmpty().ifEmpty { "/" }
        val query = withoutSecret(uri.rawQuery)
        val fragment = uri.rawFragment
        return buildString {
            append(path)
            if (!query.isNullOrEmpty()) append('?').append(query)
            if (!fragment.isNullOrEmpty()) append('#').append(fragment)
        }
    }

    /** [query] without any `phopencode_secret` pair; null when nothing is left. */
    fun withoutSecret(query: String?): String? =
        query?.split('&')?.filter { it.substringBefore('=') != BridgeSecret.PARAM }?.joinToString("&")?.ifEmpty { null }

    /**
     * An absolute, hierarchical `http(s)` address with a host, canonicalized to US-ASCII via
     * [URI.toASCIIString] (blocking BiDi control spoofing) and bounded to [MAX_URL_LENGTH], or null.
     */
    fun parseHttp(url: String): URI? {
        val parsed = parseRawHttp(url, maxLength = MAX_URL_LENGTH) ?: return null
        return canonicalHttp(parsed)
    }

    private fun canonicalHttp(parsed: URI): URI? {
        val ascii = parsed.toASCIIString()
        if (ascii.length > MAX_URL_LENGTH) return null
        val canonical = try {
            URI(ascii)
        } catch (_: URISyntaxException) {
            return null
        }
        if (canonical.isOpaque || canonical.host.isNullOrEmpty()) return null
        return canonical
    }

    private fun parseRawHttp(url: String, maxLength: Int?): URI? {
        if (maxLength != null && url.length > maxLength) return null
        if (hasUnpairedSurrogate(url)) return null
        if (url.any { it.isWhitespace() || it.isISOControl() }) return null
        val scheme = SCHEME.find(url)?.value?.dropLast(1)?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val parsed = try {
            URI(url)
        } catch (_: URISyntaxException) {
            return null
        }
        if (parsed.isOpaque || parsed.host.isNullOrEmpty()) return null
        return parsed
    }

    /** Rejects lone high/low UTF-16 surrogates before [URI.toASCIIString] can choke on them. */
    private fun hasUnpairedSurrogate(text: String): Boolean {
        var index = 0
        while (index < text.length) {
            val char = text[index]
            when {
                char.isHighSurrogate() -> {
                    if (index + 1 >= text.length || !text[index + 1].isLowSurrogate()) return true
                    index += 2
                }
                char.isLowSurrogate() -> return true
                else -> index++
            }
        }
        return false
    }

    fun isOn(origin: PreviewOrigin, uri: URI): Boolean =
        uri.scheme.equals("http", ignoreCase = true) &&
            uri.rawUserInfo == null &&
            uri.host == PreviewOrigin.HOST &&
            uri.port == origin.bridgePort
}
