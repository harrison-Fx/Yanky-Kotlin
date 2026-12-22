// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package com.yanky.android.adapters

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.content.ComponentName
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import yanky.engine.FileActions
import yanky.engine.PlayerApp

/** Hands a saved file to another app. Only files Yanky saved (content uris from MediaStore) are ever passed in. */
class AndroidFileActions(private val app: Application) : FileActions {
    override fun share(uri: String, mime: String, name: String) {
        val u = Uri.parse(uri)
        val send = Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, u).putExtra(Intent.EXTRA_TITLE, name)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        Launch.sheet(app, Intent.createChooser(send, null).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    /** "Open with": the system's own chooser, which offers Just once / Always. A file with no app that can open it throws. */
    override fun play(uri: String, mime: String) {
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(uri), mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        Launch.sheet(app, Intent.createChooser(view, null).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    private fun viewIntent(uri: Uri, mime: String) = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

    /** Apps that can open a file of this type, without Yanky itself. Needs the <queries> entries in the manifest. */
    override fun players(mime: String): List<PlayerApp> {
        val pm = app.packageManager
        val probe = viewIntent(Uri.parse("content://media/external/" + (if (mime.startsWith("audio/")) "audio" else "video") + "/media/0"), mime)
        return pm.queryIntentActivities(probe, PackageManager.MATCH_DEFAULT_ONLY)
            .filter { it.activityInfo.packageName != app.packageName && it.activityInfo.exported }
            .distinctBy { it.activityInfo.packageName + "/" + it.activityInfo.name }
            .map { r -> PlayerApp(r.activityInfo.packageName + "/" + r.activityInfo.name, r.loadLabel(pm).toString(), runCatching { icon(r.loadIcon(pm)) }.getOrNull()) }
            .sortedBy { it.label.lowercase() }
    }

    override fun playIn(uri: String, mime: String, app: String): Boolean {
        val (pkg, cls) = app.split('/', limit = 2).takeIf { it.size == 2 } ?: return false
        val intent = viewIntent(Uri.parse(uri), mime).setComponent(ComponentName(pkg, cls))
        if (this.app.packageManager.resolveActivity(intent, 0) == null) return false
        return try { Launch.sheet(this.app, intent); true } catch (_: android.content.ActivityNotFoundException) { false }
    }

    private fun icon(d: android.graphics.drawable.Drawable): String {
        val size = 96
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        d.setBounds(0, 0, size, size); d.draw(Canvas(bmp))
        val out = java.io.ByteArrayOutputStream(); bmp.compress(Bitmap.CompressFormat.PNG, 100, out); bmp.recycle()
        return "data:image/png;base64," + android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP)
    }
}
