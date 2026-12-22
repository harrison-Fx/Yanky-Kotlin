// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package yanky.engine

/** What the ongoing notification shows. [percent] null with [bar] true is the moving, indeterminate bar; [bar] false has no bar at all. */
data class NoteView(val title: String, val text: String, val percent: Int?, val bar: Boolean)

/** Works out the ongoing notification from the job list. Plain words, titles only (never a link). */
object ProgressNote {
    val PLAIN = NoteView("Yanky is downloading", "Tap to open", null, false)

    fun of(jobs: List<Map<String, Any?>>, paused: Boolean): NoteView {
        if (paused) return PLAIN
        val running = jobs.filter { it["state"] == "RUNNING" }
        if (running.isEmpty()) return PLAIN
        val todo = running.size + jobs.count { it["state"] == "QUEUED" }
        val title = if (todo > 1) "Yanky: downloading ${running.size} of $todo" else "Yanky: downloading"
        val active = running.filter { it["phase"] != "waiting_network" }
        if (active.isEmpty()) return NoteView(title, "Waiting for the internet\u2026", null, false)
        val downloading = active.filter { it["phase"] == "download" }
        if (downloading.isNotEmpty()) {
            val pct = downloading.map { ((it["progress"] as? Number)?.toDouble() ?: 0.0).coerceIn(0.0, 100.0) }.average().toInt()
            val first = downloading.first()
            val name = (first["title"] as? String)?.trim()?.takeIf { it.isNotEmpty() }?.let { if (it.length > 60) it.take(59) + "\u2026" else it } ?: "Downloading\u2026"
            val speed = (first["speed"] as? String)?.trim().orEmpty()
            return NoteView(title, if (speed.isEmpty()) name else "$name \u00b7 $speed", pct, true)
        }
        val phases = active.map { it["phase"] as? String ?: "" }
        val text = when {
            "converting" in phases -> "Converting\u2026"
            phases.any { it == "merge" || it == "publish" } -> "Finishing\u2026"
            else -> "Preparing\u2026"
        }
        return NoteView(title, text, null, true)
    }
}
