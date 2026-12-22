// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package yanky.engine

import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Same entry shape the desktop UI already renders: {seq, ts, text, kind, job, history}. */
data class Entry(val seq: Long, val ts: Long, val text: String, val kind: String, val job: Int?, val history: Boolean) {
    fun toMap() = mapOf("seq" to seq, "ts" to ts, "text" to text, "kind" to kind, "job" to job, "history" to history)
}

/**
 * The log: a ring in memory and, when [dir] is given, two rotating JSON-lines files of [maxFileBytes] each, so it survives
 * a restart. Appends are not fsynced except after an error line and on [flush]. seq keeps rising across restarts and [clear].
 * Every line is cut to [MAX_LINE] characters and has other people's URL queries (and all signed media addresses) removed;
 * the job's own link only loses its share-tracking parameters.
 */
class Log(private val cap: Int = 5000, private val clock: () -> Long = System::currentTimeMillis,
          private val dir: File? = null, private val maxFileBytes: Long = 1_000_000, keepOnLoad: Int = 2000) {
    private val buf = ArrayDeque<Entry>()
    private var next = 1L
    private val ansi = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]")
    private val cur = dir?.let { File(it, "log.0.jsonl") }
    private val old = dir?.let { File(it, "log.1.jsonl") }
    private val seqFile = dir?.let { File(it, "seq") }

    /** The link of a job, which may keep its query in that job's lines. */
    @Volatile var ownLink: (Int) -> String? = { null }

    init {
        if (dir != null) {
            dir.mkdirs()
            val saved = runCatching { seqFile!!.readText().trim().toLong() }.getOrDefault(0L)
            val loaded = (read(old!!) + read(cur!!))
            buf.addAll(loaded.takeLast(keepOnLoad))
            next = maxOf(saved, loaded.maxOfOrNull { it.seq } ?: 0L) + 1
            // A crash can leave half a line: start the next entry on a new one.
            runCatching { val f = cur!!; if (f.length() > 0 && f.readBytes().last() != '\n'.code.toByte()) f.appendText("\n") }
        }
    }

    @Synchronized fun add(text: String, kind: String = "info", job: Int? = null, history: Boolean = false): Long {
        val plain = ansi.replace(text, "").filter { it == '\t' || it >= ' ' }
        val clean = redact(plain, job?.let { ownLink(it) }).take(MAX_LINE).fixSurrogates()
        val e = Entry(next++, clock(), clean, kind, job, history)
        buf.addLast(e)
        while (buf.size > cap) buf.removeFirst()
        if (cur != null) runCatching { write(e) }
        return e.seq
    }

    /** Entries with seq > [after]. If the caller is behind the ring, it gets what is left (gap is visible via first seq). */
    @Synchronized fun since(after: Long): List<Entry> = buf.filter { it.seq > after }
    @Synchronized fun lastSeq(): Long = next - 1
    @Synchronized fun size(): Int = buf.size

    /** Forget everything, on disk too. */
    @Synchronized fun clear() {
        buf.clear()
        cur?.delete(); old?.delete()
        runCatching { seqFile?.writeText((next - 1).toString()) }
    }

    /** Make sure what was written reaches the disk (pause, stop). */
    @Synchronized fun flush() { cur?.let { f -> runCatching { FileOutputStream(f, true).use { it.fd.sync() } } } }

    /** Everything that is kept (both files), as readable text. */
    @Synchronized fun exportText(): String {
        val all = if (cur != null) read(old!!) + read(cur) else buf.toList()
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        return all.joinToString("") { "${fmt.format(Date(it.ts))} ${it.kind.uppercase().padEnd(6)} ${it.text}\n" }
    }

    private fun write(e: Entry) {
        val f = cur!!
        if (f.length() >= maxFileBytes) { old!!.delete(); f.renameTo(old) }
        val line = (Json.write(e.toMap()) + "\n").toByteArray(Charsets.UTF_8)
        FileOutputStream(f, true).use { it.write(line); if (e.kind == "error") it.fd.sync() }
    }

    private fun read(f: File): List<Entry> {
        if (!f.isFile) return emptyList()
        return f.readLines(Charsets.UTF_8).mapNotNull { line ->
            runCatching {
                val m = Json.parse(line) as Map<*, *>
                Entry((m["seq"] as Number).toLong(), (m["ts"] as Number).toLong(), m["text"] as String, m["kind"] as String,
                    (m["job"] as? Number)?.toInt(), m["history"] as? Boolean ?: false)
            }.getOrNull()
        }
    }

    companion object {
        const val MAX_LINE = 500
        private val url = Regex("https?://[^\\s\"'<>)\\]]+")
        private val media = Regex("googlevideo\\.com|videoplayback|[?&/](sig|signature|lsig|expire)[=/]", RegexOption.IGNORE_CASE)

        /** Drop si, is, feature and utm_*: they can point back to whoever shared the link. */
        private fun untrack(u: String): String {
            val tail = u.takeLastWhile { it in ".,:;" }
            val body = u.dropLast(tail.length)
            val anchor = body.indexOf('#').let { if (it < 0) "" else body.substring(it) }
            val rest = body.dropLast(anchor.length)
            if ('?' !in rest) return u
            val kept = rest.substringAfter('?').split('&').filterNot { p ->
                val name = p.substringBefore('=').lowercase()
                name == "si" || name == "is" || name == "feature" || name.startsWith("utm_")
            }
            return rest.substringBefore('?') + (if (kept.isEmpty()) "" else "?" + kept.joinToString("&")) + anchor + tail
        }

        /** Signed media addresses are cut to the host; other URLs lose their query unless they are the job's own link. */
        fun redact(text: String, own: String?): String {
            if (!text.contains("http")) return text
            return url.replace(text) { m ->
                val u = m.value
                when {
                    media.containsMatchIn(u) -> u.substringBefore("://") + "://" + u.substringAfter("://").substringBefore('/').substringBefore('?') + "/…"
                    own != null && u.trimEnd('.', ',', ':', ';') == own -> untrack(u)
                    else -> {
                        val cut = u.indexOfFirst { it == '?' || it == '#' }
                        if (cut < 0) u else u.substring(0, cut) + "?…"
                    }
                }
            }
        }
    }
}
