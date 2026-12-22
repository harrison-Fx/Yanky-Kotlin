// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package com.yanky.android

import android.app.Application
import android.content.Intent
import android.os.Build
import com.yanky.android.adapters.AndroidClipboard
import com.yanky.android.adapters.AndroidFileActions
import com.yanky.android.adapters.AndroidFolderOpener
import com.yanky.android.adapters.AndroidLogSharer
import com.yanky.android.adapters.AndroidNetworkState
import com.yanky.android.adapters.AndroidThumbnailer
import com.yanky.android.adapters.FastYtDlp
import com.yanky.android.adapters.FfmpegMerger
import com.yanky.android.adapters.FileCookieStore
import com.yanky.android.adapters.MediaStoreStorage
import com.yanky.android.adapters.YtDlpDownloader
import com.yanky.android.adapters.YtDlpUpdater
import com.yanky.android.runner.ForegroundRunner
import yanky.engine.Engine
import yanky.engine.Options
import yanky.engine.PlayerCache
import yanky.engine.Precompiled
import yanky.engine.SignIn
import yanky.engine.State
import java.io.File

/** Process-wide engine: created once, shared by the activity (through the WebView bridge) and the foreground service. */
object EngineHolder {
    @Volatile private var engine: Engine? = null
    @Volatile var runner: ForegroundRunner? = null
        private set

    /** The engine if it is already running, without starting it. */
    fun peek(): Engine? = engine
    @Volatile var clipboard: AndroidClipboard? = null
        private set
    @Volatile var thumbnailer: AndroidThumbnailer? = null
        private set

    @Volatile private var store: FileCookieStore? = null

    /** One store per process (it wipes leftover per-job copies when created). */
    @Synchronized fun cookies(app: Application): FileCookieStore = store ?: FileCookieStore(app).also { store = it }

    @Synchronized
    fun get(app: Application): Engine {
        engine?.let { return it }
        val r = ForegroundRunner(app)
        // Android-side tuning (the engine's own defaults are tuned for a fast desktop):
        //  retryDelayMs 15 s  - a real back-off before the retry (the engine default of 200 ms is no back-off at all; matters for the 403 plan)
        //  graceMs 1.5 s      - how long an adapter may take to obey a cancel before it is abandoned (ours obey in ~70 ms)
        //  stallCheckMs 1 s   - the watchdog polls once a second instead of every 50 ms
        val opt = Options(retryDelayMs = 15_000, graceMs = 1_500, stallCheckMs = 1_000, keepFinished = 500)
        val dir = File(app.filesDir, "engine").apply { mkdirs() }
        val updater = YtDlpUpdater(app)
        val version = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull() ?: "?"
        val about = "Yanky $version, yt-dlp ${updater.peekVersion()}, ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}"
        val fast = FastYtDlp(app)
        val installed = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).lastUpdateTime }.getOrDefault(0L)
        val precompiled = Precompiled(fast.dir, fast.source, "$installed", { src, out -> fast.build(src, out, updater.peekVersion()) })
        val players = PlayerCache(File(app.noBackupFilesDir, "ytdlp-cache"), fast.source)
        players.tidy()
        val downloader = YtDlpDownloader(app, precompiled = precompiled, players = players)
        val clip = AndroidClipboard(app)
        val thumbs = AndroidThumbnailer(app)
        val e = Engine(dir, downloader, FfmpegMerger(app), MediaStoreStorage(app), r, opt, updater = updater, updateCheckAfterMs = 30_000L,
            playlistSource = downloader, opener = AndroidFolderOpener(app), files = AndroidFileActions(app), clipboard = clip, thumbs = thumbs,
            logDir = File(app.noBackupFilesDir, "log"), about = about, sharer = AndroidLogSharer(app), precompiled = precompiled,
            licences = com.yanky.android.adapters.AssetLicences(app),
            archiveHttp = com.yanky.android.adapters.AndroidHttpGet(app), urls = com.yanky.android.adapters.AndroidUrlOpener(app), appUpdateSource = com.yanky.android.adapters.GitHubReleaseSource(), appInstaller = com.yanky.android.adapters.AndroidInstaller(app), appCheckAfterMs = 20_000L, cookies = cookies(app), network = AndroidNetworkState(app), signIn = object : SignIn {
                override fun start(site: String) { app.startActivity(Intent(app, SignInActivity::class.java).putExtra("site", site).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            })
        applyAndroidDefaults(e.state)
        r.note = { e.log.add(it, "info") }
        e.start()
        r.attach(e.queue) { e.log.add(it, "warn") }
        runner = r
        clipboard = clip
        thumbnailer = thumbs
        engine = e
        return e
    }

    /**
     * Android defaults for settings, applied once (marker key) so a later change by the user is not overwritten:
     *  stall_ms 300 s   - yt-dlp extraction takes 75-86 s on the 32-bit dev phone and the engine's 120 s default is too tight
     *  concurrency 2    - measured 2026-12-17: more at once finished sooner on both test devices. Existing installs keep theirs.
     */
    private fun applyAndroidDefaults(s: State) {
        if (s.get("android_defaults_v1") != true) {
            s.set("stall_ms", 300_000L)
            s.set("concurrency", 2L)
            s.set("android_defaults_v1", true)
        }
    }
}
