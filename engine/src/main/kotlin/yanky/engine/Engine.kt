// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package yanky.engine

import java.io.File

class Engine(
    val dir: File, dl: Downloader, merger: Merger, storage: Storage, runner: Runner,
    opt: Options = Options(), hook: CrashHook? = null, updater: Updater? = null, updateTimeoutMs: Long = 120_000L,
    val cookies: CookieStore? = null, val signIn: SignIn? = null, network: NetworkState? = null,
    logDir: File? = null, about: String = "", val sharer: LogSharer? = null, val precompiled: Precompiled? = null,
    playlistSource: PlaylistSource? = null, updateCheckAfterMs: Long = 0L, val opener: FolderOpener? = null, val files: FileActions? = null, val clipboard: ClipboardSource? = null,
    thumbs: Thumbnailer? = null, val licences: LicenceSource? = null,
    appUpdateSource: AppUpdateSource? = null, appInstaller: AppInstaller? = null, appCheckAfterMs: Long = 0L,
    archiveHttp: HttpGet? = null, val urls: UrlOpener? = null, archiveBase: String = ArchiveLookup.API, archiveGapMs: Long = ArchiveLookup.GAP_MS, archiveSleep: (Long) -> Unit = { Thread.sleep(it) },
) {
    // The start line comes first: the UI treats it as the boundary between this run and older history.
    val log = Log(dir = logDir).also { if (logDir != null) it.add(if (about.isEmpty()) "App restarted" else "App restarted. $about", "system") }
    val state = State(dir, hook)
    val archive = Archive(File(dir, "archive.txt"))
    val saved = Saved(File(dir, "saved.txt"))
    val history = History(AtomicFile(File(dir, "history.json"), hook))
    val library = Library(AtomicFile(File(dir, "library.json"), hook))
    val queue = Queue(dl, merger, storage, runner, state, archive, log, opt, cookies, network, saved, thumbs, history, library)
    val playlists = Playlists(playlistSource, queue, cookies, Folders(dir), saved, archive, state, log, network)
    val ytdlp = updater?.let { Ytdlp(it, queue, log, updateTimeoutMs, File(dir, "update_check.json"), opt.clock) { precompiled?.poke() } }
    val appUpdate = if (appUpdateSource != null && appInstaller != null) AppUpdate(appUpdateSource, appInstaller, network, state, queue, log, dir, opt.clock) else null
    val archiveLookup = ArchiveLookup(archiveHttp, AtomicFile(File(dir, "archive.json"), hook), state, log, opt.clock, archiveSleep, archiveBase, archiveGapMs)
    private val appCheckDelay = appCheckAfterMs
    val bridge = Bridge(this)
    private var preparing: Thread? = null
    private var lastClip: String? = null

    /** A link the person copied since the last one offered, or null. Only when the setting `clipboard_links` is on (the phone is not asked otherwise). One link is offered once. */
    @Synchronized fun takeClipboardLink(): String? {
        if (state.get("clipboard_links") != true) return null
        val link = Links.singleLink(clipboard?.read()) ?: run { lastClip = null; return null }   // something else was copied: the same link copied again counts as new
        if (link == lastClip) return null
        lastClip = link
        return link
    }

    private val checkAfterMs = updateCheckAfterMs

    fun start() {
        queue.start()
        ytdlp?.let { y ->
            queue.onSiteTrouble = { y.maybeCheck(afterTrouble = true) }
            if (checkAfterMs > 0) Thread({ runCatching { Thread.sleep(checkAfterMs); y.maybeCheck() } }, "ytdlp-check-start").apply { isDaemon = true }.start()
        }
        // One update check per start, never in the way of start-up.
        if (appCheckDelay > 0) appUpdate?.let { u -> Thread({ runCatching { Thread.sleep(appCheckDelay); u.checkOnLaunch() } }, "app-update-start").apply { isDaemon = true }.start() }
        precompiled?.let {
            it.idle = queue::isIdle
            it.log = { text, kind -> log.add(text, kind) }
            preparing = it.start()
        }
    }
    fun shutdown() { preparing?.interrupt(); queue.shutdown() }
}
