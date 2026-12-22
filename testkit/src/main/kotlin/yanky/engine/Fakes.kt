// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package yanky.engine

import java.io.File
import java.io.IOException
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Scripted by the link's query string: ?id=..&title=..&mode=ok|fail|infofail|hang|hardhang|empty|flaky|slowok&ms=..&sep=0|1&failn=N */
class FakeDownloader : Downloader {
    private val tries = ConcurrentHashMap<String, AtomicInteger>()
    val calls = AtomicLong()
    val seen = java.util.concurrent.CopyOnWriteArrayList<String>()   // "format/quality" of every download

    private fun q(url: String): Map<String, String> =
        url.substringAfter('?', "").split('&').filter { it.contains('=') }.associate {
            it.substringBefore('=') to runCatching { URLDecoder.decode(it.substringAfter('='), "UTF-8") }.getOrDefault("")
        }

    private fun nap(ms: Long, c: CancelToken) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { c.check(); Thread.sleep(1) }
    }

    val cookieSeen = java.util.concurrent.ConcurrentHashMap<String, String>()   // url -> "info:..|download:.."
    private fun note(url: String, what: String, f: java.io.File?) { cookieSeen.merge(url, "$what:" + (f?.takeIf { it.isFile }?.readText() ?: "none")) { a, b -> "$a|$b" } }

    override fun info(url: String, cancel: CancelToken, beat: () -> Unit, cookies: java.io.File?): MediaInfo {
        note(url, "info", cookies)
        q(url)["err"]?.let { throw PortError("downloader", it.replace('+', ' '), retryable = true) }
        val p = q(url); calls.incrementAndGet()
        if (p["mode"] == "infofail") throw RuntimeException("HTTP Error 404: Not Found")
        if (p["mode"] == "infohang") { while (true) nap(50, cancel) }
        // infoms=N: a long Info phase. It beats every 50 ms, except in mode infosilent (same length, no beats).
        val infoMs = p["infoms"]?.toLongOrNull() ?: 0L
        if (infoMs > 0) { val end = System.currentTimeMillis() + infoMs; while (System.currentTimeMillis() < end) { nap(50, cancel); if (p["mode"] != "infosilent") beat() } }
        return MediaInfo(p["id"] ?: url.hashCode().toString(), p["title"] ?: "Video ${p["id"] ?: ""}", thumb = p["thumb"], duration = p["dur"]?.toLongOrNull(), site = p["site"])
    }

    override fun download(req: DlRequest, log: (String) -> Unit, cancel: CancelToken): DlResult {
        val p = q(req.url); calls.incrementAndGet()
        val id = p["id"] ?: req.url.hashCode().toString()
        val ms = p["ms"]?.toLongOrNull() ?: 2L
        val mode = p["mode"] ?: "ok"
        val n = tries.computeIfAbsent(req.url) { AtomicInteger() }.incrementAndGet()
        when (mode) {
            "fail" -> { log("[download] ERROR: HTTP Error 403: Forbidden"); throw RuntimeException("HTTP Error 403: Forbidden") }
            "flaky" -> if (n <= (p["failn"]?.toIntOrNull() ?: 1)) throw RuntimeException("temporary network error")
            "hang" -> while (true) nap(50, cancel)                 // well behaved: obeys cancel
            "hardhang" -> while (true) { try { Thread.sleep(50) } catch (_: InterruptedException) {} }  // ignores cancel and interrupt
            "throwerror" -> throw StackOverflowError()
        }
        req.outDir.mkdirs()
        p["size"]?.toLongOrNull()?.let { req.onSize(it) }   // size=N: the adapter announces a stream of N bytes
        for (i in 1..5) { nap(ms, cancel); log("[download] ${i * 20}.0% of 1.00MiB at 2.00MiB/s ETA 00:0${5 - i}") }
        seen.add(req.audioFormat + "/" + req.audioQuality)
        note(req.url, "download", req.cookies)
        if (req.audioOnly && req.audioFormat != "original") {
            req.onPhase("converting")
            // "conv=N": N silent steps of 100 ms; "beat=0" makes them a hang with no sign of life.
            repeat(p["conv"]?.toIntOrNull() ?: 0) { nap(100, cancel); if (p["beat"] != "0") req.beat() }
            val out = File(req.outDir, "$id.${req.audioFormat}")
            out.writeBytes("VID".toByteArray() + ByteArray(2048) { (it % 251).toByte() })
            return DlResult(id, p["title"] ?: "Video $id", req.audioFormat, out, null)
        }
        val sep = (p["sep"] ?: "1") == "1" && !req.audioOnly
        val v = File(req.outDir, "$id.f137.mp4"); val a = File(req.outDir, "$id.f140.m4a")
        if (mode == "empty") { v.writeBytes(ByteArray(0)); return DlResult(id, p["title"] ?: "t", "mp4", v, null) }
        if (mode == "stray") Thread { Thread.sleep(300); runCatching { File(req.outDir, "late.tmp").writeText("late") } }.start()
        v.writeBytes((if (mode == "badmerge") "BAD" else "VID").toByteArray() + ByteArray(2048) { (it % 251).toByte() })
        if (sep) a.writeBytes("AUD".toByteArray() + ByteArray(512) { (it % 241).toByte() })
        return DlResult(id, p["title"] ?: "Video $id", if (req.audioOnly) "m4a" else "mp4", v, if (sep) a else null, height = p["h"]?.toIntOrNull())
    }
}

