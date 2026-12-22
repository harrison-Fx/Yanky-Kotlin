// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package yanky.engine

import java.io.File

/**
 * A permanent list of what ended: one entry per job that finished DONE or FAILED, written when it ends. Removing a card, clearing the list,
 * or deleting the saved file never touches it; only [delete] / [clear] do. Newest last on disk, newest first when listed. At most [CAP] entries.
 * Holds the facts needed to show and to download again; never cookies, headers or the tool's raw output.
 */
class History(private val file: AtomicFile?, private val cap: Int = CAP) {
    companion object { const val CAP = 2000 }

    private val items = ArrayList<MutableMap<String, Any?>>()
    private var next = 1L
    private val isGood = { t: String -> Json.parse(t).let { j -> j is Map<*, *> && j["items"] is List<*> } }
    /** True when no file existed (a first run of this feature), so the queue may seed the list from the jobs it already has. */
    var fresh = false; private set
    /** Told, never while the history's lock is held, about the picture of an entry that left the list, so its file can go if nothing else uses it. */
    @Volatile var onDrop: (String?) -> Unit = {}

    init {
        val t = file?.read(isGood)
        if (t == null) fresh = true else {
            val m = Json.parse(t) as Map<*, *>
            (m["next"] as? Number)?.toLong()?.let { next = it }
            for (e in m["items"] as List<*>) {
                @Suppress("UNCHECKED_CAST") val x = (e as? Map<String, Any?>) ?: continue
                val id = (x["id"] as? Number)?.toLong() ?: continue
                items.add(LinkedHashMap(x).also { it["id"] = id })
                if (id >= next) next = id + 1
            }
        }
    }

    private fun save() {
        val f = file ?: return
        runCatching { f.write(Json.write(linkedMapOf("v" to 1L, "next" to next, "items" to items)), isGood) }
    }

    /** Adds one ended job. [ts] is when it ended (ms). Returns the new id. */
    fun add(j: Job, ts: Long): Long {
        val dropped = ArrayList<String?>()
        val id = synchronized(this) { addLocked(j, ts, dropped) }
        dropped.forEach { onDrop(it) }       // outside the lock: the callback takes the queue's lock, and the queue calls in here holding it
        return id
    }

    private fun addLocked(j: Job, ts: Long, dropped: MutableList<String?>): Long {
        val id = next++
        val e = linkedMapOf<String, Any?>(
            "id" to id, "title" to (j.title ?: ""), "url" to j.url, "site" to j.site, "state" to if (j.state == JobState.DONE) "DONE" else "FAILED",
            "ts" to ts, "ext" to j.ext, "height" to j.height?.toLong(), "size" to j.size, "audio_only" to j.audioOnly, "thumb" to j.thumb,
            "quality" to j.quality, "audio_format" to j.audioFormat, "duration" to j.duration,
        )
        if (j.state != JobState.DONE) e["error"] = j.error
        items.add(e)
        while (items.size > cap) dropped.add(items.removeAt(0)["thumb"] as? String)
        save()
        return id
    }

    /** Fills in what was made after the job ended (picture, length, height). Matches the entry by link and finish time. */
    @Synchronized fun patch(url: String, ts: Long, thumb: String?, duration: Long?, height: Int?) {
        val e = items.lastOrNull { it["url"] == url && it["ts"] == ts && it["state"] == "DONE" } ?: return
        var changed = false
        if (e["thumb"] == null && thumb != null) { e["thumb"] = thumb; changed = true }
        if (e["duration"] == null && duration != null) { e["duration"] = duration; changed = true }
        if (e["height"] == null && height != null) { e["height"] = height.toLong(); changed = true }
        if (changed) save()
    }

    @Synchronized fun list(limit: Int?): Map<String, Any?> {
        val n = (limit ?: CAP).coerceIn(1, CAP)
        return linkedMapOf("items" to items.asReversed().take(n).map { LinkedHashMap(it) }, "total" to items.size.toLong())
    }

    @Synchronized fun holds(thumb: String?): Boolean = thumb != null && items.any { it["thumb"] == thumb }

    fun delete(id: Long): Boolean {
        val t: String?
        synchronized(this) {
            val i = items.indexOfFirst { it["id"] == id }
            if (i < 0) return false
            t = items.removeAt(i)["thumb"] as? String
            save()
        }
        onDrop(t)
        return true
    }

    fun clear() {
        val ts = synchronized(this) { items.map { it["thumb"] as? String }.also { items.clear(); save() } }
        ts.forEach { onDrop(it) }
    }

    @Synchronized fun size() = items.size
}
