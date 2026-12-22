// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package yanky.engine

/** The only surface the WebView sees. Never throws and always returns valid JSON: {"ok":true,"data":...} or {"ok":false,"error":"..."}. */
class Bridge(private val e: Engine) {
    fun call(method: String, argsJson: String): String {
        return try {
            val args: Map<*, *> = if (argsJson.isBlank()) emptyMap<String, Any?>() else (Json.parse(argsJson) as? Map<*, *> ?: throw IllegalArgumentException("arguments must be an object"))
            Json.write(mapOf("ok" to true, "data" to dispatch(method, args)))
        } catch (t: NeedConsent) {
            "{\"ok\":false,\"need_consent\":true}"
        } catch (t: Throwable) {
            val msg = when (t) { is JsonError -> "bad arguments: ${t.message}"; is IllegalArgumentException -> t.message ?: "bad request"; else -> "internal error: ${t.javaClass.simpleName}" }
            runCatching { Json.write(mapOf("ok" to false, "error" to msg.take(300))) }.getOrDefault("{\"ok\":false,\"error\":\"internal error\"}")
        }
    }

    private fun cookies() = e.cookies ?: throw IllegalArgumentException("signing in is not available")
    private fun site(a: Map<*, *>): String = (a["site"] as? String)?.takeIf { it in Sites.all } ?: throw IllegalArgumentException("unknown site")

    private fun au() = e.appUpdate ?: throw IllegalArgumentException("app updates are not available")
    private fun ytdlp() = e.ytdlp ?: throw IllegalArgumentException("updating is not available")

    private fun int(a: Map<*, *>, k: String): Int = (a[k] as? Number)?.toLong()?.takeIf { it in 0..Int.MAX_VALUE }?.toInt() ?: throw IllegalArgumentException("missing or bad '$k'")

    private fun long(a: Map<*, *>, k: String): Long = (a[k] as? Number)?.toLong()?.takeIf { it >= 0 } ?: throw IllegalArgumentException("missing or bad '$k'")
    /** The saved file an action is about: a Library entry (library_id) or, as before, a finished job (id). */
    private fun located(a: Map<*, *>): Queue.Located = libraryId(a)?.let { e.queue.locateLibrary(it) } ?: e.queue.locateJob(int(a, "id"))
    /** The Library entry an action is about: {library:true, id} (the page) or {library_id}; null when it is a job id. */
    private fun libraryId(a: Map<*, *>): Long? = when {
        a["library_id"] != null -> long(a, "library_id")
        a["library"] == true -> long(a, "id")
        else -> null
    }

