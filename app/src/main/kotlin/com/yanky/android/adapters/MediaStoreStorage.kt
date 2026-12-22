// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package com.yanky.android.adapters

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import yanky.engine.PortError
import yanky.engine.Storage
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Engine `Storage` port: staging in the app's private `filesDir/staging/<jobId>`, publishing to the public
 * `Download/Yanky/` folder through MediaStore (scoped storage, no permission needed for files this app creates).
 *
 * publish() is all-or-nothing: the row is inserted with IS_PENDING=1 (invisible to galleries and file managers),
 * filled and fsynced, then flipped to IS_PENDING=0. Any failure deletes the pending row. Stale pending rows left by a
 * crash are deleted when this class is constructed.
 */
class MediaStoreStorage(private val ctx: Context, private val relPath: String = "Download/Yanky/") : Storage {
    private val root = File(ctx.filesDir, "staging").apply { mkdirs() }
    private val resolver: ContentResolver get() = ctx.contentResolver
    private val coll: Uri = MediaStore.Downloads.EXTERNAL_CONTENT_URI

    init { runCatching { cleanStalePending() } }

    override fun stagingRoot(): File = root
    /** Deletes the saved file: by the uri publish() returned, or by name and folder when only the name is known (recovered after a crash). */
    override fun delete(displayName: String, folder: String, uri: String?): Boolean {
        if (uri != null && uri.startsWith("content://")) {
            val n = resolver.delete(Uri.parse(uri), null, null)
            if (n > 0) return true
        }
        var any = false
        for (id in rows("${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?", arrayOf(displayName, pathFor(folder)))) {
            if (resolver.delete(android.content.ContentUris.withAppendedId(coll, id), null, null) > 0) any = true
        }
        return any
    }

    override fun locate(displayName: String, folder: String): String? =
        rows("${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.IS_PENDING} = 0", arrayOf(displayName, pathFor(folder)))
            .firstOrNull()?.let { android.content.ContentUris.withAppendedId(coll, it).toString() }

    /** The smaller of the app's private space and the shared storage, where downloads end up. */
    override fun freeBytes(): Long = runCatching { minOf(root.usableSpace, android.os.Environment.getExternalStorageDirectory().usableSpace) }.getOrDefault(Long.MAX_VALUE)
    override fun staging(jobId: Int): File = File(root, jobId.toString()).apply { mkdirs() }
    override fun cleanStaging(jobId: Int) { File(root, jobId.toString()).deleteRecursively() }

    /** True if a file (pending or finished) with this name already exists in our folder. */
    override fun exists(displayName: String, folder: String): Boolean =
        rows("${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?", arrayOf(displayName, pathFor(folder))).isNotEmpty()

    /** `Download/Yanky/` or `Download/Yanky/<folder>/`. */
    private fun pathFor(folder: String): String = if (folder.isEmpty()) relPath else "$relPath$folder/"

    override fun publish(src: File, displayName: String, folder: String): String {
        if (!src.isFile) throw IOException("source file is missing: ${src.name}")
        if (exists(displayName, folder)) throw PortError("storage", "exists: $displayName", retryable = true)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeFor(displayName))
            put(MediaStore.MediaColumns.RELATIVE_PATH, pathFor(folder))
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(coll, values) ?: throw IOException("MediaStore insert failed")
        try {
            val pfd = resolver.openFileDescriptor(uri, "w") ?: throw IOException("cannot open $uri for writing")
            var written = 0L
            pfd.use { p ->
                FileOutputStream(p.fileDescriptor).use { o ->
                    src.inputStream().use { i -> written = i.copyTo(o, 256 * 1024) }
                    o.flush(); o.fd.sync()
                }
            }
            if (written != src.length()) throw IOException("short write: $written of ${src.length()} bytes")
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            if (resolver.update(uri, done, null, null) != 1) throw IOException("could not finalise $displayName")
            // MediaStore renames on a name clash ("x (1).mp4"); a different final name means we lost a race.
            val finalName = resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
            if (finalName != displayName) throw PortError("storage", "exists: $displayName", retryable = true)
            return uri.toString()
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }         // never leave a partial or pending row
            throw t
        }
    }

    /** Delete rows this app left pending (crash during publish). Only called when no publish can be running. */
    fun cleanStalePending(): Int {
        var n = 0
        // Our folder and the playlist folders under it.
        for (id in rows("${MediaStore.MediaColumns.IS_PENDING} = 1 AND (${MediaStore.MediaColumns.RELATIVE_PATH} = ? OR ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?)", arrayOf(relPath, "$relPath%"))) {
            n += runCatching { resolver.delete(android.content.ContentUris.withAppendedId(coll, id), null, null) }.getOrDefault(0)
        }
        return n
    }

    /** Ids of rows matching [selection], pending ones included. */
    @Suppress("DEPRECATION")
    internal fun rows(selection: String, args: Array<String>): List<Long> {
        val proj = arrayOf(MediaStore.MediaColumns._ID)
        val cursor = if (Build.VERSION.SDK_INT >= 30) {
            val b = Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args)
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            }
            resolver.query(coll, proj, b, null)
        } else {
            resolver.query(MediaStore.setIncludePending(coll), proj, selection, args, null)
        }
        return cursor?.use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } } ?: emptyList()
    }

    private fun mimeFor(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "mp4", "m4v" -> "video/mp4"
        "webm" -> "video/webm"
        "mkv" -> "video/x-matroska"
        "m4a" -> "audio/mp4"
        "mp3" -> "audio/mpeg"
        "opus", "ogg" -> "audio/ogg"
        "flac" -> "audio/flac"
        "wav" -> "audio/x-wav"
        else -> "application/octet-stream"
    }
}
