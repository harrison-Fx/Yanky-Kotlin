// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package com.yanky.android.adapters

import android.app.Application
import kotlinx.coroutines.runBlocking
import org.foss.youtube.next.YoutubeDL
import org.foss.youtube.next.YoutubeDLRequest
import org.foss.youtube.next.YoutubeDLResponse
import yanky.engine.CancelToken
import yanky.engine.Canceled
import yanky.engine.DlRequest
import yanky.engine.DlResult
import yanky.engine.Downloader
import yanky.engine.Json
import yanky.engine.MediaInfo
import yanky.engine.PlayerCache
import yanky.engine.PlaylistRow
import yanky.engine.PlaylistSource
import yanky.engine.PortError
import yanky.engine.Precompiled
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Codec preference for the default format selection. Default = H.264 + AAC in mp4 (plays everywhere).
 * AV1/Opus stays selectable: `FormatPolicy(video = "av01", audio = "opus")`.
 */
data class FormatPolicy(val video: String = "h264", val audio: String = "aac") {
    /** yt-dlp `-S` sort string. [maxHeight] caps the resolution but keeps the codec preference within a resolution. */
    fun sort(maxHeight: Int?): String =
        (if (maxHeight != null) "res:$maxHeight," else "") + "vcodec:$video,res,acodec:$audio"
}

/**
 * Engine `Downloader` port backed by youtubedl-android-next (yt-dlp in a child Python process).
 *
 * - info() runs one extraction (`--dump-single-json`) and caches the JSON; download() of the same URL then uses
 *   `--load-info-json` so the ~80 s extraction on this phone is not paid twice. Any failure (and 403 in particular)
 *   drops the cache, so the engine's retry performs a FRESH extraction with new signed URLs.
 * - Cancel: the process is stopped via the library (`destroyProcessById`) and any helper child (ffmpeg, QuickJS, aria2)
 *   belonging to the job is SIGKILLed by command line; the job's output directory is wiped before Canceled is thrown.
 * - 403 / transient network errors -> `PortError(retryable = true)`; unavailable/private/unsupported -> `retryable = false`.
 */
