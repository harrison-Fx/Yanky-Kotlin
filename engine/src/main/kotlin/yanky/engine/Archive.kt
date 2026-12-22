// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package yanky.engine

import java.io.File
import java.io.FileOutputStream

/** "Already downloaded" list: one key per line, append-only, tolerant of a torn last line. */
class Archive(private val file: File) {
    private val keys = HashSet<String>()
    init {
        if (file.exists()) {
            val bytes = runCatching { file.readBytes() }.getOrDefault(ByteArray(0))
            val text = String(bytes, Charsets.UTF_8)
            val lines = text.split('\n')
            // The last piece is only trusted if the file ends with a newline (otherwise the write was torn).
            val complete = if (text.endsWith("\n")) lines else lines.dropLast(1)
            for (l in complete) { val k = l.trim(); if (k.isNotEmpty() && k.length < 500 && k.none { it < ' ' }) keys.add(k) }
            // Heal a torn tail so the next append starts on a fresh line.
            if (bytes.isNotEmpty() && !text.endsWith("\n")) runCatching {
                FileOutputStream(file, true).use { it.write('\n'.code); it.fd.sync() }
            }
        }
    }
    @Synchronized fun contains(key: String) = key in keys
    @Synchronized fun size() = keys.size
    /** Forgets a key (the file was deleted on purpose, so the video may be downloaded again). Rewrites the file safely. */
    @Synchronized fun remove(key: String) {
        if (!keys.remove(key)) return
        val tmp = File(file.path + ".tmp")
        FileOutputStream(tmp).use { o -> keys.forEach { o.write((it + "\n").toByteArray(Charsets.UTF_8)) }; o.fd.sync() }
        java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }
    @Synchronized fun add(key: String) {
        val k = key.filter { it >= ' ' }.trim().take(499)
        if (k.isEmpty() || k in keys) return
        file.parentFile?.mkdirs()
        FileOutputStream(file, true).use { it.write((k + "\n").toByteArray(Charsets.UTF_8)); it.fd.sync() }
        keys.add(k)
    }
}
