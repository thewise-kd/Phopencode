package io.github.thewisekd.phopencode.core.api_http.base

import okio.Buffer

// Four 4 MiB images take just over 21 MiB in Base64. Allow some room for re-encoding,
// and two such prompts in a list. This is a transfer allowance, not a buffer size.
private const val PROMPT_BYTES = 24L * 1024 * 1024

/** The exact paths to Prompt.FileAttachment.data. A null path component denotes an array. */
internal enum class AttachmentPath(val allowance: Long, vararg val keys: String?) {
    Prompt(PROMPT_BYTES, "data", "payload", "files", null, "data"),
    Inbox(2 * PROMPT_BYTES, "data", null, "payload", "files", null, "data"),
    History(2 * PROMPT_BYTES, "data", null, "files", null, "data"),
    Event(PROMPT_BYTES, "data", "item", "payload", "files", null, "data"),
}

/**
 * Copies JSON across arbitrary read boundaries without collecting the Base64 strings that
 * the model discards. Only literal keys and plain Base64 match: leave escapes and all JSON
 * syntax for the regular decoder to validate. Tool inputs and metadata can also have `files`
 * or `data` keys, so track the entire path. No stack or unbounded token storage is needed:
 * below an unmatched container we only count nesting until we leave it.
 */
internal class AttachmentFilter(path: AttachmentPath) {
    private val keys = path.keys
    private var depth = 0
    private var matched = 0
    private var matchingValue = false
    private val key = StringBuilder()
    private var quoted = false
    private var escaped = false
    private var dropping = false
    var skipped = 0L
        private set

    fun copy(input: Buffer, count: Long, output: Buffer) {
        val before = output.size
        repeat(count.toInt()) {
            val byte = input.readByte().toInt()
            val c = byte.toChar()
            if (dropping && (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '+' || c == '/' || c == '=')) {
                return@repeat
            }
            dropping = false
            output.writeByte(byte)
            if (quoted) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> {
                        escaped = true
                        key.clear() // Escaped names cannot be literal keys.
                        key.append('\\')
                    }
                    c == '"' -> quoted = false
                    key.length <= 7 -> key.append(c) // Longest key is "payload"; keep one extra to reject prefixes.
                }
            } else when (c) {
                '"' -> {
                    quoted = true
                    key.clear()
                    dropping = matchingValue && matched == keys.size
                    matchingValue = false
                }
                ':' -> matchingValue = depth == matched && depth > 0 && key.contentEquals(keys[depth - 1])
                ',' -> matchingValue = false
                '{', '[' -> {
                    val onPath = depth == 0 || matchingValue || (depth == matched && keys[depth - 1] == null)
                    if (onPath && depth < keys.size && (c == '[') == (keys[depth] == null)) matched++
                    depth++
                    matchingValue = false
                }
                '}', ']' -> {
                    depth = (depth - 1).coerceAtLeast(0)
                    matched = minOf(matched, depth)
                    matchingValue = false
                }
            }
        }
        skipped += count - (output.size - before)
    }
}
