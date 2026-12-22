// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package com.yanky.android.runner

import android.app.Application
import android.content.Intent
import android.util.Log
import yanky.engine.NoteView
import yanky.engine.ProgressNote
import yanky.engine.Queue
import yanky.engine.Runner
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Engine `Runner` port backed by a foreground service of type `dataSync` ([YankyService]), plus a small watcher.
 *
 * Why a watcher: the engine only holds the runner while a job is RUNNING, but Android 12+ refuses to START a foreground service from the
 * background, so dropping the service during a retry wait (or between queued jobs) could leave the next attempt unprotected and unable to
 * restart the service. So the service is kept for the whole life of the queue instead:
 *  - it starts when the engine takes its first hold (the app is visible then: jobs are added from the UI),
 *  - it stays up while any job is RUNNING or QUEUED and the queue is not paused (this covers retry waits),
 *  - it stops [graceMs] after the queue is truly idle, or immediately on the Android time limit (queue paused).
 * The watcher also tells the user when something needs them ([Notifier]): a job failed, the queue was paused, the service could not start.
 * Notifications are suppressed while the app is on screen (the user can see the state there).
 *
 * [onTimeout] is the engine's callback for Android 15+'s dataSync time limit; [YankyService.onTimeout] calls [fireTimeout].
 */
class ForegroundRunner(private val app: Application, private val graceMs: Long = 3_000, private val pollMs: Long = 1_000) : Runner {
    private val lock = Any()
    private var holds = 0
    private var serviceUp = false
    @Volatile private var timeoutCb: (() -> Unit)? = null
    @Volatile var appVisible = false
    /** What the ongoing notification shows now (the service reads it when it starts, so a restart does not show stale text). */
    @Volatile private var shown: NoteView = ProgressNote.PLAIN
    fun currentNote(): NoteView = shown
    val notifier = Notifier(app)
    private val locks = WorkLocks(app)
    /** Adds a line to the engine log. */
    @Volatile var note: (String) -> Unit = {}

    private fun setUp(up: Boolean) {
        if (!up) locks.set(false)       // no service, no locks
        if (up && !serviceUp) note("Background service started")
        if (!up && serviceUp) note("Background service stopped")
        serviceUp = up
        shown = ProgressNote.PLAIN      // a new service starts with the plain text; the next tick brings it up to date
    }

    // watcher state (only touched by the watcher thread)
    private var idleSince = 0L
    private var prev: Map<Int, String>? = null
    private var wasPaused = false
    private var lastStartFailureAt = 0L
    private val warnedNotificationsOff = AtomicBoolean()

    override fun hold(reason: String): AutoCloseable {
        synchronized(lock) {
            holds++
            if (!serviceUp) setUp(startService(reason))
        }
        val closed = AtomicBoolean()
        return AutoCloseable { if (closed.compareAndSet(false, true)) synchronized(lock) { holds-- } }
    }

    override fun onTimeout(cb: () -> Unit) { timeoutCb = cb }

    /** The OS says the dataSync time budget is spent: tell the engine to stop cleanly (it pauses and requeues running jobs). */
    fun fireTimeout() { timeoutCb?.invoke() }

    /** Called by the service when it is destroyed, so the next start makes a fresh one. */
    internal fun onServiceDestroyed() { synchronized(lock) { setUp(false) } }

    fun isServiceUp(): Boolean = synchronized(lock) { serviceUp }

    /** Start watching the queue. [warn] adds a line to the engine log (shown on the debug page). */
    fun attach(queue: Queue, warn: (String) -> Unit) {
        Thread({
            while (true) {
                runCatching { tick(queue, warn) }.onFailure { Log.w("YankyRunner", "watcher: $it") }
                try { Thread.sleep(pollMs) } catch (_: InterruptedException) { return@Thread }
            }
        }, "yanky-watch").apply { isDaemon = true }.start()
    }

    private var lastRev = -1L
    private var lastPending = true

