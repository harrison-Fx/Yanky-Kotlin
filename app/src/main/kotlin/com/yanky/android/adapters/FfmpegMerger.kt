// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package com.yanky.android.adapters

import android.app.Application
import kotlinx.coroutines.runBlocking
import org.foss.youtube.next.YoutubeDL
import yanky.engine.CancelToken
import yanky.engine.Canceled
import yanky.engine.Merger
import yanky.engine.PortError
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Engine `Merger` port backed by the ffmpeg binary bundled with youtubedl-android-next (`-c copy`, no re-encode).
 * Writes `<out>.part`, renames it onto [out] only when ffmpeg succeeded; on failure or cancel neither file is left behind.
 */
class FfmpegMerger(private val app: Application) : Merger {

    override fun merge(video: File, audio: File, out: File, cancel: CancelToken) {
        cancel.check()
        runBlocking { YoutubeDL.initializeLib(app) }
        val tmp = File(out.path + ".part")
        var ok = false
        try {
            val fmt = when (val e = out.extension.lowercase()) { "mkv" -> "matroska"; "m4a" -> "ipod"; "" -> "mp4"; else -> e }
            val pb = ProcessBuilder(
                YoutubeDL.getFFmpegBinary().path, "-nostdin", "-y", "-v", "error",
                "-i", video.path, "-i", audio.path, "-map", "0:v:0", "-map", "1:a:0", "-c", "copy", "-f", fmt, tmp.path,
            ).redirectErrorStream(true)
            val env = pb.environment()
            env["LD_LIBRARY_PATH"] = listOfNotNull(YoutubeDL.getFFLibPath(), env["LD_LIBRARY_PATH"]).joinToString(":")
            val p = pb.start()
            cancel.onCancel { runCatching { p.destroyForcibly() } }
            val text = p.inputStream.bufferedReader().readText()
            val code = p.waitFor()
            cancel.check()
            if (code != 0 || !tmp.isFile || tmp.length() == 0L) {
                throw PortError("merger", "ffmpeg exited $code: ${text.lines().firstOrNull { it.isNotBlank() }.orEmpty().take(200)}")
            }
            Files.move(tmp.toPath(), out.toPath(), StandardCopyOption.REPLACE_EXISTING)
            ok = true
        } catch (t: Throwable) {
            // Killing ffmpeg closes the pipe we are reading, which surfaces as InterruptedIOException("read interrupted") or similar.
            // After a cancel, whatever error we got is the cancel.
            if (t !is Canceled && cancel.isCanceled) throw Canceled(cancel.reason ?: "canceled")
            throw t
        } finally {
            tmp.delete()
            if (!ok) out.delete()
        }
    }
}
