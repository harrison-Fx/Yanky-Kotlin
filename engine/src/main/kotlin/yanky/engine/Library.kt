// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package yanky.engine

import java.io.File

/**
 * The Library: one entry per download that finished and was saved, kept on its own. It is independent of the job list and of the History:
 * clearing the list, removing a card, or clearing or editing the History never touches it. An entry leaves only through [delete] (forget it,
 * the file stays), [clear] (forget all, the files stay), or when the person deletes the download itself (the queue calls [removeFile]).
 * A file found to be gone is marked exists=false, never dropped silently. Holds what is needed to show, open, share and delete the file.
 * Never cookies, headers or the tool's raw output.
 */
class Library(private val file: AtomicFile?, private val cap: Int = CAP) {
    companion object { const val CAP = 5000 }

    private val items = ArrayList<MutableMap<String, Any?>>()
    private var next = 1L
    private val isGood = { t: String -> Json.parse(t).let { j -> j is Map<*, *> && j["items"] is List<*> } }
    /** True when no file existed (a first run of this feature), so the queue may seed the library from the jobs it already has. */
    var fresh = false; private set
    /** Told, never while this lock is held, about the picture of an entry that left, so its file can go if nothing else uses it. */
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

    /** Adds one saved download. Returns the new id, or the id it already has (the same file is never listed twice). */
    fun add(j: Job, ts: Long): Long? {
        val name = j.finalName ?: return null
        val dropped = ArrayList<String?>()
        val id = synchronized(this) {
            items.firstOrNull { it["final_name"] == name && it["folder"] == j.folder && it["url"] == j.url && it["finished_at"] == ts }?.let { return (it["id"] as Long) }
            val id = next++
            items.add(linkedMapOf(
                "id" to id, "title" to (j.title ?: name), "url" to j.url, "site" to j.site, "final_name" to name, "folder" to j.folder, "uri" to j.uri,
                "ext" to j.ext, "height" to j.height?.toLong(), "size" to j.size, "duration" to j.duration, "audio_only" to j.audioOnly,
                "thumb" to j.thumb, "finished_at" to ts, "media_id" to j.mediaId, "quality" to j.quality, "audio_format" to j.audioFormat, "exists" to true, "favourite" to false, "job_id" to j.id.toLong(),
            ))
            while (items.size > cap) dropped.add(items.removeAt(0)["thumb"] as? String)
            save()
            id
        }
        dropped.forEach { onDrop(it) }
        return id
    }

    /** Fills in what was made after the job ended (picture, length, height). Matched by file name, folder and finish time. */
    @Synchronized fun patch(name: String, folder: String, ts: Long, thumb: String?, duration: Long?, height: Int?) {
        val e = items.lastOrNull { it["final_name"] == name && it["folder"] == folder && it["finished_at"] == ts } ?: return
        var changed = false
        if (e["thumb"] == null && thumb != null) { e["thumb"] = thumb; changed = true }
        if (e["duration"] == null && duration != null) { e["duration"] = duration; changed = true }
        if (e["height"] == null && height != null) { e["height"] = height.toLong(); changed = true }
        if (changed) save()
    }

    /** Newest first. The file uri stays inside the engine: the page gets the facts, not the address. */
    @Synchronized fun list(limit: Int?): Map<String, Any?> {
        val n = (limit ?: CAP).coerceIn(1, CAP)
        return linkedMapOf("items" to items.asReversed().take(n).map { e -> LinkedHashMap(e).also { it.remove("uri") } }, "total" to items.size.toLong())
    }

    @Synchronized fun get(id: Long): Map<String, Any?>? = items.firstOrNull { it["id"] == id }?.let { LinkedHashMap(it) }
    @Synchronized fun holds(thumb: String?): Boolean = thumb != null && items.any { it["thumb"] == thumb }
    @Synchronized fun size() = items.size

    /** Marks whether the saved file is still there. Returns true if the mark changed. */
    @Synchronized fun mark(id: Long, exists: Boolean): Boolean {
        val e = items.firstOrNull { it["id"] == id } ?: return false
        if (e["exists"] == exists) return false
        e["exists"] = exists; save(); return true
    }

    /** Stars or un-stars one entry (by Library id) or the entries of one saved file. Returns false when nothing matched. */
    @Synchronized fun setFavourite(id: Long, on: Boolean): Boolean {
        val e = items.firstOrNull { it["id"] == id } ?: return false
        if (e["favourite"] != on) { e["favourite"] = on; save() }
        return true
    }
    @Synchronized fun setFavouriteByFile(name: String, folder: String, on: Boolean): Boolean {
        val hit = items.filter { it["final_name"] == name && it["folder"] == folder }
        if (hit.isEmpty()) return false
        if (hit.any { it["favourite"] != on }) { hit.forEach { it["favourite"] = on }; save() }
        return true
    }

    /** All entries as (id, name, folder), for a check that the files are still there. */
    @Synchronized fun files(): List<Triple<Long, String, String>> = items.map { Triple(it["id"] as Long, it["final_name"] as? String ?: "", it["folder"] as? String ?: "") }

    /** Forget one entry; its file stays. */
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

    /** The saved file was deleted: its entries go. */
    fun removeFile(name: String, folder: String) {
        val ts = synchronized(this) {
            val gone = items.filter { it["final_name"] == name && it["folder"] == folder }
            if (gone.isEmpty()) return
            items.removeAll(gone.toSet()); save(); gone.map { it["thumb"] as? String }
        }
        ts.forEach { onDrop(it) }
    }

    /** Forget every entry; the files stay. */
    fun clear() {
        val ts = synchronized(this) { items.map { it["thumb"] as? String }.also { items.clear(); save() } }
        ts.forEach { onDrop(it) }
    }
}