    private fun tick(queue: Queue, warn: (String) -> Unit) {
        val rev = queue.rev()
        val paused = queue.isPaused()
        if (!lastPending && rev == lastRev && paused == wasPaused) {
            // Nothing moved and nothing changed since the last full look (every add, remove and state change raises the revision): building the whole
            // job list again is wasted work (it cost ~1 % of a core per second-tick with 300 finished jobs). Only the idle stop is left to do.
            val now = System.currentTimeMillis()
            synchronized(lock) {
                if (idleSince == 0L) idleSince = now
                if (serviceUp && holds == 0 && now - idleSince >= graceMs) { runCatching { app.stopService(Intent(app, YankyService::class.java)) }; setUp(false) }
            }
            if (appVisible) notifier.clearPausedAndWaiting()
            return
        }
        val jobs = queue.list()
        val state = jobs.associate { (it["id"] as Long).toInt() to (it["state"] as String) }
        val pending = jobs.any { it["state"] == "RUNNING" } || (!paused && jobs.any { it["state"] == "QUEUED" })
        lastRev = rev; lastPending = pending
        val now = System.currentTimeMillis()

        // ---- wake lock + Wi-Fi lock: only while a download is really moving (not while waiting for the internet, paused or idle) ----
        val moving = !paused && isServiceUp() && jobs.any { it["state"] == "RUNNING" && it["phase"] != "waiting_network" }
        locks.set(moving); if (moving) locks.renew()

        // ---- service lifetime ----
        synchronized(lock) {
            if (pending) {
                idleSince = 0
                // retry at once when the app is on screen (a start is allowed then); in the background wait 30 s between refused attempts
                if (!serviceUp && (appVisible || now - lastStartFailureAt > 30_000)) {
                    setUp(startService("queue"))
                    if (!serviceUp) {
                        lastStartFailureAt = now
                        // Android refused (app in the background): the job cannot be protected. Tell the user how to continue.
                        if (!appVisible) { notifier.cannotRunInBackground(); warn("Android would not let Yanky keep running in the background; open Yanky to continue.") }
                    }
                }
            } else {
                if (idleSince == 0L) idleSince = now
                if (serviceUp && holds == 0 && now - idleSince >= graceMs) {
                    runCatching { app.stopService(Intent(app, YankyService::class.java)) }
                    setUp(false)
                }
            }
        }

        // ---- progress in the ongoing notification: only when the words or the percent changed, never while the app is on screen ----
        if (!appVisible) {
            val v = ProgressNote.of(jobs, paused)
            synchronized(lock) {
                if (serviceUp && v != shown && notifier.enabled()) { shown = v; notifier.ongoing(v) }
            }
        }

        // ---- tell the user when something needs them ----
        val before = prev
        prev = state
        if (before != null && !appVisible) {
            if (!notifier.enabled() && warnedNotificationsOff.compareAndSet(false, true)) {
                warn("Notifications are off for Yanky: it cannot tell you when a download fails or finishes.")
            }
            for (j in jobs) {
                val id = (j["id"] as Long).toInt()
                val now0 = j["state"] as String
                val was = before[id]
                if (now0 == was) continue
                val label = (j["title"] as? String)?.takeIf { it.isNotBlank() } ?: (j["url"] as String)
                if (now0 == "FAILED") notifier.failed(id, label, j["error"] as? String)
                if (now0 == "DONE" && was != null) notifier.finished(id, (j["final_name"] as? String) ?: label)
            }
            if (paused && !wasPaused) notifier.paused()
        }
        if (!paused && wasPaused) notifier.clearPausedAndWaiting()
        if (appVisible) notifier.clearPausedAndWaiting()
        wasPaused = paused
    }

    private fun startService(reason: String): Boolean = try {
        app.startForegroundService(Intent(app, YankyService::class.java).putExtra("reason", reason))
        true
    } catch (t: Throwable) {
        // e.g. ForegroundServiceStartNotAllowedException when the app is in the background on Android 12+.
        Log.w("YankyRunner", "could not start the foreground service: $t")
        false
    }
}
