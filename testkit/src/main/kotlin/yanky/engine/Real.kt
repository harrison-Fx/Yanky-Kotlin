// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package yanky.engine

import java.io.File
import java.util.concurrent.TimeUnit

private fun killTree(p: Process) {
    runCatching { p.descendants().forEach { it.destroyForcibly() } }
    p.destroyForcibly()
}

/** The "real" downloader contract exercised against actual yt-dlp as a child process (stand-in for the youtubedl-android adapter). */
class YtDlpProcessDownloader(private val python: String = "python3") : Downloader {
    private fun base() = mutableListOf(python, "-m", "yt_dlp", "--no-playlist", "--no-warnings", "--no-colors", "--socket-timeout", "5", "--retries", "0")

    override fun info(url: String, cancel: CancelToken, beat: () -> Unit, cookies: File?): MediaInfo {
        val out = run(base() + listOf("--skip-download", "--print", "%(id)s\t%(title)s", url), null, cancel)
        val line = out.lines().lastOrNull { it.contains('\t') } ?: throw RuntimeException("no info: ${out.lines().lastOrNull()}")
        return MediaInfo(line.substringBefore('\t'), line.substringAfter('\t'))
    }

    override fun download(req: DlRequest, log: (String) -> Unit, cancel: CancelToken): DlResult {
        req.outDir.mkdirs()
        val cmd = base() + listOf("--newline", "--no-part", "-o", File(req.outDir, "%(id)s.%(ext)s").path,
            "--print", "after_move:RESULT\t%(id)s\t%(title)s\t%(ext)s\t%(filepath)s", req.url)
        val out = run(cmd, log, cancel)
        val r = out.lines().lastOrNull { it.startsWith("RESULT\t") } ?: throw RuntimeException("yt-dlp finished without a result")
        val f = r.split('\t')
        return DlResult(f[1], f[2], f[3], File(f[4]), null)
    }

    private fun run(cmd: List<String>, log: ((String) -> Unit)?, cancel: CancelToken): String {
        cancel.check()
        val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
        cancel.onCancel { killTree(p) }
        val sb = StringBuilder()
        p.inputStream.bufferedReader().useLines { ls -> for (l in ls) { sb.appendLine(l); log?.invoke(l) } }
        val code = p.waitFor()
        cancel.check()
        if (code != 0) throw RuntimeException("yt-dlp exited $code: " + sb.lines().lastOrNull { it.isNotBlank() }.orEmpty().take(200))
        return sb.toString()
    }
}

class FfmpegProcessMerger(private val ffmpeg: String = "ffmpeg") : Merger {
    override fun merge(video: File, audio: File, out: File, cancel: CancelToken) {
        cancel.check()
        val tmp = File(out.parentFile, out.nameWithoutExtension + ".part." + out.extension)
        try {
            val p = ProcessBuilder(ffmpeg, "-nostdin", "-y", "-v", "error", "-i", video.path, "-i", audio.path, "-c", "copy", tmp.path)
                .redirectErrorStream(true).start()
            cancel.onCancel { killTree(p) }
            val text = p.inputStream.bufferedReader().readText()
            val code = p.waitFor()
            cancel.check()
            if (code != 0 || !tmp.isFile || tmp.length() == 0L) throw RuntimeException("ffmpeg exited $code: ${text.lines().firstOrNull().orEmpty().take(200)}")
            java.nio.file.Files.move(tmp.toPath(), out.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally { tmp.delete() }
    }
}
