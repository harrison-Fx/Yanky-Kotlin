// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package yanky.engine

import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** One entry of a playlist as the lister reports it. Unavailable (deleted, private) videos come with no title. */
data class PlaylistRow(
    val id: String, val title: String?, val duration: Long?,
    val playlistTitle: String? = null, val playlistId: String? = null, val count: Int? = null,
)

/** Reads a playlist's entries without opening each video. [onRow] is called as rows arrive. Throws PortError (yt-dlp's message) or Canceled. */
interface PlaylistSource {
    fun list(url: String, cancel: CancelToken, cookies: File?, onRow: (PlaylistRow) -> Unit)
}

/** Opens a sub-folder of the Yanky folder in the platform's file app. Throws if that is not possible. */
interface FolderOpener { fun open(folder: String) }

/** A video to queue from a list: its link, the title already known, and the folder it is saved in. */
data class NewJob(val url: String, val title: String? = null, val folder: String = "")

/** The playlist screen's back end: one list is read at a time; the page polls [get] and then adds the chosen videos with one batch. */
class Playlists(
    private val source: PlaylistSource?, private val queue: Queue, private val cookies: CookieStore?, private val folders: Folders,
    private val saved: Saved, private val archive: Archive, private val state: State, private val log: Log, private val network: NetworkState?,
) {
    companion object {
        const val SIGN_IN = "Sign in to Yanky to use this list"
        const val COULD_NOT_OPEN = "Yanky could not open that list. Check that it is yours and that your YouTube sign-in still works."
        const val CANT_READ = "Yanky could not read that playlist. See the log for details."
        const val MAX_ROWS = 5000
        private val gone = setOf("[Private video]", "[Deleted video]")
    }

    private class Session(val listId: String, val url: String) {
        val cancel = CancelToken()
        val rows = ArrayList<PlaylistRow>()      // guarded by this
        @Volatile var phase = "loading"          // loading, ready, failed
        @Volatile var error: String? = null
        @Volatile var title: String? = null
        @Volatile var count: Int? = null
        @Volatile var truncated = false
    }

    @Volatile private var current: Session? = null
    private val threads = AtomicInteger()

    private fun available(r: PlaylistRow) = !r.title.isNullOrBlank() && r.title !in gone

    @Synchronized fun start(url: String): Map<String, Any?> {
        val src = source ?: throw IllegalArgumentException("Playlists are not available.")
        val u = url.trim()
        val id = Links.playlistId(u) ?: throw IllegalArgumentException(Links.playlistRefusal(u))
        if (Links.isMix(id)) throw IllegalArgumentException(Links.MIX)
        current?.cancel?.cancel("replaced")
        val s = Session(id, "https://www.youtube.com/playlist?list=$id")
        current = s
        Thread({ read(src, s) }, "playlist-" + threads.incrementAndGet()).apply { isDaemon = true; start() }
        return mapOf("started" to true)
    }

    @Synchronized fun cancel(): Boolean {
        val s = current ?: return false
        s.cancel.cancel("user"); current = null
        return true
    }

    private fun read(src: PlaylistSource, s: Session) {
        var cookieFile: File? = null
        val site = Sites.forUrl(s.url)
        val signedIn = site != null && cookies?.status(site)?.state == "signed_in"
        val t0 = System.currentTimeMillis()
        try {
            if (signedIn && site != null) cookieFile = runCatching { cookies?.copy(site) }.getOrNull()
            log.add("Reading a playlist" + if (cookieFile != null) " with your ${Sites.label(site.orEmpty())} sign-in" else "", "info")
            src.list(s.url, s.cancel, cookieFile) { r ->
                synchronized(s) {
                    if (s.title == null) s.title = r.playlistTitle
                    if (s.count == null) s.count = r.count
                    s.rows.add(r)
                    if (s.rows.size >= MAX_ROWS) { s.truncated = true; s.cancel.cancel("enough") }
                }
            }
            finish(s, t0)
        } catch (c: Canceled) {
            if (c.reason == "enough") finish(s, t0)
        } catch (e: PortError) {
            if (s.cancel.isCanceled) return
            val raw = e.message.orEmpty()
            s.error = explain(raw, cookieFile != null); s.phase = "failed"
            log.add("Playlist: ${s.error}", "warn")
            log.add(Log.redact(raw, s.url).take(300), "warn")
        } catch (t: Throwable) {
            if (s.cancel.isCanceled) return
            s.error = CANT_READ; s.phase = "failed"
            log.add("Playlist: ${t.javaClass.simpleName}: ${(t.message ?: "").take(200)}", "warn")
        } finally { cookieFile?.delete() }
    }

    private fun finish(s: Session, t0: Long) {
        s.phase = "ready"
        val n = synchronized(s) { s.rows.size }
        log.add("Playlist read: $n videos in ${(System.currentTimeMillis() - t0 + 500) / 1000} s", "info")
    }

    private fun explain(raw: String, signedIn: Boolean): String = when {
        network != null && !network.isOnline() -> ErrorText.NO_INTERNET
        listOf("does not exist", "private", "Sign in", "login").any { raw.contains(it, ignoreCase = true) } -> if (signedIn) COULD_NOT_OPEN else SIGN_IN
        else -> ErrorText.plain(raw).takeIf { it != ErrorText.UNKNOWN } ?: CANT_READ
    }

    private fun skipOn() = state.get("skip_seen") as? Boolean ?: true

    /** Where an already downloaded video is, or null when it is not in the history (or the history is switched off). */
    private fun have(id: String, audioOnly: Boolean, fmt: String): Map<String, Any?>? {
        if (!skipOn()) return null
        // The video id, or the same video saved earlier by pasting its plain watch link.
        val keys = listOf(seenKey(id, audioOnly, fmt), seenKey("url:https://www.youtube.com/watch?v=$id", audioOnly, fmt))
        if (keys.none { archive.contains(it) }) return null
        val rec = keys.firstNotNullOfOrNull { saved.get(it) }
        val folder = rec?.folder ?: ""
        return linkedMapOf("path" to Saved.shown(folder), "folder" to folder.ifEmpty { null }, "title" to rec?.title, "file" to rec?.file)
    }

    /** The list as read so far. [from] skips the rows the page already has. */
    fun get(from: Int, audioOnly: Boolean?, audioFormat: String?): Map<String, Any?> {
        val s = current ?: return linkedMapOf("state" to "none")
        val ao = audioOnly ?: (state.get("audio_only") as? Boolean ?: false)
        val fmt = audioFormat ?: (state.get("audio_format") as? String ?: "original")
        val (rows, total) = synchronized(s) { s.rows.drop(from.coerceIn(0, s.rows.size)) to s.rows.size }
        val out = linkedMapOf<String, Any?>(
            "state" to s.phase, "error" to s.error, "title" to s.title, "playlist_id" to s.listId, "count" to s.count?.toLong(), "loaded" to total.toLong(),
            "from" to from.coerceIn(0, total).toLong(), "truncated" to s.truncated,
        )
        s.title?.let { t -> val f = folders.peek(s.listId, t); out["folder"] = f; out["path"] = Saved.shown(f) }
        out["rows"] = rows.map { r ->
            val ok = available(r)
            linkedMapOf<String, Any?>("id" to r.id, "title" to r.title?.takeIf { ok }, "duration" to r.duration, "thumb" to "https://i.ytimg.com/vi/${r.id}/default.jpg", "available" to ok)
                .also { m -> if (ok) have(r.id, ao, fmt)?.let { m["have"] = it } }
        }
        return out
    }

    /** Queues the chosen videos ([ids] null = all), in list order, with one save. Videos already downloaded are not added and are reported. */
    fun add(ids: List<String>?, audioOnly: Boolean?, quality: String?, audioFormat: String?, audioQuality: String?): Map<String, Any?> {
        val s = current ?: throw IllegalArgumentException("Open a playlist first.")
        require(ids == null || ids.size <= 20_000) { "too many videos" }
        val ao = audioOnly ?: (state.get("audio_only") as? Boolean ?: false)
        val fmt = audioFormat ?: (state.get("audio_format") as? String ?: "original")
        val rows = synchronized(s) { s.rows.toList() }
        val want = ids?.toHashSet()
        val seen = HashSet<String>()
        val items = ArrayList<NewJob>()
        val skipped = ArrayList<Map<String, Any?>>()
        var unavailable = 0
        val folder by lazy { folders.assign(s.listId, s.title) }
        for (r in rows) {
            if (want != null && r.id !in want) continue
            if (!seen.add(r.id)) continue
            if (!available(r)) { unavailable++; continue }
            val h = have(r.id, ao, fmt)
            if (h != null) { skipped.add(linkedMapOf("id" to r.id, "title" to (r.title ?: h["title"]), "where" to h["path"], "folder" to h["folder"])); continue }
            items.add(NewJob("https://www.youtube.com/watch?v=${r.id}", r.title, folder))
        }
        queue.addMany(items, "playlist \"${(s.title ?: "").take(60)}\"", ao, quality, audioFormat, audioQuality)
        return linkedMapOf("added" to items.size.toLong(), "skipped" to skipped, "unavailable" to unavailable.toLong(),
            "folder" to if (items.isEmpty()) null else folder, "path" to if (items.isEmpty()) null else Saved.shown(folder))
    }
}
