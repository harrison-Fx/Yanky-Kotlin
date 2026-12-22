// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package com.yanky.android.adapters

import android.app.Application
import yanky.engine.HttpGet
import yanky.engine.HttpStatusException
import java.net.HttpURLConnection
import java.net.URL

/** A plain https GET for the archive lookup: https only, no redirects, no cookies, at most 2 MB, User-Agent "Yanky-Android/<version>". */
class AndroidHttpGet(private val app: Application) : HttpGet {
    private val agent: String by lazy {
        val v = try { app.packageManager.getPackageInfo(app.packageName, 0).versionName } catch (t: Exception) { null }
        "Yanky-Android/${v ?: "?"}"
    }

    override fun get(url: String, timeoutMs: Int): String {
        require(url.startsWith("https://")) { "https only" }
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.instanceFollowRedirects = false
            c.connectTimeout = timeoutMs; c.readTimeout = timeoutMs
            c.setRequestProperty("User-Agent", agent)
            c.setRequestProperty("Accept", "application/json")
            val code = c.responseCode
            if (code != 200) throw HttpStatusException(code)
            val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(8192)
            c.inputStream.use { i -> while (true) { val n = i.read(buf); if (n < 0) break; out.write(buf, 0, n); if (out.size() > 2_000_000) throw java.io.IOException("too big") } }
            return out.toByteArray().decodeToString()
        } finally { c.disconnect() }
    }
}
