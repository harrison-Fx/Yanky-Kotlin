// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package com.yanky.android.adapters

import java.io.File

/**
 * yt-dlp runs as a child process of the app (libpython.so) and starts its own children (ffmpeg, the QuickJS solver, aria2).
 * Killing only the Python process can orphan those, so on cancel we also find and SIGKILL same-uid processes by command line.
 * Android lets an app see and signal only processes of its own uid, which is exactly the set we need.
 */
internal object ProcTree {
    /** Binary names the youtubedl-android-next natives run as. */
    val HELPERS = listOf("libpython.so", "libffmpeg.so", "libffprobe.so", "libqjs-cli.so", "libaria2c.so")

    /** PIDs (other than this app process) whose command line satisfies [match]. */
    fun pids(match: (String) -> Boolean): List<Int> {
        val me = android.os.Process.myPid()
        val dirs = File("/proc").listFiles() ?: return emptyList()
        val out = ArrayList<Int>()
        for (d in dirs) {
            val pid = d.name.toIntOrNull() ?: continue
            if (pid == me) continue
            val cmd = runCatching { File(d, "cmdline").readBytes().toString(Charsets.UTF_8).replace('\u0000', ' ') }.getOrNull()
            if (!cmd.isNullOrBlank() && match(cmd)) out.add(pid)
        }
        return out
    }

    /** SIGKILL every same-uid helper process whose command line contains [tag]. Returns how many were signalled. */
    fun killContaining(tag: String): Int {
        val victims = pids { c -> c.contains(tag) && HELPERS.any { c.contains(it) } }
        victims.forEach { runCatching { android.os.Process.killProcess(it) } }
        return victims.size
    }

    /** Helper processes still alive (for tests: nothing should be left after a cancel). */
    fun leftovers(tag: String? = null): List<Int> = pids { c -> HELPERS.any { c.contains(it) } && (tag == null || c.contains(tag)) }
}
