// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package com.yanky.android.adapters

import android.app.Application
import android.content.Intent
import android.net.Uri
import yanky.engine.UrlOpener

/** Opens an http(s) address in the person's own browser. Nothing else leaves the app. */
class AndroidUrlOpener(private val app: Application) : UrlOpener {
    override fun open(url: String): Boolean {
        val u = Uri.parse(url)
        if (u.scheme != "https" && u.scheme != "http") return false
        return try { Launch.sheet(app, Intent(Intent.ACTION_VIEW, u)); true } catch (t: Throwable) { false }
    }
}
