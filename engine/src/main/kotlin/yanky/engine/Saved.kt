// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package yanky.engine

import java.io.File
import java.io.FileOutputStream

/**
 * What was saved where, per "already downloaded" key: the title, the sub-folder under Download/Yanky ("" = the main folder) and the file name.
 * One line per entry (key, title, folder, file separated by tabs), append-only, tolerant of a torn last line. Videos saved before this
 * list existed are in the archive but not here: they are reported with the main folder only.
 */
class Saved(private val file: File?) {
    data class Rec(val title: String, val folder: String, val file: String)

    private val map = HashMap<String, Rec>()

    init {
        val f0 = file
        if (f0 != null && f0.exists()) {
            val bytes = runCatching { f0.readBytes() }.getOrDefault(ByteArray(0))
            val text = String(bytes, Charsets.UTF_8)
            val lines = text.split('\n')
            for (l in if (text.endsWith("\n")) lines else lines.dropLast(1)) {
                val f = l.split('\t')
                if (f.size == 4 && f[0].isNotEmpty() && f[0].length < 500) map[f[0]] = Rec(f[1], f[2], f[3])
            }
            if (bytes.isNotEmpty() && !text.endsWith("\n")) runCatching { FileOutputStream(f0, true).use { it.write('\n'.code); it.fd.sync() } }
        }
    }

    @Synchronized fun get(key: String): Rec? = map[key]

    /** Forgets a key (the file was deleted on purpose). Rewrites the file safely. */
    @Synchronized fun remove(key: String) {
        if (map.remove(key) == null) return
        val f = file ?: return
        val tmp = File(f.path + ".tmp")
        FileOutputStream(tmp).use { o -> map.forEach { (k, r) -> o.write("$k\t${r.title}\t${r.folder}\t${r.file}\n".toByteArray(Charsets.UTF_8)) }; o.fd.sync() }
        java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }

    @Synchronized fun add(key: String, rec: Rec) {
        val k = clean(key).take(499)
        if (k.isEmpty() || map.containsKey(k)) return
        val r = Rec(clean(rec.title).take(300), clean(rec.folder).take(100), clean(rec.file).take(300))
        val f1 = file
        if (f1 != null) {
            f1.parentFile?.mkdirs()
            FileOutputStream(f1, true).use { it.write("$k\t${r.title}\t${r.folder}\t${r.file}\n".toByteArray(Charsets.UTF_8)); it.fd.sync() }
        }
        map[k] = r
    }

    private fun clean(s: String) = s.map { if (it < ' ' || it == '\u007f') ' ' else it }.joinToString("").trim()

    companion object {
        const val ROOT = "Downloads / Yanky"
        /** The folder as shown to the person. */
        fun shown(folder: String) = if (folder.isEmpty()) ROOT else "$ROOT / $folder"
    }
}

/** Playlist -> folder name under Download/Yanky. The same playlist always gets the same folder; a different playlist with the same name gets "Name (PLxxxx)". */
class Folders(dir: File?) {
    private val store = dir?.let { AtomicFile(File(it, "folders.json")) }
    private val map = LinkedHashMap<String, String>()
    private val isObj = { t: String -> Json.parse(t) is Map<*, *> }

    init {
        store?.read(isObj)?.let { t -> (Json.parse(t) as Map<*, *>).forEach { (k, v) -> if (k is String && v is String) map[k] = v } }
    }

    /** The folder this playlist would get, without remembering it. */
    @Synchronized fun peek(listId: String, title: String?): String = map[listId] ?: choose(listId, title)

    @Synchronized fun assign(listId: String, title: String?): String {
        map[listId]?.let { return it }
        val name = choose(listId, title)
        map[listId] = name
        runCatching { store?.write(Json.write(map), isObj) }
        return name
    }

    private fun choose(listId: String, title: String?): String {
        val base = Naming.safeFolder(title)
        val taken = map.filter { it.key != listId }.values.map { it.lowercase() }.toSet()
        if (base.lowercase() !in taken) return base
        var n = 6
        while (true) {
            val cand = base + " (" + listId.take(n) + ")"
            if (cand.lowercase() !in taken || n >= listId.length) return if (cand.lowercase() !in taken) cand else "$base (${listId.take(6)}-${map.size})"
            n++
        }
    }
}
