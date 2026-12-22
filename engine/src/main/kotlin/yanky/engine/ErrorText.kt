// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package yanky.engine

/** Turns a raw tool message into one sentence for the card. The raw text goes to the log and to `error_detail`. */
object ErrorText {
    const val UNKNOWN = "Could not download this link. See the log for details."
    const val STALLED = "Stopped: no progress for a while."
    const val NO_SPACE = "No space left on device. Free some storage and try again."
    const val SAVE_STUCK = "Saving took too long and was stopped. Check your downloads before trying again."
    const val NEEDS_SIGN_IN = "This site needs you to be signed in, which Yanky cannot do for it yet."
    const val BLOCKED = "The site blocked the request. Updating yt-dlp (Settings) may help."
    const val NO_INTERNET = "No internet connection. Try again later."

    private val table: List<Pair<Regex, String>> = listOf(
        "no space left|ENOSPC" to NO_SPACE,
        "no progress" to STALLED,
        "confirm your age|age.restricted" to "This video is age-restricted.",
        "members.only|Join this channel|Private video|video is private" to "This video is private or members-only.",
        "not (made this video )?available in your (country|location)|geo.?restrict|blocked it in your country" to "This video is not available in your country.",
        "Video unavailable|video is unavailable|has been removed|no longer available|account .* terminated|HTTP Error 404|HTTP Error 410" to "This video is unavailable or was removed.",
        "client challenge|anti.?bot|captcha|verify you are (a )?human|Cloudflare" to BLOCKED,
        "HTTP Error 429|Too Many Requests|HTTP(?: Error)? 403|Forbidden" to "The site refused the link for now. Try again later.",
        "Requested format is not available|No video formats" to "That format is not available for this video.",
        "Unsupported URL|is not a valid URL" to "That link is not a video.",
        "Sign in|login required|Login details|registered users" to "This video needs you to sign in.",
        "only works when logged|logged.in|account credentials" to NEEDS_SIGN_IN,
        "timed out|timeout" to "The site took too long to answer.",
        "Errno 7|Errno 101|Errno 103|Errno 104|name resolution|No address associated|unreachable|Connection (reset|refused|aborted)|TransportError" to "The connection dropped while downloading.",
    ).map { (p, m) -> Regex(p, RegexOption.IGNORE_CASE) to m }

    fun plain(raw: String): String = table.firstOrNull { it.first.containsMatchIn(raw) }?.second ?: UNKNOWN
}