    private fun dispatch(m: String, a: Map<*, *>): Any? = when (m) {
        "addJob" -> e.queue.addChecked(a["url"] as? String ?: throw IllegalArgumentException("missing 'url'"), a["audio_only"] as? Boolean, a["quality"] as? String, a["audio_format"] as? String, a["audio_quality"] as? String).let { r ->
            if (r.id != null) mapOf("id" to r.id) else linkedMapOf("skipped" to true, "title" to r.title, "where" to r.where, "folder" to r.folder)
        }
        "startPlaylist" -> e.playlists.start(a["url"] as? String ?: throw IllegalArgumentException("missing 'url'"))
        "getPlaylist" -> e.playlists.get(((a["from"] as? Number)?.toInt() ?: 0).coerceAtLeast(0), a["audio_only"] as? Boolean, a["audio_format"] as? String)
        "addPlaylist" -> e.playlists.add((a["ids"] as? List<*>)?.map { it as? String ?: throw IllegalArgumentException("'ids' must be a list of ids") }, a["audio_only"] as? Boolean, a["quality"] as? String, a["audio_format"] as? String, a["audio_quality"] as? String)
        "cancelPlaylist" -> e.playlists.cancel()
        "showInFolder" -> {
            val o = e.opener ?: throw IllegalArgumentException("Opening the folder is not available.")
            val folder = (a["folder"] as? String).orEmpty()
            require(folder.length <= 100 && folder.none { it < ' ' || it == '/' || it == '\\' }) { "bad folder" }
            try { o.open(folder) } catch (t: Throwable) { throw IllegalArgumentException("Could not open the folder.") }
            mapOf("started" to true)
        }
        "deleteDownload" -> libraryId(a)?.let { e.queue.deleteLibraryDownload(it) } ?: e.queue.deleteDownload(int(a, "id"))
        "shareDownload" -> {
            val share = e.files ?: throw IllegalArgumentException("Sharing is not available.")
            val f = located(a)
            try { share.share(f.uri, Mime.of(f.ext ?: f.name.substringAfterLast('.', "")), f.title) } catch (t: Throwable) { throw IllegalArgumentException("Could not open the share screen.") }
            mapOf("started" to true)
        }
        "playWith" -> {
            val files = e.files ?: throw IllegalArgumentException("Opening files is not available.")
            val f = located(a); val uri = f.uri
            val mime = Mime.of(f.ext ?: f.name.substringAfterLast('.', ""))
            val key = if (f.audioOnly || mime.startsWith("audio/")) "player_audio" else "player_video"
            val app = (a["app"] as? String)?.takeIf { it.isNotEmpty() }
            try {
                if (app != null) {
                    require(State.APP_ID.matches(app) && app.length <= 200) { "bad app" }
                    if (!files.playIn(uri, mime, app)) throw IllegalArgumentException("That app can not open the file.")
                    if (a["remember"] == true) e.state.set(key, app)
                } else {
                    val dflt = e.state.get(key) as? String ?: ""
                    if (dflt.isNotEmpty() && !files.playIn(uri, mime, dflt)) {
                        e.state.set(key, ""); e.log.add("The default player is no longer available; asking again", "info")
                        files.play(uri, mime)
                    } else if (dflt.isEmpty()) files.play(uri, mime)
                }
            } catch (t: IllegalArgumentException) { throw t } catch (t: Throwable) { e.log.add("Could not open the file: ${t.javaClass.simpleName}: ${t.message}".take(200), "warn"); throw IllegalArgumentException("Could not open the file.") }
            mapOf("started" to true)
        }
        "listPlayers" -> {
            val files = e.files ?: throw IllegalArgumentException("Opening files is not available.")
            val kind = a["kind"] as? String
            require(kind == "video" || kind == "audio") { "kind must be video or audio" }
            val all = files.players(if (kind == "video") "video/mp4" else "audio/mp4")
            val dflt = (e.state.get("player_$kind") as? String).orEmpty()
            val picked = all.take(12).let { top -> if (dflt.isNotEmpty() && top.none { it.id == dflt }) all.firstOrNull { it.id == dflt }?.let { top.dropLast(1) + it } ?: top else top }
            linkedMapOf("apps" to picked.map { linkedMapOf("id" to it.id, "label" to it.label, "icon" to it.icon) },
                "default" to dflt.takeIf { d -> d.isNotEmpty() && all.any { it.id == d } })
        }
        "takeClipboardLink" -> mapOf("url" to e.takeClipboardLink())
        "listJobs" -> when {
            a["active"] == true -> e.queue.overview()
            a["since"] is Number -> e.queue.listSince((a["since"] as Number).toLong()).let { (rev, jobs) -> if (jobs == null) linkedMapOf("rev" to rev, "unchanged" to true) else linkedMapOf("rev" to rev, "jobs" to jobs) }
            else -> e.queue.list()
        }
        "cancelJob" -> e.queue.cancel(int(a, "id"))
        "retryJob" -> e.queue.retry(int(a, "id"))
        "removeJob" -> e.queue.remove(int(a, "id"))
        "getLicences" -> (e.licences?.list() ?: throw IllegalArgumentException("The licence list is not available.")).let { Json.parse(it) }
        "getLicenceText" -> {
            val id = a["id"] as? String ?: throw IllegalArgumentException("missing 'id'")
            require(Regex("[A-Za-z0-9][A-Za-z0-9.+-]{0,39}").matches(id)) { "bad id" }
            linkedMapOf("id" to id, "text" to (e.licences?.text(id) ?: throw IllegalArgumentException("That licence text is not available.")))
        }
        "listLibrary" -> { if (a["check"] == true) e.queue.checkLibrary(); e.library.list((a["limit"] as? Number)?.toInt()) }
        "setFavourite" -> {
            val on = a["favourite"] as? Boolean ?: throw IllegalArgumentException("missing 'favourite'")
            if (libraryId(a) != null) { if (!e.library.setFavourite(libraryId(a)!!, on)) throw IllegalArgumentException("That download was not found.") }
            else e.queue.favouriteJob(int(a, "id"), on)
            true
        }
        "removeLibrary" -> { e.library.delete(long(a, "id")); true }
        "clearLibrary" -> { e.library.clear(); true }
        "listHistory" -> e.history.list((a["limit"] as? Number)?.toInt())
        "deleteHistory" -> { e.history.delete((a["id"] as? Number)?.toLong() ?: throw IllegalArgumentException("missing or bad 'id'")); true }
        "clearHistory" -> { e.history.clear(); true }
        "getSettings" -> e.state.all()
        "setSetting" -> e.state.set(a["key"] as? String ?: throw IllegalArgumentException("missing 'key'"), a["value"]).also { if (!it) throw IllegalArgumentException("that value is not allowed for this setting") }
        "getLog" -> e.log.since((a["after"] as? Number)?.toLong() ?: 0L).map { it.toMap() }
        "resume" -> { e.queue.resume(); true }
        "clearLog" -> { e.log.clear(); true }
        "shareLog" -> {
            val sharer = e.sharer ?: throw IllegalArgumentException("Sharing the log is not available.")
            val text = e.log.exportText()
            if (text.isEmpty()) throw IllegalArgumentException("The log is empty.")
            try { sharer.share(text) } catch (t: Throwable) {
                e.log.add("could not share the log: ${t.javaClass.simpleName}: ${t.message}", "warn")
                throw IllegalArgumentException("Could not open the share screen.")
            }
            mapOf("started" to true)
        }
        "getCookieStatus" -> mapOf("sites" to Sites.all.map { s -> cookies().status(s).let { linkedMapOf("site" to s, "state" to it.state, "saved_at" to it.savedAt) } })
        "startSignIn" -> { val s = site(a); (e.signIn ?: throw IllegalArgumentException("signing in is not available")).start(s); mapOf("started" to true) }
        "signOut" -> { val s = site(a); cookies().clear(s); e.log.add("Signed out of ${Sites.label(s)}", "info"); true }
        "getYtdlpInfo" -> ytdlp().info()
        "getUpdateStatus" -> ytdlp().let { it.maybeCheck(); it.status() }
        "updateYtdlp" -> { ytdlp().startUpdate(); mapOf("started" to true) }
        "archiveLookup" -> {
            val force = a["force"] == true
            val id: String; val kind: String
            if (a["video_id"] != null) { id = a["video_id"] as? String ?: ""; kind = ""; require(ArchiveLookup.isId(id)) { "That isn't a valid video ID." } }
            else {
                val j = e.queue.get(int(a, "id")) ?: throw IllegalArgumentException("No such download")
                kind = if (j.state == JobState.FAILED) ArchiveLookup.goneKind(j.errorDetail).ifEmpty { ArchiveLookup.goneKind(j.error) } else ""
                id = ArchiveLookup.youtubeId(j.url)
                require(kind.isNotEmpty() && id.isNotEmpty()) { "That link isn't a private or deleted YouTube video." }
            }
            e.archiveLookup.gate()
            e.archiveLookup.lookup(id, kind, force)
        }
        "archiveConsent" -> { e.archiveLookup.consent(a["never_ask"] == true); true }
        "archiveOpen" -> { e.archiveLookup.open(e.urls, a["url"] as? String ?: throw IllegalArgumentException("missing 'url'")); true }
        "archiveSite" -> { e.archiveLookup.site(e.urls); true }
        "archiveClear" -> { e.archiveLookup.clear(); true }
        "getAppUpdate" -> au().status()
        "checkAppUpdate" -> { au().checkNow(); mapOf("started" to true) }
        "downloadAppUpdate" -> { au().startDownload(); mapOf("started" to true) }
        "cancelAppUpdate" -> { au().cancelDownload(); mapOf("started" to true) }
        "installAppUpdate" -> au().install()
        else -> throw IllegalArgumentException("unknown method '${m.take(40)}'")
    }
}
