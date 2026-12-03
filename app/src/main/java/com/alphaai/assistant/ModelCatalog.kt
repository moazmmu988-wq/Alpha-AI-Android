package com.alphaai.assistant

import java.util.Locale

/** Small formatting helpers that outlived the on-device model catalog. */
object ModelCatalog {

    fun formatSize(bytes: Long): String = when {
        bytes >= 1_000_000_000L -> String.format(Locale.US, "%.1f GB", bytes / 1e9)
        bytes >= 1_000_000L -> String.format(Locale.US, "%.0f MB", bytes / 1e6)
        bytes >= 1_000L -> String.format(Locale.US, "%.0f KB", bytes / 1e3)
        else -> "$bytes B"
    }
}
