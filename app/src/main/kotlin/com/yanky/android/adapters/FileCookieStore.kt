// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package com.yanky.android.adapters

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebStorage
import yanky.engine.CookieStore
import yanky.engine.SiteStatus
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Saved sign-ins as Netscape cookie files in no-backup app-private storage. Nothing here logs file contents.
 * <site>.txt = the sign-in, <site>.expired = it stopped working, run/ = per-job copies (wiped at process start).
 */
class FileCookieStore(private val app: Application) : CookieStore {
    private val dir = File(app.noBackupFilesDir, "cookies")
    private val runDir = File(dir, "run")

    init { runDir.deleteRecursively() }

    private fun file(site: String) = File(dir, "$site.txt")
    private fun marker(site: String) = File(dir, "$site.expired")
    private fun savedAt(f: File) = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(f.lastModified()))

    @Synchronized override fun status(site: String): SiteStatus {
        val f = file(site)
        if (!f.isFile) return SiteStatus("signed_out", "")
        return SiteStatus(if (marker(site).exists()) "expired" else "signed_in", savedAt(f))
    }

    @Synchronized override fun copy(site: String): File? {
        val f = file(site)
        if (!f.isFile) return null
        runDir.mkdirs()
        return f.copyTo(File(runDir, "$site-${UUID.randomUUID()}.txt"))
    }

    @Synchronized override fun markExpired(site: String, savedAt: String) {
        if (file(site).isFile && savedAt(file(site)) == savedAt) marker(site).createNewFile()
    }

    /** Called by the sign-in screen with the finished file text. */
    @Synchronized fun save(site: String, netscape: String) {
        dir.mkdirs()
        val tmp = File(dir, "$site.tmp")
        tmp.writeText(netscape)
        file(site).delete()
        check(tmp.renameTo(file(site))) { "could not save the sign-in" }
        marker(site).delete()
    }

    @Synchronized override fun clear(site: String) {
        file(site).delete(); marker(site).delete()
        wipeWebView(app)
    }

    companion object {
        private var purged = false

        /**
         * Once per process, BEFORE the first WebView exists: drop everything the browser kept. Our own pages store nothing,
         * and YouTube's service worker caches pages with sign-in tokens in them, which the WebView APIs do not clear.
         */
        @Synchronized fun purgeBrowserData(app: Context) {
            if (purged) return
            purged = true
            File(app.dataDir, "app_webview").deleteRecursively()
            File(app.cacheDir, "WebView").deleteRecursively()
        }

        /** Android cannot clear one site's cookies, and our own page uses none: remove them all. */
        fun wipeWebView(app: Context) {
            val main = Handler(Looper.getMainLooper())
            main.post {
                CookieManager.getInstance().removeAllCookies { CookieManager.getInstance().flush() }
                WebStorage.getInstance().deleteAllData()
            }
            // The service worker cache has no API; delete its files once the sign-in page is gone.
            main.postDelayed({ File(app.dataDir, "app_webview/Default/Service Worker").deleteRecursively() }, 1500)
        }
    }
}