class YtDlpDownloader(
    private val app: Application,
    private val policy: FormatPolicy = FormatPolicy(),
    private val cacheDir: File = File(app.cacheDir, "ytinfo"),
    private val precompiled: Precompiled? = null,
    private val players: PlayerCache? = null,
) : Downloader, PlaylistSource {

    /** Null if the plugin could not be put in place: then yt-dlp runs without the player cache. */
    private val plugins: File? = players?.let { installPlugin() }

    private class Cached(val file: File, val at: Long)
    private val cache = ConcurrentHashMap<String, Cached>()

    init {
        cacheDir.mkdirs()
        // Leftovers from a previous process are useless (their signed URLs are stale); drop them.
        cacheDir.listFiles()?.forEach { it.delete() }
        // yt-dlp's JavaScript scripts (3.5 MB each) stay behind when a run is killed midway.
        app.cacheDir.listFiles()?.filter { it.isFile && it.name.startsWith("tmp") && it.name.endsWith(".js") }?.forEach { it.delete() }
    }

    private fun ensureInit() { runBlocking { YoutubeDL.initializeLib(app) } }

    override fun info(url: String, cancel: CancelToken, beat: () -> Unit, cookies: File?): MediaInfo {
        cancel.check(); ensureInit()
        val req = YoutubeDLRequest(url).apply {
            addOption("--dump-single-json"); addOption("--skip-download"); addOption("--no-playlist")
            // With a sign-in, warnings stay on: yt-dlp reports dead cookies only as a warning.
            if (cookies == null) addOption("--no-warnings") else addOption("--cookies", cookies.path)
            addOption("--no-colors"); addOption("--socket-timeout", 30)
            // --dump-single-json implies --quiet; --no-quiet makes yt-dlp's "[youtube] ..." progress lines flow (to stdout) so each one
            // can be reported as a heartbeat. The JSON is still the last line that starts with '{'.
            addOption("--no-quiet")
        }
        usePlayerCache(req)
        var note: String? = null
        val res = try { exec(req, { line -> PlayerCache.note(line)?.let { note = it }; beat() }, cancel, tag = url, secret = cookies != null) } catch (e: Throwable) { if (e !is Canceled) dropCache(url, cookies); throw e }
        val json = res.out.lines().lastOrNull { it.startsWith("{") } ?: run { dropCache(url, cookies); throw PortError("downloader", "yt-dlp returned no metadata") }
        val m = (Json.parse(json) as? Map<*, *>) ?: run { dropCache(url, cookies); throw PortError("downloader", "unreadable metadata") }
        val id = (m["id"] as? String).orEmpty().ifEmpty { url.hashCode().toString() }
        val title = (m["title"] as? String).orEmpty().ifEmpty { id }
        val f = File(cacheDir, id.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.ifEmpty { "x" } + "-" + UUID.randomUUID().toString().take(8) + ".json")
        // yt-dlp writes cookie values into the info JSON; they must not be cached (the download passes --cookies again).
        f.writeText(if (cookies == null) json else Json.write(withoutCookies(m)))
        cache.put(cacheKey(url, cookies), Cached(f, System.currentTimeMillis()))?.file?.delete()
        players?.tidy()
        val thumb = (m["thumbnail"] as? String)?.takeIf { it.startsWith("http") }
        val duration = (m["duration"] as? Number)?.toLong()?.takeIf { it > 0 }
        val site = ((m["extractor_key"] ?: m["extractor"]) as? String)?.takeIf { it.isNotBlank() }
        return MediaInfo(id, title, note = note, thumb = thumb, duration = duration, site = site)
    }

    /**
     * The entries of a playlist, without opening each video (`--flat-playlist`): one short JSON line per entry, handed on as it arrives.
     * A deleted or private entry has an id and no title. The list's own title and size come with every line.
     */
    override fun list(url: String, cancel: CancelToken, cookies: File?, onRow: (PlaylistRow) -> Unit) {
        cancel.check(); ensureInit()
        val req = YoutubeDLRequest(url).apply {
            addOption("--flat-playlist"); addOption("--no-colors"); addOption("--socket-timeout", 30)
            if (cookies == null) addOption("--no-warnings") else addOption("--cookies", cookies.path)
            addOption("--print", "%(.{id,title,duration,playlist_title,playlist_id,playlist_count})j")
        }
        exec(req, { line ->
            if (line.startsWith("{")) {
                val m = runCatching { Json.parse(line) as? Map<*, *> }.getOrNull()
                val id = (m?.get("id") as? String)?.takeIf { it.isNotBlank() }
                if (m != null && id != null) onRow(PlaylistRow(id, (m["title"] as? String), (m["duration"] as? Number)?.toLong(),
                    m["playlist_title"] as? String, m["playlist_id"] as? String, (m["playlist_count"] as? Number)?.toInt()))
            }
        }, cancel, tag = url, secret = cookies != null)
    }

    override fun download(req: DlRequest, log: (String) -> Unit, cancel: CancelToken): DlResult {
        cancel.check(); ensureInit()
        req.outDir.mkdirs()
        val cached = cache[cacheKey(req.url, req.cookies)]?.takeIf { it.file.isFile && System.currentTimeMillis() - it.at < CACHE_MS }
        val r = if (cached != null) YoutubeDLRequest(emptyList<String>()).apply { addOption("--load-info-json", cached.file.path) } else YoutubeDLRequest(req.url)
        r.addOption("--no-playlist"); r.addOption("--no-colors")
        val cookies = req.cookies
        if (cookies == null) r.addOption("--no-warnings") else r.addOption("--cookies", cookies.path)
        r.addOption("--newline"); r.addOption("--progress"); r.addOption("--no-mtime"); r.addOption("--socket-timeout", 30)
        val convert = req.audioOnly && req.audioFormat != "original"
        if (req.audioOnly) {
            // Pick a source that already is the wanted codec where possible: yt-dlp then copies it instead of re-encoding.
            r.addOption("-f", if (req.audioFormat == "original" || req.audioFormat == "m4a") "ba[ext=m4a]/ba/b" else "ba/b")
            r.addOption("-S", "acodec:${if (req.audioFormat == "opus") "opus" else policy.audio}")
            if (convert) {
                r.addOption("-x"); r.addOption("--audio-format", req.audioFormat)
                audioQualityArg(req.audioFormat, req.audioQuality)?.let { r.addOption("--audio-quality", it) }
            }
        } else {
            r.addOption("-f", "bv*+ba/b")
            r.addOption("-S", policy.sort(maxHeight(req.quality)))
            r.addOption("--merge-output-format", "mp4")
        }
        r.addOption("-o", File(req.outDir, "%(id)s.%(ext)s").path)
        r.addOption("--print", "after_move:RESULT\t$nonce\t%(id)s\t%(title)s\t%(ext)s\t%(filepath)s")
        r.addOption("--print", "before_dl:FORMAT|%(height)s|%(ext)s|%(vcodec)s|%(acodec)s|%(filesize,filesize_approx)s")
        // --print implies --quiet; turn it back off so the "[youtube] ... Downloading ..." lines flow during a fresh extraction.
        // Those lines are the only heartbeat the engine's stall watchdog sees (it counts log lines as activity).
        r.addOption("--no-quiet")
        usePlayerCache(r)
        if (cached != null) log("[adapter] using cached extraction (no second yt-dlp extraction)")

        // Conversion (ffmpeg inside yt-dlp) is silent for minutes. Heartbeat from the files actually growing, never from a bare timer.
        val converting = AtomicBoolean(false)
        val running = AtomicBoolean(true)
        val watcher = if (!convert) null else Thread {
            var last = -1L
            while (running.get()) {
                if (converting.get()) {
                    val size = req.outDir.listFiles()?.sumOf { it.length() } ?: 0L
                    if (size != last) { last = size; req.beat() }
                }
                try { Thread.sleep(2000) } catch (_: InterruptedException) { break }
            }
        }.apply { isDaemon = true; start() }
        var height: Int? = null                      // of the video stream, from yt-dlp's own FORMAT line
        val onLine: (String) -> Unit = { line ->
            if (convert && line.startsWith("[ExtractAudio]") && converting.compareAndSet(false, true)) req.onPhase("converting")
            if (line.startsWith("FORMAT|")) {
                line.split('|').getOrNull(5)?.toDoubleOrNull()?.let { if (it > 0) req.onSize(it.toLong()) }
                if (!req.audioOnly) line.split('|').getOrNull(1)?.toIntOrNull()?.let { if (it > 0) height = it }
                formatLine(line, req.audioOnly)?.let(log)
            } else log(line)
        }

        val res = try {
            exec(r, onLine, cancel, tag = req.outDir.path, secret = cookies != null)
        } catch (e: Throwable) {
            // Failed or cancelled: leave nothing behind in the job's directory, and make a retry re-extract from scratch.
            wipe(req.outDir)
            // Should a saved player ever give wrong addresses, the next try solves it fresh.
            if (e is PortError && e.message.orEmpty().contains("403")) players?.clear()
            if (e !is Canceled) dropCache(req.url, cookies)
            throw e
        } finally { running.set(false); watcher?.interrupt() }
        val out = collect(req, res).copy(height = height)
        dropCache(req.url, cookies)
        return out
    }

    /** "FORMAT|1080|mp4|avc1.64|mp4a.40|84000000" -> "format: 1080p mp4 (avc1 + mp4a), about 84 MB" (parts yt-dlp does not know are left out). */
    private fun formatLine(line: String, audioOnly: Boolean): String? {
        val f = line.split('|').map { if (it == "NA" || it == "none") "" else it }
        if (f.size < 6) return null
        val head = listOf(if (audioOnly || f[1].isEmpty()) "" else "${f[1]}p", f[2]).filter { it.isNotEmpty() }.joinToString(" ")
        if (head.isEmpty()) return null
        val codecs = listOf(if (audioOnly) "" else f[3], f[4]).map { it.substringBefore('.') }.filter { it.isNotEmpty() }.joinToString(" + ")
        val mb = f[5].toDoubleOrNull()?.let { if (it < 950_000) ", less than 1 MB" else ", about ${Math.round(it / 1_000_000)} MB" } ?: ""
        return "format: " + (if (audioOnly) "audio " else "") + head + (if (codecs.isEmpty()) "" else " ($codecs)") + mb
    }

    private fun installPlugin(): File? = runCatching {
        val dir = File(app.noBackupFilesDir, "ytdlp-plugins")
        val file = File(dir, "yanky/yt_dlp_plugins/extractor/yanky_player_cache.py")
        file.parentFile!!.mkdirs()
        app.assets.open("ytdlp/yanky_player_cache.py").use { input -> file.outputStream().use { input.copyTo(it) } }
        dir
    }.getOrNull()

    private fun usePlayerCache(r: YoutubeDLRequest) {
        val p = players ?: return
        val dir = plugins ?: return
        r.addOption("--plugin-dirs", dir.path)
        r.addOption("--cache-dir", p.dir().path)          // without it the library adds --no-cache-dir
    }

    /** yt-dlp --audio-quality: mp3 VBR level or a bitrate for opus. Null = yt-dlp's default; meaningless for lossless formats. */
    private fun audioQualityArg(format: String, quality: String): String? = when (format) {
        "mp3" -> if (quality == "high") "0" else "5"
        "opus" -> if (quality == "high") "160K" else "96K"
        else -> null
    }

    /** 720 / "720" / "720p" -> 720; "best" or anything else -> null (no cap). */
    private val nonce = java.util.UUID.randomUUID().toString().replace("-", "").take(16)

    private fun maxHeight(q: String): Int? = Regex("^(\\d{3,4})p?$").find(q.trim())?.groupValues?.get(1)?.toIntOrNull()

    private fun collect(req: DlRequest, res: YoutubeDLResponse): DlResult {
        // The marker carries a random per-run value, so a video title with a line break cannot forge a result line.
        val line = res.out.lines().lastOrNull { it.startsWith("RESULT\t$nonce\t") }
        if (line != null) {
            val f = line.split('\t').drop(1)
            if (f.size >= 5) {
                val file = File(f.last())
                // After a conversion the file's own extension is the truth, whatever the info dict says.
                val ext = if (req.audioOnly && req.audioFormat != "original") file.extension else f[f.size - 2]
                if (file.isFile && file.length() > 0) return DlResult(f[1], f.subList(2, f.size - 2).joinToString("\t"), ext, file, null)
            }
        }
        // yt-dlp left no merged file: look for the separate streams it keeps as <id>.f<format>.<ext>
        val parts = req.outDir.listFiles()?.filter { it.isFile && it.length() > 0 && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") } ?: emptyList()
        val streams = parts.filter { Regex("\\.f[\\w-]+\\.[A-Za-z0-9]+$").containsMatchIn(it.name) }
        val audioExt = setOf("m4a", "mp3", "opus", "ogg", "aac", "weba", "flac", "wav")
        val audio = streams.firstOrNull { it.extension.lowercase() in audioExt }
        val video = streams.firstOrNull { it.extension.lowercase() !in audioExt }
        val id = (parts.firstOrNull()?.name ?: "video").substringBefore('.')
        if (video != null && audio != null) return DlResult(id, id, video.extension, video, audio)
        val single = parts.maxByOrNull { it.length() }
        if (single != null) return DlResult(id, id, single.extension, single, null)
        throw PortError("downloader", "no output file", retryable = true)
    }

    /** A signed-in and a signed-out extraction are different things. */
    private fun cacheKey(url: String, cookies: File?) = (if (cookies == null) "" else "signed-in ") + url
    private fun dropCache(url: String, cookies: File?) { cache.remove(cacheKey(url, cookies))?.file?.delete() }

    private fun withoutCookies(v: Any?): Any? = when (v) {
        is Map<*, *> -> v.entries.filter { !(it.key as String).equals("cookies", true) && !(it.key as String).equals("cookie", true) }
            .associate { (it.key as String) to withoutCookies(it.value) }
        is List<*> -> v.map { withoutCookies(it) }
        else -> v
    }

    /** yt-dlp quotes a bad cookie-file line, value and all, in its warnings and errors. Never let such a line out. */
    private fun safe(line: String) = if (line.contains('\t') || line.contains("cookie file entry", true) || line.contains("Cookie:", true)) "[a cookie-file line was hidden]" else line

    private fun wipe(dir: File) { dir.listFiles()?.forEach { runCatching { it.deleteRecursively() } } }

    /** One yt-dlp invocation, from the precompiled copy when there is one; a copy that does not run is dropped and the original used. */
    private fun exec(req: YoutubeDLRequest, log: ((String) -> Unit)?, cancel: CancelToken, tag: String, secret: Boolean = false): YoutubeDLResponse {
        val fast = precompiled?.current()
        val usingFast = FastYtDlp.LibraryPath.use(fast)
        var raw = ""
        try {
            return run(req, log, cancel, tag, secret) { raw = it }
        } catch (e: PortError) {
            // yt-dlp's own failures print "ERROR:". A Python crash without one means the copy itself is bad.
            val crashed = raw.lines().none { it.trimStart().startsWith("ERROR") } &&
                listOf("Traceback (most recent call last)", "zipimport", "can't find '__main__'").any { raw.contains(it) }
            if (!usingFast || !crashed) throw e
            precompiled?.markBad(e.message ?: "")
            FastYtDlp.LibraryPath.use(null)
            return run(req, log, cancel, tag, secret) {}
        }
    }

    /** Throws Canceled if [cancel] fired, PortError (classified) on failure; [failed] gets the raw text first. */
    private fun run(req: YoutubeDLRequest, log: ((String) -> Unit)?, cancel: CancelToken, tag: String, secret: Boolean, failed: (String) -> Unit): YoutubeDLResponse {
        val pid = UUID.randomUUID()
        val live = AtomicBoolean(true)                         // false once we return: no log lines after that
        val tail = ArrayDeque<String>()
        cancel.onCancel {
            runCatching { YoutubeDL.destroyProcessById(pid) }
            ProcTree.killContaining(tag)
        }
        try {
            val res = runBlocking {
                YoutubeDL.execute(req, pid, false) { _, _, raw ->
                    val line = if (secret && !raw.startsWith("RESULT\t")) safe(raw) else raw
                    if (live.get()) {
                        synchronized(tail) { tail.addLast(line); while (tail.size > 40) tail.removeFirst() }
                        log?.invoke(line)
                    }
                }
            }
            cancel.check()
            val err = if (secret) res.err.lines().joinToString("\n") { safe(it) } else res.err
            if (res.exitCode != 0) { val text = err + "\n" + synchronized(tail) { tail.joinToString("\n") }; failed(text); throw classify(text) }
            return res
        } catch (t: Throwable) {
            if (cancel.isCanceled) {
                ProcTree.killContaining(tag)                    // belt and braces: children that outlived the Python process
                throw Canceled(cancel.reason ?: "canceled")
            }
            if (t is Canceled || t is PortError) throw t
            val why = t.message ?: t.javaClass.simpleName
            val text = (if (secret) why.lines().joinToString("\n") { safe(it) } else why) + "\n" + synchronized(tail) { tail.joinToString("\n") }
            failed(text)
            throw classify(text)
        } finally { live.set(false) }
    }

    private fun classify(raw: String): PortError {
        val lines = raw.lines().map { it.trim() }.filter { it.isNotEmpty() }
        var line = lines.lastOrNull { it.startsWith("ERROR") } ?: lines.lastOrNull() ?: "yt-dlp failed"
        // Some errors print a bare "ERROR:" and put the message on the following lines (or just before it).
        if (line.removePrefix("ERROR:").isBlank()) {
            val at = lines.lastIndexOf(line)
            val progress = Regex("\\d% of ")
            val rest = lines.drop(at + 1).filterNot { progress.containsMatchIn(it) }.take(1)
                .ifEmpty { lines.take(maxOf(0, at)).filterNot { progress.containsMatchIn(it) }.takeLast(1) }
            line = ("ERROR: " + rest.joinToString(" ").removePrefix("[download] ")).trim()
        }
        line = line.take(220)
        // Said only as a warning, next to an unrelated-looking error: carry it along so the engine can act on it.
        if (raw.contains("cookies are no longer valid")) line = "cookies are no longer valid: $line"
        if (raw.contains("HTTP Error 403")) return PortError("downloader", "HTTP 403 Forbidden (retrying with a fresh extraction): $line", retryable = true)
        val permanent = listOf(
            "Video unavailable", "This video is unavailable", "Private video", "This video is private", "members-only", "Join this channel", "confirm your age",
            "has been removed", "account associated with this video has been terminated", "not available in your country",
            "Unsupported URL", "HTTP Error 404", "HTTP Error 410", "is not a valid URL",
        )
        return PortError("downloader", line, retryable = permanent.none { raw.contains(it, ignoreCase = true) })
    }

    companion object { private const val CACHE_MS = 30 * 60_000L }
}
