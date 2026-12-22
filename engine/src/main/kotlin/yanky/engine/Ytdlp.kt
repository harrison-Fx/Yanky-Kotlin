// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package yanky.engine

import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** The downloader tool (yt-dlp) as something that can be asked for its version and updated. Implemented by the platform adapter. */
interface Updater {
    /** Version read from the file that actually runs. */
    fun fileVersion(): String
    /** Version the updating library believes it has installed, or null. */
    fun storedVersion(): String?
    /** Drop that belief, so the next [update] really downloads. */
    fun forgetStoredVersion()
    /** Fetch the latest stable release if the library thinks one is needed. Blocking; throws on failure. */
    fun update()
    /** The newest stable release's version, without installing anything. Blocking; throws on failure. */
    fun latest(): String? = null
}

/** idle -> running -> done | failed. No download starts while running, and it refuses to start while one is running. */
class Ytdlp(
    private val updater: Updater, private val queue: Queue, private val log: Log, private val timeoutMs: Long = 120_000L,
    private val statusFile: java.io.File? = null, private val clock: () -> Long = System::currentTimeMillis, private val finished: () -> Unit = {},
) {
    private var state = "idle"
    private var message = ""
    private var from = ""
    private var to = ""

    // The last look at what is newest (a check never installs anything). Kept over restarts.
    private var latest: String? = null
    private var checkedAt: Long? = null
    private var lastTry = 0L
    private var checking = false
    private val statusStore = statusFile?.let { AtomicFile(it) }
    init {
        runCatching {
            val m = statusStore?.read { Json.parse(it) is Map<*, *> }?.let { Json.parse(it) as Map<*, *> }
            latest = (m?.get("latest") as? String)?.takeIf { it.length in 1..40 }
            checkedAt = (m?.get("checked_at") as? Number)?.toLong()
        }
    }

    private fun parts(v: String) = v.trim().split('.').take(3).map { it.toIntOrNull() ?: 0 }
    private fun newer(a: String, b: String): Boolean {
        val x = parts(a); val y = parts(b)
        for (i in 0 until 3) { val d = (x.getOrElse(i) { 0 }).compareTo(y.getOrElse(i) { 0 }); if (d != 0) return d > 0 }
        return false
    }

    /** `{available, current, latest, checked_at}`: is a newer yt-dlp out, as of the last check (null/false before the first one). Installing stays a separate tap (updateYtdlp). */
    fun status(): Map<String, Any?> {
        val cur = runCatching { updater.fileVersion() }.getOrDefault("")
        val l = synchronized(this) { latest }
        return linkedMapOf("available" to (l != null && cur.isNotEmpty() && newer(l, cur)), "current" to cur, "latest" to l, "checked_at" to synchronized(this) { checkedAt })
    }

    /**
     * Look for a newer yt-dlp in the background: at most once a day, and only while nothing is downloading.
     * [afterTrouble] (a login or anti-bot error just happened) shortens that to once an hour and does not wait for idle.
     */
    fun maybeCheck(afterTrouble: Boolean = false) {
        synchronized(this) {
            if (checking || state == "running") return
            val now = clock()
            val gap = if (afterTrouble) HOUR else DAY
            val last = maxOf(lastTry, checkedAt ?: 0L)
            if (last != 0L && now >= last && now - last < gap) return
            if (!afterTrouble && !queue.isIdle()) return
            checking = true; lastTry = now
        }
        Thread({ check() }, "ytdlp-check").apply { isDaemon = true }.start()
    }

    private fun check() {
        try {
            val l = updater.latest()
            if (l.isNullOrBlank() || l.length > 40) { log.add("yt-dlp: could not tell what the newest version is", "warn"); return }
            val cur = runCatching { updater.fileVersion() }.getOrDefault("")
            synchronized(this) { latest = l; checkedAt = clock() }
            statusStore?.write(Json.write(mapOf("latest" to l, "checked_at" to checkedAt))) { Json.parse(it) is Map<*, *> }
            log.add(if (cur.isNotEmpty() && newer(l, cur)) "yt-dlp: a newer version is out ($l, installed $cur)" else "yt-dlp: up to date ($cur)", "info")
        } catch (t: Throwable) {
            log.add("yt-dlp: update check failed: ${t.javaClass.simpleName}", "warn")
        } finally { synchronized(this) { checking = false } }
    }

    fun info(): Map<String, Any?> {
        val v = runCatching { updater.fileVersion() }.getOrDefault("")
        synchronized(this) { return linkedMapOf("version" to v, "update" to linkedMapOf("state" to state, "message" to message, "from" to from, "to" to to)) }
    }

    fun startUpdate() {
        synchronized(this) {
            require(state != "running") { "An update is already running." }
            require(queue.holdForMaintenance()) { "Wait for the downloads to finish." }
            state = "running"; message = "Updating…"; from = ""; to = ""
        }
        Thread({ run() }, "ytdlp-update").apply { isDaemon = true }.start()
    }

    /** "2026.11.04" and "2026.11.04.232659" (a build suffix) are the same release. */
    private companion object { const val HOUR = 3_600_000L; const val DAY = 86_400_000L }
    private fun release(v: String) = v.trim().split('.').take(3).joinToString(".")

    private fun run() {
        var end = "failed"; var msg = "Could not update. Check the internet connection and try again."; var old = ""; var new = ""
        try {
            val task = FutureTask(Callable {
                old = updater.fileVersion()
                val stored = updater.storedVersion()
                if (stored != null && release(stored) != release(old)) {
                    log.add("yt-dlp: the recorded version $stored does not match the file ($old); updating anyway", "warn")
                    updater.forgetStoredVersion()
                }
                updater.update()
                updater.fileVersion()
            })
            Thread(task, "ytdlp-download").apply { isDaemon = true }.start()
            new = task.get(timeoutMs, TimeUnit.MILLISECONDS)
            end = "done"; msg = if (new == old) "Already up to date" else "Updated to $new"
            log.add(if (new == old) "yt-dlp: already up to date ($new)" else "yt-dlp: updated from $old to $new", "info")
        } catch (e: TimeoutException) {
            msg = "The update took too long. Try again later."
            log.add("yt-dlp update timed out", "error")
        } catch (e: Throwable) {
            val cause = if (e is ExecutionException) e.cause ?: e else e
            log.add("yt-dlp update failed: ${cause.javaClass.simpleName}: ${(cause.message ?: "").take(300)}", "error")
        } finally {
            synchronized(this) { state = end; message = msg; from = old; to = new }
            queue.releaseMaintenance()
            finished()
        }
    }
}
