// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package yanky.engine

import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Test hook: called at named stages of a write so a test can "crash" there by throwing. */
fun interface CrashHook { fun at(stage: String) }

/**
 * Whole-file atomic storage: write temp, fsync, keep the last good copy as .bak, rename over the real file.
 * A read returns the newest copy that passes [validate]; a torn or corrupt file falls back to .bak, then to null.
 */
class AtomicFile(val file: File, private val hook: CrashHook? = null) {
    private val bak = File(file.path + ".bak")
    private val tmp = File(file.path + ".tmp")

    @Synchronized fun write(text: String, validate: (String) -> Boolean) {
        file.parentFile?.mkdirs()
        FileOutputStream(tmp).use { it.write(text.toByteArray(Charsets.UTF_8)); it.fd.sync() }
        hook?.at("tmp-written")
        // Keep the previous file as .bak only if it is itself good, so a corrupt file never overwrites a good backup.
        if (file.exists() && runCatching { validate(file.readText(Charsets.UTF_8)) }.getOrDefault(false)) {
            Files.copy(file.toPath(), bak.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        hook?.at("bak-made")
        try {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        hook?.at("renamed")
    }

    @Synchronized fun read(validate: (String) -> Boolean): String? {
        for (f in listOf(file, bak)) {
            if (!f.exists()) continue
            val t = runCatching { f.readText(Charsets.UTF_8) }.getOrNull() ?: continue
            if (runCatching { validate(t) }.getOrDefault(false)) return t
        }
        return null
    }
}