/** Update source over a map of url -> bytes; counts calls. */
class FakeUpdateSource : AppUpdateSource {
    @Volatile var manifestText: String? = null
    @Volatile var etag = "\"v1\""
    @Volatile var fail = false
    val files = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
    val manifests = java.util.concurrent.atomic.AtomicInteger(); val downloads = java.util.concurrent.atomic.AtomicInteger()
    @Volatile var sentEtag: String? = null
    override fun manifest(etag: String?): ManifestReply {
        manifests.incrementAndGet(); sentEtag = etag
        if (fail) throw java.io.IOException("offline")
        return if (etag == this.etag) ManifestReply(null, etag) else ManifestReply(manifestText, this.etag)
    }
    override fun download(url: String, dest: File, maxBytes: Long, progress: (Long) -> Unit, cancelled: () -> Boolean) {
        downloads.incrementAndGet()
        if (fail) throw java.io.IOException("offline")
        val b = files[url] ?: throw java.io.IOException("404")
        require(b.size <= maxBytes) { "too big" }
        dest.writeBytes(b); progress(b.size.toLong())
    }
}

class FakeInstaller(var code: Long = 1000002L, var name: String = "1.0.0", var abis: List<String> = listOf("arm64-v8a", "armeabi-v7a")) : AppInstaller {
    @Volatile var allowed = false; @Volatile var refuse: String? = null
    val installed = java.util.concurrent.atomic.AtomicInteger(); val asked = java.util.concurrent.atomic.AtomicInteger()
    override fun version() = AppVersion(code, name, abis)
    override fun canInstall() = allowed
    override fun askPermission() { asked.incrementAndGet() }
    override fun verify(apk: File, minCode: Long): String? = refuse
    override fun install(apk: File) { installed.incrementAndGet() }
}

class FakeUpdater(@Volatile var file: String = "2026.11.04.232659", @Volatile var stored: String? = null, val latest: String = "2026.12.12") : Updater {
    @Volatile var fail = false
    @Volatile var sleepMs = 0L
    @Volatile var forgot = 0
    @Volatile var checks = 0
    @Volatile var checkFails = false
    override fun latest(): String? { checks++; if (checkFails) throw java.io.IOException("offline"); return latest }
    override fun fileVersion() = file
    override fun storedVersion() = stored
    override fun forgetStoredVersion() { forgot++; stored = null }
    override fun update() {
        Thread.sleep(sleepMs)
        if (fail) throw java.io.IOException("unable to resolve host")
        if (stored == latest) return          // the real library's "already up to date"
        file = latest; stored = latest
    }
}

