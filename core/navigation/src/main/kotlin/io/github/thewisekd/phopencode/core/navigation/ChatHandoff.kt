package io.github.thewisekd.phopencode.core.navigation

import java.nio.charset.CharacterCodingException
import kotlinx.serialization.json.Json

/**
 * An already re-encoded image, never a route argument. Construction copies the input; the caller
 * owns and should wipe both that input and any snapshots obtained through [bytes]. The current
 * owner closes the image on discard, or transfers ownership with [ChatHandoffStore.offer].
 */
class PendingImage private constructor(
    val mimeType: String,
    val fileName: String,
    private var content: ByteArray?,
) : AutoCloseable {
    constructor(bytes: ByteArray, mimeType: String, fileName: String) : this(mimeType, fileName, null) {
        require(bytes.size in 1..MAX_BYTES)
        require(mimeType == "image/png" || mimeType == "image/jpeg" || mimeType == "image/webp")
        require(fileName.fitsUtf8(255) && '/' !in fileName && isProjectPath(fileName))
        content = bytes.copyOf()
    }

    /** An independent snapshot, empty after close or transfer. */
    val bytes: ByteArray
        @Synchronized get() = content?.copyOf() ?: byteArrayOf()

    /** Invalidate all aliases of the sender's handle, without another multi-MiB copy. */
    @Synchronized
    internal fun move(): PendingImage? {
        val owned = content ?: return null
        content = null
        return PendingImage(mimeType, fileName, owned)
    }

    @Synchronized
    override fun close() {
        content?.fill(0)
        content = null
    }

    override fun toString(): String = "PendingImage(***)"

    companion object {
        const val MAX_BYTES = 4 * 1024 * 1024
    }
}

/** Memory only: never put the payload, its text or its image into saved state or a [Route]. */
class ChatHandoffPayload(
    val text: String? = null,
    val filePath: String? = null,
    val image: PendingImage? = null,
) {
    init {
        require(text == null || text.fitsUtf8(MAX_TEXT_BYTES))
        require(filePath == null || isProjectPath(filePath))
        require(!text.isNullOrBlank() || filePath != null || image != null)
    }

    override fun toString(): String = "ChatHandoffPayload(***)"

    companion object {
        const val MAX_TEXT_BYTES = 8 * 1024
    }
}

private fun String.fitsUtf8(limit: Int): Boolean = length <= limit && try {
    encodeToByteArray(throwOnInvalidSequence = true).size <= limit
} catch (_: CharacterCodingException) {
    false
}

private fun isProjectPath(path: String): Boolean =
    path.fitsUtf8(4096) && path.isNotBlank() && path.none { it.isISOControl() || it == '\\' } &&
        ':' !in path.substringBefore('/') && path.split('/').none { it.isEmpty() || it == "." || it == ".." }

/** Viewer and Git routes may carry absolute paths. Only attach a file relative to this project. */
fun projectRelativePath(directory: String, path: String): String? {
    val relative = if (path.startsWith('/')) {
        if (!directory.startsWith('/')) return null
        path.removePrefix(directory.trimEnd('/') + "/")
    } else path
    return relative.takeIf(::isProjectPath)
}

/**
 * A process-local, thread-safe mailbox for the active connection. In the app [currentGeneration]
 * reads `ConnectionState.Connected.generation` directly, or null while disconnected. Call [scope]
 * on connection changes for eager cleanup and [clear] on wipe. Every access also checks synchronously
 * in case it beats that observer. The default is for a single fixed connection.
 */
class ChatHandoffStore(private val currentGeneration: () -> Long? = { 0L }) {
    class Scope internal constructor(internal val generation: Long)

    private var active: Scope? = null
    private val pending = mutableMapOf<String, ChatHandoffPayload>()

    /** Capture when binding a screen, before asynchronous work, and pass back to offer/consume. */
    @Synchronized
    fun scope(): Scope? {
        val generation = currentGeneration()
        if (generation != active?.generation) {
            clear()
            active = generation?.let(::Scope)
        }
        return active
    }

    /**
     * Takes ownership of the image even on rejection. True means the session can be popped back
     * to; a stale screen, full mailbox or already transferred image leaves any newer offer intact.
     */
    @Synchronized
    fun offer(sessionId: String, payload: ChatHandoffPayload, scope: Scope? = scope()): Boolean {
        if (scope !== this.scope() || scope == null || sessionId.isBlank() ||
            (pending.size >= MAX_PENDING && sessionId !in pending)
        ) {
            payload.image?.close()
            return false
        }
        val owned = if (payload.image == null) payload else {
            val image = payload.image.move() ?: return false
            ChatHandoffPayload(payload.text, payload.filePath, image)
        }
        pending.put(sessionId, owned)?.image?.close()
        return true
    }

    /** Removes once; ownership of any image passes to the caller. */
    @Synchronized
    fun consume(sessionId: String, scope: Scope? = scope()): ChatHandoffPayload? =
        if (scope === this.scope() && scope != null) pending.remove(sessionId) else null

    /** Discard a pending offer, e.g. if popping back to the chat failed. */
    @Synchronized
    fun clear(sessionId: String, scope: Scope? = scope()) {
        consume(sessionId, scope)?.image?.close()
    }

    /** Wipe all pending images and revoke even in-flight work from the previous scope. */
    @Synchronized
    fun clear() {
        active = null
        pending.values.forEach { it.image?.close() }
        pending.clear()
    }

