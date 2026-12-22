// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package yanky.engine

import java.io.File
import java.net.URI
import java.security.MessageDigest

/** What the running app is: its version code and name, and the processor types it can run (best first). */
data class AppVersion(val code: Long, val name: String, val abis: List<String>)

/** The answer to a manifest request: [text] is null when the server said "not modified" for the [etag] that was sent. */
class ManifestReply(val text: String?, val etag: String?)

/** Where new versions are published. Implemented by the platform adapter (GitHub release files over https). Both calls block and throw on failure. */
interface AppUpdateSource {
    fun manifest(etag: String?): ManifestReply
    /** Writes the file at [url] to [dest]; stops with an exception past [maxBytes] or when [cancelled] says so. */
    fun download(url: String, dest: File, maxBytes: Long, progress: (Long) -> Unit, cancelled: () -> Boolean)
}

/** Installing a downloaded APK. Implemented by the platform adapter (PackageInstaller). */
interface AppInstaller {
    fun version(): AppVersion
    /** Whether the person has allowed installs from Yanky (Android's "install unknown apps"). */
    fun canInstall(): Boolean
    /** Opens Android's own screen where that is allowed. */
    fun askPermission()
    /** null = fine; otherwise a plain reason: wrong package, not newer than [minCode], or signed by someone else. */
    fun verify(apk: File, minCode: Long): String?
    /** Hands the file to the system installer; the system asks the person. */
    fun install(apk: File)
}

/**
 * "A new version of Yanky is out": one check per app start (unmetered network only, at most once an hour), check-only; a download or
 * install happens only when the person asks. Nothing here can change the app without a tap on Android's own install screen.
 *
 * update.json (format 1): {"format":1,"version":"1.0.1","notes":"...","apks":{"arm64-v8a":{"url":"https://github.com/...","sha256":"64 hex","size":123,"version_code":1000012}, ...}}
 */
