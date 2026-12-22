// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package com.yanky.android.adapters

import android.app.Application
import org.foss.youtube.next.YoutubeDL
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Makes the precompiled copy of yt-dlp for [yanky.engine.Precompiled] and points the library at it.
 *
 * The downloaded yt-dlp is a zip of .py files, so every run compiles what it imports (~8 s of a run on a slow phone).
 * The copy is the same zip with a .pyc next to each file. Python ignores a .pyc made by another Python and uses the .py.
 */
class FastYtDlp(private val app: Application) {
    private fun base() = File(app.noBackupFilesDir, "youtubedl-android")
    val source get() = File(base(), "yt-dlp/yt-dlp")
    val dir get() = File(app.noBackupFilesDir, "ytdlp-fast")

    /** Run the builder, then check that the copy starts and reports the version of the original. */
    fun build(src: File, out: File, expectedVersion: String) {
        check(app.noBackupFilesDir.usableSpace > 200_000_000L) { "not enough free storage" }
        val work = File(app.cacheDir, "ytdlp-build")
        val script = File(app.cacheDir, "ytdlp-build.py").apply { writeText(SCRIPT) }
        try {
            python(script.path, src.path, out.path, work.path)
            // stderr is merged into the output and some phones print linker warnings first: the version is the last line
            val got = python(out.path, "--version").lines().map { it.trim() }.lastOrNull { it.isNotEmpty() } ?: ""
            check(expectedVersion == "unknown" || got == expectedVersion) { "the copy reports version '${got.take(40)}', not $expectedVersion" }
        } finally { work.deleteRecursively(); script.delete() }
    }

    private fun python(vararg args: String): String {
        val native = app.applicationInfo.nativeLibraryDir
        val packages = File(base(), "packages")
        val home = File(packages, "python/usr")
        val output = File(app.cacheDir, "ytdlp-build.out")
        val pb = ProcessBuilder(listOf(File(native, "libpython.so").path) + args).redirectErrorStream(true).redirectOutput(output)
        pb.environment().apply {
            put("LD_LIBRARY_PATH", listOf("ffmpeg", "python", "aria2c").joinToString(":") { File(packages, "$it/usr/lib").path } + ":" + native)
            put("PYTHONHOME", home.path); put("HOME", home.path); put("TMPDIR", app.cacheDir.path)
            put("SSL_CERT_FILE", File(home, "etc/tls/cert.pem").path)
        }
        try {
            val p = pb.start()
            if (!p.waitFor(10, TimeUnit.MINUTES)) { p.destroyForcibly(); error("took too long") }
            val text = output.readText()
            check(p.exitValue() == 0) { "exit ${p.exitValue()}: ${text.trim().takeLast(160)}" }
            return text
        } finally { output.delete() }
    }

    /** The library has no setting for which file it runs, so its private field is set. If that ever fails, it runs as before. */
    object LibraryPath {
        @Volatile private var original: File? = null

        /** [fast] null = the original. Call after the library is initialised. True if [fast] will be used. */
        @Synchronized fun use(fast: File?): Boolean = runCatching {
            val field = YoutubeDL::class.java.getDeclaredField("ytdlpPath").apply { isAccessible = true }
            if (original == null) original = field.get(null) as File
            field.set(null, fast ?: original)
            fast != null
        }.getOrDefault(false)
    }

    private companion object {
        val SCRIPT = """
            import compileall, os, py_compile, shutil, sys, zipfile
            os.nice(10)
            src, out, work = sys.argv[1:4]
            shutil.rmtree(work, ignore_errors=True)
            zipfile.ZipFile(src).extractall(work)
            compileall.compile_dir(work, quiet=2, legacy=True, workers=1,
                                   invalidation_mode=py_compile.PycInvalidationMode.UNCHECKED_HASH)
            with zipfile.ZipFile(out, "w", zipfile.ZIP_STORED) as z:
                for d, _, names in os.walk(work):
                    for n in names:
                        p = os.path.join(d, n)
                        z.write(p, os.path.relpath(p, work))
        """.trimIndent()
    }
}
