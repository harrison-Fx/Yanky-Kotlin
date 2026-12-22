// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package yanky.engine

import java.io.File

/** A plain HTTP GET, for the one place that needs it (the archive lookup). Throws [HttpStatusException] for a non-200 answer, an IOException when unreachable. */
interface HttpGet { fun get(url: String, timeoutMs: Int): String }
class HttpStatusException(val code: Int) : RuntimeException("HTTP $code")

/** Opens a web address in the person's browser. false = nothing could open it. */
interface UrlOpener { fun open(url: String): Boolean }

/** The page must ask the person first: told through the bridge as {ok:false, need_consent:true}. */
class NeedConsent : RuntimeException("consent needed")

/**
 * "Find archived copies" of a private or deleted YouTube video, by the free service Find YouTube Video (TheTechRobo).
 * Only the 11-character video ID is ever sent, and only when the person taps the button (nothing in the engine calls this by itself).
 * Nothing is downloaded from an archive. Answers are kept for a while (setting `archive_remember`), one request at a time with a gap.
 */
class ArchiveLookup(
    private val http: HttpGet?, private val file: AtomicFile, private val state: State, private val log: Log,
    private val clock: () -> Long = System::currentTimeMillis, private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val base: String = API, private val gapMs: Long = GAP_MS,
) {
    companion object {
        const val API = "https://findyoutubevideo.thetechrobo.ca/api/v5/"
        const val SITE = "https://findyoutubevideo.thetechrobo.ca/"
        const val GAP_MS = 1500L
        const val TIMEOUT_MS = 20_000
        const val FOUND_TTL = 30L * 24 * 3600 * 1000
        const val NONE_TTL = 24L * 3600 * 1000
        const val MAX_KEPT = 500
        private val ID = Regex("[A-Za-z0-9_-]{11}")
        private val URL_RX = Regex("^https?://(?:www\\.|m\\.|music\\.)?(?:youtube\\.com/(?:watch\\?(?:[^#]*&)?v=|shorts/|embed/|live/|v/)|youtu\\.be/)([A-Za-z0-9_-]{11})(?![A-Za-z0-9_-])", RegexOption.IGNORE_CASE)
        private val I = RegexOption.IGNORE_CASE
        private val GONE = listOf(
            "private" to Regex("Private video|Video is private|This video is private", I),
            "terminated" to Regex("account .*terminated|channel .*terminated|account associated .* is closed", I),
            "removed" to Regex("has been removed|removed by the uploader|been deleted|video (is )?no longer available|Video unavailable|This video is unavailable|This video isn't available any more", I),
        )
        // Looks like "gone" but is a restriction: never offered.
        private val NOT_GONE = Regex("blocked it|copyright|not available in your country|in your country|geo|age.?restricted|confirm your age|Sign in to confirm|not a bot|members.only|Join this channel|HTTP Error 429|live event will begin|Premieres in", I)

        fun isId(s: String) = ID.matches(s)
        /** The 11-character ID of a YouTube link, or "". */
        fun youtubeId(url: String?): String = url?.trim()?.let { URL_RX.find(it)?.groupValues?.get(1) } ?: ""
        /** "private" | "removed" | "terminated" when an error text says the video no longer exists, else "". */
        fun goneKind(text: String?): String {
            if (text.isNullOrEmpty() || NOT_GONE.containsMatchIn(text)) return ""
            return GONE.firstOrNull { it.second.containsMatchIn(text) }?.first ?: ""
        }

        /** The service's answer boiled down to what the page shows. Throws IllegalArgumentException with a plain sentence. */
        fun summarise(id: String, data: Any?): Map<String, Any?> {
            val m = data as? Map<*, *> ?: throw IllegalArgumentException("The lookup service sent something unexpected.")
            if ((m["status"]?.toString() ?: "").startsWith("bad")) throw IllegalArgumentException("That isn't a valid video ID.")
            val keys = m["keys"] as? List<*> ?: throw IllegalArgumentException("The lookup service sent something unexpected.")
            val services = ArrayList<Map<String, Any?>>(); var nothing = 0L; var errors = 0L
            for (k in keys) {
                val s = k as? Map<*, *> ?: continue
                val links = ArrayList<Map<String, Any?>>()
                for (a in (s["available"] as? List<*>).orEmpty()) {
                    val l = a as? Map<*, *> ?: continue
                    val u = (l["url"]?.toString() ?: "")
                    if (!Regex("^https?://", I).containsMatchIn(u)) continue
                    links.add(linkedMapOf("url" to u.take(600), "title" to (l["title"]?.toString() ?: "").take(140), "note" to (l["note"]?.toString() ?: "").take(200)))
                }
                val found = s["archived"] == true || links.isNotEmpty()
                val err = s["error"]; val hasErr = err != null && err != false && err.toString().isNotEmpty()
                if (hasErr && !found) { errors++; continue }
                if (!found) { nothing++; continue }
                val tags = arrayListOf(if (s["metaonly"] == true) "Info only" else "Video copy")
                if (s["comments"] == true) tags.add("Comments")
                services.add(linkedMapOf("name" to (s["name"]?.toString() ?: "Unknown").take(60), "tags" to tags, "note" to (s["note"]?.toString() ?: "").take(240), "links" to links.take(6), "updated" to (s["lastupdated"]?.toString() ?: "").take(40)))
            }
            val copies = services.count { (it["tags"] as List<*>).contains("Video copy") }.toLong()
            return linkedMapOf("id" to id, "services" to services, "nothing" to nothing, "errors" to errors, "copies" to copies, "state" to if (copies > 0) "copy" else if (services.isNotEmpty()) "info" else "none")
        }
    }

    private class Entry(val t: Long, val r: Map<String, Any?>)
    private val cache = LinkedHashMap<String, Entry>()
    private val urls = HashSet<String>()
    private val net = Any()
    private var last = 0L
    @Volatile private var consent = false

    init {
        runCatching {
            val m = file.read { Json.parse(it) is Map<*, *> }?.let { Json.parse(it) as Map<*, *> }
            if ((m?.get("v") as? Number)?.toInt() == 1) (m["items"] as? Map<*, *>)?.forEach { (k, v) ->
                val id = k as? String ?: return@forEach; val e = v as? Map<*, *> ?: return@forEach
                val t = (e["t"] as? Number)?.toLong() ?: return@forEach
                @Suppress("UNCHECKED_CAST") val r = (e["r"] as? Map<String, Any?>) ?: return@forEach
                if (isId(id)) { cache[id] = Entry(t, r); addUrls(r) }
            }
        }
    }

    private fun addUrls(r: Map<String, Any?>) { for (s in (r["services"] as? List<*>).orEmpty()) for (l in ((s as? Map<*, *>)?.get("links") as? List<*>).orEmpty()) (l as? Map<*, *>)?.get("url")?.toString()?.let { urls.add(it) } }
    private fun fresh(e: Entry) = clock() - e.t < (if (e.r["state"] == "none") NONE_TTL else FOUND_TTL)

    private fun save() {
        if (state.get("archive_remember") != true) return
        synchronized(cache) {
            cache.entries.removeAll { !fresh(it.value) }
            if (cache.size > MAX_KEPT) cache.entries.sortedByDescending { it.value.t }.drop(MAX_KEPT).forEach { cache.remove(it.key) }
            runCatching { file.write(Json.write(linkedMapOf("v" to 1L, "items" to cache.mapValues { linkedMapOf("t" to it.value.t, "r" to it.value.r) })), { Json.parse(it) is Map<*, *> }) }
        }
    }

    /** The first-use screen was confirmed. Optionally: stop asking from now on. */
    fun consent(neverAsk: Boolean) { consent = true; if (neverAsk && state.get("archive_ask") == true) state.set("archive_ask", false) }

    /** The off switch and the first-use question, in that order. */
    fun gate() {
        if (state.get("archive_lookup") != true) throw IllegalArgumentException("Archive lookup is turned off in Settings.")
        if (state.get("archive_ask") == true && !consent) throw NeedConsent()
    }

    /** One lookup: the saved answer if fresh, otherwise one polite request. Returns the data for the page; throws IllegalArgumentException with a plain sentence. */
    fun lookup(id: String, kind: String, force: Boolean): Map<String, Any?> {
        require(isId(id)) { "That isn't a valid video ID." }
        synchronized(cache) { cache[id]?.takeIf { !force && fresh(it) } }?.let { return reply(it, kind, true) }
        val h = http ?: throw IllegalArgumentException("Archive lookup is not available.")
        val raw: String
        synchronized(net) {
            val wait = gapMs - (clock() - last)
            if (wait > 0) sleep(wait)
            try { raw = h.get(base + id, TIMEOUT_MS) }
            catch (t: HttpStatusException) { throw IllegalArgumentException(if (t.code == 429 || t.code == 503) "The lookup service is busy right now. Try again in a minute." else "The lookup service answered with an error (${t.code}).") }
            catch (t: Throwable) { throw IllegalArgumentException("Couldn't reach the lookup service. It may be down, or your connection dropped.") }
            finally { last = clock() }
        }
        val r = try { summarise(id, Json.parse(raw)) } catch (t: IllegalArgumentException) { throw t } catch (t: Throwable) { throw IllegalArgumentException("The lookup service sent something Yanky couldn't read.") }
        val e = Entry(clock(), r)
        synchronized(cache) { cache[id] = e; addUrls(r) }
        save()
        log.add("archive lookup: ${r["state"]}", "info")
        return reply(e, kind, false)
    }

    private fun reply(e: Entry, kind: String, cached: Boolean): Map<String, Any?> = LinkedHashMap(e.r).apply { put("kind", kind); put("cached", cached); put("checked_at", e.t) }

    /** Only addresses the service gave may be opened. */
    fun open(opener: UrlOpener?, url: String) {
        require(synchronized(cache) { url in urls }) { "That link didn't come from a lookup." }
        if (opener?.open(url) != true) throw IllegalArgumentException("Couldn't open the link.")
    }
    fun site(opener: UrlOpener?) { if (opener?.open(SITE) != true) throw IllegalArgumentException("Couldn't open the link.") }

    fun clear() {
        synchronized(cache) { cache.clear(); urls.clear() }
        runCatching { file.file.delete(); File(file.file.path + ".bak").delete() }
    }
}
