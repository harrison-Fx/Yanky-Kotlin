// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package com.yanky.android.adapters

import android.app.Application
import android.content.Context
import kotlinx.coroutines.runBlocking
import org.foss.youtube.next.YoutubeDL
import yanky.engine.Updater
import java.io.File
import java.util.zip.ZipInputStream

/**
 * Engine `Updater` port over the library's updater.
 * The library records the installed version in its prefs ("dlpVersion") but re-copies its BUNDLED yt-dlp over the file when the
 * library itself changes, without clearing that record: "already up to date" on an old file. So the version is always read from the file.
 */
class YtDlpUpdater(private val app: Application) : Updater {
    private fun file() = File(app.noBackupFilesDir, "youtubedl-android/yt-dlp/yt-dlp")
    private var cache: Pair<String, String>? = null   // file stamp -> version

    /** For the start line: reads the file if it is there, without initialising the library. */
    fun peekVersion(): String = runCatching { if (file().isFile) readVersion(file()) else "bundled" }.getOrDefault("unknown")

    private fun ensureInit() { runBlocking { YoutubeDL.initializeLib(app) } }

    @Synchronized override fun fileVersion(): String {
        ensureInit()
        val f = file()
        val stamp = "${f.length()}/${f.lastModified()}"
        cache?.let { if (it.first == stamp) return it.second }
        val v = readVersion(f)
        cache = stamp to v
        return v
    }

    /** The file is a zip behind a "#!" line, which Android's ZipFile rejects: skip to the first entry and stream. */
    private fun readVersion(f: File): String {
        f.inputStream().buffered().use { raw ->
            raw.mark(4096)
            var skip = 0
            var a = 0; var b = 0; var c = 0
            while (skip < 4000) {
                val d = raw.read(); if (d < 0) break
                skip++
                if (a == 0x50 && b == 0x4b && c == 3 && d == 4) break
                a = b; b = c; c = d
            }
            raw.reset()
            var left = (skip - 4).toLong().coerceAtLeast(0)
            while (left > 0) left -= raw.skip(left)
            val zip = ZipInputStream(raw)
            while (true) {
                val e = zip.nextEntry ?: break
                if (e.name == "yt_dlp/version.py") {
                    return Regex("__version__ = '([^']+)'").find(zip.readBytes().decodeToString())?.groupValues?.get(1) ?: "unknown"
                }
            }
        }
        return "unknown"
    }

    private fun prefs() = app.getSharedPreferences("youtubedl-android", Context.MODE_PRIVATE)

    override fun storedVersion(): String? = prefs().getString("dlpVersion", null)

    override fun forgetStoredVersion() {
        prefs().edit().remove("dlpVersion").remove("dlpVersionName").commit()
    }

    /** Tag of GitHub's latest yt-dlp release (what the Stable channel installs); nothing is downloaded. */
    override fun latest(): String? {
        val c = java.net.URL("https://api.github.com/repos/yt-dlp/yt-dlp/releases/latest").openConnection() as java.net.HttpURLConnection
        try {
            c.connectTimeout = 10_000; c.readTimeout = 10_000
            c.setRequestProperty("Accept", "application/vnd.github+json"); c.setRequestProperty("User-Agent", "Yanky-Android")
            if (c.responseCode != 200) throw java.io.IOException("HTTP ${c.responseCode}")
            val text = c.inputStream.use { it.readBytes(65536 * 4) }.decodeToString()
            return Regex("\"tag_name\"\\s*:\\s*\"([0-9][0-9.]*)\"").find(text)?.groupValues?.get(1)
        } finally { c.disconnect() }
    }

    private fun java.io.InputStream.readBytes(max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(8192)
        while (out.size() < max) { val n = read(buf); if (n < 0) break; out.write(buf, 0, n) }
        return out.toByteArray()
    }

    override fun update() {
        ensureInit()
        runBlocking { YoutubeDL.updateYoutubeDL(app, YoutubeDL.UpdateChannel.Stable) }
    }
}
