// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package com.yanky.android.adapters

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import yanky.engine.ThumbResult
import yanky.engine.Thumbnailer
import java.io.File
import java.io.FileOutputStream

/**
 * Pictures for saved files, made from the file itself (a video frame, or the cover art of an audio file) and kept as small JPEGs in app-private storage.
 * The page shows them through [BASE]: MainActivity answers requests for that address with the file (see [open]); nothing else of the phone's storage is reachable.
 */
class AndroidThumbnailer(private val ctx: Context) : Thumbnailer {
    private val dir = File(ctx.noBackupFilesDir, "thumbs").apply { mkdirs() }

    override fun make(uri: String, audioOnly: Boolean, key: String): ThumbResult? {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(ctx, Uri.parse(uri))
            val ms = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            var height: Int? = null
            if (!audioOnly) {
                val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
                val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
                val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                height = if (rot == 90 || rot == 270) w else h
            }
            val raw: Bitmap? = if (audioOnly) r.embeddedPicture?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                else r.getFrameAtTime(minOf((ms ?: 0L) * 100L, 10_000_000L), MediaMetadataRetriever.OPTION_CLOSEST_SYNC)   // 10 % in, at most 10 s
            var thumb: String? = null
            if (raw != null) {
                val scale = minOf(1f, MAX_W / raw.width.toFloat())
                val small = if (scale < 1f) Bitmap.createScaledBitmap(raw, (raw.width * scale).toInt().coerceAtLeast(1), (raw.height * scale).toInt().coerceAtLeast(1), true) else raw
                val name = "$key.jpg"
                val tmp = File(dir, "$name.tmp")
                FileOutputStream(tmp).use { small.compress(Bitmap.CompressFormat.JPEG, 80, it) }
                if (small !== raw) small.recycle()
                raw.recycle()
                if (tmp.renameTo(File(dir, name))) thumb = BASE + name else tmp.delete()
            }
            return if (thumb == null && ms == null && height == null) null else ThumbResult(thumb, ms?.let { (it + 500) / 1000 }, height)
        } finally { runCatching { r.release() } }
    }

    override fun discard(thumb: String?) {
        val n = thumb?.takeIf { it.startsWith(BASE) }?.removePrefix(BASE) ?: return
        if (NAME.matches(n)) File(dir, n).delete()
    }

    /** The picture behind a [BASE] address, or null (anything that is not a plain file name made here is refused). */
    fun open(url: String): java.io.InputStream? {
        val n = url.takeIf { it.startsWith(BASE) }?.removePrefix(BASE) ?: return null
        val f = File(dir, n)
        return if (NAME.matches(n) && f.isFile) f.inputStream() else null
    }

    companion object {
        const val BASE = "https://thumbs.yanky.invalid/"
        private const val MAX_W = 320f
        private val NAME = Regex("[A-Za-z0-9_-]+\\.jpg")
    }
}