class FakeCookieStore(private val dir: java.io.File) : CookieStore {
    private val at = HashMap<String, String>()
    private val expired = HashSet<String>()
    private var n = 0
    val copies = java.util.concurrent.CopyOnWriteArrayList<java.io.File>()
    val copiedFor = java.util.concurrent.CopyOnWriteArrayList<String>()
    @Synchronized fun signIn(site: String = "youtube") { n++; at[site] = "2026-12-17 10:%02d".format(n); expired.remove(site) }
    @Synchronized override fun status(site: String) = at[site].let { a -> if (a == null) SiteStatus("signed_out", "") else SiteStatus(if (site in expired) "expired" else "signed_in", a) }
    @Synchronized override fun copy(site: String): java.io.File? {
        if (site !in at) return null
        dir.mkdirs(); copiedFor.add(site)
        return java.io.File(dir, "c${copies.size}.txt").also { it.writeText("jar$n"); copies.add(it) }
    }
    @Synchronized override fun markExpired(site: String, savedAt: String) { if (savedAt == at[site]) expired.add(site) }
    @Synchronized override fun clear(site: String) { at.remove(site); expired.remove(site) }
}

class FakeMerger : Merger {
    val calls = AtomicLong()
    override fun merge(video: File, audio: File, out: File, cancel: CancelToken) {
        calls.incrementAndGet()
        cancel.check()
        val head = video.inputStream().use { it.readNBytes(3) }
        if (String(head) == "BAD") throw RuntimeException("Invalid data found when processing input")
        val tmp = File(out.path + ".part")
        try {
            tmp.outputStream().use { o -> video.inputStream().use { it.copyTo(o) }; audio.inputStream().use { it.copyTo(o) } }
            cancel.check()
            Files.move(tmp.toPath(), out.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally { tmp.delete() }
    }
}

/** Real-filesystem storage with fault injection. Published files are visible only after an atomic rename from a hidden pending file. */
class FsStorage(private val root: File) : Storage {
    private val staging = File(root, "staging").apply { mkdirs() }
    val publicDir = File(root, "public").apply { mkdirs() }
    @Volatile var failPublish: (String) -> Boolean = { false }
    @Volatile var failMidWrite = false
    @Volatile var free = Long.MAX_VALUE
    @Volatile var failLocate = false
    override fun freeBytes() = free
    override fun delete(displayName: String, folder: String, uri: String?): Boolean { val f = File(dirOf(folder), displayName); return f.exists() && f.delete() }
    override fun locate(displayName: String, folder: String): String? = if (failLocate) throw java.io.IOException("provider busy") else File(dirOf(folder), displayName).takeIf { it.isFile }?.path
    val publishes = AtomicLong()
    init { publicDir.listFiles()?.filter { it.name.startsWith(".pending-") }?.forEach { it.delete() } }   // stale pending rows from a crash

    override fun stagingRoot() = staging
    override fun staging(jobId: Int) = File(staging, jobId.toString()).apply { mkdirs() }
    override fun cleanStaging(jobId: Int) { File(staging, jobId.toString()).deleteRecursively() }
    private fun dirOf(folder: String) = if (folder.isEmpty()) publicDir else File(publicDir, folder)
    override fun exists(displayName: String, folder: String) = File(dirOf(folder), displayName).exists()
    /** Visible files in a sub-folder. */
    fun visibleIn(folder: String): List<File> = File(publicDir, folder).listFiles()?.filter { !it.name.startsWith(".") }?.sortedBy { it.name } ?: emptyList()
    fun visible(): List<File> = publicDir.listFiles()?.filter { !it.name.startsWith(".") }?.sortedBy { it.name } ?: emptyList()

    override fun publish(src: File, displayName: String, folder: String): String {
        val dir = dirOf(folder).apply { mkdirs() }
        if (File(dir, displayName).exists()) throw PortError("storage", "exists: $displayName", retryable = true)
        if (failPublish(displayName)) throw IOException("No space left on device")
        val pending = File(dir, ".pending-" + System.nanoTime() + "-" + Thread.currentThread().id)
        src.inputStream().use { i -> pending.outputStream().use { o ->
            if (failMidWrite) { o.write(i.readNBytes(100)); throw IOException("Input/output error") }
            i.copyTo(o)
        } }
        try {
            Files.move(pending.toPath(), File(dir, displayName).toPath(), StandardCopyOption.ATOMIC_MOVE)  // fails if target exists on some FS; fine
        } catch (e: java.nio.file.FileAlreadyExistsException) {
            pending.delete(); throw PortError("storage", "exists: $displayName")
        }
        publishes.incrementAndGet()
        return File(dir, displayName).path
    }
}

/** Scripted playlist: rows are given up front; [failWith] makes it fail after [failAfter] rows; [delayMs] spaces the rows out. */
class FakePlaylists : PlaylistSource {
    @Volatile var title: String? = "My Playlist"
    @Volatile var rows: List<PlaylistRow> = emptyList()
    @Volatile var failWith: String? = null
    @Volatile var failAfter = 0
    @Volatile var delayMs = 0L
    val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
    val cookieSeen = java.util.concurrent.CopyOnWriteArrayList<String>()
    override fun list(url: String, cancel: CancelToken, cookies: java.io.File?, onRow: (PlaylistRow) -> Unit) {
        calls.add(url); cookieSeen.add(cookies?.takeIf { it.isFile }?.readText() ?: "none")
        var n = 0
        for (r in rows) {
            if (failWith != null && n >= failAfter) throw PortError("downloader", "ERROR: " + failWith, retryable = false)
            val end = System.currentTimeMillis() + delayMs
            while (System.currentTimeMillis() < end) { cancel.check(); Thread.sleep(1) }
            cancel.check()
            onRow(r.copy(playlistTitle = title, playlistId = url.substringAfter("list="), count = rows.size)); n++
        }
        if (failWith != null && n >= failAfter) throw PortError("downloader", "ERROR: " + failWith, retryable = false)
    }
}

class FakeNetwork : NetworkState {
    @Volatile var online = true
    @Volatile var unmetered = true
    override fun isUnmetered() = unmetered
    private val cbs = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    override fun isOnline() = online
    override fun onOnline(cb: () -> Unit) { cbs.add(cb) }
    fun set(up: Boolean) { online = up; if (up) cbs.forEach { it() } }
}

/** A downloader that fails like yt-dlp does while the network is down; [dropMidDownload] cuts it during the first download. */
class NetDownloader(private val net: FakeNetwork, private val inner: Downloader) : Downloader {
    @Volatile var dropMidDownload = false
    private fun gate() { if (!net.online) throw PortError("downloader", "ERROR: Unable to download API page: [Errno 7] No address associated with hostname") }
    override fun info(url: String, cancel: CancelToken, beat: () -> Unit, cookies: java.io.File?): MediaInfo { gate(); return inner.info(url, cancel, beat, cookies) }
    override fun download(req: DlRequest, log: (String) -> Unit, cancel: CancelToken): DlResult {
        if (dropMidDownload) { dropMidDownload = false; net.set(false) }
        gate(); return inner.download(req, log, cancel)
    }
}

class FakeRunner : Runner {
    val open = AtomicInteger()
    val opened = AtomicLong()
    val doubleClose = AtomicInteger()
    private var cb: (() -> Unit)? = null
    override fun hold(reason: String): AutoCloseable {
        open.incrementAndGet(); opened.incrementAndGet()
        val closed = java.util.concurrent.atomic.AtomicBoolean()
        return AutoCloseable { if (closed.compareAndSet(false, true)) open.decrementAndGet() else doubleClose.incrementAndGet() }
    }
    override fun onTimeout(cb: () -> Unit) { this.cb = cb }
    fun fireTimeout() { cb?.invoke() }
}

/** A stand-in for the archive lookup service: answers per video id, or a status code / failure. Remembers what it was asked. */
class FakeHttpGet : HttpGet {
    val asked = java.util.Collections.synchronizedList(ArrayList<String>())
    @Volatile var body: String = "{}"
    @Volatile var status = 200
    @Volatile var fail = false
    override fun get(url: String, timeoutMs: Int): String {
        asked.add(url)
        if (fail) throw java.io.IOException("offline")
        if (status != 200) throw HttpStatusException(status)
        return body
    }
}
