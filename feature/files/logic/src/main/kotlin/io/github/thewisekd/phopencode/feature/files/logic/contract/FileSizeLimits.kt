package io.github.thewisekd.phopencode.feature.files.logic.contract

import io.github.thewisekd.phopencode.core.storage_api.AppSettings

/**
 * Turns a configured `fileSizeLimitBytes` from settings into safe viewer and editor byte limits.
 *
 * Settings storage does not validate on read (see [AppSettings]), so non-positive values fall back
 * to the default and values above the 100 MiB Settings ceiling are capped. For the viewer,
 * the hard ceiling scales to 10x the warning threshold (matching the 1 MiB /
 * 10 MiB defaults) and caps at [MAX_CONFIGURED_BYTES] so raising the limit above 10 MiB never
 * leaves `warnBytes > maxBytes`.
 */
internal object FileSizeLimits {
    /** 100 MiB, matching the maximum configurable limit in Settings. */
    const val MAX_CONFIGURED_BYTES: Long = 100L shl 20

    private const val VIEWER_HARD_MULTIPLIER: Long = 10L

    fun availableHeapBytes(): Long = Runtime.getRuntime().run { maxMemory() - (totalMemory() - freeMemory()) }

    /**
     * The SFTP buffer and its copy coexist; decoding, line normalization and editor/viewer state
     * can each need several more copies. Budget at most 1/16 of remaining heap for the raw file,
     * leaving headroom for rendering and other work. This also bounds reads with unknown sizes.
     */
    fun readBudget(availableHeapBytes: Long): Long = (availableHeapBytes.coerceAtLeast(0L) / 16L)
        .coerceAtMost(MAX_CONFIGURED_BYTES)

    fun sanitize(configured: Long, fallback: Long = AppSettings.DEFAULT_FILE_SIZE_LIMIT_BYTES): Long {
        if (configured <= 0L) return fallback
        return configured.coerceAtMost(MAX_CONFIGURED_BYTES)
    }

    fun viewerWarnAndMax(configured: Long, fallbackWarn: Long): Pair<Long, Long> {
        val warn = sanitize(configured, fallbackWarn)
        val max = if (warn > MAX_CONFIGURED_BYTES / VIEWER_HARD_MULTIPLIER) {
            MAX_CONFIGURED_BYTES
        } else {
            warn * VIEWER_HARD_MULTIPLIER
        }
        return warn to max
    }
}
