// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package yanky.engine

/** Replace unpaired UTF-16 surrogates (they cannot be encoded as UTF-8 and silently turn into '?'). */
fun String.fixSurrogates(): String {
    val sb = StringBuilder(length); var i = 0
    while (i < length) {
        val c = this[i]
        if (Character.isHighSurrogate(c) && i + 1 < length && Character.isLowSurrogate(this[i + 1])) { sb.append(c).append(this[i + 1]); i += 2 }
        else if (Character.isSurrogate(c)) { sb.append('_'); i++ } else { sb.append(c); i++ }
    }
    return sb.toString()
}

object Naming {
    private val bad = Regex("[\\\\/:*?\"<>|\\u0000-\\u001F\\u007F]")
    private val reserved = setOf("CON", "PRN", "AUX", "NUL") + (1..9).flatMap { listOf("COM$it", "LPT$it") }

    /** A safe folder name for a playlist: the same rules as file names, at most [maxBytes] UTF-8 bytes, "Playlist" when nothing usable is left. */
    fun safeFolder(title: String?, maxBytes: Int = 80): String {
        var b = bad.replace((title ?: "").fixSurrogates(), "_").replace(Regex("\\s+"), " ").trim().trimStart('.', ' ').trimEnd('.', ' ')
        if (b.isEmpty() || b.all { it == '_' || it == '.' }) return "Playlist"
        if (b.uppercase().substringBefore('.') in reserved) b = "_$b"
        while (b.isNotEmpty() && b.toByteArray(Charsets.UTF_8).size > maxBytes) b = b.substring(0, b.offsetByCodePoints(b.length, -1))
        return b.trimEnd('.', ' ').ifEmpty { "Playlist" }
    }

    /** A safe display name: no illegal characters, no reserved names, at most [maxBytes] UTF-8 bytes including the extension, unique per [taken]. */
    fun safeName(title: String, ext: String, maxBytes: Int = 200, taken: (String) -> Boolean = { false }): String {
        val e = ext.filter { it.isLetterOrDigit() }.take(8).lowercase().ifEmpty { "bin" }
        var base = bad.replace(title.fixSurrogates(), "_").trim().trimEnd('.', ' ')
        base = base.replace(Regex("\\s+"), " ")
        if (base.isEmpty() || base.all { it == '_' || it == '.' }) base = "video"
        if (base.uppercase().substringBefore('.') in reserved) base = "_$base"
        fun fits(b: String, suffix: String) = (b + suffix + "." + e).toByteArray(Charsets.UTF_8).size <= maxBytes
        fun cut(b: String, suffix: String): String {
            var s = b
            while (s.isNotEmpty() && !fits(s, suffix)) s = s.substring(0, s.offsetByCodePoints(s.length, -1))
            return s.trimEnd('.', ' ').ifEmpty { "video" }
        }
        var n = 1
        while (true) {
            val suffix = if (n == 1) "" else " ($n)"
            val name = cut(base, suffix) + suffix + "." + e
            if (!taken(name)) return name
            n++
            if (n > 10_000) return "video-${System.nanoTime()}.$e"
        }
    }
}
