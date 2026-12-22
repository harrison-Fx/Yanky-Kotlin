// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package com.yanky.android.adapters

import android.app.Application
import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import yanky.engine.LogSharer
import java.io.File
import java.io.FileNotFoundException

private const val KEEP_MS = 10 * 60_000L
private val NAME = Regex("yanky-log-\\d+\\.txt")
private fun shareDir(c: Context) = File(c.cacheDir, "share")
private fun sweep(c: Context, olderThanMs: Long) {
    shareDir(c).listFiles()?.filter { System.currentTimeMillis() - it.lastModified() >= olderThanMs }?.forEach { it.delete() }
}

/** Engine `LogSharer` port: writes one export file to the cache and opens the share sheet with a one-time read grant. */
class AndroidLogSharer(private val app: Application) : LogSharer {
    override fun share(text: String) {
        sweep(app, 0)
        val dir = shareDir(app).apply { mkdirs() }
        val name = "yanky-log-${System.currentTimeMillis()}.txt"
        File(dir, name).writeText(text)
        val uri = Uri.parse("content://${app.packageName}.logshare/$name")
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, "Yanky log").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri("Yanky log", uri)
        Launch.sheet(app, Intent.createChooser(send, "Share log").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        // The receiver may read late, so the copy is not removed at once.
        Handler(Looper.getMainLooper()).postDelayed({ sweep(app, KEEP_MS) }, KEEP_MS + 1_000)
    }
}

/** Read-only, not exported: only an app that was handed the URI grant can read the one export file. */
class LogShareProvider : ContentProvider() {
    override fun onCreate(): Boolean { context?.let { sweep(it, KEEP_MS) }; return true }

    private fun file(uri: Uri): File {
        val name = uri.lastPathSegment?.takeIf { NAME.matches(it) } ?: throw FileNotFoundException("no such file")
        return File(shareDir(context!!), name).takeIf { it.isFile } ?: throw FileNotFoundException("no such file")
    }

    override fun getType(uri: Uri) = "text/plain"

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val f = file(uri)
        val cols: Array<String> = projection?.map { it }?.toTypedArray() ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(cols).apply {
            addRow(cols.map { when (it) { OpenableColumns.DISPLAY_NAME -> f.name; OpenableColumns.SIZE -> f.length(); else -> null } }.toTypedArray<Any?>())
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("read only")
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
