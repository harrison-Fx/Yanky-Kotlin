// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package com.yanky.android.adapters

import yanky.engine.AppUpdate
import yanky.engine.AppUpdateSource
import yanky.engine.ManifestReply
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Update files published as GitHub release assets of the project. Every address, including each redirect GitHub makes, must pass
 * [AppUpdate.allowedUrl] (https, GitHub hosts only); at most 3 redirects; fixed timeouts; the manifest is capped at 64 KB.
 * Sends no cookies, no account, no device id: only a User-Agent of "Yanky-Android".
 */
class GitHubReleaseSource(private val manifestUrl: String = MANIFEST) : AppUpdateSource {
    companion object {
        const val MANIFEST = "https://github.com/harrison-Fx/Yanky-Kotlin/releases/latest/download/update.json"
    }

    private fun open(start: String, etag: String?): HttpURLConnection {
        var url = start
        for (hop in 0..3) {
            require(AppUpdate.allowedUrl(url)) { "address not allowed" }
            val c = URL(url).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 10_000; c.readTimeout = 20_000
            c.setRequestProperty("User-Agent", "Yanky-Android")
            if (etag != null) c.setRequestProperty("If-None-Match", etag)
            val code = c.responseCode
            if (code in 301..308 && code != 304) {
                val next = c.getHeaderField("Location") ?: throw java.io.IOException("redirect without a place")
                c.disconnect()
                url = URL(URL(url), next).toString()
                continue
            }
            return c
        }
        throw java.io.IOException("too many redirects")
    }

    override fun manifest(etag: String?): ManifestReply {
        val c = open(manifestUrl, etag)
        try {
            if (c.responseCode == 304) return ManifestReply(null, etag)
            if (c.responseCode != 200) throw java.io.IOException("HTTP ${c.responseCode}")
            val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(8192)
            c.inputStream.use { i -> while (true) { val n = i.read(buf); if (n < 0) break; out.write(buf, 0, n); if (out.size() > 65_536) throw java.io.IOException("too big") } }
            return ManifestReply(out.toByteArray().decodeToString(), c.getHeaderField("ETag")?.takeIf { it.length <= 200 })
        } finally { c.disconnect() }
    }

    override fun download(url: String, dest: File, maxBytes: Long, progress: (Long) -> Unit, cancelled: () -> Boolean) {
        val c = open(url, null)
        try {
            if (c.responseCode != 200) throw java.io.IOException("HTTP ${c.responseCode}")
            val len = c.contentLengthLong
            if (len > maxBytes) throw java.io.IOException("larger than announced")
            var total = 0L; val buf = ByteArray(64 * 1024)
            c.inputStream.use { i -> dest.outputStream().use { o ->
                while (true) {
                    if (cancelled()) throw java.io.IOException("cancelled")
                    val n = i.read(buf); if (n < 0) break
                    total += n; if (total > maxBytes) throw java.io.IOException("larger than announced")
                    o.write(buf, 0, n); progress(total)
                }
            } }
        } finally { c.disconnect() }
    }
}