class AppUpdate(
    private val source: AppUpdateSource, private val installer: AppInstaller, private val network: NetworkState?, private val state: State,
    private val queue: Queue, private val log: Log, private val dir: File, private val clock: () -> Long = System::currentTimeMillis,
) {
    companion object {
        const val GAP_MS = 3_600_000L
        const val MAX_APK = 300L * 1024 * 1024
        private val HOSTS = setOf("github.com", "objects.githubusercontent.com", "release-assets.githubusercontent.com")
        const val RELEASE_PATH = "/harrison-Fx/Yanky-Kotlin/releases/"
        private val VERSION = Regex("[0-9A-Za-z][0-9A-Za-z.+-]{0,39}")
        private val HEX = Regex("[0-9a-f]{64}")

        /** Only https, only GitHub's hosts, and on github.com only this project's release files. */
        fun allowedUrl(url: String): Boolean {
            val u = runCatching { URI(url) }.getOrNull() ?: return false
            if (u.scheme != "https" || u.userInfo != null || (u.port != -1 && u.port != 443)) return false
            val host = u.host?.lowercase() ?: return false
            if (host !in HOSTS) return false
            return host != "github.com" || (u.rawPath ?: "").startsWith(RELEASE_PATH)
        }
    }

    private class Latest(val version: String, val code: Long, val notes: String, val url: String, val sha256: String, val size: Long)

    private var phase = "idle"            // idle | checking | downloading | ready | failed
    private var message = ""
    private var latest: Latest? = null
    private var etag: String? = null
    private var text: String? = null      // the manifest as last accepted
    private var checkedAt = 0L
    private var seen: String? = null      // the version name this app had when it last started; a different one now means it was updated
    private var updatedTo: String? = null // told to the page once, then cleared
    private var lastTry = 0L
    private var got = 0L
    @Volatile private var cancel = false
    private val store = AtomicFile(File(dir, "app_update.json"))
    private val files = File(dir, "updates")

    init {
        runCatching {
            val m = store.read { Json.parse(it) is Map<*, *> }?.let { Json.parse(it) as Map<*, *> }
            etag = (m?.get("etag") as? String)?.takeIf { it.length <= 200 }
            checkedAt = (m?.get("checked_at") as? Number)?.toLong() ?: 0L
            (m?.get("text") as? String)?.let { latest = parse(it); if (latest != null) text = it }
        }
        runCatching {
            val m = store.read { Json.parse(it) is Map<*, *> }?.let { Json.parse(it) as Map<*, *> }
            seen = (m?.get("seen_version") as? String)?.takeIf { it.length <= 40 }
            val now = installer.version().name
            if (seen != null && seen != now) updatedTo = now
            if (seen != now) { seen = now; saveStore(text) }
        }
        files.listFiles()?.forEach { it.delete() }   // a half-done download from an earlier run is never reused
    }

    private fun saveStore(text: String?) {
        runCatching { store.write(Json.write(linkedMapOf("etag" to etag, "checked_at" to checkedAt, "text" to text, "seen_version" to seen)), { Json.parse(it) is Map<*, *> }) }
    }

    /** The newest release for THIS phone's processor, or null when the file is not a valid format-1 manifest (nothing from it is trusted). */
    private fun parse(text: String): Latest? {
        if (text.length > 65_536) return null
        val m = runCatching { Json.parse(text) as? Map<*, *> }.getOrNull() ?: return null
        if ((m["format"] as? Number)?.toInt() != 1) return null
        val version = (m["version"] as? String)?.takeIf { VERSION.matches(it) } ?: return null
        val notes = ((m["notes"] as? String) ?: "").take(2000)
        val apks = m["apks"] as? Map<*, *> ?: return null
        for (abi in installer.version().abis) {
            val e = apks[abi] as? Map<*, *> ?: continue
            val url = (e["url"] as? String)?.takeIf { allowedUrl(it) } ?: return null
            val sha = (e["sha256"] as? String)?.lowercase()?.takeIf { HEX.matches(it) } ?: return null
            val size = (e["size"] as? Number)?.toLong()?.takeIf { it in 1..MAX_APK } ?: return null
            val code = (e["version_code"] as? Number)?.toLong()?.takeIf { it > 0 } ?: return null
            return Latest(version, code, notes, url, sha, size)
        }
        return null
    }

    @Synchronized private fun available(): Boolean = latest?.let { it.code > installer.version().code } == true

    /** The state for the page. "updated_to" carries the new version name once, on the first read after the app was updated. */
    @Synchronized fun status(): Map<String, Any?> {
        val l = latest
        return linkedMapOf(
            "state" to phase, "enabled" to (state.get("update_check") == true), "current" to installer.version().name,
            "available" to available(), "latest" to l?.version, "notes" to l?.notes, "size" to l?.size,
            "progress" to if (phase == "downloading" && l != null) ((got * 100) / l.size).toInt().coerceIn(0, 100) else null,
            "message" to message, "checked_at" to checkedAt.takeIf { it > 0 },
            "updated_to" to updatedTo.also { updatedTo = null },
        )
    }

    /** The one check at app start: setting on, unmetered network, nothing within the last hour, nothing busy. Silent on failure. */
    fun checkOnLaunch() {
        if (state.get("update_check") != true) return
        if (network != null && !(network.isOnline() && network.isUnmetered())) return
        run(manual = false)
    }

    /** A check the person asked for: any network, no waiting time. */
    fun checkNow() { run(manual = true) }

    private fun run(manual: Boolean) {
        synchronized(this) {
            if (phase == "checking" || phase == "downloading") return
            val now = clock()
            if (!manual && maxOf(lastTry, checkedAt).let { it != 0L && now >= it && now - it < GAP_MS }) return
            lastTry = now; phase = "checking"; message = ""
        }
        Thread({ check(manual) }, "app-update-check").apply { isDaemon = true }.start()
    }

    private fun check(manual: Boolean) {
        var end = "idle"
        try {
            val r = source.manifest(etag)
            synchronized(this) {
                checkedAt = clock()
                if (r.text != null) {
                    val l = parse(r.text)
                    if (l == null) { message = "The update information could not be read."; end = if (manual) "failed" else "idle"; log.add("update: the update file was not valid", "warn"); return }
                    latest = l; etag = r.etag; text = r.text
                    saveStore(r.text)
                } else saveStore(text)
            }
            val l = synchronized(this) { latest }
            log.add(if (l != null && available()) "update: Yanky ${l.version} is available" else "update: Yanky is up to date", "info")
        } catch (t: Throwable) {
            log.add("update: check failed: ${t.javaClass.simpleName}", "warn")
            if (manual) { message = "Could not check for updates. Check the internet connection."; end = "failed" }
        } finally { synchronized(this) { phase = end } }
    }

    fun cancelDownload() { cancel = true }

    /** Downloads the APK of the newest release. Only when the person asks. */
    fun startDownload() {
        val l: Latest
        synchronized(this) {
            require(phase != "downloading" && phase != "checking") { "Please wait." }
            l = latest ?: throw IllegalArgumentException("There is no update to download.")
            require(available()) { "Yanky is up to date." }
            phase = "downloading"; message = ""; got = 0; cancel = false
        }
        Thread({ download(l) }, "app-update-download").apply { isDaemon = true }.start()
    }

    private fun download(l: Latest) {
        var end = "failed"; var msg = "Could not download the update. Check the internet connection and try again."
        val part = File(files, "yanky-${l.version}.apk.part"); val done = File(files, "yanky-${l.version}.apk")
        try {
            files.mkdirs(); files.listFiles()?.forEach { it.delete() }
            source.download(l.url, part, l.size, { n -> synchronized(this) { got = n } }, { cancel })
            if (cancel) { end = "idle"; msg = ""; return }
            if (part.length() != l.size || sha256(part) != l.sha256) { msg = "The downloaded file did not match, so it was thrown away. Try again later."; log.add("update: downloaded file failed the size/hash check", "warn"); return }
            installer.verify(part, l.code - 1)?.let { why -> msg = why; log.add("update: file refused: $why", "warn"); return }
            if (!part.renameTo(done)) { msg = "Could not save the update."; return }
            end = "ready"; msg = ""
            log.add("update: Yanky ${l.version} downloaded and checked", "info")
        } catch (t: Throwable) {
            if (cancel) { end = "idle"; msg = "" } else log.add("update: download failed: ${t.javaClass.simpleName}", "warn")
        } finally {
            if (end != "ready") { part.delete(); done.delete() }
            synchronized(this) { phase = end; message = msg }
        }
    }

    /** Hands the checked file to Android's installer. Returns {started} or {needs_permission}. Android asks the person; nothing installs silently. */
    fun install(): Map<String, Any?> {
        val l: Latest
        synchronized(this) { require(phase == "ready") { "The update is not downloaded yet." }; l = latest ?: throw IllegalArgumentException("There is no update.") }
        val f = File(files, "yanky-${l.version}.apk")
        if (!f.isFile || f.length() != l.size || sha256(f) != l.sha256) { synchronized(this) { phase = "failed"; message = "The downloaded file is gone or changed. Download it again." }; f.delete(); throw IllegalArgumentException("The downloaded file is gone or changed. Download it again.") }
        installer.verify(f, l.code - 1)?.let { throw IllegalArgumentException(it) }
        require(queue.isIdle()) { "Wait for the downloads to finish, then install." }
        if (!installer.canInstall()) { installer.askPermission(); return linkedMapOf("needs_permission" to true) }
        installer.install(f)
        log.add("update: installer opened for Yanky ${l.version}", "info")
        return linkedMapOf("started" to true)
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256"); val buf = ByteArray(64 * 1024)
        f.inputStream().use { i -> while (true) { val n = i.read(buf); if (n < 0) break; md.update(buf, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
