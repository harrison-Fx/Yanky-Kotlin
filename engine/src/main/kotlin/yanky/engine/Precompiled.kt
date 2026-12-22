// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package yanky.engine

import java.io.File

/**
 * A faster-starting copy of the downloader program, kept next to the original, which is never changed.
 *
 * [current] is the copy to run, or null: then the original runs, exactly as without this class. A copy belongs to one
 * [stamp] of the original, so an update makes it stale at once. Each copy gets its own file name, so building a new one
 * never changes a file that a running job has open; old ones are removed only while nothing is running.
 * A build or a run that fails is not tried again until the original changes.
 */
class Precompiled(
    private val dir: File,
    private val source: File,
    private val runtime: String,                       // changes when the app or its bundled Python does
    private val builder: (source: File, out: File) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Set by the engine. */
    var idle: () -> Boolean = { true }
    var log: (String, String) -> Unit = { _, _ -> }

    private val marker = File(dir, "stamp")            // "<stamp>\n<file name>"
    @Volatile private var bad: String? = null
    private val signal = Object()
    private var poked = false

    private fun stamp() = "${source.length()}/${source.lastModified()}/$runtime"

    fun current(): File? {
        if (!source.isFile) return null
        val lines = runCatching { marker.readLines() }.getOrNull() ?: return null
        if (lines.size < 2 || lines[0] != stamp()) return null
        return File(dir, lines[1]).takeIf { it.isFile && it.length() > 0 }
    }

    fun needed(): Boolean = source.isFile && current() == null && bad != stamp()

    /** Builds if needed and nothing is running. True if a new copy is ready. */
    @Synchronized fun buildIfNeeded(): Boolean {
        if (!idle()) return false
        sweep()
        if (!needed()) return false
        val before = stamp()
        val t0 = clock()
        dir.mkdirs()
        val name = "yt-dlp-${Integer.toHexString(before.hashCode())}-${t0.toString(36)}.zip"
        val tmp = File(dir, "$name.tmp")
        return try {
            builder(source, tmp)
            check(tmp.isFile && tmp.length() > 0) { "nothing was built" }
            if (stamp() != before) false                 // updated meanwhile: the next round builds the new one
            else {
                check(tmp.renameTo(File(dir, name))) { "could not move the copy into place" }
                marker.writeText("$before\n$name")
                log("yt-dlp prepared for faster starts (${(clock() - t0 + 500) / 1000} s)", "info")
                true
            }
        } catch (t: Throwable) {
            bad = before
            log("could not prepare yt-dlp for faster starts, using it as it is: ${t.javaClass.simpleName}: ${(t.message ?: "").take(200)}", "warn")
            false
        } finally { tmp.delete() }
    }

    /** The copy failed to run: drop it and do not build this stamp again. */
    fun markBad(why: String) {
        bad = stamp()
        marker.delete()
        log("the prepared yt-dlp did not run, using the original: ${why.take(200)}", "warn")
    }

    private fun sweep() {
        val keep = current()?.name
        dir.listFiles()?.filter { it.name != marker.name && it.name != keep }?.forEach { it.delete() }
        if (keep == null) marker.delete()
    }

    /** Something changed (an update finished): look again soon. */
    fun poke() = synchronized(signal) { poked = true; signal.notifyAll() }

    /** Watch from a background thread: build after [firstMs], then whenever poked, checking again while busy. */
    fun start(firstMs: Long = 15_000, busyMs: Long = 15_000, restMs: Long = 600_000): Thread = Thread({
        try {
            var wait = firstMs
            while (true) {
                synchronized(signal) { if (!poked) signal.wait(wait); poked = false }
                runCatching { buildIfNeeded() }
                wait = if (needed()) busyMs else restMs
            }
        } catch (_: InterruptedException) {}
    }, "yanky-precompile").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
}
