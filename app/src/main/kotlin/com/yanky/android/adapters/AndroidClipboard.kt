// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package com.yanky.android.adapters

import android.app.Application
import android.content.ClipboardManager
import yanky.engine.ClipboardSource

/**
 * Android lets an app read the clipboard only while it has focus, so the text is read once when the window gains focus ([refresh], called
 * only when the person has turned the setting on) and kept until the page takes it. Android 12+ shows its own "pasted from clipboard" note.
 */
class AndroidClipboard(private val app: Application) : ClipboardSource {
    @Volatile private var latest: String? = null

    fun refresh() {
        latest = runCatching {
            val cm = app.getSystemService(ClipboardManager::class.java)
            val clip = cm.primaryClip
            if (clip == null || clip.itemCount == 0) null else clip.getItemAt(0).coerceToText(app)?.toString()?.take(2100)
        }.getOrNull()
    }

    /** Reads again when asked (the page asks right after the app comes back, which can be before the focus callback ran); if Android hands nothing over, the text kept from the last focus is used. */
    override fun read(): String? {
        val before = latest
        refresh()
        if (latest == null) latest = before
        return latest
    }
}
