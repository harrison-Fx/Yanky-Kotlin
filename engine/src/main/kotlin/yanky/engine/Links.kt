// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package yanky.engine

import java.net.URI

/** YouTube links that are not a single video are refused before anything is queued. Other sites are never judged here. */
object Links {
    const val PLAYLIST = "Playlists are not supported yet. Paste a link to a single video."
    const val CHANNEL = "Channels are not supported yet. Paste a link to a single video."
    const val NOT_VIDEO = "That link is not a video."
    const val MIX = "YouTube Mixes are made up on the fly and cannot be downloaded. Open one video and paste its link instead."
    const val NOT_PLAYLIST = "That link is not a playlist."

    private val notVideo = setOf("feed", "results", "hashtag", "gaming", "premium", "account", "library", "browse", "trending")

    private fun query(u: URI, name: String): String? =
        (u.rawQuery ?: "").split('&').firstOrNull { it.substringBefore('=') == name }?.substringAfter('=', "")

    /** The list id of a YouTube playlist link (`/playlist?list=ID`, or `/watch?list=ID` with no video), else null. A video opened from a list is not one. */
    fun playlistId(url: String): String? {
        if (Sites.forUrl(url) != "youtube") return null
        val u = runCatching { URI(url.trim()) }.getOrNull() ?: return null
        val host = u.host?.lowercase()?.trimEnd('.') ?: return null
        if (host == "youtu.be") return null
        val first = (u.rawPath ?: "").split('/').filter { it.isNotEmpty() }.firstOrNull() ?: return null
        val list = query(u, "list")?.takeIf { Regex("[A-Za-z0-9_-]{2,80}").matches(it) } ?: return null
        return when (first) {
            "playlist" -> list
            "watch" -> if (query(u, "v").isNullOrEmpty()) list else null
            else -> null
        }
    }

    /** A Mix (list id starting with RD) is made up on the fly, so it has no fixed list of videos. */
    fun isMix(listId: String) = listId.startsWith("RD")

    /** Why [url] cannot be opened as a playlist. */
    fun playlistRefusal(url: String): String {
        val id = playlistId(url)
        if (id != null) return if (isMix(id)) MIX else NOT_PLAYLIST
        return when (val r = refusal(url)) { null, PLAYLIST -> NOT_PLAYLIST; else -> r }
    }

    /** The video id in a YouTube link (`watch?v=`, `youtu.be/`, `shorts/`, `live/`, `embed/`), or null. */
    fun videoId(url: String): String? {
        if (Sites.forUrl(url) != "youtube") return null
        val u = runCatching { URI(url.trim()) }.getOrNull() ?: return null
        val host = u.host?.lowercase()?.trimEnd('.') ?: return null
        val seg = (u.rawPath ?: "").split('/').filter { it.isNotEmpty() }
        val id = when {
            host == "youtu.be" -> seg.firstOrNull()
            seg.firstOrNull() == "watch" -> query(u, "v")
            seg.firstOrNull() in setOf("shorts", "live", "embed", "v") -> seg.getOrNull(1)
            else -> null
        }
        return id?.takeIf { Regex("[A-Za-z0-9_-]{6,20}").matches(it) }
    }

    /** [text] if it is exactly one web link (http or https, a host with a dot, no spaces or line breaks), else null. For text copied to the clipboard. */
    fun singleLink(text: String?): String? {
        val t = text?.trim() ?: return null
        if (t.length !in 8..2000 || t.any { it.isWhitespace() || it < ' ' }) return null
        val u = runCatching { URI(t) }.getOrNull() ?: return null
        if (u.scheme?.lowercase() !in setOf("http", "https")) return null
        val host = u.host ?: return null
        return if (host.contains('.')) t else null
    }

    fun refusal(url: String): String? {
        if (Sites.forUrl(url) != "youtube") return null
        val u = runCatching { URI(url.trim()) }.getOrNull() ?: return null
        val host = u.host?.lowercase()?.trimEnd('.') ?: return null
        val seg = (u.rawPath ?: "").split('/').filter { it.isNotEmpty() }
        if (host == "youtu.be") return if (seg.isEmpty()) NOT_VIDEO else null
        val first = seg.firstOrNull() ?: return NOT_VIDEO
        val params = (u.rawQuery ?: "").split('&').map { it.substringBefore('=') }.toSet()
        return when {
            first == "playlist" && params.contains("list") && playlistId(url)?.let { isMix(it) } == true -> MIX
            first == "playlist" || first == "watch_videos" -> PLAYLIST
            first == "embed" && seg.getOrNull(1) == "videoseries" -> PLAYLIST
            // A video opened from a playlist (?v=...&list=...) stays one video.
            first == "watch" -> if ("v" !in params && "list" in params) PLAYLIST else null
            // A channel's /live is the video being broadcast now.
            first.startsWith("@") || first.startsWith("%40") || first == "channel" || first == "c" || first == "user" -> if (seg.last() == "live") null else CHANNEL
            first in notVideo -> NOT_VIDEO
            else -> null
        }
    }
}
