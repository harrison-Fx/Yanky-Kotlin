// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package yanky.engine

import java.io.File
import java.net.URI

/**
 * One site Yanky can sign in to. This table is the only place a site is described.
 * [hosts]: the cookie file is passed ONLY for URLs on these hosts (whole host or parent domain, never a substring).
 * [proof]: groups of cookie NAMES; the sign-in counts as done when every name of at least one group is present (names only, never values).
 * [jarUrls]: where the sign-in window reads cookies from. [domains]: the domains written into the saved file.
 */
data class SiteDef(
    val id: String, val label: String, val loginUrl: String, val hosts: List<String>, val proof: List<List<String>>,
    val jarUrls: List<String>, val domains: List<String>,
) {
    fun proved(names: Set<String>) = proof.any { g -> g.all { it in names } }
}

/** Sites a saved sign-in can be used for. Hosts are matched whole (or as a parent domain), never by substring. */
object Sites {
    private val defs: List<SiteDef> = listOf(
        SiteDef("youtube", "YouTube", "https://accounts.google.com/ServiceLogin?service=youtube&continue=https%3A%2F%2Fwww.youtube.com%2F",
            listOf("youtube.com", "youtu.be", "youtube-nocookie.com"),
            listOf(listOf("SAPISID", "LOGIN_INFO"), listOf("__Secure-1PAPISID", "LOGIN_INFO"), listOf("__Secure-3PAPISID", "LOGIN_INFO")),
            listOf("https://www.youtube.com/"), listOf(".youtube.com")),
        SiteDef("x", "X", "https://x.com/i/flow/login", listOf("x.com", "twitter.com"),
            listOf(listOf("auth_token", "ct0")), listOf("https://x.com/"), listOf(".x.com", ".twitter.com")),
        SiteDef("instagram", "Instagram", "https://www.instagram.com/accounts/login/", listOf("instagram.com"),
            listOf(listOf("sessionid", "ds_user_id")), listOf("https://www.instagram.com/"), listOf(".instagram.com")),
        SiteDef("tiktok", "TikTok", "https://www.tiktok.com/login", listOf("tiktok.com"),
            listOf(listOf("sessionid"), listOf("sid_tt")), listOf("https://www.tiktok.com/"), listOf(".tiktok.com")),
        SiteDef("facebook", "Facebook", "https://www.facebook.com/login/", listOf("facebook.com", "fb.watch"),
            listOf(listOf("c_user", "xs")), listOf("https://www.facebook.com/"), listOf(".facebook.com")),
        SiteDef("reddit", "Reddit", "https://www.reddit.com/login/", listOf("reddit.com"),
            listOf(listOf("reddit_session")), listOf("https://www.reddit.com/"), listOf(".reddit.com")),
    )
    val all: List<String> = defs.map { it.id }
    fun def(site: String): SiteDef? = defs.firstOrNull { it.id == site }
    fun label(site: String) = def(site)?.label ?: site
    fun forUrl(url: String): String? {
        val host = runCatching { URI(url.trim()).host }.getOrNull()?.lowercase()?.trimEnd('.') ?: return null
        return defs.firstOrNull { d -> d.hosts.any { host == it || host.endsWith(".$it") } }?.id
    }
}

/** [state] is signed_out, signed_in or expired. [savedAt] is "yyyy-MM-dd HH:mm" or "", and changes with every new sign-in. */
data class SiteStatus(val state: String, val savedAt: String)

/** The saved sign-ins. Implementations must never log or return cookie values. */
interface CookieStore {
    fun status(site: String): SiteStatus
    /** A private, writable copy of the site's cookie file for one job (yt-dlp rewrites it), or null when there is none. */
    fun copy(site: String): File?
    /** The sign-in saved at [savedAt] no longer works. Ignored if a newer one has replaced it. */
    fun markExpired(site: String, savedAt: String)
    fun clear(site: String)
}

/** Opens the platform's sign-in screen. */
interface SignIn { fun start(site: String) }

/** What a failed download says about the sign-in. */
object SignInErrors {
    private val needed = listOf("Sign in to confirm", "confirm your age", "age-restricted", "Login details are needed", "login required",
        "only available to registered users", "Sign in if you've been granted access", "cookies are no longer valid",
        "requiring login", "cookies are needed", "--cookies for the authentication")
    /** With a saved sign-in, only these mean the sign-in itself is bad. Members-only, private or age checks do not. */
    private val broken = listOf("cookies are no longer valid", "Login details are needed", "login required", "requiring login",
        "Sign in to confirm you're not a bot", "Sign in to confirm you’re not a bot")
    fun needsSignIn(msg: String) = needed.any { msg.contains(it, ignoreCase = true) }
    fun signInBroken(msg: String) = broken.any { msg.contains(it, ignoreCase = true) }
}