    companion object {
        /** Bound the whole mailbox to at most 16 MiB of image data, across all sessions. */
        const val MAX_PENDING = 4
    }
}

/** Bounded Markdown for the composer. All untrusted fields, including paths, go inside the fence. */
object ChatSnippets {
    private const val LIMIT = ChatHandoffPayload.MAX_TEXT_BYTES
    private val bridgeSecret = Regex("phopencode_secret=[^\\s&#]*", RegexOption.IGNORE_CASE)
    private val webAddress = Regex("https?://\\S+", RegexOption.IGNORE_CASE)
    private val queryKey = Regex("""\?[\w.-]+""")
    // Even a single non-whitespace run can contain multiple addresses, e.g. a comma-separated list.
    private val userInfo = Regex("(https?://|^//)[^/]*@", RegexOption.IGNORE_CASE)
    private val partialAuthority = Regex("""(?:https?:)?//[^/\s?#]*\z""", RegexOption.IGNORE_CASE)

    /** A cut through URL user info can lose the '@' needed for redaction. Drop that trailing address. */
    fun boundedConsoleText(text: String, limit: Int): String {
        if (text.length <= limit) return text
        val end = if (limit > 0 && text[limit - 1].isHighSurrogate() && text[limit].isLowSurrogate()) limit - 1 else limit
        return partialAuthority.replaceFirst(text.substring(0, end), "…")
    }

    /** Pass an already secret-stripped console entry. Do not forward URL credentials or queries. */
    fun console(level: String, kind: String, url: String?, message: String, line: Int? = null): String {
        val source = url?.takeIf { it.length <= 4096 }?.let(::redactUrl)?.takeIf { it.isNotBlank() }
        // The WebView may report the address as the message itself, even without a source.
        val text = boundedConsoleText(message, LIMIT + 1)
        val safeText = if (kind == "RefusedRequest" || message == url) {
            redactUrl(text)
        } else {
            redactMessage(text)
        }
        val body = buildString {
            append("Preview console: ${level.take(64)} / ${kind.take(64)}\n")
            if (source != null) append("$source${location(line)}\n")
            append(safeText)
        }
        return fenced("text", bridgeSecret.replace(body, "***"))
    }

    private fun redactMessage(text: String): String = buildString {
        var start = 0
        for (match in webAddress.findAll(text)) {
            append(text, start, match.range.first)
            append(redactUrl(match.value))
            start = match.range.last + 1
            // Raw URLs can have whitespace before a query, another parameter or a fragment.
            var next = start
            while (next < text.length && text[next].isWhitespace()) next++
            if (next == text.length || text[next] in "?&#;") return@buildString
            val marker = match.value.indexOfFirst { it == '?' || it == '#' }
            if (marker >= 0) {
                if (!text[next].isLetterOrDigit() || !completeQueryValue(match.value.substring(marker))) return@buildString
            }
        }
        append(text, start, text.length)
    }

    // Whitespace may be part of a raw query. Keep subsequent text only after a complete,
    // self-delimited value. Don't attempt to parse nested structures from an untrusted page.
    private fun completeQueryValue(query: String): Boolean {
        if (!queryKey.matches(query.substringBefore('='))) return false
        val value = query.substringAfter('=', "")
        if (value.isEmpty() || value.first() !in "\"[{" || value.drop(1).any { it == '[' || it == '{' }) return false
        return try {
            Json.parseToJsonElement(value)
            true
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    private fun redactUrl(url: String): String {
        val address = url.trim().substringBefore('?').substringBefore('#')
        if (':' in address.substringBefore('/') && !address.startsWith("http://", ignoreCase = true) &&
            !address.startsWith("https://", ignoreCase = true)
        ) return "***"
        return userInfo.replace(address, "$1")
    }

    fun file(path: String, excerpt: String, line: Int? = null): String {
        require(isProjectPath(path))
        return fenced("text", "File: $path${location(line)}\n${excerpt.take(LIMIT + 1)}")
    }

    fun diff(path: String, excerpt: String, hunkHeader: String? = null): String {
        require(isProjectPath(path))
        val header = hunkHeader?.let { it.take(1024) + "\n" }.orEmpty()
        return fenced("diff", "Diff: $path\n$header${excerpt.take(LIMIT + 1)}")
    }

    private fun location(line: Int?): String = line?.let { ":$it" }.orEmpty()

    /** Use a longer fence than any backtick run. Even a body made entirely of ticks must fit. */
    private fun fenced(language: String, body: String): String {
        val bytes = body.encodeToByteArray()
        var available = LIMIT - language.length - 2 // newlines around the body
        var length = minOf(bytes.size, available)
        while (true) {
            var width = 3
            var run = 0
            for (index in 0 until length) {
                run = if (bytes[index] == '`'.code.toByte()) run + 1 else 0
                width = maxOf(width, run + 1)
            }
            val room = available - 2 * width
            if (length <= room) {
                val fence = "`".repeat(width)
                val suffix = if (length < bytes.size) "…" else ""
                return "$fence$language\n${bytes.decodeToString(endIndex = length)}$suffix\n$fence"
            }
            available = LIMIT - language.length - 2 - 3 // also reserve the UTF-8 ellipsis
            length = maxOf(length / 2, available - 2 * width)
            while (length > 0 && bytes[length].toInt() and 0xc0 == 0x80) length--
        }
    }
}
