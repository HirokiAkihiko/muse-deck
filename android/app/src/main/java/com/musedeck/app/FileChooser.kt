package com.musedeck.app

/**
 * Pure logic for the account WebView file chooser.
 *
 * The platform `FileChooserParams.createIntent()` builds an
 * ACTION_GET_CONTENT intent. On Samsung foldables that lands in
 * My Files in multi-select checkbox mode: tapping a file only
 * ticks it, the confirm affordance is easy to miss, and tapping
 * "Batal" silently returns nothing to the page — the user sees
 * "cannot send file" even though the picker opened. We build an
 * ACTION_OPEN_DOCUMENT (SAF) intent instead: one tap selects,
 * long-press multi-selects when the page asked for multiple.
 */

private val EXTENSION_MIME = mapOf(
    "png" to "image/png", "jpg" to "image/jpeg",
    "jpeg" to "image/jpeg", "gif" to "image/gif",
    "webp" to "image/webp", "bmp" to "image/bmp",
    "svg" to "image/svg+xml", "heic" to "image/heic",
    "mp4" to "video/mp4", "mov" to "video/quicktime",
    "webm" to "video/webm", "mkv" to "video/x-matroska",
    "mp3" to "audio/mpeg", "wav" to "audio/wav",
    "m4a" to "audio/mp4", "ogg" to "audio/ogg",
    "pdf" to "application/pdf", "txt" to "text/plain",
    "md" to "text/markdown", "csv" to "text/csv",
    "json" to "application/json", "zip" to "application/zip",
    "doc" to "application/msword",
    "docx" to
        "application/vnd.openxmlformats-officedocument" +
        ".wordprocessingml.document",
    "xls" to "application/vnd.ms-excel",
    "xlsx" to
        "application/vnd.openxmlformats-officedocument" +
        ".spreadsheetml.sheet",
    "ppt" to "application/vnd.ms-powerpoint",
    "pptx" to
        "application/vnd.openxmlformats-officedocument" +
        ".presentationml.presentation",
    "apk" to "application/vnd.android.package-archive",
)

private val MIME_PATTERN = Regex(
    """^([a-z0-9!#$&^_.+-]+|\*)/([a-z0-9!#$&^_.+-]+|\*)$"""
)

/**
 * Normalise a page input's accept list into SAF intent fields:
 * the intent `type` plus EXTRA_MIME_TYPES (empty when the type
 * alone is enough). Extensions (".pdf") become MIME types;
 * unknown entries are dropped, and if nothing usable remains
 * the picker accepts everything rather than nothing.
 */
fun fileChooserMimeSpec(
    acceptTypes: Array<String>?
): Pair<String, Array<String>> {
    val mimes = LinkedHashSet<String>()
    for (raw in acceptTypes ?: emptyArray()) {
        for (part in raw.split(',')) {
            val entry = part.trim().lowercase()
            when {
                entry.isEmpty() -> Unit
                entry.startsWith(".") ->
                    EXTENSION_MIME[entry.drop(1)]
                        ?.let { mimes.add(it) }
                MIME_PATTERN.matches(entry) -> mimes.add(entry)
            }
        }
    }
    return when {
        mimes.isEmpty() || "*/*" in mimes ->
            "*/*" to emptyArray()
        mimes.size == 1 -> mimes.first() to emptyArray()
        else -> "*/*" to mimes.toTypedArray()
    }
}

/** Dedupe picker URIs, preserving order, dropping blanks. */
fun dedupeChooserUris(uris: List<String?>): List<String> {
    val seen = LinkedHashSet<String>()
    for (uri in uris) {
        val value = uri?.trim().orEmpty()
        if (value.isNotEmpty()) seen.add(value)
    }
    return seen.toList()
}

enum class FileChooserOutcome { SELECTED, CANCELLED, EMPTY }

/**
 * Classify a picker result so the UI can say what happened
 * instead of returning to the chat in silence.
 */
fun fileChooserOutcome(
    resultOk: Boolean,
    uriCount: Int
): FileChooserOutcome = when {
    !resultOk -> FileChooserOutcome.CANCELLED
    uriCount > 0 -> FileChooserOutcome.SELECTED
    else -> FileChooserOutcome.EMPTY
}
