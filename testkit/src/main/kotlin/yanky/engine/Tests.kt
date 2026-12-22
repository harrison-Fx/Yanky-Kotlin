// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package yanky.engine

import java.io.File
import java.net.URLEncoder
import java.nio.file.Files
import java.util.Random
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.exitProcess
import yanky.engine.H.check
import yanky.engine.H.test

object H {
    val results = ArrayList<Triple<String, Boolean, String>>()
    /** `only:<text>` on the command line runs just the tests whose name contains the text (quick checks while developing). */
    var only: String? = null
    fun test(name: String, body: () -> String?) {
        only?.let { if (!name.contains(it, ignoreCase = true)) return }
        val t0 = System.currentTimeMillis()
        try {
            val note = body()
            results.add(Triple(name, true, (note ?: "") + " [${System.currentTimeMillis() - t0}ms]"))
            println("PASS  $name ${note ?: ""} [${System.currentTimeMillis() - t0}ms]")
        } catch (t: Throwable) {
            results.add(Triple(name, false, t.toString().take(300)))
            println("FAIL  $name :: ${t.toString().take(400)}")
            t.stackTrace.take(6).forEach { println("        at $it") }
        }
    }
    fun check(c: Boolean, msg: () -> String) { if (!c) throw AssertionError(msg()) }
    fun tmp(): File = Files.createTempDirectory("yk-").toFile()
    fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    fun url(id: String, mode: String = "ok", title: String = "Title $id", extra: String = "") = "http://fake/v?id=$id&title=${enc(title)}&mode=$mode$extra"
}

fun url(id: String, mode: String = "ok", title: String = "Title $id", extra: String = "") = H.url(id, mode, title, extra)

class Env(val concurrency: Long = 2, val opt: Options = Options(retryDelayMs = 20, graceMs = 100, keepFinished = 5000), dir: File = H.tmp(), val hook: CrashHook? = null) {
    val dir = dir
    val dl = FakeDownloader(); val merger = FakeMerger(); val storage = FsStorage(File(dir, "fs")); val runner = FakeRunner()
    val engine = Engine(File(dir, "data"), dl, merger, storage, runner, opt, hook).also { it.state.set("concurrency", concurrency); it.start() }
    val q get() = engine.queue
    fun states() = q.list().groupingBy { it["state"] as String }.eachCount()
    fun cleanup() { runCatching { engine.shutdown() }; runCatching { dir.deleteRecursively() } }
}

fun stagingLeft(s: FsStorage) = s.stagingRoot().listFiles()?.size ?: 0
fun hiddenLeft(s: FsStorage) = s.publicDir.listFiles()?.count { it.name.startsWith(".") } ?: 0

fun threadDump(): String = Thread.getAllStackTraces().entries.filter { it.key.name.startsWith("worker") || it.key.name == "main" }
    .joinToString("\n") { "${it.key.name}: ${it.value.take(6).joinToString(" <- ")}" }

// ----------------------------------------------------------------------------------------------------------------------------- unit

fun unitTests() {
    test("json: 60k garbage inputs never throw anything but JsonError") {
        val r = Random(1); var ok = 0; var bad = 0
        val alphabet = "{}[]\",:0123456789.-+eEtrufalsn \n\\u\u0000é😀"
        repeat(60_000) {
            val s = String(CharArray(r.nextInt(40)) { alphabet[r.nextInt(alphabet.length)] })
            try { Json.parse(s); ok++ } catch (e: JsonError) { bad++ }
        }
        // deep nesting must be refused, not overflow the stack
        try { Json.parse("[".repeat(100_000)); check(false) { "deep nesting accepted" } } catch (_: JsonError) {}
        "ok=$ok bad=$bad"
    }
    test("json: write/parse round trip of 20k random structures") {
        val r = Random(2)
        fun gen(d: Int): Any? = when (r.nextInt(if (d > 3) 5 else 7)) {
            0 -> null; 1 -> r.nextBoolean(); 2 -> r.nextLong() / 1000; 3 -> String(CharArray(r.nextInt(12)) { (r.nextInt(0x7ff) + 1).toChar() }.filter { !Character.isSurrogate(it) }.toCharArray())
            4 -> "x\"\\\n\t\u0001é"; 5 -> List(r.nextInt(4)) { gen(d + 1) }; else -> (0 until r.nextInt(4)).associate { "k$it" to gen(d + 1) }
        }
        repeat(20_000) { val v = gen(0); val s = Json.write(v); check(Json.parse(s) == v) { "mismatch for $s" } }
        null
    }
    test("naming: 30k hostile titles give legal, bounded, unique names") {
        val r = Random(3); val taken = HashSet<String>()
        val pieces = listOf("CON", "nul", "a/b", "..", "  ", "x:y*z?", "\"q\"", "😀", "日本語", "é", "\u0000", "AUX.txt", "COM1", "trailing.", " lead", "\uD83D", "very".repeat(80))
        repeat(30_000) {
            val title = (0 until r.nextInt(6)).joinToString("") { pieces[r.nextInt(pieces.size)] + (if (r.nextBoolean()) "" else "x".repeat(r.nextInt(100))) }
            val name = Naming.safeName(title, listOf("mp4", "m4a", "MKV", "", "..", "mp4/../x")[r.nextInt(6)], 120) { it in taken }
            check(taken.add(name)) { "duplicate $name" }
            val bytes = name.toByteArray(Charsets.UTF_8).size
            check(bytes <= 120) { "too long ($bytes): $name" }
            check(!Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]").containsMatchIn(name)) { "illegal char in '$name'" }
            check(!name.startsWith(".") || name.length > 1) { "bad $name" }
            check(!name.substringBeforeLast('.').let { it.endsWith(".") || it.endsWith(" ") }) { "trailing dot/space '$name'" }
            check(name.substringBeforeLast('.').uppercase() !in setOf("CON", "PRN", "AUX", "NUL")) { "reserved '$name'" }
            check(name.none { Character.isSurrogate(it) } || String(name.toByteArray(Charsets.UTF_8), Charsets.UTF_8) == name) { "broken surrogate '$name'" }
        }
        "30000 unique names"
    }
    test("log: 1.5M lines keep a bounded ring, gapless increasing seq, ANSI stripped, since() correct") {
        val l = Log(cap = 5000)
        repeat(1_500_000) { l.add(if (it % 1000 == 0) "\u001B[31mred\u001B[0m $it" else "line $it") }
        check(l.size() == 5000) { "size ${l.size()}" }
        val all = l.since(0); check(all.first().seq == 1_500_000L - 4999) { "first seq ${all.first().seq}" }
        check(all.zipWithNext().all { (a, b) -> b.seq == a.seq + 1 }) { "gap in seq" }
        check(l.since(1_499_990).size == 10) { "since" }
        check(l.since(2_000_000).isEmpty()) { "since future" }
        check(all.none { it.text.contains('\u001B') }) { "ansi left" }
        val long = l.add("x".repeat(1_000_000)); check(l.since(long - 1).first().text.length == Log.MAX_LINE) { "long line not capped" }
        null
    }
    test("atomic file: crash at every stage, 600 writes, never lose the last good value") {
        val d = H.tmp(); var last = "none"; var losses = 0; var cur = 0
        val isNum = { t: String -> t.startsWith("v") && t.drop(1).toIntOrNull() != null }
        for (stage in listOf("tmp-written", "bak-made", "renamed")) {
            repeat(200) { i ->
                cur++
                val prev = AtomicFile(File(d, "f.json")).read(isNum)
                val af = AtomicFile(File(d, "f.json")) { s -> if (s == stage) throw RuntimeException("crash@$s") }
                try { af.write("v$cur", isNum) } catch (e: RuntimeException) { check(e.message == "crash@$stage") { "$e" } }
                val now = AtomicFile(File(d, "f.json")).read(isNum)
                // allowed outcomes: the previous value, or the new one; never null once something was stored, never a torn value
                if (prev != null) check(now == prev || now == "v$cur") { "stage $stage: prev=$prev now=$now" } else check(now == null || now == "v$cur") { "first $now" }
                if (prev != null && now == null) losses++
                last = now ?: last
            }
        }
        d.deleteRecursively(); check(losses == 0) { "$losses losses" }; "last=$last"
    }
    test("corruption: truncate at every byte and flip bytes in settings/jobs/archive, engine always starts clean") {
        val src = Env(); src.q.add(url("a")); src.q.add(url("b", "fail")); src.engine.state.set("quality", "720p"); src.engine.state.set("audio_only", true)
        src.q.awaitIdle(10_000); Thread.sleep(100); src.engine.shutdown()
        val dataDir = File(src.dir, "data"); val files = listOf("settings.json", "jobs.json", "archive.txt")
        val r = Random(4); var cases = 0
        for (fname in files) {
            val good = File(dataDir, fname).readBytes()
            val variants = ArrayList<ByteArray>()
            for (n in 0..good.size) variants.add(good.copyOf(n))
            repeat(400) { val b = good.copyOf(); repeat(1 + r.nextInt(4)) { if (b.isNotEmpty()) b[r.nextInt(b.size)] = r.nextInt(256).toByte() }; variants.add(b) }
            variants.add(ByteArray(0)); variants.add(ByteArray(5000) { 0 }); variants.add("{\"jobs\": 5}".toByteArray()); variants.add("[1,2,3]".toByteArray()); variants.add("null".toByteArray())
            for (v in variants) {
                val d = H.tmp(); dataDir.copyRecursively(File(d, "data")); File(d, "data/$fname").writeBytes(v)
                File(d, "data/$fname.bak").delete()   // worst case: no backup to fall back on
                val fs = FsStorage(File(d, "fs"))
                val e = Engine(File(d, "data"), FakeDownloader(), FakeMerger(), fs, FakeRunner())
                val s = e.state.all()
                check(s["quality"] is String && s["audio_only"] is Boolean && s["concurrency"] is Long && s["max_attempts"] is Long) { "$fname n=${v.size}: bad settings types $s" }
                check(e.queue.list().all { (it["id"] as Long) > 0 && it["url"] is String }) { "$fname: bad job survived" }
                e.start(); e.queue.add(url("x${cases}")); check(e.queue.awaitIdle(5000)) { "$fname n=${v.size}: engine did not run after corruption: ${String(v)} ${e.state.all()}" }
                e.shutdown(); d.deleteRecursively(); cases++
            }
        }
        src.cleanup(); "$cases damaged-file cases"
    }
    test("settings: wrong types and out-of-range values are refused, bridge never accepts them") {
        val e = Env(); val s = e.engine.state
        check(!s.set("concurrency", 0L) && !s.set("concurrency", 99L) && !s.set("concurrency", "4") && !s.set("quality", 5L) && !s.set("audio_only", "yes") && !s.set("", 1L))
        check(s.set("concurrency", 4.0) && s.get("concurrency") == 4L)
        val r = e.engine.bridge.call("setSetting", """{"key":"concurrency","value":-3}""")
        check(r.contains("\"ok\":false")) { r }
        e.cleanup(); null
    }
}

// ----------------------------------------------------------------------------------------------------------------------------- contracts

fun downloaderContract(label: String, mk: () -> Downloader, goodUrl: String, badUrl: String, slowUrl: String, hangUrl: String) {
    test("contract[$label] downloader: good link gives a real non-empty file and streams log lines") {
        val d = H.tmp(); val lines = ArrayList<String>()
        val info = mk().info(goodUrl, CancelToken())
        val r = mk().download(DlRequest(goodUrl, false, "best", d), { synchronized(lines) { lines.add(it) } }, CancelToken())
        check(info.id.isNotEmpty() && info.title.isNotEmpty()) { "empty info" }
        check(r.video?.let { it.isFile && it.length() > 0 } == true) { "no file" }
        check(lines.isNotEmpty()) { "no log lines" }
        d.deleteRecursively(); "id=${info.id} lines=${lines.size}"
    }
    test("contract[$label] downloader: bad link throws promptly (not hang, not empty success)") {
        val t0 = System.currentTimeMillis(); val d = H.tmp()
        try { mk().download(DlRequest(badUrl, false, "best", d), {}, CancelToken()); check(false) { "bad link succeeded" } } catch (e: RuntimeException) { check(e !is Canceled) { "wrong error" } }
        check(System.currentTimeMillis() - t0 < 20_000) { "took too long" }
        d.deleteRecursively(); null
    }
    test("contract[$label] downloader: cancel mid-download returns within 2s, no log lines after return") {
        val d = H.tmp(); val tok = CancelToken(); val after = AtomicInteger(); val returnedFlag = java.util.concurrent.atomic.AtomicBoolean()
        var thrown: Throwable? = null; var t1 = 0L
        val th = Thread { try { mk().download(DlRequest(slowUrl, false, "best", d), { if (returnedFlag.get()) after.incrementAndGet() }, tok) } catch (t: Throwable) { thrown = t }; returnedFlag.set(true); t1 = System.currentTimeMillis() }
        th.start(); Thread.sleep(1500); val t0 = System.currentTimeMillis(); tok.cancel("user"); th.join(10_000)
        check(!th.isAlive) { "adapter ignored cancel" }
        check(thrown is Canceled) { "expected Canceled, got $thrown" }
        check(t1 - t0 < 2000) { "cancel took ${t1 - t0}ms" }
        Thread.sleep(300); check(after.get() == 0) { "${after.get()} log lines after return" }
        d.deleteRecursively(); "cancel latency ${t1 - t0}ms"
    }
    test("contract[$label] downloader: server that never answers is stoppable by cancel") {
        val d = H.tmp(); val tok = CancelToken(); var thrown: Throwable? = null
        val th = Thread { try { mk().download(DlRequest(hangUrl, false, "best", d), {}, tok) } catch (t: Throwable) { thrown = t } }
        th.start(); Thread.sleep(1200); val t0 = System.currentTimeMillis(); tok.cancel("stalled"); th.join(10_000)
        check(!th.isAlive) { "stuck after cancel" }; check(thrown is Canceled) { "got $thrown" }
        d.deleteRecursively(); "stopped in ${System.currentTimeMillis() - t0}ms"
    }
}

fun mergerContract(label: String, mk: () -> Merger, makeInputs: (File) -> Pair<File, File>, corrupt: (File) -> Unit) {
    test("contract[$label] merger: merges, output exists, no temp left") {
        val d = H.tmp(); val (v, a) = makeInputs(d); val out = File(d, "out.mp4")
        mk().merge(v, a, out, CancelToken())
        check(out.isFile && out.length() > 0) { "no output" }
        check(d.listFiles()!!.none { it.name.contains(".part") }) { "temp left: ${d.list()?.toList()}" }
        d.deleteRecursively(); "out=${out.length()}B"
    }
    test("contract[$label] merger: corrupt input throws and leaves no output behind") {
        val d = H.tmp(); val (v, a) = makeInputs(d); corrupt(v); val out = File(d, "out.mp4")
        try { mk().merge(v, a, out, CancelToken()); check(false) { "corrupt input merged" } } catch (e: RuntimeException) { check(e !is Canceled) }
        check(!out.exists()) { "partial output visible" }; check(d.listFiles()!!.none { it.name.contains(".part") }) { "temp left" }
        d.deleteRecursively(); null
    }
    test("contract[$label] merger: already-cancelled token returns Canceled and leaves nothing") {
        val d = H.tmp(); val (v, a) = makeInputs(d); val out = File(d, "out.mp4"); val t = CancelToken(); t.cancel("user")
        try { mk().merge(v, a, out, t); check(false) } catch (_: Canceled) {}
        check(!out.exists()); d.deleteRecursively(); null
    }
}

fun storageContract() {
    test("contract[fs] storage: publish is visible only when complete; failures leave nothing visible") {
        val d = H.tmp(); val s = FsStorage(d); val src = File(d, "src.bin"); src.writeBytes(ByteArray(50_000) { it.toByte() })
        check(!s.exists("a.mp4")); s.publish(src, "a.mp4"); check(s.exists("a.mp4") && File(s.publicDir, "a.mp4").length() == 50_000L)
        try { s.publish(src, "a.mp4"); check(false) } catch (e: PortError) { check(e.message!!.startsWith("exists")) }
        s.failMidWrite = true; try { s.publish(src, "b.mp4"); check(false) } catch (_: java.io.IOException) {}
        check(!s.exists("b.mp4")) { "partial file visible after failed publish" }
        s.failMidWrite = false; s.failPublish = { true }; try { s.publish(src, "c.mp4"); check(false) } catch (_: java.io.IOException) {}
        check(!s.exists("c.mp4"))
        val s2 = FsStorage(d); check(hiddenLeft(s2) == 0) { "stale pending files survive a restart" }
        d.deleteRecursively(); null
    }
}

// ----------------------------------------------------------------------------------------------------------------------------- integration / stress

fun stressTests() {
    test("pipeline: 20 jobs with separate audio and video all merged and published once") {
        val e = Env(); val ids = (1..20).map { e.q.add(url("p$it", extra = "&ms=3")) }
        check(e.q.awaitIdle(20_000)) { "not idle" }
        check(e.states() == mapOf("DONE" to 20)) { "${e.states()}" }
        check(e.storage.visible().size == 20 && e.dl.calls.get() == 40L && e.merger.calls.get() == 20L) { "files=${e.storage.visible().size}" }
        check(stagingLeft(e.storage) == 0 && hiddenLeft(e.storage) == 0) { "leftovers" }
        check(e.runner.open.get() == 0 && e.q.holdsOpened.get() == e.q.holdsClosed.get()) { "hold leak" }
        e.cleanup(); "ids=${ids.size}"
    }
    test("audio-only: no merge, m4a published") {
        val e = Env(); e.q.add(url("au1"), audioOnly = true); check(e.q.awaitIdle(5000))
        check(e.merger.calls.get() == 0L && e.storage.visible().single().extension == "m4a") { "${e.storage.visible()}" }
        e.cleanup(); null
    }
    test("chaos: 2000 jobs, 8 workers, 30% hostile outcomes (fail, hang, hard-hang that ignores cancel, StackOverflowError, empty file, bad merge)") {
        val e = Env(concurrency = 8); e.engine.state.set("stall_ms", 150L)
        val r = Random(7); val expect = HashMap<Int, String>()
        val modes = listOf("ok" to 70, "fail" to 8, "flaky" to 6, "empty" to 3, "badmerge" to 3, "hang" to 2, "hardhang" to 1, "infofail" to 3, "throwerror" to 2)
        val total = modes.sumOf { it.second }
        val t0 = System.currentTimeMillis()
        for (i in 0 until 2000) {
            var x = r.nextInt(total); var mode = "ok"
            for ((m, w) in modes) { if (x < w) { mode = m; break }; x -= w }
            val id = e.q.add(url("c$i", mode, "Chaos $i", "&ms=1"))
            expect[id] = if (mode == "ok" || mode == "flaky") "DONE" else "FAILED"
        }
        val idle = e.q.awaitIdle(240_000)
        if (!idle) println(threadDump())
        check(idle) { "not idle: ${e.states()}" }
        val wrong = e.q.list().filter { expect[(it["id"] as Long).toInt()] != it["state"] }
        check(wrong.isEmpty()) { "${wrong.size} jobs ended in the wrong state, e.g. ${wrong.take(3)}" }
        val done = expect.values.count { it == "DONE" }
        check(e.storage.visible().size == done) { "visible ${e.storage.visible().size} != $done" }
        check(e.storage.visible().map { it.name }.toSet().size == done)
        check(stagingLeft(e.storage) == 0) { "staging left: ${stagingLeft(e.storage)}" }
        check(hiddenLeft(e.storage) == 0) { "hidden left" }
        check(e.runner.open.get() == 0 && e.runner.doubleClose.get() == 0 && e.q.holdsOpened.get() == e.q.holdsClosed.get()) { "hold imbalance open=${e.runner.open.get()}" }
        val seqs = e.engine.log.since(0).map { it.seq }; check(seqs.zipWithNext().all { (a, b) -> b == a + 1 }) { "log gap" }
        check(Json.parse(File(e.dir, "data/jobs.json").readText()) is Map<*, *>)
        val dt = System.currentTimeMillis() - t0
        val note = "done=$done failed=${2000 - done} abandoned_calls=${e.q.abandoned.get()} ${2000 * 1000 / dt} jobs/s"
        e.cleanup(); note
    }
    test("a call that ignores cancel (hard hang) never blocks the other workers") {
        val e = Env(concurrency = 2); e.engine.state.set("stall_ms", 200L); e.engine.state.set("max_attempts", 1L)
        val bad = e.q.add(url("h1", "hardhang")); val oks = (1..40).map { e.q.add(url("k$it", extra = "&ms=2")) }
        val t0 = System.currentTimeMillis(); check(e.q.awaitIdle(30_000)) { "stuck: ${e.states()}" }
        check(e.states() == mapOf("DONE" to 40, "FAILED" to 1)) { "${e.states()}" }
        check(e.q.get(bad)!!.error!!.contains("no progress")) { e.q.get(bad)!!.error ?: "" }
        e.cleanup(); "finished in ${System.currentTimeMillis() - t0}ms, abandoned=${e.q.abandoned.get()}"
    }
    test("info heartbeat: a long Info phase that keeps beating is not stalled; a silent one of the same length is") {
        val e = Env(concurrency = 2); e.engine.state.set("stall_ms", 400L); e.engine.state.set("max_attempts", 1L)
        val beating = e.q.add(url("hb1", extra = "&infoms=1500&ms=2")); val silent = e.q.add(url("hb2", "infosilent", extra = "&infoms=1500&ms=2"))
        check(e.q.awaitIdle(30_000)) { "stuck: ${e.states()}" }
        val st = e.q.list().associate { (it["id"] as Long).toInt() to (it["state"] as String) }
        check(st[beating] == "DONE") { "beating Info (1500ms > stall 400ms) -> ${st[beating]} ${e.q.get(beating)?.error}" }
        check(st[silent] == "FAILED" && e.q.get(silent)!!.error!!.contains("no progress")) { "silent Info -> ${st[silent]} ${e.q.get(silent)?.error}" }
        e.cleanup(); "beating=DONE silent=FAILED(no progress)"
    }
    test("Android time limit: 60 pause/resume cycles in a 300-job run, nothing fails, nothing published twice") {
        val e = Env(concurrency = 4); val n = 300; repeat(n) { e.q.add(url("t$it", extra = "&ms=4")) }
        var cycles = 0; val t0 = System.currentTimeMillis()
        while (cycles < 60 && System.currentTimeMillis() - t0 < 60_000) {
            Thread.sleep(40); e.runner.fireTimeout(); cycles++; check(e.q.isPaused())
            Thread.sleep(30); e.q.resume()
        }
        check(e.q.awaitIdle(90_000)) { "not idle ${e.states()}" }
        check(e.states() == mapOf("DONE" to n)) { "${e.states()}" }
        check(e.storage.visible().size == n && e.storage.publishes.get() == n.toLong()) { "files=${e.storage.visible().size} publishes=${e.storage.publishes.get()}" }
        check(e.q.list().all { (it["attempts"] as Long) <= 1 }) { "pauses consumed retry attempts" }
        check(e.runner.open.get() == 0 && e.runner.doubleClose.get() == 0) { "hold imbalance open=${e.runner.open.get()} double=${e.runner.doubleClose.get()}" }
        e.cleanup(); "cycles=$cycles"
    }
    test("paused queue stays paused until resume (no job starts while paused)") {
        val e = Env(); e.q.pauseForTimeout(); val id = e.q.add(url("z1")); Thread.sleep(400)
        check(e.q.get(id)!!.state == JobState.QUEUED) { "started while paused" }
        e.q.resume(); check(e.q.awaitIdle(5000)); check(e.q.get(id)!!.state == JobState.DONE); e.cleanup(); null
    }
    test("storage faults: failed and torn publishes retry, never leave a visible partial file") {
        val e = Env(concurrency = 4); val r = Random(9)
        e.storage.failPublish = { r.nextInt(4) == 0 }
        repeat(150) { e.q.add(url("s$it", extra = "&ms=1")) }
        e.engine.state.set("max_attempts", 8L)
        check(e.q.awaitIdle(60_000)) { "${e.states()}" }
        e.storage.failPublish = { false }; e.storage.failMidWrite = true; repeat(20) { e.q.add(url("m$it", extra = "&ms=1")) }; e.engine.state.set("max_attempts", 2L)
        check(e.q.awaitIdle(60_000))
        val vis = e.storage.visible()
        check(vis.none { it.length() < 100 }) { "tiny file visible" }
        val done = e.states()["DONE"] ?: 0
        check(vis.size == done) { "visible=${vis.size} done=$done" }
        check(hiddenLeft(e.storage) >= 0)
        check((e.states()["FAILED"] ?: 0) >= 20) { "torn-write jobs should fail: ${e.states()}" }
        e.cleanup(); "done=$done failed=${e.states()["FAILED"]}"
    }
    test("concurrency race: 8 threads add/cancel/retry/remove/read/set settings via the bridge for 6s, no deadlock, invariants hold") {
        val e = Env(concurrency = 4); val b = e.engine.bridge; val stop = System.currentTimeMillis() + 6000; val errs = AtomicInteger(); val calls = AtomicInteger()
        e.storage.failPublish = { Random().nextInt(10) == 0 }
        val ts = (0 until 8).map { t -> Thread {
            val r = Random(t.toLong())
            while (System.currentTimeMillis() < stop) {
                val res = when (r.nextInt(8)) {
                    0, 1, 2 -> b.call("addJob", """{"url":"${url("r${t}_${r.nextInt(1000000)}", listOf("ok", "ok", "fail", "flaky")[r.nextInt(4)], extra = "&ms=2")}"}""")
                    3 -> b.call("cancelJob", """{"id":${1 + r.nextInt(300)}}""")
                    4 -> b.call("retryJob", """{"id":${1 + r.nextInt(300)}}""")
                    5 -> b.call("removeJob", """{"id":${1 + r.nextInt(300)}}""")
                    6 -> b.call("setSetting", """{"key":"concurrency","value":${1 + r.nextInt(8)}}""")
                    else -> b.call("listJobs", "{}") + b.call("getLog", """{"after":${r.nextInt(100)}}""")
                }
                calls.incrementAndGet(); if (!res.startsWith("{\"ok\":")) errs.incrementAndGet()
            }
        }.also { it.start() } }
        ts.forEach { it.join(20_000); check(!it.isAlive) { "deadlock in client thread\n" + threadDump() } }
        e.storage.failPublish = { false }
        e.q.list().filter { it["state"] == "FAILED" || it["state"] == "CANCELED" }.forEach { e.q.retry((it["id"] as Long).toInt()) }
        val idle = e.q.awaitIdle(90_000); if (!idle) println(threadDump()); check(idle) { "never settled: ${e.states()}" }
        check(errs.get() == 0) { "${errs.get()} malformed bridge replies" }
        val st = e.states(); check(st.keys.none { it == "QUEUED" || it == "RUNNING" }) { "$st" }
        val doneTitles = e.q.list().filter { it["state"] == "DONE" }.size
        check(e.storage.visible().none { it.length() < 100 }) { "partial file visible" }
        check(e.storage.visible().map { it.name }.toSet().size == e.storage.visible().size)
        check(e.runner.open.get() == 0 && e.runner.doubleClose.get() == 0) { "hold imbalance" }
        e.cleanup(); "bridge calls=${calls.get()} states=$st"
    }
    test("bridge fuzz: 40k random calls always return valid JSON with an ok flag, never throw") {
        val e = Env(); val b = e.engine.bridge; val r = Random(11)
        val methods = listOf("addJob", "listJobs", "cancelJob", "retryJob", "removeJob", "getSettings", "setSetting", "getLog", "resume", "nope", "", "\u0000", "a".repeat(5000))
        val args = listOf("", "{}", "null", "[]", "5", "\"x\"", "{\"url\":5}", "{\"url\":\"ftp://x\"}", "{\"url\":\"\"}", "{\"id\":\"a\"}", "{\"id\":-1}", "{\"id\":99999999999999}", "{\"key\":null}", "{\"key\":\"concurrency\",\"value\":{}}",
            "{\"after\":\"x\"}", "{\"url\":\"http://x/\\u0000y\"}", "{\"url\":\"" + "h".repeat(9000) + "\"}", "{", "{\"a\":[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]}")
        var oks = 0
        repeat(40_000) {
            val a = if (r.nextInt(5) == 0) String(CharArray(r.nextInt(30)) { (r.nextInt(120) + 1).toChar() }) else args[r.nextInt(args.size)]
            val m = methods[r.nextInt(methods.size)]
            val res = b.call(m, a)
            val j = Json.parse(res) as Map<*, *>
            check(j["ok"] is Boolean) { "no ok flag: $res" }
            if (j["ok"] == true) oks++ else check(j["error"] is String) { "no error text: $res" }
            check(!res.contains("Exception") && !res.contains("at yanky")) { "stack trace leaked: ${res.take(200)}" }
        }
        e.cleanup(); "ok replies=$oks"
    }
    test("shutdown mid-run then restart in-process: every job finishes exactly once") {
        val d = H.tmp(); val urls = (0 until 120).map { url("w$it", extra = "&ms=8") }
        var e = Env(concurrency = 4, dir = d); urls.forEach { e.q.add(it) }; Thread.sleep(250); e.engine.shutdown()
        val mid = e.q.list().groupingBy { it["state"] as String }.eachCount()
        val e2 = Env(concurrency = 4, dir = d)
        check(e2.q.awaitIdle(60_000)) { "${e2.states()}" }
        check(e2.states() == mapOf("DONE" to 120)) { "${e2.states()}" }
        check(e2.storage.visible().size == 120) { "files=${e2.storage.visible().size}" }
        e2.cleanup(); "state at shutdown=$mid"
    }
    test("skip_seen: same media id is not downloaded twice, even through a restart") {
        val d = H.tmp(); val e = Env(dir = d); e.q.add(url("dup1")); e.q.add(url("dup1", title = "other title")); e.q.awaitIdle(5000)
        val e2 = Env(dir = d); e2.q.add(url("dup1", title = "third")); e2.q.awaitIdle(5000)
        check(e2.storage.visible().size == 1) { "files=${e2.storage.visible().map { it.name }}" }
        check(e2.dl.calls.get() == 1L) { "only info() should run for a seen link, calls=${e2.dl.calls.get()}" }
        e2.cleanup(); null
    }
    test("skip_seen: the key is media id + audio-only flag (audio after video is not a duplicate; the same form twice is)") {
        val d = H.tmp(); val e = Env(dir = d); val u = url("fmt1")
        e.q.add(u, false); e.q.awaitIdle(5000)
        e.q.add(u, true); e.q.awaitIdle(5000)                    // audio of a video already saved as video: must be fetched
        check(e.storage.visible().map { it.name.substringAfterLast('.') }.sorted() == listOf("m4a", "mp4")) { "files=${e.storage.visible().map { it.name }}" }
        val before = e.dl.calls.get()
        e.q.add(u, true); e.q.add(u, false); e.q.awaitIdle(5000) // both forms are seen now: both skipped (info() only)
        check(e.storage.visible().size == 2) { "duplicates were saved: ${e.storage.visible().map { it.name }}" }
        check(e.dl.calls.get() - before == 2L) { "only info() should run for the two seen links, extra calls=${e.dl.calls.get() - before}" }
        val e2 = Env(dir = d); e2.q.add(u, true); e2.q.add(u, false); e2.q.awaitIdle(5000)  // and through a restart
        check(e2.storage.visible().size == 2) { "restart lost the audio key: ${e2.storage.visible().map { it.name }}" }
        e2.cleanup(); null
    }
    test("audio format: default stays original; each format reaches the downloader and names the file") {
        val e = Env()
        e.q.add(url("af0"), true); e.q.awaitIdle(5000)
        check(e.dl.seen == listOf("original/standard")) { "default=${e.dl.seen}" }
        for (f in listOf("m4a", "mp3", "opus", "flac", "wav")) e.q.add(url("af-$f"), true, null, f, "high")
        e.q.awaitIdle(10_000)
        val ext = e.storage.visible().map { it.name.substringAfterLast('.') }.sorted()
        check(ext == listOf("flac", "m4a", "m4a", "mp3", "opus", "wav")) { "files=$ext" }
        check(e.q.list().all { it["state"] == "DONE" }) { "${e.states()}" }
        check(e.q.list().last()["audio_format"] == "wav" && e.q.list().last()["audio_quality"] == "high")
        e.cleanup(); null
    }
    test("audio format: settings are the fallback; bad values are refused; video ignores them") {
        val e = Env()
        check(e.engine.state.set("audio_format", "mp3")); check(e.engine.state.set("audio_quality", "high"))
        check(!e.engine.state.set("audio_format", "aiff")); check(!e.engine.state.set("audio_quality", "max")); check(!e.engine.state.set("audio_format", 3L))
        e.q.add(url("as1"), true); e.q.awaitIdle(5000)
        check(e.dl.seen.last() == "mp3/high") { "${e.dl.seen}" }
        e.q.add(url("as2"), false); e.q.awaitIdle(5000)
        check(e.storage.visible().map { it.name.substringAfterLast('.') }.sorted() == listOf("mp3", "mp4")) { "${e.storage.visible().map { it.name }}" }
        check(runCatching { e.q.add(url("as3"), true, null, "aiff") }.exceptionOrNull() is IllegalArgumentException)
        e.cleanup(); null
    }
    test("audio format: converting phase shows, a long conversion that beats is not stalled, a silent one is") {
        val e = Env(); check(e.engine.state.set("stall_ms", 700L)); e.engine.state.set("max_attempts", 1L)
        val a = e.q.add(url("cv1", extra = "&conv=20"), true, null, "mp3")
        var saw = false
        repeat(150) { if (e.q.get(a)?.phase == "converting") saw = true; Thread.sleep(20) }
        e.q.awaitIdle(5000)
        check(saw) { "never showed the converting phase" }
        check(e.q.get(a)?.state == JobState.DONE) { "beating conversion ended ${e.q.get(a)?.state} ${e.q.get(a)?.error}" }
        val b = e.q.add(url("cv2", extra = "&conv=30&beat=0"), true, null, "mp3"); e.q.awaitIdle(8000)
        check(e.q.get(b)?.state == JobState.FAILED) { "silent conversion ended ${e.q.get(b)?.state}" }
        e.cleanup(); null
    }
    test("audio format: cancel while converting leaves nothing; the choice survives a restart") {
        val d = H.tmp(); val e = Env(dir = d)
        val a = e.q.add(url("cc1", extra = "&conv=100"), true, null, "flac")
        repeat(200) { if (e.q.get(a)?.phase != "converting") Thread.sleep(10) }
        check(e.q.get(a)?.phase == "converting"); e.q.cancel(a); e.q.awaitIdle(5000)
        check(e.q.get(a)?.state == JobState.CANCELED) { "${e.q.get(a)?.state}" }
        check(e.storage.visible().isEmpty() && stagingLeft(e.storage) == 0) { "left over: ${e.storage.visible()}" }
        e.engine.shutdown()
        val e2 = Env(dir = d)
        check(e2.q.get(a)?.audioFormat == "flac") { "lost after restart: ${e2.q.get(a)?.audioFormat}" }
        e2.cleanup(); null
    }
    test("skip_seen: the audio format is part of the key; old '#audio' keys still mean original audio") {
        val e = Env(); val u = url("sk1")
        for (f in listOf("original", "mp3", "flac")) { e.q.add(u, true, null, f); e.q.awaitIdle(5000) }
        check(e.storage.visible().map { it.name.substringAfterLast('.') }.sorted() == listOf("flac", "m4a", "mp3")) { "files=${e.storage.visible().map { it.name }}" }
        val before = e.dl.calls.get()
        for (f in listOf("original", "mp3", "flac")) e.q.add(u, true, null, f)
        e.q.awaitIdle(5000)
        check(e.storage.visible().size == 3 && e.dl.calls.get() - before == 3L) { "repeats were fetched: ${e.storage.visible().map { it.name }}" }
        check(e.engine.archive.contains("sk1#audio") && e.engine.archive.contains("sk1#audio.mp3")) { "unexpected keys" }
        e.cleanup(); null
    }
    fun updEnv(u: FakeUpdater, timeoutMs: Long = 5000): Pair<Engine, FakeDownloader> {
        val d = H.tmp(); val dl = FakeDownloader()
        val e = Engine(File(d, "data"), dl, FakeMerger(), FsStorage(File(d, "fs")), FakeRunner(), Options(retryDelayMs = 20, graceMs = 100), updater = u, updateTimeoutMs = timeoutMs)
        e.start(); return e to dl
    }
    fun upd(e: Engine) = ((Json.parse(e.bridge.call("getYtdlpInfo", "")) as Map<*, *>)["data"] as Map<*, *>)
    fun settled(e: Engine): Map<*, *> { repeat(500) { if ((upd(e)["update"] as Map<*, *>)["state"] != "running") return upd(e); Thread.sleep(10) }; error("update never finished") }
    test("yt-dlp update: idle, running, done; a stale stored version is dropped so it really updates") {
        val u = FakeUpdater(stored = "2026.12.12"); u.sleepMs = 200; val (e, _) = updEnv(u)
        check((upd(e)["update"] as Map<*, *>)["state"] == "idle" && upd(e)["version"] == "2026.11.04.232659")
        check(e.bridge.call("updateYtdlp", "").contains("\"started\":true"))
        check((upd(e)["update"] as Map<*, *>)["state"] == "running")
        check(e.bridge.call("updateYtdlp", "").contains("already running"))
        val done = settled(e); val s = done["update"] as Map<*, *>
        check(s["state"] == "done" && s["from"] == "2026.11.04.232659" && s["to"] == "2026.12.12" && done["version"] == "2026.12.12") { "$done" }
        check(u.forgot == 1)
        e.bridge.call("updateYtdlp", ""); val again = settled(e)["update"] as Map<*, *>
        check(again["message"] == "Already up to date" && again["from"] == again["to"] && u.forgot == 1) { "$again" }
        e.shutdown(); null
    }
    test("yt-dlp update check: once a day when idle, never installs, kept over restarts; a login/anti-bot failure asks again within the hour") {
        val d = H.tmp(); val u = FakeUpdater(); val dl = FakeDownloader(); val now = java.util.concurrent.atomic.AtomicLong(1_800_000_000_000L)
        fun mk() = Engine(File(d, "data"), dl, FakeMerger(), FsStorage(File(d, "fs")), FakeRunner(), Options(retryDelayMs = 20, graceMs = 100, clock = now::get), updater = u).also { it.start() }
        fun st(e: Engine) = ((Json.parse(e.bridge.call("getUpdateStatus", "")) as Map<*, *>)["data"] as Map<*, *>)
        fun until(what: String, f: () -> Boolean) { repeat(400) { if (f()) return; Thread.sleep(10) }; error(what) }
        var e = mk()
        val first = st(e)
        check(first["available"] == false && first["latest"] == null && first["checked_at"] == null) { "before any check: $first" }
        until("first check") { u.checks == 1 && st(e)["latest"] != null }
        var s = st(e)
        check(s["available"] == true && s["latest"] == "2026.12.12" && s["current"] == "2026.11.04.232659" && s["checked_at"] == now.get()) { "$s" }
        check(u.file == "2026.11.04.232659" && u.forgot == 0) { "a check must not install" }
        now.addAndGet(3_600_000L); st(e); Thread.sleep(150); check(u.checks == 1) { "asked again within a day: ${u.checks}" }
        e.shutdown(); e = mk(); s = st(e)
        check(s["latest"] == "2026.12.12" && s["checked_at"] != null) { "not kept over a restart: $s" }
        Thread.sleep(150); check(u.checks == 1) { "asked again after restart within a day: ${u.checks}" }
        now.addAndGet(25 * 3_600_000L); st(e); until("daily check") { u.checks == 2 }
        // after an update, "available" goes away by itself
        e.bridge.call("updateYtdlp", ""); until("update") { upd(e)["version"] == "2026.12.12" }
        check(st(e)["available"] == false) { "still available after updating" }
        // a login or anti-bot failure asks again after an hour, not a day
        now.addAndGet(2 * 3_600_000L)
        val id = ((Json.parse(e.bridge.call("addJob", """{"url":"https://www.youtube.com/watch?id=cf1&err=Cloudflare+client+challenge+blocked"}""")) as Map<*, *>)["data"] as Map<*, *>)["id"]
        until("trouble check") { u.checks == 3 }
        e.bridge.call("cancelJob", """{"id":$id}"""); Thread.sleep(100); e.bridge.call("removeJob", """{"id":$id}""")
        // an ordinary failure does not
        now.addAndGet(2 * 3_600_000L); e.bridge.call("addJob", """{"url":"https://www.youtube.com/watch?id=nf1&err=HTTP+Error+404+Not+Found"}""")
        Thread.sleep(400); check(u.checks == 3) { "ordinary failure asked: ${u.checks}" }
        e.shutdown()
        // a failed check keeps the old answer, logs, and is not repeated at once
        val u2 = FakeUpdater(); u2.checkFails = true; val d2 = H.tmp()
        val e2 = Engine(File(d2, "data"), FakeDownloader(), FakeMerger(), FsStorage(File(d2, "fs")), FakeRunner(), Options(clock = now::get), updater = u2).also { it.start() }
        st(e2); until("failed check") { u2.checks == 1 }; Thread.sleep(100); st(e2); Thread.sleep(100)
        check(u2.checks == 1 && st(e2)["available"] == false && st(e2)["checked_at"] == null) { "failed check: ${u2.checks} ${st(e2)}" }
        check(e2.log.toString().contains("update check failed") || e2.bridge.call("getLog", "{}").contains("update check failed")) { "not logged" }
        e2.shutdown(); null
    }
    test("yt-dlp update: a failure and a timeout end as failed with a plain message, and the queue runs again") {
        val u = FakeUpdater(); u.fail = true; val (e, _) = updEnv(u)
        e.bridge.call("updateYtdlp", ""); val s = settled(e)["update"] as Map<*, *>
        check(s["state"] == "failed" && (s["message"] as String).startsWith("Could not update")) { "$s" }
        check(e.log.since(0).any { it.toMap().toString().contains("unable to resolve host") }) { "raw error not in the log" }
        e.queue.add(url("up1")); e.queue.awaitIdle(5000); check(e.queue.list().single()["state"] == "DONE")
        e.shutdown()
        val slow = FakeUpdater(); slow.sleepMs = 5000; val (e2, _) = updEnv(slow, timeoutMs = 200)
        e2.bridge.call("updateYtdlp", ""); val t = settled(e2)["update"] as Map<*, *>
        check(t["state"] == "failed" && (t["message"] as String).contains("too long")) { "$t" }
        e2.shutdown(); null
    }
    test("yt-dlp update: refused while a job runs; jobs added during an update wait for it") {
        val u = FakeUpdater(); val (e, dl) = updEnv(u)
        val a = e.queue.add(url("up2", "hang")); repeat(300) { if (e.queue.get(a)?.state != JobState.RUNNING) Thread.sleep(10) }
        check(e.bridge.call("updateYtdlp", "").contains("Wait for the downloads to finish."))
        e.queue.cancel(a); e.queue.awaitIdle(5000)
        u.sleepMs = 400; check(e.bridge.call("updateYtdlp", "").contains("\"started\":true"))
        val before = dl.calls.get(); val b = e.queue.add(url("up3")); Thread.sleep(200)
        check(e.queue.get(b)?.state == JobState.QUEUED && dl.calls.get() == before) { "a job started during the update" }
        settled(e); e.queue.awaitIdle(5000); check(e.queue.get(b)?.state == JobState.DONE)
        e.shutdown(); null
    }
    class Acc { val d = H.tmp(); val store = FakeCookieStore(File(d, "jars")); val dl = FakeDownloader(); var opened = ""
        val e = Engine(File(d, "data"), dl, FakeMerger(), FsStorage(File(d, "fs")), FakeRunner(), Options(retryDelayMs = 20, graceMs = 100), cookies = store,
            signIn = object : SignIn { override fun start(site: String) { opened = site } }).also { it.start() }
        fun run(u: String): Job { val id = e.queue.add(u); e.queue.awaitIdle(5000); return e.queue.get(id)!! }
        fun site(): Map<*, *> = (((Json.parse(e.bridge.call("getCookieStatus", "")) as Map<*, *>)["data"] as Map<*, *>)["sites"] as List<*>).map { it as Map<*, *> }.single { it["site"] == "youtube" }
    }
    test("sign-in: hosts are matched whole, never by substring") {
        for (u in listOf("https://youtube.com/watch?v=1", "https://www.youtube.com/x", "https://music.youtube.com/x", "https://m.youtube.com./x", "https://YOUTU.BE/1", "https://www.youtube-nocookie.com/embed/1"))
            check(Sites.forUrl(u) == "youtube") { u }
        for (u in listOf("https://notyoutube.com/x", "https://youtube.com.evil.example/x", "https://evil.example/?u=youtube.com", "https://youtube.com@evil.example/x", "https://vimeo.com/1", "not a url"))
            check(Sites.forUrl(u) == null) { u }
        null
    }
    test("sign-in: site registry: every site is listed, hosts never cross, a cookie never rides on another site, proof is by cookie names") {
        val a = Acc()
        val sites = (((Json.parse(a.e.bridge.call("getCookieStatus", "")) as Map<*, *>)["data"] as Map<*, *>)["sites"] as List<*>).map { (it as Map<*, *>)["site"] }
        check(sites == listOf("youtube", "x", "instagram", "tiktok", "facebook", "reddit")) { "$sites" }
        val want = mapOf("https://x.com/a/status/1" to "x", "https://twitter.com/a/status/1" to "x", "https://mobile.twitter.com/a/status/1" to "x",
            "https://www.instagram.com/reel/abc/" to "instagram", "https://www.tiktok.com/@a/video/1" to "tiktok", "https://www.facebook.com/watch/?v=1" to "facebook",
            "https://fb.watch/abc/" to "facebook", "https://www.reddit.com/r/a/comments/1/" to "reddit", "https://old.reddit.com/r/a/" to "reddit")
        want.forEach { (u, s) -> check(Sites.forUrl(u) == s) { "$u -> ${Sites.forUrl(u)}" } }
        for (u in listOf("https://notx.com/a", "https://x.com.evil.example/a", "https://evil.example/?u=x.com", "https://reddit.com.evil.example/", "https://instagram.com@evil.example/", "https://threads.net/@a/post/1"))
            check(Sites.forUrl(u) == null) { u }
        check(Sites.def("x")!!.proved(setOf("auth_token", "ct0", "guest_id")) && !Sites.def("x")!!.proved(setOf("auth_token")) && !Sites.def("x")!!.proved(setOf("ct0", "guest_id")))
        check(Sites.def("tiktok")!!.proved(setOf("sid_tt")) && Sites.def("reddit")!!.proved(setOf("reddit_session")) && !Sites.def("facebook")!!.proved(setOf("c_user")))
        // A sign-in for X is used for X links only: a Reddit, YouTube or plain link gets no cookie file.
        a.store.signIn("x")
        val xu = "https://x.com/a/status/ck1"; val ru = "https://www.reddit.com/r/a/comments/ck2/"; val yu = "https://www.youtube.com/watch?id=ck3"
        a.run(xu); a.run(ru); a.run(yu)
        check(a.dl.cookieSeen[xu] == "info:jar1|download:jar1") { "${a.dl.cookieSeen[xu]}" }
        check(a.dl.cookieSeen[ru] == "info:none|download:none" && a.dl.cookieSeen[yu] == "info:none|download:none") { "cookie crossed sites: ${a.dl.cookieSeen}" }
        check(a.store.copiedFor.all { it == "x" }) { "${a.store.copiedFor}" }
        check(a.e.bridge.call("startSignIn", """{"site":"reddit"}""").contains("\"started\":true") && a.opened == "reddit")
        null
    }
    test("sign-in: cookies go only to the matching site, none when signed out, copies are removed, sign-out stops it") {
        val a = Acc(); val yt = "https://www.youtube.com/watch?id=ck1"; val other = url("ck2")
        check(a.site()["state"] == "signed_out" && a.site()["saved_at"] == "")
        a.run(yt); check(a.dl.cookieSeen[yt] == "info:none|download:none") { "${a.dl.cookieSeen}" }
        check(a.e.bridge.call("startSignIn", """{"site":"youtube"}""").contains("\"started\":true") && a.opened == "youtube")
        check(a.e.bridge.call("startSignIn", """{"site":"nope"}""").contains("unknown site"))
        a.store.signIn(); check(a.site()["state"] == "signed_in")
        val yt2 = "https://youtu.be/ck3?id=ck3"
        check(a.run(yt2).state == JobState.DONE); check(a.dl.cookieSeen[yt2] == "info:jar1|download:jar1") { "${a.dl.cookieSeen[yt2]}" }
        a.run(other); check(a.dl.cookieSeen[other] == "info:none|download:none") { "cookies sent elsewhere: ${a.dl.cookieSeen[other]}" }
        check(a.store.copies.isNotEmpty() && a.store.copies.none { it.exists() }) { "a cookie copy was left behind" }
        check(a.e.log.since(0).any { it.toMap().toString().contains("Using your saved YouTube sign-in") })
        check(a.e.log.since(0).none { it.toMap().toString().contains("jar1") }) { "cookie content in the log" }
        check(a.e.bridge.call("signOut", """{"site":"youtube"}""").contains("\"ok\":true")); check(a.site()["state"] == "signed_out")
        val yt4 = "https://www.youtube.com/watch?id=ck4"; a.run(yt4); check(a.dl.cookieSeen[yt4] == "info:none|download:none")
        a.e.shutdown(); null
    }
    test("sign-in: needed gives a friendly message; a dead sign-in expires; members-only does not; no retries") {
        val a = Acc()
        fun yt(id: String, err: String) = "https://www.youtube.com/watch?id=$id&err=" + err.replace(" ", "+")
        val j1 = a.run(yt("e1", "Sign in to confirm your age"))
        check(j1.state == JobState.FAILED && j1.error == "This video needs you to sign in. Open Settings, Accounts." && j1.attempts == 1) { "${j1.error} ${j1.attempts}" }
        a.store.signIn()
        for ((id, err) in listOf("e2" to "Join this channel to get access to members-only content", "e3" to "Private video. Sign in if you've been granted access", "e4" to "Sign in to confirm your age")) {
            val j = a.run(yt(id, err)); check(a.site()["state"] == "signed_in" && !j.error!!.contains("expired")) { "$err -> ${j.error} ${a.site()}" }
        }
        val j5 = a.run(yt("e5", "cookies are no longer valid: ERROR: no formats"))
        check(j5.state == JobState.FAILED && j5.error == "Your YouTube sign-in has expired. Sign in again in Settings." && j5.attempts == 1) { "${j5.error}" }
        check(a.site()["state"] == "expired")
        a.store.signIn(); check(a.site()["state"] == "signed_in")
        a.store.markExpired("youtube", "2026-12-17 10:01"); check(a.site()["state"] == "signed_in") { "an old job expired the new sign-in" }
        val plain = a.run(url("e6", "ok") + "&err=Sign+in+to+confirm+your+age")
        check(!plain.error!!.contains("Settings")) { "another site got the YouTube message: ${plain.error}" }
        a.e.shutdown(); null
    }
    class Net(waitMs: Long = 20_000) { val d = H.tmp(); val net = FakeNetwork(); val dl = NetDownloader(net, FakeDownloader()); val runner = FakeRunner()
        val storage = FsStorage(File(d, "fs"))
        val e = Engine(File(d, "data"), dl, FakeMerger(), storage, runner, Options(retryDelayMs = 20, graceMs = 100, stallCheckMs = 20, networkWaitMs = waitMs), network = net)
            .also { it.state.set("concurrency", 1L); it.state.set("max_attempts", 1L); it.state.set("stall_ms", 200L); it.start() }
        fun add(id: String) = e.queue.add(url(id))
        fun until(id: Int, f: (Job) -> Boolean): Job { repeat(500) { val j = e.queue.get(id)!!; if (f(j)) return j; Thread.sleep(10) }; val j = e.queue.get(id)!!; error("job is ${j.state} ${j.phase} ${j.error}") }
    }
    test("network: a drop waits without using a try, then finishes; the stall watchdog leaves it alone") {
        for (mid in listOf(false, true)) {
            val n = Net(); if (mid) n.dl.dropMidDownload = true else n.net.set(false)
            val a = n.add("net$mid")
            n.until(a) { it.phase == "waiting_network" }
            Thread.sleep(500)   // longer than the stall limit
            val j = n.e.queue.get(a)!!
            check(j.state == JobState.RUNNING && j.phase == "waiting_network" && j.attempts == 1) { "${j.state} ${j.phase} ${j.attempts}" }
            check(n.runner.open.get() == 1) { "the hold was dropped while waiting" }
            n.net.set(true)
            val done = n.until(a) { it.state == JobState.DONE }
            check(done.attempts == 1 && n.storage.visible().size == 1 && n.runner.opened.get() == 1L) { "attempts=${done.attempts} holds=${n.runner.opened.get()}" }
            n.e.shutdown()
        }
        null
    }
    test("network: gives up after the cap; cancel and pause work while waiting") {
        val n = Net(waitMs = 300); n.net.set(false)
        val a = n.add("cap"); val j = n.until(a) { it.state == JobState.FAILED }
        check(j.error == "No internet connection. Try again later.") { "${j.error}" }
        n.e.shutdown()
        val m = Net(); m.net.set(false)
        val b = m.add("cancel"); m.until(b) { it.phase == "waiting_network" }; m.e.queue.cancel(b); m.until(b) { it.state == JobState.CANCELED }
        val c = m.add("pause"); m.until(c) { it.phase == "waiting_network" }; m.e.queue.pauseForTimeout()
        m.until(c) { it.state == JobState.QUEUED }; m.net.set(true); Thread.sleep(200)
        check(m.e.queue.get(c)!!.state == JobState.QUEUED) { "a paused queue started again" }
        m.e.queue.resume(); m.until(c) { it.state == JobState.DONE }
        m.e.shutdown(); null
    }
    test("network: an ordinary failure while online still uses up tries") {
        val n = Net(); val a = n.e.queue.add(url("plain", "fail"))
        val j = n.until(a) { it.state == JobState.FAILED }; check(j.attempts == 1 && !j.error!!.contains("internet")) { "${j.attempts} ${j.error}" }
        n.e.shutdown(); null
    }
    test("idle: workers sleep without a timer and still react to add and to a settings change") {
        val e = Env(concurrency = 1)
        Thread.sleep(200)
        val busy = Thread.getAllStackTraces().keys.filter { it.name.startsWith("worker-") && it.state == Thread.State.TIMED_WAITING }
        check(busy.isEmpty()) { "${busy.size} workers still wake on a timer" }
        val a = e.q.add(url("idle1", "hang")); val b = e.q.add(url("idle2", "hang")); Thread.sleep(200)
        check(e.q.get(a)!!.state == JobState.RUNNING && e.q.get(b)!!.state == JobState.QUEUED)
        e.engine.state.set("concurrency", 2L); Thread.sleep(200)
        check(e.q.get(b)!!.state == JobState.RUNNING) { "raising the limit did not wake a worker" }
        e.q.cancel(a); e.q.cancel(b); e.q.awaitIdle(5000); e.cleanup(); null
    }
    test("links: playlists, channels and non-video YouTube pages are refused; videos and other sites are not") {
        val e = Env()
        fun refused(u: String) = Links.refusal(u)
        for (u in listOf("https://www.youtube.com/playlist?list=PL1", "https://music.youtube.com/playlist?list=PL1", "https://www.youtube.com/watch?list=PL1", "https://youtube.com/watch_videos?video_ids=a,b", "https://www.youtube.com/embed/videoseries?list=PL1"))
            check(refused(u) == Links.PLAYLIST) { "$u -> ${refused(u)}" }
        for (u in listOf("https://www.youtube.com/channel/UC123", "https://www.youtube.com/@someone", "https://www.youtube.com/@someone/videos", "https://www.youtube.com/c/Name", "https://www.youtube.com/user/name"))
            check(refused(u) == Links.CHANNEL) { "$u -> ${refused(u)}" }
        for (u in listOf("https://www.youtube.com/", "https://youtube.com", "https://youtu.be/", "https://www.youtube.com/feed/history", "https://www.youtube.com/results?search_query=x", "https://m.youtube.com/hashtag/x"))
            check(refused(u) == Links.NOT_VIDEO) { "$u -> ${refused(u)}" }
        for (u in listOf("https://www.youtube.com/watch?v=abc", "https://www.youtube.com/watch?v=abc&list=PL1&index=2", "https://youtu.be/abc?list=PL1", "https://www.youtube.com/shorts/abc", "https://www.youtube.com/live/abc",
            "https://www.youtube.com/@someone/live", "https://www.youtube.com/embed/abc", "https://vimeo.com/channels/x", "https://example.com/playlist?list=1", "https://notyoutube.com/@x"))
            check(refused(u) == null) { "$u wrongly refused: ${refused(u)}" }
        val r = e.engine.bridge.call("addJob", """{"url":"https://www.youtube.com/playlist?list=PL1"}""")
        check(r.contains("\"ok\":false") && r.contains("Playlists are not supported yet") && e.q.list().isEmpty()) { r }
        e.cleanup(); null
    }
    test("low storage: a full disk at save time gives a plain message, no retries, nothing left behind") {
        val d = H.tmp(); val fs = FsStorage(File(d, "fs")); fs.failPublish = { true }
        val e = Engine(File(d, "data"), FakeDownloader(), FakeMerger(), fs, FakeRunner(), Options(retryDelayMs = 20, graceMs = 100)).also { it.start() }
        val a = e.queue.add(url("full")); e.queue.awaitIdle(5000); val j = e.queue.get(a)!!
        check(j.state == JobState.FAILED && j.attempts == 1 && j.error == "No space left on device. Free some storage and try again.") { "${j.state} ${j.attempts} ${j.error}" }
        check(fs.visible().isEmpty() && fs.stagingRoot().listFiles().orEmpty().isEmpty()) { "leftovers" }
        e.shutdown(); null
    }
    test("app update: one check per start on an unmetered network, an hour apart, ETag, check-only; download is checked by size and hash; install needs permission, an idle queue and an OK from the installer; hostile manifests are refused") {
        val d = H.tmp(); val src = FakeUpdateSource(); val inst = FakeInstaller(); val net = FakeNetwork(); val now = java.util.concurrent.atomic.AtomicLong(1_800_000_000_000L)
        val apk = ByteArray(5000) { (it * 7).toByte() }
        fun sha(b: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
        val good = "https://github.com/harrison-Fx/Yanky-Kotlin/releases/download/v1.0.1/Yanky-1.0.1-64-bit-most-phones.apk"
        fun manifest(url: String = good, sha: String = sha(apk), size: Int = apk.size, code: Long = 1000012L, version: String = "1.0.1", format: Int = 1) =
            """{"format":$format,"version":"$version","notes":"Fixes","apks":{"arm64-v8a":{"url":"$url","sha256":"$sha","size":$size,"version_code":$code}}}"""
        src.manifestText = manifest(); src.files[good] = apk
        fun mk(appCheckMs: Long = 0L) = Engine(File(d, "data"), FakeDownloader(), FakeMerger(), FsStorage(File(d, "fs")), FakeRunner(), Options(retryDelayMs = 20, graceMs = 100, clock = now::get),
            network = net, appUpdateSource = src, appInstaller = inst, appCheckAfterMs = appCheckMs).also { it.start() }
        fun st(e: Engine) = ((Json.parse(e.bridge.call("getAppUpdate", "")) as Map<*, *>)["data"] as Map<*, *>)
        fun until(what: String, f: () -> Boolean) { repeat(500) { if (f()) return; Thread.sleep(10) }; error(what) }
        var e = mk(10)
        until("launch check") { src.manifests.get() == 1 && st(e)["latest"] != null && st(e)["state"] == "idle" }
        var s = st(e)
        check(s["available"] == true && s["latest"] == "1.0.1" && s["current"] == "1.0.0" && s["notes"] == "Fixes" && s["enabled"] == true) { "$s" }
        check(src.downloads.get() == 0) { "a check must not download" }
        // restart within the hour: no new request; after the hour: asks with the ETag and keeps the answer on "not modified"
        e.shutdown(); e = mk(10); Thread.sleep(300); check(src.manifests.get() == 1) { "asked again within the hour" }
        check(st(e)["latest"] == "1.0.1") { "answer not kept over a restart" }
        e.shutdown(); now.addAndGet(2 * 3_600_000L); e = mk(10); until("second check") { src.manifests.get() == 2 }
        check(src.sentEtag == "\"v1\"" && st(e)["available"] == true) { "etag not sent or answer lost: ${src.sentEtag}" }
        // metered or offline: silent, no request; the setting off: none either
        e.shutdown(); now.addAndGet(2 * 3_600_000L); net.unmetered = false; e = mk(10); Thread.sleep(300); check(src.manifests.get() == 2) { "checked on a metered network" }
        net.unmetered = true; e.bridge.call("setSetting", """{"key":"update_check","value":false}"""); e.shutdown(); e = mk(10); Thread.sleep(300); check(src.manifests.get() == 2) { "checked with the setting off" }
        e.bridge.call("setSetting", """{"key":"update_check","value":true}""")
        // a failing source is silent at launch and does not repeat at once; a manual check says so
        src.fail = true; e.bridge.call("checkAppUpdate", ""); until("manual failure") { st(e)["state"] == "failed" }
        check(st(e)["available"] == true && (st(e)["message"] as String).contains("Could not check")) { "${st(e)}" }
        src.fail = false
        // download: wrong hash is thrown away; right one is checked and kept; installer refusal is shown
        src.files[good] = ByteArray(5000) { 1 }
        e.bridge.call("downloadAppUpdate", ""); until("bad hash") { st(e)["state"] == "failed" }
        check((st(e)["message"] as String).contains("did not match") && File(d, "data/updates").listFiles().orEmpty().isEmpty()) { "${st(e)}" }
        src.files[good] = apk; inst.refuse = "The downloaded file is signed by someone else, so it was not installed."
        e.bridge.call("downloadAppUpdate", ""); until("refused") { st(e)["state"] == "failed" }
        check((st(e)["message"] as String).contains("signed by someone else")) { "${st(e)}" }
        inst.refuse = null
        check(e.bridge.call("installAppUpdate", "").contains("not downloaded"))  { "install before download" }
        e.bridge.call("downloadAppUpdate", ""); until("ready") { st(e)["state"] == "ready" }
        // install: needs the permission first, then goes to the installer once, and only while no download runs
        var r = e.bridge.call("installAppUpdate", "")
        check(r.contains("needs_permission") && inst.asked.get() == 1 && inst.installed.get() == 0) { r }
        inst.allowed = true
        val busy = (Json.parse(e.bridge.call("addJob", """{"url":"https://www.youtube.com/watch?id=slow1&mode=hang"}""")) as Map<*, *>)["data"] as Map<*, *>
        r = e.bridge.call("installAppUpdate", ""); check(r.contains("Wait for the downloads") && inst.installed.get() == 0) { r }
        e.bridge.call("cancelJob", """{"id":${busy["id"]}}"""); until("idle") { e.queue.isIdle() }
        r = e.bridge.call("installAppUpdate", ""); check(r.contains("started") && inst.installed.get() == 1) { r }
        // a changed file on disk is refused at install time
        File(d, "data/updates").listFiles()!!.first().appendBytes(byteArrayOf(1))
        check(e.bridge.call("installAppUpdate", "").contains("gone or changed") && inst.installed.get() == 1) { "tampered file installed" }
        e.shutdown()
        // hostile or wrong manifests are never trusted
        for ((what, text) in listOf(
            "http" to manifest(url = good.replace("https", "http")), "other host" to manifest(url = "https://evil.example/yanky.apk"),
            "other repo" to manifest(url = "https://github.com/someone/else/releases/download/v1/a.apk"), "lookalike host" to manifest(url = "https://github.com.evil.example/harrison-Fx/Yanky-Kotlin/releases/x.apk"),
            "userinfo" to manifest(url = "https://github.com@evil.example/harrison-Fx/Yanky-Kotlin/releases/x.apk"), "bad hash text" to manifest(sha = "xyz"),
            "huge size" to manifest(size = 999_999_999), "format 2" to manifest(format = 2), "bad version" to manifest(version = "1.0.1; rm"), "not json" to "<html>", "too long" to manifest() + " ".repeat(70_000),
        )) {
            val d2 = H.tmp(); val s2 = FakeUpdateSource(); s2.manifestText = text
            val e2 = Engine(File(d2, "data"), FakeDownloader(), FakeMerger(), FsStorage(File(d2, "fs")), FakeRunner(), Options(retryDelayMs = 20, graceMs = 100, clock = now::get), network = net, appUpdateSource = s2, appInstaller = FakeInstaller(), appCheckAfterMs = 0L).also { it.start() }
            e2.bridge.call("checkAppUpdate", ""); until("hostile $what") { s2.manifests.get() == 1 && st(e2)["state"] != "checking" }
            check(st(e2)["available"] == false && st(e2)["latest"] == null) { "$what was trusted: ${st(e2)}" }
            check(e2.bridge.call("downloadAppUpdate", "").contains("\"ok\":false") && s2.downloads.get() == 0) { "$what downloaded" }
            e2.shutdown()
        }
        // an older or equal version is not an update; the other ABI list picks its own file
        val d3 = H.tmp(); val s3 = FakeUpdateSource(); s3.manifestText = manifest(code = 1000002L)
        val e3 = Engine(File(d3, "data"), FakeDownloader(), FakeMerger(), FsStorage(File(d3, "fs")), FakeRunner(), Options(retryDelayMs = 20, graceMs = 100, clock = now::get), network = net, appUpdateSource = s3, appInstaller = FakeInstaller(), appCheckAfterMs = 0L).also { it.start() }
        e3.bridge.call("checkAppUpdate", ""); until("same version") { s3.manifests.get() == 1 && st(e3)["state"] != "checking" }
        check(st(e3)["available"] == false && st(e3)["latest"] == "1.0.1") { "${st(e3)}" }
        e3.shutdown()
        check(AppUpdate.allowedUrl("https://objects.githubusercontent.com/x") && !AppUpdate.allowedUrl("https://objects.githubusercontent.com:8443/x") && !AppUpdate.allowedUrl("ftp://github.com/harrison-Fx/Yanky-Kotlin/releases/x")) { "allowedUrl" }
        null
    }
    test("licences: the list and one text come through the bridge; bad ids refused; the shipped list is well formed and every text it names exists") {
        val fake = object : LicenceSource {
            override fun list() = """{"v":1,"app":{"name":"Yanky"},"items":[]}"""
            override fun text(id: String) = if (id == "MIT") "MIT text" else null
        }
        val d = H.tmp()
        val e = Engine(File(d, "data"), FakeDownloader(), FakeMerger(), FsStorage(File(d, "fs")), FakeRunner(), Options(retryDelayMs = 20, graceMs = 100), licences = fake).also { it.start() }
        check(e.bridge.call("getLicences", "{}").contains("\"name\":\"Yanky\"")) { e.bridge.call("getLicences", "{}") }
        check(e.bridge.call("getLicenceText", """{"id":"MIT"}""").contains("MIT text"))
        for (bad in listOf("""{"id":"../x"}""", """{"id":""}""", """{"id":"a/b"}""", """{"id":5}""", "{}", """{"id":"NOPE"}"""))
            check(e.bridge.call("getLicenceText", bad).contains("\"ok\":false")) { bad }
        e.shutdown()
        val none = Engine(File(d, "data2"), FakeDownloader(), FakeMerger(), FsStorage(File(d, "fs2")), FakeRunner(), Options(retryDelayMs = 20, graceMs = 100)).also { it.start() }
        check(none.bridge.call("getLicences", "{}").contains("\"ok\":false")); none.shutdown()
        // the real asset files
        val dir = listOf(File("app/src/main/assets/licences"), File("../app/src/main/assets/licences")).firstOrNull { it.isDirectory }
        check(dir != null) { "assets/licences not found from ${File(".").absolutePath}" }
        val doc = Json.parse(File(dir, "licences.json").readText()) as Map<*, *>
        val app = doc["app"] as Map<*, *>
        check(app["licence"] == "GPL-3.0-or-later" && app["source"].toString().startsWith("https://github.com/") && app["version"] == "@VERSION@" && app["copyright"] == "Copyright (C) 2026 harrison-Fx") { "app entry: $app" }
        val items = doc["items"] as List<*>; check(items.size >= 25)
        val groups = (doc["groups"] as List<*>).map { (it as Map<*, *>)["id"] }.toSet()
        val ids = HashSet<Any?>()
        for (i in items) { i as Map<*, *>
            check(ids.add(i["id"]) && i["name"].toString().isNotEmpty() && i["licence"].toString().isNotEmpty() && i["group"] in groups && i["url"].toString().startsWith("https://")) { "bad item $i" }
            (i["text_id"] as? String)?.let { t -> check(File(dir, "$t.txt").length() > 500) { "text missing for $t" } }
        }
        check(File(dir, "GPL-3.0-or-later.txt").readText().contains("GNU GENERAL PUBLIC LICENSE") && File(dir, "GPL-3.0-or-later.txt").length() > 30000)
        check(items.any { (it as Map<*, *>)["licence"] == "GPL-3.0" }) { "the GPL-3.0 library must be listed" }
        null
    }
    test("library (own record): kept for every saved download; list/clear/remove of jobs, History and files-by-job never touch it; removeLibrary and clearLibrary keep files; deleteDownload by library id deletes; restart; ids; missing file marked; bad calls") {
        val d = H.tmp(); val fs = FsStorage(File(d, "fs")); val shared = java.util.concurrent.CopyOnWriteArrayList<String>()
        val files = object : FileActions {
            override fun share(uri: String, mime: String, name: String) { shared.add("$mime|$name|${File(uri).name}") }
            override fun play(uri: String, mime: String) { shared.add("play|$mime|${File(uri).name}") }
        }
        fun boot() = Engine(File(d, "data"), FakeDownloader(), FakeMerger(), fs, FakeRunner(), Options(retryDelayMs = 20, graceMs = 100), files = files).also { it.start() }
        var e = boot()
        @Suppress("UNCHECKED_CAST") fun lib(limit: String = "{}") = (Json.parse(e.bridge.call("listLibrary", limit)) as Map<*, *>)["data"] as Map<String, Any?>
        @Suppress("UNCHECKED_CAST") fun items() = lib()["items"] as List<Map<String, Any?>>
        check(items().isEmpty() && lib()["total"] == 0L)
        val a = e.queue.add(url("lb1") + "&title=First&site=TED&dur=61&h=480&thumb=https://x/t.jpg")
        val b = e.queue.add(url("lb2") + "&title=Second")
        val c = e.queue.add(url("lb3") + "&title=Song", audioOnly = true, audioFormat = "mp3")
        val bad = e.queue.add(url("lb4", mode = "fail") + "&title=Broken")
        e.queue.awaitIdle(8000)
        val l = items(); check(l.size == 3 && lib()["total"] == 3L) { "3 expected (failed is not kept): ${l.map { it["title"] }}" }
        val first = l.first { it["title"] == "First" }
        check(first["site"] == "TED" && first["height"] == 480L && first["duration"] == 61L && first["thumb"] == "https://x/t.jpg" && first["audio_only"] == false &&
            (first["finished_at"] as Long) > 0 && first["exists"] == true && first["url"] == e.queue.get(a)!!.url && (first["final_name"] as String).isNotEmpty() && first["folder"] == "" && first["size"] != null) { "$first" }
        check(l.none { it.containsKey("uri") }) { "the file address must stay inside the engine" }
        check(l.first { it["title"] == "Song" }["audio_only"] == true && l.map { it["id"] }.toSet().size == 3 && (l[0]["finished_at"] as Long) >= (l[2]["finished_at"] as Long)) { "order/ids" }
        check(!Json.write(l).contains("cookie", ignoreCase = true))
        // nothing on the queue or history side touches it
        check(e.bridge.call("removeJob", """{"id":$a}""").contains("true") && e.bridge.call("removeJob", """{"id":$bad}""").contains("true")) { "remove" }
        e.bridge.call("removeJob", """{"id":$b}"""); e.bridge.call("removeJob", """{"id":$c}"""); e.bridge.call("clearHistory", "{}")
        val hid = ((Json.parse(e.bridge.call("listHistory", "{}")) as Map<*, *>)["data"] as Map<*, *>)["items"].let { (it as List<*>).size }
        check(items().size == 3 && hid == 0) { "library changed by queue/history actions: ${items().size}" }
        // actions by library id
        val fid = (first["id"] as Long)
        check(e.bridge.call("shareDownload", """{"library_id":$fid}""").contains("\"started\":true") && shared.last().startsWith("video/mp4|First")) { shared.toString() }
        check(e.bridge.call("playWith", """{"library_id":$fid}""").contains("\"started\":true") && shared.last().startsWith("play|video/mp4|First")) { shared.toString() }
        check(e.bridge.call("shareDownload", """{"id":$fid,"library":true}""").contains("\"started\":true") && shared.last().startsWith("video/mp4|First")) { "page form: ${shared}" }
        check(e.bridge.call("shareDownload", """{"library_id":99999}""").contains("not found") && e.bridge.call("playWith", """{"library_id":"x"}""").contains("\"ok\":false")) { "unknown/bad" }
        // favourites: by library id and by job id, kept over a restart and over removing the job
        check(items().all { it["favourite"] == false } && items().all { it["job_id"] != null })
        check(e.bridge.call("setFavourite", """{"id":$fid,"library":true,"favourite":true}""").contains("\"ok\":true") && items().first { it["id"] == fid }["favourite"] == true) { "fav by library id" }
        val cEntry = items().first { it["title"] == "Song" }
        val jobForSong = (cEntry["job_id"] as Long).toInt()
        check(e.queue.get(jobForSong) == null) { "job was removed above" }
        check(e.bridge.call("setFavourite", """{"id":$jobForSong,"favourite":true}""").contains("not found")) { "fav of a removed job" }
        check(e.bridge.call("setFavourite", """{"id":$fid,"library":true}""").contains("\"ok\":false") && e.bridge.call("setFavourite", """{"id":99999,"library":true,"favourite":true}""").contains("not found")) { "bad fav calls" }
        val live = e.queue.add(url("lbf") + "&title=Live"); e.queue.awaitIdle(5000)
        check(e.bridge.call("setFavourite", """{"id":$live,"favourite":true}""").contains("\"ok\":true") && items().first { it["title"] == "Live" }["favourite"] == true) { "fav by job id" }
        e.bridge.call("removeJob", """{"id":$live}""")
        check(items().first { it["title"] == "Live" }["favourite"] == true) { "favourite lost with the job" }
        e.bridge.call("setFavourite", """{"id":$live,"favourite":false}""")
        e.shutdown(); e = boot()
        check(items().first { it["id"] == fid }["favourite"] == true && lib()["total"] == 4L) { "favourite lost on restart" }
        e.bridge.call("removeLibrary", """{"id":${items().first { it["title"] == "Live" }["id"]}}""")
        // restart: kept, ids never reused
        check(items().size == 3) { "lost on restart" }
        val after = e.queue.add(url("lb5") + "&title=After"); e.queue.awaitIdle(5000)
        val ids = items().map { it["id"] as Long }; check(ids.toSet().size == 4 && ids.first() == ids.max()) { "ids: $ids" }
        // forget one: the file stays; forget all: the files stay
        val sid = items().first { it["title"] == "Second" }["id"] as Long; val sName = e.library.get(sid)!!["final_name"] as String
        check(e.bridge.call("removeLibrary", """{"id":$sid}""").contains("true") && items().none { it["id"] == sid } && fs.exists(sName, "")) { "removeLibrary must keep the file" }
        check(e.bridge.call("removeLibrary", """{"id":424242}""").contains("true") && items().size == 3) { "unknown id harmless" }
        check(e.bridge.call("removeLibrary", "{}").contains("\"ok\":false") && e.bridge.call("removeLibrary", """{"id":"x"}""").contains("\"ok\":false")) { "bad id" }
        // a file that vanishes is marked, not dropped; opening it says so
        val sf = items().first { it["title"] == "Song" }; val songName = e.library.get(sf["id"] as Long)!!["final_name"] as String
        File(fs.publicDir, songName).delete()
        check(e.bridge.call("playWith", """{"library_id":${sf["id"]}}""").contains("The file is gone") && items().first { it["id"] == sf["id"] }["exists"] == false && items().size == 3) { "missing file" }
        e.bridge.call("listLibrary", """{"check":true}"""); Thread.sleep(300)
        check(items().first { it["title"] == "After" }["exists"] == true) { "present file wrongly marked" }
        // a storage ERROR is not "the file is gone": the entry keeps its mark and the page gets a retry message
        val af = items().first { it["title"] == "After" }
        fs.failLocate = true
        val rr = e.bridge.call("playWith", """{"library_id":${af["id"]}}"""); fs.failLocate = false
        check(rr.contains("Try again") && !rr.contains("is gone") && items().first { it["id"] == af["id"] }["exists"] == true) { "storage error must not mark missing: $rr" }
        // deleteDownload by library id: file, entry, matching job card and the seen-keys go; the link can be downloaded again
        val afterName = e.library.get(items().first { it["title"] == "After" }["id"] as Long)!!["final_name"] as String
        val aid = items().first { it["title"] == "After" }["id"]
        check(e.bridge.call("deleteDownload", """{"library_id":$aid}""").contains("\"deleted\":true") && !fs.exists(afterName, "") && items().none { it["title"] == "After" } && e.queue.get(after) == null) { "delete by library id" }
        check(e.bridge.call("deleteDownload", """{"library_id":$aid}""").contains("not found")) { "delete twice" }
        // deleting by the old job id also removes the entry
        val c2 = e.queue.add(url("lb6") + "&title=Third"); e.queue.awaitIdle(5000)
        check(items().any { it["title"] == "Third" } && e.bridge.call("deleteDownload", """{"id":$c2}""").contains("\"deleted\":true") && items().none { it["title"] == "Third" }) { "delete by job id" }
        check(e.bridge.call("clearLibrary", "{}").contains("\"ok\":true") && items().isEmpty() && fs.visible().isNotEmpty()) { "clearLibrary keeps files" }
        e.shutdown(); e = boot(); check(items().isEmpty()) { "clear not kept" }
        e.shutdown()
        // first run with the feature: the finished jobs already in the list seed it; no library file means fresh
        val d2 = H.tmp(); val fs2 = FsStorage(File(d2, "fs"))
        val e0 = Engine(File(d2, "data"), FakeDownloader(), FakeMerger(), fs2, FakeRunner(), Options(retryDelayMs = 20, graceMs = 100)).also { it.start() }
        e0.queue.add(url("lbs1") + "&title=Old"); e0.queue.awaitIdle(5000); e0.shutdown()
        File(d2, "data/library.json").delete(); File(d2, "data/library.json.bak").delete()
        val e1 = Engine(File(d2, "data"), FakeDownloader(), FakeMerger(), fs2, FakeRunner(), Options(retryDelayMs = 20, graceMs = 100)).also { it.start() }
        check(e1.library.size() == 1 && (e1.library.list(null)["items"] as List<*>).size == 1) { "seed from jobs: ${e1.library.size()}" }
        e1.shutdown()
        File(d2, "data/library.json").writeText("{ not json"); File(d2, "data/library.json.bak").delete()
        val e2 = Engine(File(d2, "data"), FakeDownloader(), FakeMerger(), fs2, FakeRunner(), Options(retryDelayMs = 20, graceMs = 100)).also { it.start() }
        check(e2.library.size() == 1) { "damaged file falls back to a fresh seed" }
        e2.shutdown()
        // the cap
        val lc = Library(AtomicFile(File(d2, "cap.json")), cap = 5)
        repeat(8) { i -> lc.add(Job(i + 1, "https://x/$i", false, "best").also { it.finalName = "f$i.mp4"; it.title = "t$i" }, 1000L + i) }
        check(lc.size() == 5 && (lc.list(null)["items"] as List<*>).first().let { (it as Map<*, *>)["title"] } == "t7") { "cap/order" }
        null
    }
    test("library: a finished job carries its facts; delete removes file, job and history (also when the file is already gone); share and play-ready lookups") {
        val d = H.tmp(); val fs = FsStorage(File(d, "fs")); val shared = java.util.concurrent.CopyOnWriteArrayList<String>()
        val files = object : FileActions {
            override fun share(uri: String, mime: String, name: String) { shared.add("$mime|$name|${File(uri).name}") }
            override fun play(uri: String, mime: String) { shared.add("play|$mime|${File(uri).name}") }
        }
        fun boot() = Engine(File(d, "data"), FakeDownloader(), FakeMerger(), fs, FakeRunner(), Options(retryDelayMs = 20, graceMs = 100), files = files).also { it.start() }
        var e = boot()
        val a = e.queue.add(url("lib1") + "&title=First+one&site=Youtube&dur=125&h=720&thumb=https://x/t.jpg")
        val b = e.queue.add(url("lib2") + "&title=Second&site=TED&dur=61&thumb=https://x/ted.jpg")
        e.queue.awaitIdle(5000)
        @Suppress("UNCHECKED_CAST") fun jobs() = (Json.parse(e.bridge.call("listJobs", "{}")) as Map<*, *>)["data"] as List<Map<String, Any?>>
        val ja = jobs().first { (it["id"] as Number).toInt() == a }; val jb = jobs().first { (it["id"] as Number).toInt() == b }
        check(ja["state"] == "DONE" && ja["site"] == "Youtube" && ja["duration"] == 125L && ja["height"] == 720L && ja["ext"] == "mp4") { "a: $ja" }
        check(ja["thumb"] == "https://i.ytimg.com/vi/lib1/mqdefault.jpg") { "youtube thumb: ${ja["thumb"]}" }
        check(jb["thumb"] == "https://x/ted.jpg" && jb["site"] == "TED" && jb["height"] == null) { "b: $jb" }
        val fileA = fs.visible().first { it.name.startsWith("First one") }
        check((ja["size"] as Long) == fileA.length() && (ja["finished_at"] as Long) > 1_000_000_000_000L) { "size/finished: ${ja["size"]} ${ja["finished_at"]} ${fileA.length()}" }
        check(!jobs().any { it["state"] != "DONE" || it["id"] == null }) { "all done" }
        // restart: the facts stay
        e.shutdown(); e = boot()
        check(jobs().first { (it["id"] as Number).toInt() == a }["duration"] == 125L) { "lost over a restart" }
        // share and the errors
        check(e.bridge.call("shareDownload", """{"id":$a}""").contains("\"started\":true") && shared.single().startsWith("video/mp4|First one")) { shared.toString() }
        check(e.bridge.call("shareDownload", """{"id":999}""").contains("not found")) { "share unknown" }
        check(e.bridge.call("playWith", """{"id":$a}""").contains("\"started\":true") && shared.last().startsWith("play|video/mp4|First one")) { shared.toString() }
        check(e.bridge.call("playWith", """{"id":999}""").contains("not found")) { "play unknown" }
        // delete: file, job and history go; the same link can be downloaded again
        val r = e.bridge.call("deleteDownload", """{"id":$a}""")
        check(r.contains("\"deleted\":true") && r.contains("\"already_gone\":false") && !fileA.exists() && e.queue.get(a) == null) { r }
        check(!e.archive.contains("lib1") && !e.archive.contains("url:" + url("lib1") + "&title=First+one&site=Youtube&dur=125&h=720&thumb=https://x/t.jpg")) { "history kept" }
        val again = e.queue.addChecked(url("lib1") + "&title=First+one"); check(again.id != null) { "could not be added again" }
        e.queue.awaitIdle(5000)
        // the file is gone on its own: delete still removes the job and says so; sharing says the file is gone
        val fileB = fs.visible().first { it.name.startsWith("Second") }; fileB.delete()
        check(e.bridge.call("shareDownload", """{"id":$b}""").contains("The file is gone") && e.bridge.call("playWith", """{"id":$b}""").contains("The file is gone")) { "share/play gone" }
        val r2 = e.bridge.call("deleteDownload", """{"id":$b}""")
        check(r2.contains("\"deleted\":false") && r2.contains("\"already_gone\":true") && e.queue.get(b) == null) { r2 }
        check(e.bridge.call("deleteDownload", """{"id":$b}""").contains("not found")) { "twice" }
        val q = e.queue.add(url("lib3") + "&ms=3000"); check(e.bridge.call("deleteDownload", """{"id":$q}""").contains("Only a finished download")) { "running job" }
        e.queue.cancel(q); e.queue.awaitIdle(5000); e.shutdown(); null
    }
    test("pictures: a finished download without one gets thumb / duration / height from the file in the background, once; ones that have them are left alone; removing forgets the picture") {
        val d = H.tmp(); val fs = FsStorage(File(d, "fs")); val made = java.util.concurrent.CopyOnWriteArrayList<String>(); val dropped = java.util.concurrent.CopyOnWriteArrayList<String?>()
        val th = object : Thumbnailer {
            override fun make(uri: String, audioOnly: Boolean, key: String): ThumbResult? { made.add(key); return if (audioOnly) null else ThumbResult("pic://$key", 9L, 360) }
            override fun discard(thumb: String?) { dropped.add(thumb) }
        }
        fun boot() = Engine(File(d, "data"), FakeDownloader(), FakeMerger(), fs, FakeRunner(), Options(retryDelayMs = 20, graceMs = 100), thumbs = th).also { it.start() }
        var e = boot()
        val a = e.queue.add(url("bf1") + "&title=No+pic&site=TED")
        val b = e.queue.add(url("bf2") + "&title=Has+all&site=TED&dur=61&h=480&thumb=https://x/t.jpg")
        e.queue.awaitIdle(5000)
        @Suppress("UNCHECKED_CAST") fun job(id: Int) = ((Json.parse(e.bridge.call("listJobs", "{}")) as Map<*, *>)["data"] as List<Map<String, Any?>>).first { (it["id"] as Number).toInt() == id }
        val t0 = System.currentTimeMillis(); while (job(a)["thumb"] == null && System.currentTimeMillis() - t0 < 3000) Thread.sleep(20)
        val ja = job(a); val jb = job(b)
        check((ja["thumb"] as? String)?.startsWith("pic://") == true && ja["duration"] == 9L && ja["height"] == 360L) { "a: $ja" }
        check(jb["thumb"] == "https://x/t.jpg" && jb["duration"] == 61L && jb["height"] == 480L && made.size == 1) { "b: $jb made=$made" }
        // a restart: nothing is lacking, so nothing is made again
        e.shutdown(); e = boot(); Thread.sleep(300)
        check(made.size == 1 && (job(a)["thumb"] as String).startsWith("pic://")) { "made again: $made" }
        // removing the card keeps the picture (the history still shows it); it goes with the last thing that shows it
        check(e.bridge.call("removeJob", """{"id":$a}""").contains("true") && dropped.none { it?.startsWith("pic://") == true }) { "dropped too early: $dropped" }
        val hid = ((((Json.parse(e.bridge.call("listHistory", "{}")) as Map<*, *>)["data"] as Map<*, *>)["items"] as List<*>).map { it as Map<*, *> }.first { it["title"] == "No pic" })["id"]
        // the History entry and the Library entry both show it: it goes only with the last of them
        check(e.bridge.call("deleteHistory", """{"id":$hid}""").contains("true") && dropped.none { it?.startsWith("pic://") == true }) { "dropped while the library still shows it: $dropped" }
        val lid = ((((Json.parse(e.bridge.call("listLibrary", "{}")) as Map<*, *>)["data"] as Map<*, *>)["items"] as List<*>).map { it as Map<*, *> }.first { it["title"] == "No pic" })["id"]
        check(e.bridge.call("removeLibrary", """{"id":$lid}""").contains("true") && dropped.last()?.startsWith("pic://") == true) { "not forgotten: $dropped" }
        e.shutdown(); null
    }
    test("history: a finished or failed job is kept for good; remove / clear / delete file do not touch it; deleteHistory and clearHistory do; survives a restart; capped; bad calls refused") {
        val d = H.tmp(); val fs = FsStorage(File(d, "fs"))
        fun boot() = Engine(File(d, "data"), FakeDownloader(), FakeMerger(), fs, FakeRunner(), Options(retryDelayMs = 20, graceMs = 100)).also { it.start() }
        var e = boot()
        @Suppress("UNCHECKED_CAST") fun hist(limit: String = "{}") = (Json.parse(e.bridge.call("listHistory", limit)) as Map<*, *>)["data"] as Map<String, Any?>
        @Suppress("UNCHECKED_CAST") fun items(limit: String = "{}") = hist(limit)["items"] as List<Map<String, Any?>>
        check(items().isEmpty() && hist()["total"] == 0L) { "not empty at start" }
        val a = e.queue.add(url("h1") + "&title=First&site=TED&dur=61&h=480&thumb=https://x/t.jpg", quality = "720p")
        val b = e.queue.add(url("h2", mode = "fail") + "&title=Broken")
        val c = e.queue.add(url("h3") + "&title=Song", audioOnly = true, audioFormat = "mp3")
        e.queue.awaitIdle(8000)
        val l = items(); check(l.size == 3 && hist()["total"] == 3L) { "3 expected: ${l.map { it["title"] to it["state"] }}" }
        val first = l.first { it["title"] == "First" }; val bad = l.first { it["state"] == "FAILED" }; val song = l.first { it["title"] == "Song" }
        check(first["state"] == "DONE" && first["site"] == "TED" && first["height"] == 480L && first["thumb"] == "https://x/t.jpg" && first["audio_only"] == false && first["quality"] == "720p" && (first["ts"] as Long) > 0 && first["url"] == e.queue.get(a)!!.url) { "first: $first" }
        check(bad["error"] != null && bad["url"] == e.queue.get(b)!!.url && song["audio_only"] == true && song["audio_format"] == "mp3") { "bad/song: $bad $song" }
        check(l.map { it["id"] }.toSet().size == 3) { "ids not unique" }
        val text = Json.write(l); check(!text.contains("cookie", ignoreCase = true)) { "cookie in history" }
        check(l[0]["ts"] as Long >= l[2]["ts"] as Long) { "not newest first" }
        check(items("""{"limit":2}""").size == 2 && hist("""{"limit":2}""")["total"] == 3L) { "limit" }
        // queue side: remove, delete file, clear do not touch the history
        check(e.bridge.call("removeJob", """{"id":$a}""").contains("true") && e.bridge.call("removeJob", """{"id":$b}""").contains("true")) { "remove" }
        check(e.bridge.call("deleteDownload", """{"id":$c}""").contains("\"deleted\":true")) { "delete file" }
        check(items().size == 3) { "history changed by queue actions: ${items().size}" }
        // survives a restart, ids never reused
        e.shutdown(); e = boot()
        check(items().size == 3) { "lost on restart" }
        val n = e.queue.add(url("h4") + "&title=After"); e.queue.awaitIdle(5000)
        val ids = items().map { it["id"] as Long }; check(ids.toSet().size == 4 && ids.first() == ids.max()) { "id reuse / order: $ids" }
        // delete one, then clear
        check(e.bridge.call("deleteHistory", """{"id":${first["id"]}}""").contains("true") && items().size == 3 && items().none { it["id"] == first["id"] }) { "deleteHistory" }
        check(e.bridge.call("deleteHistory", """{"id":999999}""").contains("true") && items().size == 3) { "unknown id must be harmless" }
        check(e.bridge.call("deleteHistory", "{}").contains("\"ok\":false") && e.bridge.call("deleteHistory", """{"id":"x"}""").contains("\"ok\":false")) { "bad id" }
        check(e.bridge.call("clearHistory", "{}").contains("\"ok\":true") && items().isEmpty() && hist()["total"] == 0L) { "clear" }
        e.shutdown(); e = boot(); check(items().isEmpty()) { "clear not kept" }
        check(e.bridge.call("nosuchmethod", "{}").contains("\"ok\":false")) { "unknown method" }
        e.shutdown()
        // first run with the feature: jobs already in the list become the first entries; a damaged file falls back, not crashes
        val d2 = H.tmp(); val fs2 = FsStorage(File(d2, "fs"))
        val e0 = Engine(File(d2, "data"), FakeDownloader(), FakeMerger(), fs2, FakeRunner(), Options(retryDelayMs = 20, graceMs = 100)).also { it.start() }
        e0.queue.add(url("s1") + "&title=Old"); e0.queue.awaitIdle(5000); e0.shutdown()
        File(d2, "data/history.json").delete(); File(d2, "data/history.json.bak").delete()
        val e1 = Engine(File(d2, "data"), FakeDownloader(), FakeMerger(), fs2, FakeRunner(), Options(retryDelayMs = 20, graceMs = 100)).also { it.start() }
        check(e1.history.size() == 1) { "not seeded: ${e1.history.size()}" }; e1.shutdown()
        File(d2, "data/history.json").writeText("{broken"); File(d2, "data/history.json.bak").delete()
        val e2 = Engine(File(d2, "data"), FakeDownloader(), FakeMerger(), fs2, FakeRunner(), Options(retryDelayMs = 20, graceMs = 100)).also { it.start() }
        check(e2.history.size() == 1) { "damaged file: ${e2.history.size()}" }; e2.shutdown()
        // cap
        val h = History(AtomicFile(File(H.tmp(), "h.json")), cap = 50)
        val j = Job(1, "http://x/", false, "best"); j.state = JobState.DONE
        for (i in 1..55) h.add(j, i.toLong())
        check(h.size() == 50 && History.CAP == 2000 && (h.list(1)["items"] as List<*>).size == 1) { "cap ${h.size()}" }
        null
    }
    test("default player: listPlayers, play in a chosen app, remember per category, a vanished default is cleared and the chooser comes back") {
        val Q = "\""
        val d = H.tmp(); val fs = FsStorage(File(d, "fs")); val log = java.util.concurrent.CopyOnWriteArrayList<String>()
        val installed = java.util.concurrent.CopyOnWriteArrayList(listOf("org.vlc/Main", "com.mx/Play"))
        val files = object : FileActions {
            override fun share(uri: String, mime: String, name: String) {}
            override fun play(uri: String, mime: String) { log.add("chooser|$mime") }
            override fun players(mime: String) = installed.map { PlayerApp(it, it.substringBefore('/'), null) }
            override fun playIn(uri: String, mime: String, app: String): Boolean { if (app !in installed) return false; log.add("in|$app|$mime"); return true }
        }
        val e = Engine(File(d, "data"), FakeDownloader(), FakeMerger(), fs, FakeRunner(), Options(retryDelayMs = 20, graceMs = 100), files = files).also { it.start() }
        val v = e.queue.add(url("dp1") + "&title=Vid"); val au = e.queue.add(url("dp2") + "&title=Song", audioOnly = true)
        e.queue.awaitIdle(5000)
        fun call(m: String, a: String) = e.bridge.call(m, a)
        val lp = call("listPlayers", """{"kind":"video"}""")
        check(lp.contains("${Q}org.vlc/Main${Q}") && lp.contains("${Q}default${Q}:null") && call("listPlayers", """{"kind":"x"}""").contains("kind must be")) { lp }
        check(call("getSettings", "{}").contains("${Q}player_video${Q}:${Q}${Q}")) { "defaults" }
        // no default: the chooser; chosen once: that app, nothing saved
        call("playWith", """{"id":$v}"""); check(log.last() == "chooser|video/mp4") { log.toString() }
        call("playWith", """{"id":$v,"app":"org.vlc/Main"}"""); check(log.last() == "in|org.vlc/Main|video/mp4" && call("listPlayers", """{"kind":"video"}""").contains("${Q}default${Q}:null")) { log.toString() }
        // always: saved for video only
        call("playWith", """{"id":$v,"app":"com.mx/Play","remember":true}""")
        check(call("listPlayers", """{"kind":"video"}""").contains("${Q}default${Q}:${Q}com.mx/Play${Q}") && call("listPlayers", """{"kind":"audio"}""").contains("${Q}default${Q}:null")) { "remember" }
        call("playWith", """{"id":$v}"""); check(log.last() == "in|com.mx/Play|video/mp4") { "default not used: $log" }
        call("playWith", """{"id":$au}"""); check(log.last().startsWith("chooser|audio")) { "audio must not use the video default: $log" }
        // bad input, an app that cannot open it, and a vanished default
        check(call("playWith", """{"id":$v,"app":"../x"}""").contains("${Q}ok${Q}:false") && call("playWith", """{"id":$v,"app":"no.app/X"}""").contains("can not open")) { "bad app" }
        check(call("getSettings", "{}").contains("com.mx/Play")) { "a failed try must not change the default" }
        installed.remove("com.mx/Play")
        check(call("listPlayers", """{"kind":"video"}""").contains("${Q}default${Q}:null")) { "vanished default listed" }
        call("playWith", """{"id":$v}"""); check(log.last() == "chooser|video/mp4" && call("getSettings", "{}").contains("${Q}player_video${Q}:${Q}${Q}")) { "not cleared: $log" }
        check(!e.state.set("player_video", "bad value") && e.state.set("player_video", "a.b/C\$D") && e.state.set("player_video", "")) { "setting validation" }
        e.shutdown(); null
    }
    test("settings: theme takes system, light or dark only, defaults to system and survives a restart") {
        val d = H.tmp(); var s = State(d)
        check(s.get("theme") == "system" && s.all()["theme"] == "system") { "default" }
        check(s.get("debug_mode") == false && s.set("debug_mode", true) && s.set("debug_mode", false) && !s.set("debug_mode", "on")) { "debug_mode" }
        check(s.set("theme", "dark") && s.set("theme", "light") && s.set("theme", "system")) { "good values refused" }
        check(!s.set("theme", "purple") && !s.set("theme", 1L) && !s.set("theme", true) && !s.set("theme", null) && s.get("theme") == "system") { "bad value accepted" }
        s.set("theme", "dark"); s = State(d); check(s.get("theme") == "dark") { "not kept: ${s.get("theme")}" }
        File(d, "settings.json").writeText("{\"theme\":\"neon\"}"); s = State(d); check(s.get("theme") == "system") { "bad file value: ${s.get("theme")}" }
        val e = Engine(File(d, "e"), FakeDownloader(), FakeMerger(), FsStorage(File(d, "fs")), FakeRunner())
        check(e.bridge.call("setSetting", """{"key":"theme","value":"dark"}""").contains("\"ok\":true") && e.bridge.call("setSetting", """{"key":"theme","value":"pink"}""").contains("\"ok\":false") && e.bridge.call("getSettings", "{}").contains("\"theme\":\"dark\"")) { "bridge" }
        e.shutdown(); null
    }
    test("clipboard: on by default; off asks nothing; on offers one link once; junk, several links and other schemes are ignored") {
        val d = H.tmp(); var text: String? = null; var reads = 0
        val src = object : ClipboardSource { override fun read(): String? { reads++; return text } }
        val e = Engine(File(d, "e"), FakeDownloader(), FakeMerger(), FsStorage(File(d, "fs")), FakeRunner(), clipboard = src)
        fun take() = Json.parse(e.bridge.call("takeClipboardLink", "{}")).let { ((it as Map<*, *>)["data"] as Map<*, *>)["url"] }
        check(e.state.get("clipboard_links") == true) { "default must be on" }
        check(e.bridge.call("setSetting", """{"key":"clipboard_links","value":false}""").contains("\"ok\":true"))
        text = "https://www.youtube.com/watch?v=abcdefghijk"
        check(take() == null && reads == 0) { "off: asked the phone ($reads reads)" }
        check(e.bridge.call("setSetting", """{"key":"clipboard_links","value":true}""").contains("\"ok\":true"))
        check(take() == text) { "on: not offered" }
        check(take() == null) { "offered twice" }
        text = "  https://vimeo.com/22439234\n"; check(take() == "https://vimeo.com/22439234") { "trim" }
        for (bad in listOf("hello world", "https://a.com https://b.com", "https://a.com\nhttps://b.com", "ftp://a.com/x", "javascript:alert(1)", "https://localhost", "", "   ", "http://", "x".repeat(3000))) { text = bad; check(take() == null) { "accepted: ${bad.take(30)}" } }
        text = null; check(take() == null) { "null text" }
        text = "https://www.youtube.com/watch?v=abcdefghijk"; check(take() == text) { "the first link again after another one was offered" }
        text = "https://a.com/x"; check(take() == text && take() == null) { "once" }
        text = "just words"; check(take() == null); text = "https://a.com/x"; check(take() == text) { "same link copied again after other text must be offered again" }
        check(!e.state.set("clipboard_links", "yes") && !e.state.set("clipboard_links", 1L)) { "bad type accepted" }
        e.shutdown(); null
    }
    test("updated_to is told once after the app's version changed; beta_note_seen is a boolean setting, false at first") {
        val d = H.tmp(); val inst = FakeInstaller(name = "0.9.0-beta.1")
        fun mk() = Engine(File(d, "data"), FakeDownloader(), FakeMerger(), FsStorage(File(d, "fs")), FakeRunner(), network = FakeNetwork(), appUpdateSource = FakeUpdateSource(), appInstaller = inst, appCheckAfterMs = 600_000L).also { it.start() }
        fun st(e: Engine) = ((Json.parse(e.bridge.call("getAppUpdate", "")) as Map<*, *>)["data"] as Map<*, *>)
        var e = mk(); check(st(e)["updated_to"] == null) { "first start is not an update" }
        e.shutdown(); e = mk(); check(st(e)["updated_to"] == null) { "same version restart" }
        e.shutdown(); inst.name = "0.9.0-beta.2"; e = mk()
        check(st(e)["updated_to"] == "0.9.0-beta.2") { "not told" }
        check(st(e)["updated_to"] == null) { "told twice" }
        e.shutdown(); e = mk(); check(st(e)["updated_to"] == null) { "told again after a restart" }
        check(e.state.get("beta_note_seen") == false) { "default must be false" }
        check(e.bridge.call("setSetting", """{"key":"beta_note_seen","value":true}""").contains("\"ok\":true") && e.state.get("beta_note_seen") == true)
        check(!e.state.set("beta_note_seen", "yes") && !e.state.set("beta_note_seen", 1L)) { "bad type accepted" }
        e.shutdown(); e = mk(); check(e.state.get("beta_note_seen") == true) { "not kept" }
        e.shutdown(); null
    }
    test("archive: youtubeId, goneKind and summarise read links, errors and the service's answer like the desktop") {
        for (u in listOf("https://www.youtube.com/watch?v=dQw4w9WgXcQ", "https://youtu.be/dQw4w9WgXcQ?t=5", "https://m.youtube.com/shorts/dQw4w9WgXcQ", "https://www.youtube.com/embed/dQw4w9WgXcQ", "https://www.youtube.com/live/dQw4w9WgXcQ", "https://music.youtube.com/watch?list=x&v=dQw4w9WgXcQ"))
            check(ArchiveLookup.youtubeId(u) == "dQw4w9WgXcQ") { "id of $u" }
        for (u in listOf("https://vimeo.com/dQw4w9WgXcQ", "https://www.youtube.com/watch?v=short", "https://www.youtube.com/watch?v=dQw4w9WgXcQxx", "https://evil.com/youtu.be/dQw4w9WgXcQ", "", "ftp://youtu.be/dQw4w9WgXcQ"))
            check(ArchiveLookup.youtubeId(u) == "") { "accepted $u" }
        check(ArchiveLookup.goneKind("ERROR: [youtube] x: Private video. Sign in to confirm your age") == "") { "a restriction must not count" }
        check(ArchiveLookup.goneKind("ERROR: [youtube] x: This video is private") == "private" && ArchiveLookup.goneKind("Video unavailable") == "removed")
        check(ArchiveLookup.goneKind("The uploader's account associated with this video has been terminated") == "terminated" || ArchiveLookup.goneKind("This video is no longer available because the YouTube account associated with this video has been terminated.") == "terminated")
        for (t in listOf("The uploader has not made this video available in your country", "Video unavailable. This video contains content from X, who has blocked it", "Sign in to confirm you're not a bot", "HTTP Error 429", "Premieres in 3 hours", "members-only content", "age-restricted", "", "something else")) check(ArchiveLookup.goneKind(t) == "") { "gone: $t" }
        val answer = """{"status":"ok","keys":[
          {"name":"Wayback Machine","archived":true,"available":[{"url":"https://web.archive.org/x","title":"T","note":"n"},{"url":"javascript:alert(1)","title":"bad"}],"comments":true,"lastupdated":"2020"},
          {"name":"Filmot","archived":true,"metaonly":true,"available":[]},
          {"name":"GhostArchive","archived":false,"error":"TimeoutError","available":[]},
          {"name":"Odysee","archived":false,"available":[]}, 7]}"""
        val r = ArchiveLookup.summarise("dQw4w9WgXcQ", Json.parse(answer))
        check(r["state"] == "copy" && r["copies"] == 1L && r["nothing"] == 1L && r["errors"] == 1L) { "$r" }
        val sv = r["services"] as List<*>; check(sv.size == 2) { "$r" }
        val first = sv[0] as Map<*, *>; check(first["tags"] == listOf("Video copy", "Comments") && (first["links"] as List<*>).size == 1) { "link without http kept: $first" }
        check((sv[1] as Map<*, *>)["tags"] == listOf("Info only"))
        check(ArchiveLookup.summarise("x", Json.parse("""{"status":"ok","keys":[{"name":"F","archived":true,"metaonly":true}]}"""))["state"] == "info")
        check(ArchiveLookup.summarise("x", Json.parse("""{"status":"ok","keys":[{"name":"F","archived":false}]}"""))["state"] == "none")
        for ((what, j) in listOf("bad id" to """{"status":"bad_id"}""", "no keys" to """{"status":"ok"}""", "not an object" to "[1]")) {
            val msg = runCatching { ArchiveLookup.summarise("x", Json.parse(j)) }.exceptionOrNull()?.message
            check(msg != null && msg.isNotEmpty()) { "$what accepted" }
        }
        null
    }
    test("archive: lookup caches (30 days found, 1 day none), force refreshes, errors are plain and not kept, one request per gap, remember off writes nothing, cap 500") {
        val d = H.tmp(); val http = FakeHttpGet(); val now = java.util.concurrent.atomic.AtomicLong(1_800_000_000_000L); val slept = java.util.Collections.synchronizedList(ArrayList<Long>())
        val found = """{"status":"ok","keys":[{"name":"Wayback Machine","archived":true,"available":[{"url":"https://web.archive.org/x","title":"T"}]}]}"""
        val none = """{"status":"ok","keys":[{"name":"Odysee","archived":false}]}"""
        fun mk() = Engine(File(d, "data"), FakeDownloader(), FakeMerger(), FsStorage(File(d, "fs")), FakeRunner(), Options(retryDelayMs = 20, graceMs = 100, clock = now::get), archiveHttp = http, archiveSleep = { slept.add(it); now.addAndGet(it) })
        var e = mk(); val a = e.archiveLookup; e.state.set("archive_ask", false)
        fun call(id: String, force: Boolean = false) = Json.parse(e.bridge.call("archiveLookup", """{"video_id":"$id","force":$force}""")) as Map<*, *>
        http.body = found
        var r = call("aaaaaaaaaaa"); check(r["ok"] == true && (r["data"] as Map<*, *>)["cached"] == false && http.asked.size == 1 && http.asked[0].endsWith("/api/v5/aaaaaaaaaaa")) { "$r ${http.asked}" }
        r = call("aaaaaaaaaaa"); check((r["data"] as Map<*, *>)["cached"] == true && http.asked.size == 1) { "second call asked again" }
        now.addAndGet(29L * 24 * 3600 * 1000); call("aaaaaaaaaaa"); check(http.asked.size == 1) { "found answer expired early" }
        now.addAndGet(2L * 24 * 3600 * 1000); call("aaaaaaaaaaa"); check(http.asked.size == 2) { "found answer kept too long" }
        call("aaaaaaaaaaa", true); check(http.asked.size == 3) { "force did not ask" }
        http.body = none; call("bbbbbbbbbbb"); call("bbbbbbbbbbb"); check(http.asked.size == 4) { "none not cached" }
        now.addAndGet(25L * 3600 * 1000); call("bbbbbbbbbbb"); check(http.asked.size == 5) { "none answer kept more than a day" }
        check(slept.isNotEmpty() && slept.all { it in 1..1500 }) { "gap: $slept" }
        // errors: plain sentences, nothing kept
        val before = http.asked.size
        for ((st, text) in listOf(429 to "busy", 503 to "busy", 500 to "error (500)")) { http.status = st; val x = call("ccccccccccc"); check(x["ok"] == false && (x["error"] as String).contains(text)) { "$st: $x" } }
        http.status = 200; http.fail = true; check((call("ccccccccccc")["error"] as String).contains("Couldn't reach")); http.fail = false
        http.body = "<html>"; check((call("ccccccccccc")["error"] as String).contains("couldn't read")); http.body = """{"status":"bad_id"}"""; check((call("ccccccccccc")["error"] as String).contains("valid video ID"))
        http.body = found; check(call("ccccccccccc")["ok"] == true && http.asked.size == before + 7) { "an error was cached" }
        // saved over a restart; clear removes it and the file
        e.shutdown(); e = mk(); e.state.set("archive_ask", false); val n = http.asked.size
        check((Json.parse(e.bridge.call("archiveLookup", """{"video_id":"ccccccccccc"}""")) as Map<*, *>)["ok"] == true && http.asked.size == n) { "not kept over a restart" }
        check(File(d, "data/archive.json").isFile)
        e.bridge.call("archiveClear", ""); check(!File(d, "data/archive.json").exists()) { "file stays" }
        e.state.set("archive_remember", false); call("ddddddddddd"); check(!File(d, "data/archive.json").exists()) { "wrote with remember off" }
        // cap: 500 newest kept
        e.state.set("archive_remember", true); http.body = found
        for (i in 0 until 505) { now.addAndGet(1000); val id = "x" + i.toString().padStart(10, '0'); check(e.archiveLookup.lookup(id, "", false)["state"] == "copy") }
        val saved = ((Json.parse(File(d, "data/archive.json").readText()) as Map<*, *>)["items"] as Map<*, *>)
        check(saved.size == 500 && "x0000000504" in saved && "x0000000000" !in saved) { "cap: ${saved.size}" }
        e.shutdown(); null
    }
    test("archive: consent gate, off switch, only failed gone YouTube jobs, archiveOpen only for returned links, settings are booleans") {
        val d = H.tmp(); val http = FakeHttpGet(); val opened = java.util.Collections.synchronizedList(ArrayList<String>())
        http.body = """{"status":"ok","keys":[{"name":"Wayback Machine","archived":true,"available":[{"url":"https://web.archive.org/x","title":"T"}]}]}"""
        val dl = FakeDownloader()
        val e = Engine(File(d, "data"), dl, FakeMerger(), FsStorage(File(d, "fs")), FakeRunner(), Options(retryDelayMs = 20, graceMs = 100), archiveHttp = http, urls = object : UrlOpener { override fun open(url: String) = opened.add(url) }, archiveGapMs = 0)
        fun call(m: String, a: String = "{}") = e.bridge.call(m, a)
        check(e.state.get("archive_lookup") == true && e.state.get("archive_ask") == true && e.state.get("archive_remember") == true) { "defaults" }
        check(!e.state.set("archive_ask", "no") && !e.state.set("archive_lookup", 1L) && !e.state.set("archive_remember", "x")) { "bad type accepted" }
        // a failed job that is gone, one that failed for another reason, one that is not YouTube
        fun fail(url: String, msg: String): Int {
            val id = ((Json.parse(call("addJob", """{"url":"$url"}""")) as Map<*, *>)["data"] as Map<*, *>)["id"].let { (it as Number).toInt() }
            val j = e.queue.get(id)!!; j.state = JobState.FAILED; j.error = msg; j.errorDetail = msg; return id
        }
        val gone = fail("https://www.youtube.com/watch?v=aaaaaaaaaaa", "ERROR: [youtube] aaaaaaaaaaa: Video unavailable")
        val geo = fail("https://www.youtube.com/watch?v=bbbbbbbbbbb", "Video unavailable. The uploader has not made this video available in your country")
        val other = fail("https://vimeo.com/123456", "Video unavailable")
        val jobs = ((Json.parse(call("listJobs")) as Map<*, *>)["data"] as List<*>).associate { (it as Map<*, *>)["id"] to it }
        check((jobs[gone.toLong()] as Map<*, *>)["gone"] == "removed" && (jobs[geo.toLong()] as Map<*, *>)["gone"] == null && (jobs[other.toLong()] as Map<*, *>)["gone"] == null) { "gone flag: $jobs" }
        for (id in listOf(geo, other)) check(call("archiveLookup", """{"id":$id}""").contains("isn't a private or deleted YouTube video")) { "lookup for $id" }
        check(http.asked.isEmpty())
        // consent first, nothing sent before it
        check(call("archiveLookup", """{"id":$gone}""") == "{\"ok\":false,\"need_consent\":true}" && http.asked.isEmpty()) { "no consent gate" }
        check(call("archiveConsent") == """{"ok":true,"data":true}""" && e.state.get("archive_ask") == true)
        val r = Json.parse(call("archiveLookup", """{"id":$gone}""")) as Map<*, *>
        check(r["ok"] == true && (r["data"] as Map<*, *>)["kind"] == "removed" && http.asked.size == 1) { "$r" }
        // open: only what came back
        check(call("archiveOpen", """{"url":"https://web.archive.org/x"}""").contains("\"ok\":true") && opened == listOf("https://web.archive.org/x"))
        check(call("archiveOpen", """{"url":"https://evil.example/"}""").contains("didn't come from a lookup") && opened.size == 1)
        check(call("archiveSite").contains("\"ok\":true") && opened.last() == ArchiveLookup.SITE)
        // never ask again persists; the off switch beats everything
        val e2 = Engine(File(d, "data2"), FakeDownloader(), FakeMerger(), FsStorage(File(d, "fs2")), FakeRunner(), archiveHttp = http, archiveGapMs = 0)
        e2.bridge.call("archiveConsent", """{"never_ask":true}"""); check(e2.state.get("archive_ask") == false) { "never ask not saved" }
        check(e2.bridge.call("archiveLookup", """{"video_id":"ddddddddddd"}""").contains("\"ok\":true"))
        e2.state.set("archive_lookup", false); check(e2.bridge.call("archiveLookup", """{"video_id":"eeeeeeeeeee"}""").contains("turned off") && http.asked.size == 2)
        check(e2.bridge.call("archiveLookup", """{"video_id":"short"}""").contains("valid video ID"))
        e.shutdown(); e2.shutdown(); null
    }
    test("free space: a download that will not fit is stopped before it starts, with the plain text and no retry") {
        for (case in listOf("small" to false, "fits" to true, "unknown" to true)) {
            val d = H.tmp(); val fs = FsStorage(File(d, "fs")); fs.free = 500_000_000L   // 500 MB free
            val e = Engine(File(d, "data"), FakeDownloader(), FakeMerger(), fs, FakeRunner(), Options(retryDelayMs = 20, graceMs = 100)).also { it.start() }
            // 300 MB stream needs 2 x 300 + 100 = 700 MB: no. 100 MB needs 300 MB: yes. No size announced: never blocks.
            val q = when (case.first) { "small" -> "&size=300000000"; "fits" -> "&size=100000000"; else -> "" }
            val a = e.queue.add(url("space" + case.first) + q); e.queue.awaitIdle(5000); val j = e.queue.get(a)!!
            if (case.second) check(j.state == JobState.DONE) { "${case.first}: ${j.state} ${j.error}" }
            else {
                check(j.state == JobState.FAILED && j.attempts == 1 && j.error == ErrorText.NO_SPACE) { "${j.state} ${j.attempts} ${j.error}" }
                check(fs.visible().isEmpty() && fs.stagingRoot().listFiles().orEmpty().isEmpty()) { "leftovers" }
                check(e.log.since(0).any { it.text.contains("not enough free storage: needs about 700 MB, 500 MB free") }) { "log line missing" }
            }
            e.shutdown()
        }
        null
    }
    test("network: the old speed is cleared while waiting for the internet") {
        val n = Net(); n.dl.dropMidDownload = true
        val a = n.add("spd"); n.until(a) { it.phase == "waiting_network" }
        check(n.e.queue.get(a)!!.speed == "") { "speed kept: ${n.e.queue.get(a)!!.speed}" }
        n.e.shutdown(); null
    }
    test("log: survives a restart, rotates, seq keeps rising, clearLog empties it") {
        val d = H.tmp(); val dir = File(d, "log")
        val a = Log(dir = dir, maxFileBytes = 4_000)
        repeat(200) { a.add("line $it", "info", 1) }
        val files = dir.listFiles()!!.filter { it.name.endsWith(".jsonl") }
        check(files.size == 2 && files.all { it.length() < 4_300 }) { files.joinToString { "${it.name}=${it.length()}" } }
        File(dir, "log.0.jsonl").appendText("{\"seq\":999,\"ts")                       // a crash in the middle of a line
        val b = Log(dir = dir, maxFileBytes = 4_000)
        check(b.since(0).isNotEmpty() && b.since(0).last().text == "line 199" && b.lastSeq() == 200L) { "${b.lastSeq()}" }
        check(b.add("after") == 201L)
        check(Log(dir = dir, maxFileBytes = 4_000).since(200).single().text == "after") { "line after the broken one lost" }
        check(b.exportText().contains("line 199") && b.exportText().contains("after"))
        b.clear(); check(b.since(0).isEmpty() && dir.listFiles()!!.none { it.name.endsWith(".jsonl") })
        val c = Log(dir = dir); check(c.since(0).isEmpty() && c.add("new") == 202L) { "seq restarted: ${c.lastSeq()}" }
        d.deleteRecursively(); null
    }
    test("log: other links lose their query, signed media addresses are cut, long lines are cut") {
        val own = "https://www.youtube.com/watch?v=abc"
        check(Log.redact("#1 queued: $own", own) == "#1 queued: $own")
        check(Log.redact("see https://example.com/p?token=SECRET#x now", own) == "see https://example.com/p?… now") { Log.redact("see https://example.com/p?token=SECRET#x now", own) }
        for (m in listOf("https://rr1---sn.googlevideo.com/videoplayback?expire=1&sig=SECRET", "https://cdn.example/v/sig/SECRET/x.mp4")) {
            val r = Log.redact("ERROR: $m failed", m); check(!r.contains("SECRET") && r.endsWith("failed")) { r }
        }
        for ((raw, want) in listOf("https://youtu.be/abc?is=TRACK" to "https://youtu.be/abc", "https://www.youtube.com/watch?v=abc&si=T&list=P&feature=share&utm_source=x#t" to "https://www.youtube.com/watch?v=abc&list=P#t",
                "https://example.com/a?id=1&isbn=2" to "https://example.com/a?id=1&isbn=2"))
            check(Log.redact("#1 queued: $raw", raw) == "#1 queued: $want") { Log.redact("#1 queued: $raw", raw) }
        check(Log.redact("see https://youtu.be/abc?si=T.", "https://youtu.be/abc?si=T") == "see https://youtu.be/abc.")
        val l = Log(); l.add("x".repeat(2000)); check(l.since(0).single().text.length == 500); null
    }
    test("errors: raw tool text becomes a plain sentence") {
        val cases = listOf("ERROR: [Errno 28] No space left on device" to ErrorText.NO_SPACE, "ERROR: Sign in to confirm your age" to "This video is age-restricted.",
            "ERROR: Private video" to "This video is private or members-only.", "ERROR: The uploader has not made this video available in your country" to "This video is not available in your country.",
            "ERROR: Video unavailable" to "This video is unavailable or was removed.", "ERROR: [youtube] x: This video is unavailable" to "This video is unavailable or was removed.", "HTTP 403 Forbidden (retrying)" to "The site refused the link for now. Try again later.",
            "ERROR: HTTP Error 429: Too Many Requests" to "The site refused the link for now. Try again later.", "ERROR: Requested format is not available" to "That format is not available for this video.",
            "ERROR: Unsupported URL: https://x" to "That link is not a video.", "ERROR: The read operation timed out" to "The site took too long to answer.",
            "ERROR: [Errno 7] No address associated with hostname" to "The connection dropped while downloading.", "something odd" to ErrorText.UNKNOWN,
            "ERROR: [vimeo] 22439234: The web client only works when logged-in. Use --cookies, --username and --password, to provide account credentials" to ErrorText.NEEDS_SIGN_IN,
            "ERROR: [Bandcamp] x: Got client challenge webpage response with chrome-152:windows-10; please report this issue" to ErrorText.BLOCKED,
            "ERROR: [youtube] x: Sign in to confirm you're not a bot. Use --cookies-from-browser or --cookies for the authentication" to "This video needs you to sign in.")
        for ((raw, want) in cases) check(ErrorText.plain(raw) == want) { "$raw -> ${ErrorText.plain(raw)}" }
        null
    }
    test("log: progress becomes speed and four milestones, events are kept, card error is plain") {
        val d = H.tmp()
        val noisy = object : Downloader {
            val inner = FakeDownloader()
            override fun info(url: String, cancel: CancelToken, beat: () -> Unit, cookies: File?) = inner.info(url, cancel, beat, cookies)
            override fun download(req: DlRequest, log: (String) -> Unit, cancel: CancelToken): DlResult {
                if (req.url.contains("bad")) throw PortError("downloader", "ERROR: Video unavailable https://x.example/a?k=SECRET", retryable = false)
                log("[info] x: Downloading 1 format(s): 137+140")
                log("format: 1080p mp4 (avc1 + mp4a), about 84 MB")
                log("[download] Destination: /data/x.f137.mp4")
                for (i in 0..1000) log("[download]  ${i / 10.0}% of ~ 10.00MiB at    1.81MiB/s ETA 00:01")
                log("[download] Destination: /data/x.f140.m4a")
                for (p in listOf("0.0", "25.0", "80.0", "100")) log("[download]  $p% of 1.00MiB at 9.00MiB/s ETA 00:00")      // jumps over 50
                log("[Merger] Merging formats into \"/data/x.mp4\"")
                log("Deleting original file /data/x.f140.m4a (pass -k to keep)")
                log("WARNING: something worth keeping")
                return inner.download(req, {}, cancel)
            }
        }
        val e = Engine(File(d, "data"), noisy, FakeMerger(), FsStorage(File(d, "fs")), FakeRunner(), Options(retryDelayMs = 20, graceMs = 100), logDir = File(d, "log"), about = "Yanky test").also { it.start() }
        val a = e.queue.add(url("noisy")); e.queue.awaitIdle(10_000)
        val b = e.queue.add(url("bad")); e.queue.awaitIdle(10_000)
        val all = e.log.since(0)
        check(all.first().kind == "system" && all.first().text == "App restarted. Yanky test") { all.first().text }
        check(all.size < 40 && all.none { it.text.contains("% of") }) { "${all.size} lines" }
        val marks = all.filter { it.job == a && it.kind == "download" }.map { it.text.substringAfter("downloading ") }
        check(marks == listOf("video 25%", "video 50%", "video 75%", "video 100%", "audio 25%", "audio 50%", "audio 75%", "audio 100%")) { "$marks" }
        check(all.none { it.text.contains("/data/") || it.text.contains("format(s)") }) { "path lines kept" }
        for (want in listOf("#$a queued", "#$a started, try 1 of 3", "#$a info ready in", "#$a format: 1080p", "#$a saved \"", "WARNING: something"))
            check(all.any { it.text.contains(want) }) { "missing $want in ${all.map { it.text }}" }
        val bad = e.queue.get(b)!!
        check(bad.error == "This video is unavailable or was removed." && bad.errorDetail!!.startsWith("downloader: ERROR") && !bad.errorDetail!!.contains("SECRET")) { "${bad.error} / ${bad.errorDetail}" }
        check(e.queue.list().first { (it["id"] as Long).toInt() == b }["error_detail"] != null && e.queue.list().first { (it["id"] as Long).toInt() == a }["speed"] == "")
        check(all.any { it.kind == "error" && it.text.contains("Video unavailable") } && all.none { it.text.contains("SECRET") })
        check(e.bridge.call("clearLog", "{}").contains("\"ok\":true") && e.log.since(0).isEmpty())
        check(e.bridge.call("shareLog", "{}").contains("\"ok\":false"))
        e.shutdown(); d.deleteRecursively(); null
    }
    test("prepared copy: built once, stale after an update, not while busy, failures not repeated") {
        val d = H.tmp(); val src = File(d, "yt-dlp").apply { writeText("v1") }; val dir = File(d, "fast")
        var builds = 0; var fail = false; var busy = true; val said = ArrayList<String>()
        val p = Precompiled(dir, src, "app1", { s, out -> builds++; if (fail) error("boom"); out.writeText("compiled " + s.readText()) })
        p.idle = { !busy }; p.log = { t, _ -> said.add(t) }
        check(p.current() == null && p.needed() && !p.buildIfNeeded() && builds == 0) { "built while busy" }
        busy = false
        check(p.buildIfNeeded() && p.current()!!.readText() == "compiled v1" && !p.buildIfNeeded() && builds == 1)
        val first = p.current()!!
        src.writeText("version two")                                    // an update
        check(p.current() == null && p.needed()) { "stale copy still in use" }
        busy = true; check(!p.buildIfNeeded() && first.isFile) { "old file removed while busy" }
        busy = false; check(p.buildIfNeeded() && p.current()!!.readText() == "compiled version two")
        check(!p.buildIfNeeded() && !first.exists() && dir.listFiles()!!.size == 2) { dir.list()!!.joinToString() }
        check(Precompiled(dir, src, "app2", { _, _ -> }).current() == null) { "kept across an app update" }
        p.markBad("crash"); check(p.current() == null && !p.needed() && !p.buildIfNeeded() && builds == 2) { "rebuilt a bad copy" }
        src.writeText("three, longer still"); fail = true
        check(!p.buildIfNeeded() && p.current() == null && !p.needed() && builds == 3 && said.last().contains("boom")) { said.joinToString() }
        check(!p.buildIfNeeded() && builds == 3) { "failure repeated" }
        fail = false; src.writeText("four"); check(p.buildIfNeeded() && p.current() != null)
        val during = Precompiled(File(d, "other"), src, "app1", { _, out -> out.writeText("x"); src.writeText("changed while building") })
        check(!during.buildIfNeeded() && during.current() == null && during.needed()) { "published a copy of the old file" }
        d.deleteRecursively(); null
    }
    test("prepared copy: an update triggers a rebuild, and a queue with work is not idle") {
        val d = H.tmp(); val src = File(d, "yt-dlp").apply { writeText("v1") }
        val p = Precompiled(File(d, "fast"), src, "app1", { s, out -> out.writeText(s.readText()) })
        val e = Env(); check(e.q.isIdle()); e.q.add(url("busy", "hang")); Thread.sleep(100); check(!e.q.isIdle()) { "running job counted as idle" }; e.cleanup()
        p.idle = { true }; val t = p.start(firstMs = 10, busyMs = 20, restMs = 60_000)
        repeat(200) { if (p.current() == null) Thread.sleep(10) }; check(p.current() != null) { "not built at start" }
        src.writeText("version two"); p.poke()
        repeat(200) { if (p.current() == null) Thread.sleep(10) }; check(p.current()?.readText() == "version two") { "not rebuilt after the poke" }
        t.interrupt(); d.deleteRecursively(); null
    }
    test("notification text: plain when idle or paused, one bar value, averages, preparing/converting/waiting words, titles only") {
        fun j(state: String, phase: String = "", progress: Double = 0.0, title: String? = null, speed: String = "") =
            mapOf<String, Any?>("state" to state, "phase" to phase, "progress" to progress, "title" to title, "speed" to speed, "url" to "https://example.com/secret?x=1")
        val P = ProgressNote.PLAIN
        check(ProgressNote.of(emptyList(), false) == P && ProgressNote.of(listOf(j("QUEUED"), j("DONE")), false) == P) { "idle should be plain" }
        check(ProgressNote.of(listOf(j("RUNNING", "download", 40.0, "A")), true) == P) { "paused should be plain" }
        val one = ProgressNote.of(listOf(j("RUNNING", "download", 42.4, "My clip", "1.81MiB/s")), false)
        check(one == NoteView("Yanky: downloading", "My clip \u00b7 1.81MiB/s", 42, true)) { "one: $one" }
        check(ProgressNote.of(listOf(j("RUNNING", "download", 10.0, "A", "")), false).text == "A") { "no speed yet: no separator" }
        val three = ProgressNote.of(listOf(j("RUNNING", "download", 20.0, "A", "1MiB/s"), j("RUNNING", "download", 61.0, "B", "2MiB/s"), j("QUEUED")), false)
        check(three.title == "Yanky: downloading 2 of 3" && three.percent == 40 && three.text.startsWith("A") && three.bar) { "three: $three" }
        check(ProgressNote.of(listOf(j("RUNNING", "info", 0.0, null)), false) == NoteView("Yanky: downloading", "Preparing\u2026", null, true)) { "preparing" }
        check(ProgressNote.of(listOf(j("RUNNING", "converting")), false).text == "Converting\u2026" && ProgressNote.of(listOf(j("RUNNING", "merge")), false).text == "Finishing\u2026") { "converting/finishing" }
        check(ProgressNote.of(listOf(j("RUNNING", "download", 50.0, "A"), j("RUNNING", "info")), false).percent == 50) { "a preparing job does not drag the average down" }
        val wait = ProgressNote.of(listOf(j("RUNNING", "waiting_network", 30.0, "A")), false)
        check(wait.text == "Waiting for the internet\u2026" && !wait.bar && wait.percent == null) { "waiting: $wait" }
        val bad = ProgressNote.of(listOf(j("RUNNING", "download", 250.0, null), j("RUNNING", "download", -5.0, "x".repeat(200))), false)
        check(bad.percent == 50 && bad.text.length <= 62 + 0 && !bad.text.contains("http") && !bad.title.contains("http")) { "bad input: $bad" }
        val noTitle = ProgressNote.of(listOf(j("RUNNING", "download", 5.0, null)), false)
        check(noTitle.text == "Downloading\u2026") { "no title must not show the link: $noTitle" }
        "ok"
    }
    test("player cache: newest three kept, an update starts empty, plugin lines become log lines") {
        val d = H.tmp(); val src = File(d, "yt-dlp").apply { writeText("v1") }; val pc = PlayerCache(File(d, "cache"), src)
        val first = pc.dir(); val sec = File(first, "challenge-solver").apply { mkdirs() }
        for (i in 1..5) File(sec, "player,3A$i.json").apply { writeText("x"); setLastModified(1_000_000_000_000L + i * 10_000) }
        File(sec, "lib.json").writeText("x")
        pc.tidy(); check(sec.list()!!.sorted() == listOf("lib.json", "player,3A3.json", "player,3A4.json", "player,3A5.json")) { sec.list()!!.joinToString() }
        src.writeText("version two"); check(pc.dir() != first)
        pc.tidy(); check(!first.exists()) { "old version's cache kept" }
        pc.clear(); check(!File(d, "cache").exists())
        check(PlayerCache.note("[youtube] [jsc:quickjs] YankyPlayerCache hit 1ba5f3ca") == "Player cache: hit (1ba5f3ca)")
        check(PlayerCache.note("YankyPlayerCache miss bf5d5f5bXYZ") == "Player cache: miss (bf5d5f5b, first time for this player, slower)")
        check(PlayerCache.note("YankyPlayerCache unreadable")!!.contains("solving again") && PlayerCache.note("[info] something else") == null)
        val noted = object : Downloader {
            val inner = FakeDownloader()
            override fun info(url: String, cancel: CancelToken, beat: () -> Unit, cookies: File?) = inner.info(url, cancel, beat, cookies).let { MediaInfo(it.id, it.title, note = "Player cache: hit (abc)") }
            override fun download(req: DlRequest, log: (String) -> Unit, cancel: CancelToken): DlResult {
                log("[youtube] [jsc:quickjs] YankyPlayerCache miss 1ba5f3ca"); log("[FixupM4a] Correcting container of \"/data/x.m4a\""); return inner.download(req, {}, cancel)
            }
        }
        val e = Engine(File(d, "data"), noted, FakeMerger(), FsStorage(File(d, "fs")), FakeRunner(), Options(graceMs = 100)).also { it.start() }
        val a = e.queue.add(url("noted")); e.queue.awaitIdle(5000)
        val t = e.log.since(0).map { it.text }
        check("#$a Player cache: hit (abc)" in t && "#$a Player cache: miss (1ba5f3ca, first time for this player, slower)" in t && t.none { "Fixup" in it || "Yanky" in it }) { "$t" }
        e.shutdown(); d.deleteRecursively(); null
    }
    class Saving(saveMs: Long, capMs: Long = 600_000, val fails: Boolean = false) {
        val d = H.tmp(); val fs = FsStorage(File(d, "fs")); @Volatile var saving = false
        val e = Engine(File(d, "data"), FakeDownloader(), FakeMerger(), fs, FakeRunner(), Options(retryDelayMs = 20, graceMs = 100, stallCheckMs = 20, saveCapMs = capMs))
        init { fs.failPublish = { saving = true; Thread.sleep(saveMs); fails }; e.state.set("concurrency", 1L); e.state.set("stall_ms", 200L); e.start() }
        fun add(id: String) = e.queue.add(url(id))
        fun waitSaving() { repeat(500) { if (!saving) Thread.sleep(5) }; check(saving) { "never started saving" } }
        fun job(id: Int) = e.queue.get(id)!!
        fun done() { e.shutdown(); d.deleteRecursively() }
    }
    test("save: a pause during a slow save lets it finish, then pauses, and nothing is saved twice") {
        val s = Saving(700); val a = s.add("p1"); val b = s.add("p2"); s.waitSaving(); s.e.queue.pauseForTimeout()
        repeat(300) { if (s.job(a).state == JobState.RUNNING) Thread.sleep(10) }
        check(s.job(a).state == JobState.DONE && s.job(b).state == JobState.QUEUED) { "${s.job(a).state} ${s.job(b).state}" }
        s.e.queue.resume(); check(s.e.queue.awaitIdle(10_000)); Thread.sleep(300)
        check(s.job(b).state == JobState.DONE && s.fs.publishes.get() == 2L && s.fs.visible().size == 2) { "publishes=${s.fs.publishes.get()} files=${s.fs.visible().size}" }
        s.done(); null
    }
    test("save: a cancel during a slow save ends DONE with one file and a plain log line; a stall limit does not cut it") {
        val s = Saving(700); val a = s.add("c1"); s.waitSaving(); check(s.e.queue.cancel(a))
        check(s.e.queue.awaitIdle(10_000)); Thread.sleep(300)
        check(s.job(a).state == JobState.DONE && s.fs.publishes.get() == 1L && s.fs.visible().size == 1) { "${s.job(a).state} ${s.fs.publishes.get()}" }
        check(s.e.log.since(0).any { it.text == "#$a Cancel arrived too late, the file was already being saved" })
        val t = s.add("c2"); s.waitSaving(); check(s.e.queue.awaitIdle(10_000) && s.job(t).state == JobState.DONE) { "slow save without cancel: ${s.job(t).state} ${s.job(t).error}" }
        s.done(); null
    }
    test("save: a save that fails after a cancel leaves the job canceled, not retried") {
        val s = Saving(500, fails = true); val a = s.add("f1"); s.waitSaving(); s.e.queue.cancel(a)
        check(s.e.queue.awaitIdle(10_000)); Thread.sleep(200)
        check(s.job(a).state == JobState.CANCELED && s.job(a).attempts == 1 && s.fs.visible().isEmpty()) { "${s.job(a).state} ${s.job(a).attempts}" }
        s.done(); null
    }
    test("save: a save that never answers fails the job after the cap, without trying again") {
        val s = Saving(3_000, capMs = 300); val a = s.add("s1"); check(s.e.queue.awaitIdle(10_000))
        check(s.job(a).state == JobState.FAILED && s.job(a).attempts == 1 && s.job(a).error == ErrorText.SAVE_STUCK) { "${s.job(a).state} ${s.job(a).attempts} ${s.job(a).error}" }
        s.done(); null
    }
    test("save: shutdown waits for a save in progress") {
        val s = Saving(3_600); val a = s.add("q1"); s.waitSaving(); s.e.shutdown()
        check(s.fs.publishes.get() == 1L && s.job(a).state == JobState.DONE) { "publishes=${s.fs.publishes.get()} ${s.job(a).state}" }
        s.d.deleteRecursively(); null
    }
    test("late writes from an abandoned adapter are swept and never published") {
        val e = Env(); e.q.add(url("st1", "stray", extra = "&ms=1")); e.q.awaitIdle(5000); Thread.sleep(600)
        e.q.add(url("st2")); e.q.awaitIdle(5000)
        check(stagingLeft(e.storage) == 0) { "stray file survived: ${e.storage.stagingRoot().listFiles()?.toList()}" }
        check(e.storage.visible().none { it.name.contains("late") }); e.cleanup(); null
    }
    test("throughput: state writes with a 500-job queue stay cheap") {
        val e = Env(concurrency = 1); e.q.pauseForTimeout()
        val t0 = System.nanoTime(); repeat(500) { e.q.add(url("big$it")) }; val ms = (System.nanoTime() - t0) / 1_000_000
        val size = File(e.dir, "data/jobs.json").length()
        e.cleanup(); "500 adds (each persists the whole list with fsync): ${ms}ms total, ${ms / 500.0}ms each, jobs.json=${size / 1024}KB"
    }
}

// ----------------------------------------------------------------------------------------------------------------------------- crash (kill -9)

fun crashChild(dir: File, n: Int) {
    val opt = Options(retryDelayMs = 10, graceMs = 100, keepFinished = 5000)
    val e = Engine(File(dir, "data"), FakeDownloader(), FakeMerger(), FsStorage(File(dir, "fs")), FakeRunner(), opt)
    val have = e.queue.list().map { it["url"] as String }.toSet()
    e.state.set("concurrency", 4L)
    for (i in 0 until n) { val u = url("c$i", if (i % 10 == 0) "fail" else "ok", "Crash title $i", "&ms=40"); if (u !in have) e.queue.add(u) }
    e.start(); e.queue.awaitIdle(120_000); e.shutdown()
}

fun crashTest(cp: String) {
    test("kill -9 the whole engine 30 times mid-run; every job still ends correct, exactly once, with no partial files") {
        val d = H.tmp(); val n = 600; val r = Random(5); var kills = 0
        fun child() = ProcessBuilder("java", "-cp", cp, "yanky.engine.TestsKt", "crashchild", d.path, n.toString()).redirectErrorStream(true).redirectOutput(File(d, "child.log")).start()
        repeat(30) {
            val p = child(); Thread.sleep(350L + r.nextInt(1500)); if (p.isAlive) { p.destroyForcibly(); kills++ }; p.waitFor()
        }
        val fin = child(); check(fin.waitFor(150, java.util.concurrent.TimeUnit.SECONDS)) { "final run did not finish" }; check(fin.exitValue() == 0) { "final run exit ${fin.exitValue()}: " + File(d, "child.log").readText().takeLast(500) }
        val jobs = State(File(d, "data")).loadJobs()
        check(jobs.size == n) { "jobs=${jobs.size}" }
        check(jobs.map { it["id"] }.toSet().size == n) { "duplicate job ids" }
        val bad = jobs.filter { j -> val i = (j["url"] as String).substringAfter("id=c").substringBefore('&').toInt(); j["state"] != (if (i % 10 == 0) "FAILED" else "DONE") }
        check(bad.isEmpty()) { "${bad.size} wrong end states, e.g. ${bad.take(2)}" }
        val fs = FsStorage(File(d, "fs")); val okN = jobs.count { it["state"] == "DONE" }
        val names = fs.visible().map { it.name }
        check(names.size == okN) { "visible files ${names.size} != done jobs $okN; dupes: ${names.filter { it.contains(" (") }.take(5)}" }
        check(names.none { Regex(" \\(\\d+\\)\\.").containsMatchIn(it) }) { "a duplicate copy was published" }
        check(hiddenLeft(fs) == 0) { "pending files left" }
        check(stagingLeft(fs) == 0) { "staging left" }
        val arch = File(d, "data/archive.txt").readLines().filter { it.isNotBlank() }; check(arch.size == arch.toSet().size) { "archive duplicates" }
        d.deleteRecursively(); "kills=$kills jobs=$n done=$okN"
    }
}

// ----------------------------------------------------------------------------------------------------------------------------- real adapters

fun realTests(port: Int) {
    val base = "http://127.0.0.1:$port"
    val dlMk = { YtDlpProcessDownloader() }
    downloaderContract("yt-dlp process", dlMk, "$base/clip.mp4", "$base/missing.mp4", "$base/slow.mp4", "$base/hang")
    mergerContract("ffmpeg process", { FfmpegProcessMerger() }, { d -> File("/tmp/media/v.mp4").copyTo(File(d, "v.mp4")) to File("/tmp/media/a.m4a").copyTo(File(d, "a.m4a")) },
        { v -> v.writeBytes(ByteArray(4000) { (it * 7).toByte() }) })
    test("end to end with the real yt-dlp, real ffmpeg and real filesystem: download, cancel, 404, hang, merge") {
        class Dual(val real: Downloader) : Downloader {
            override fun info(url: String, cancel: CancelToken, beat: () -> Unit, cookies: File?) = if (url.contains("/dual")) MediaInfo("dual", "Dual stream") else real.info(url, cancel, beat)
            override fun download(req: DlRequest, log: (String) -> Unit, cancel: CancelToken): DlResult {
                if (!url_is_dual(req.url)) return real.download(req, log, cancel)
                val v = real.download(req.copy(url = "$base/v.mp4", outDir = File(req.outDir, "v")), log, cancel)
                val a = real.download(req.copy(url = "$base/a.m4a", outDir = File(req.outDir, "a")), log, cancel)
                return DlResult("dual", "Dual stream", "mp4", v.video, a.video)
            }
            fun url_is_dual(u: String) = u.contains("/dual")
        }
        val d = H.tmp(); val storage = FsStorage(File(d, "fs"))
        val e = Engine(File(d, "data"), Dual(YtDlpProcessDownloader()), FfmpegProcessMerger(), storage, FakeRunner(), Options(retryDelayMs = 50, graceMs = 1500, keepFinished = 100))
        e.state.set("max_attempts", 1L); e.state.set("stall_ms", 2500L); e.start()
        val good = e.queue.add("$base/clip.mp4"); val dual = e.queue.add("$base/dual"); val nf = e.queue.add("$base/missing.mp4"); val hang = e.queue.add("$base/hang"); val slow = e.queue.add("$base/slow.mp4")
        Thread.sleep(1500); val t0 = System.currentTimeMillis(); e.queue.cancel(slow)
        check(e.queue.awaitIdle(60_000)) { "not idle ${e.queue.list().map { it["state"] }}" }
        val st = e.queue.list().associate { (it["id"] as Long).toInt() to (it["state"] as String) }
        check(st[good] == "DONE" && st[dual] == "DONE") { "$st ${e.queue.get(good)?.error} ${e.queue.get(dual)?.error}" }
        check(st[nf] == "FAILED") { "404 -> ${st[nf]}" }; check(st[hang] == "FAILED" && e.queue.get(hang)!!.error!!.contains("no progress")) { "hang -> ${st[hang]} ${e.queue.get(hang)?.error}" }
        check(st[slow] == "CANCELED") { "slow -> ${st[slow]} ${e.queue.get(slow)?.error}" }
        val files = storage.visible(); check(files.size == 2) { files.map { it.name }.toString() }
        for (f in files) { val p = ProcessBuilder("ffprobe", "-v", "error", "-show_entries", "stream=codec_type", "-of", "csv=p=0", f.path).redirectErrorStream(true).start(); val o = p.inputStream.bufferedReader().readText(); p.waitFor(); check(p.exitValue() == 0) { "${f.name} not playable: $o" } }
        val merged = files.first { it.name.startsWith("Dual") }
        val pr = ProcessBuilder("ffprobe", "-v", "error", "-show_entries", "stream=codec_type", "-of", "csv=p=0", merged.path).start(); val kinds = pr.inputStream.bufferedReader().readText().lines().filter { it.isNotBlank() }.toSet(); pr.waitFor()
        check(kinds == setOf("video", "audio")) { "merged file streams: $kinds" }
        check(stagingLeft(storage) == 0) { "staging left" }
        val left = ProcessBuilder("pgrep", "-f", "yt_dlp.*127.0.0.1:$port").start().inputStream.bufferedReader().readText().trim()
        check(left.isEmpty()) { "orphan yt-dlp processes: $left" }
        e.shutdown(); d.deleteRecursively(); "cancel+settle ${System.currentTimeMillis() - t0}ms, merged streams=$kinds"
    }
}

/** Repro helper for the flaky pause/resume stress test: same scenario, looped, and it prints why a job FAILED. Run: :testkit:run --args="pauserepro 40" */
fun pauseRepro(runs: Int) {
    var bad = 0
    for (r in 1..runs) {
        val e = Env(concurrency = 4); val n = 300; repeat(n) { e.q.add(url("t$it", extra = "&ms=4")) }
        var cycles = 0; val t0 = System.currentTimeMillis()
        while (cycles < 60 && System.currentTimeMillis() - t0 < 60_000) {
            Thread.sleep(40); e.runner.fireTimeout(); cycles++
            Thread.sleep(30); e.q.resume()
        }
        val idle = e.q.awaitIdle(90_000)
        val failed = e.q.list().filter { it["state"] == "FAILED" }
        val retried = e.q.list().count { (it["attempts"] as Long) > 1 }
        if (failed.isEmpty() && idle) { println("run $r ok  states=${e.states()} jobsWithAttempts>1=$retried abandoned=${e.q.abandoned.get()}") }
        else {
            bad++
            println("run $r BAD idle=$idle states=${e.states()} abandoned=${e.q.abandoned.get()} jobsWithAttempts>1=$retried")
            for (f in failed) {
                println("   FAILED job: $f")
                val id = (f["id"] as Number).toInt()
                e.engine.log.since(0).filter { it.job == id }.forEach { println("      log[${it.seq}] ${it.kind}: ${it.text.take(200)}") }
            }
        }
        e.cleanup()
    }
    println("pauserepro: $bad/$runs runs had a failure")
}

// ----------------------------------------------------------------------------------------------------------------------------- playlists

fun playlistTests() {
    fun rows(vararg ids: String) = ids.map { PlaylistRow(it, if (it.startsWith("gone")) null else "Song $it", 100L) }
    class P(val rowsIn: List<PlaylistRow>, hook: CrashHook? = null, signedIn: Boolean = false) {
        val d = H.tmp(); val fs = FsStorage(File(d, "fs")); val src = FakePlaylists().also { it.rows = rowsIn }
        val store = FakeCookieStore(File(d, "ck")).also { if (signedIn) it.signIn() }
        val e = Engine(File(d, "data"), FakeDownloader(), FakeMerger(), fs, FakeRunner(), Options(retryDelayMs = 20, graceMs = 100, keepFinished = 5000), hook,
            cookies = store, playlistSource = src).also { it.state.set("concurrency", 3L); it.start() }
        fun call(m: String, a: String = "{}") = e.bridge.call(m, a)
        fun data(m: String, a: String = "{}"): Map<*, *> { val r = Json.parse(call(m, a)) as Map<*, *>; check(r["ok"] == true) { "$m failed: $r" }; return r["data"] as Map<*, *> }
        fun err(m: String, a: String = "{}"): String { val r = Json.parse(call(m, a)) as Map<*, *>; check(r["ok"] == false) { "$m should fail: $r" }; return r["error"] as String }
        fun open(id: String = "PLabcdef123456"): Map<*, *> {
            data("startPlaylist", """{"url":"https://www.youtube.com/playlist?list=$id"}""")
            repeat(500) { if (data("getPlaylist")["state"] == "loading") Thread.sleep(10) }
            return data("getPlaylist")
        }
        fun done() { e.shutdown(); d.deleteRecursively() }
    }
    test("links: playlist ids, Mix, video ids, and what stays a single video") {
        check(Links.playlistId("https://www.youtube.com/playlist?list=PLabc123") == "PLabc123")
        check(Links.playlistId("https://www.youtube.com/watch?list=PLabc123") == "PLabc123")
        check(Links.playlistId("https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=PLabc123") == null)
        check(Links.playlistId("https://youtu.be/dQw4w9WgXcQ?list=PLabc123") == null)
        check(Links.playlistId("https://example.com/playlist?list=PLabc123") == null)
        check(Links.refusal("https://www.youtube.com/playlist?list=RDabc123") == Links.MIX)
        check(Links.refusal("https://www.youtube.com/playlist?list=PLabc123") == Links.PLAYLIST)
        check(Links.refusal("https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=RDdQw4w9WgXcQ") == null)
        check(Links.playlistRefusal("https://www.youtube.com/playlist?list=RDabc123") == Links.MIX)
        check(Links.playlistRefusal("https://www.youtube.com/@someone") == Links.CHANNEL)
        check(Links.playlistRefusal("https://www.youtube.com/watch?v=dQw4w9WgXcQ") == Links.NOT_PLAYLIST)
        check(Links.videoId("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=5") == "dQw4w9WgXcQ")
        check(Links.videoId("https://youtu.be/dQw4w9WgXcQ?si=x") == "dQw4w9WgXcQ")
        check(Links.videoId("https://www.youtube.com/shorts/dQw4w9WgXcQ") == "dQw4w9WgXcQ")
        check(Links.videoId("https://example.com/watch?v=dQw4w9WgXcQ") == null); null
    }
    test("folders: clean names, same playlist same folder, a second playlist with the same name gets (id), kept across restarts") {
        check(Naming.safeFolder("A/B:C*?") == "A_B_C__" && Naming.safeFolder("  ...  ") == "Playlist" && Naming.safeFolder(null) == "Playlist" && Naming.safeFolder("CON") == "_CON")
        check(Naming.safeFolder("x".repeat(500)).toByteArray().size <= 80 && Naming.safeFolder("日本語".repeat(40)).toByteArray().size <= 80)
        val d = H.tmp(); val f = Folders(d)
        val a = f.assign("PLaaaaaa111", "Road trip"); val b = f.assign("PLbbbbbb222", "road trip"); val a2 = f.assign("PLaaaaaa111", "Renamed since")
        check(a == "Road trip" && b == "road trip (PLbbbb)" && a2 == a) { "$a | $b | $a2" }
        val g = Folders(d); check(g.assign("PLbbbbbb222", "x") == b && g.peek("PLcccccc333", "Road trip") == "Road trip (PLcccc)") { "after restart" }
        d.deleteRecursively(); null
    }
    test("playlist: rows arrive, unavailable ones are marked, the title and folder are known") {
        val p = P(rows("a1", "a2", "gone1", "a3")); val r = p.open()
        check(r["state"] == "ready" && r["title"] == "My Playlist" && r["count"] == 4L && r["loaded"] == 4L && r["playlist_id"] == "PLabcdef123456") { "$r" }
        check(r["folder"] == "My Playlist" && r["path"] == "Downloads / Yanky / My Playlist") { "$r" }
        val rs = (r["rows"] as List<*>).map { it as Map<*, *> }
        check(rs.map { it["id"] } == listOf("a1", "a2", "gone1", "a3") && rs.map { it["available"] } == listOf(true, true, false, true)) { "$rs" }
        check(rs[0]["thumb"] == "https://i.ytimg.com/vi/a1/default.jpg" && rs[2]["title"] == null && rs.none { it.containsKey("have") })
        check((p.data("getPlaylist", """{"from":3}""")["rows"] as List<*>).size == 1)
        check(p.src.calls == listOf("https://www.youtube.com/playlist?list=PLabcdef123456") && p.src.cookieSeen == listOf("none"))
        p.done(); null
    }
    test("playlist: adding saves the queue once, puts the files in the playlist folder, skips what is gone, and a second add is skipped as downloaded") {
        var saves = 0; val hook = CrashHook { if (it == "renamed") saves++ }
        val p = P(rows("b1", "b2", "gone2", "b3"), hook); p.open()
        val before = saves
        val r = p.data("addPlaylist")
        check(saves == before + 1) { "queue saved ${saves - before} times for one add" }
        check(r["added"] == 3L && r["unavailable"] == 1L && (r["skipped"] as List<*>).isEmpty() && r["folder"] == "My Playlist") { "$r" }
        check(p.e.queue.awaitIdle(10_000))
        check(p.fs.visibleIn("My Playlist").size == 3 && p.fs.visible().none { it.isFile }) { "${p.fs.visibleIn("My Playlist")} ${p.fs.visible()}" }
        check(p.e.queue.list().all { it["folder"] == "My Playlist" && it["state"] == "DONE" })
        // the saved record knows where each one is, including after a restart
        val rs = (p.data("getPlaylist")["rows"] as List<*>).map { it as Map<*, *> }
        val h = rs[0]["have"] as Map<*, *>
        check(h["path"] == "Downloads / Yanky / My Playlist" && h["folder"] == "My Playlist" && h["title"] != null && rs[2]["have"] == null) { "$h" }
        val again = p.data("addPlaylist", """{"ids":["b1","b3","b2"]}""")
        check(again["added"] == 0L && (again["skipped"] as List<*>).size == 3 && ((again["skipped"] as List<*>)[0] as Map<*, *>)["where"] == "Downloads / Yanky / My Playlist") { "$again" }
        check(p.e.queue.list().size == 3)
        p.done(); null
    }
    test("playlist: with 'skip already downloaded' off, rows carry no 'have' and everything is added again") {
        val p = P(rows("c1", "c2")); p.open(); p.data("addPlaylist"); check(p.e.queue.awaitIdle(10_000))
        check(p.call("setSetting", """{"key":"skip_seen","value":false}""").contains("true"))
        val rs = (p.data("getPlaylist")["rows"] as List<*>).map { it as Map<*, *> }
        check(rs.none { it.containsKey("have") }) { "$rs" }
        val r = p.data("addPlaylist", """{"ids":["c1"]}""")
        check(r["added"] == 1L && (r["skipped"] as List<*>).isEmpty()); check(p.e.queue.awaitIdle(10_000))
        check(p.e.queue.list().size == 3 && p.fs.visibleIn("My Playlist").size == 3) { "${p.fs.visibleIn("My Playlist").map { it.name }}" }
        p.done(); null
    }
    test("playlist: chosen ids only, in list order, no duplicates; two playlists with one name use two folders") {
        val p = P(rows("d1", "d2", "d3", "d1")); p.open()
        val r = p.data("addPlaylist", """{"ids":["d3","d1","zzz"]}""")
        check(r["added"] == 2L) { "$r" }
        check(p.e.queue.list().map { (it["url"] as String).substringAfter("v=") } == listOf("d1", "d3")) { "${p.e.queue.list().map { it["url"] }}" }
        check(p.e.queue.awaitIdle(10_000))
        p.src.rows = rows("e1"); p.open("PLother000999"); p.data("addPlaylist"); check(p.e.queue.awaitIdle(10_000))
        check(p.fs.visibleIn("My Playlist (PLothe)").size == 1 && p.fs.visibleIn("My Playlist").size == 2) { "${p.fs.publicDir.list()?.toList()}" }
        p.done(); null
    }
    test("playlist: a single link already downloaded is not queued; the answer says what and where; old downloads without a record say the main folder") {
        val e = Env(); val u = url("s1", title = "Seen one")
        val first = e.engine.bridge.call("addJob", """{"url":"$u"}"""); check(first.contains("\"id\":1")) { first }
        check(e.q.awaitIdle(5000))
        val r = Json.parse(e.engine.bridge.call("addJob", """{"url":"$u"}""")) as Map<*, *>; val d = r["data"] as Map<*, *>
        check(d["skipped"] == true && d["title"] == "Seen one" && d["where"] == "Downloads / Yanky" && d["folder"] == null && e.q.list().size == 1) { "$r" }
        File(e.engine.dir, "archive.txt").appendText("url:http://old/x\n")                   // an old download: archive line, no record
        val e2 = Engine(e.engine.dir, FakeDownloader(), FakeMerger(), e.storage, FakeRunner(), e.opt)
        val old = (Json.parse(e2.bridge.call("addJob", """{"url":"http://old/x"}""")) as Map<*, *>)["data"] as Map<*, *>
        check(old["skipped"] == true && old["title"] == null && old["where"] == "Downloads / Yanky") { "$old" }
        e.engine.state.set("skip_seen", false)
        check((Json.parse(e.engine.bridge.call("addJob", """{"url":"$u"}""")) as Map<*, *>)["data"].toString().contains("id=")) { "off: should queue" }
        e2.shutdown(); e.cleanup(); null
    }
    test("playlist: a second link to the same video, found after the info step, ends as skipped with where") {
        val e = Env(1); e.q.add(url("same1", title = "One")); check(e.q.awaitIdle(5000))
        val b = e.q.add(url("same1", title = "One", extra = "&x=2")); check(e.q.awaitIdle(5000))
        val m = e.q.get(b)!!.toMap()
        check(m["state"] == "DONE" && m["skipped"] == true && m["where"] == "Downloads / Yanky") { "$m" }
        check(e.storage.visible().size == 1); e.cleanup(); null
    }
    test("playlist: errors are plain; signed out says sign in, signed in says could not open; the cookie copy is gone and never logged") {
        val p = P(rows("f1"))
        p.src.failWith = "The playlist does not exist."
        var r = p.open("PLprivate0001"); check(r["state"] == "failed" && r["error"] == Playlists.SIGN_IN) { "$r" }
        p.store.signIn(); r = p.open("PLprivate0001")
        check(r["state"] == "failed" && r["error"] == Playlists.COULD_NOT_OPEN) { "$r" }
        check(p.src.cookieSeen.last() == "jar1" && p.store.copies.all { !it.exists() }) { "${p.src.cookieSeen} copies left" }
        check(p.e.log.since(0).none { "jar1" in it.text }) { "cookie text in the log" }
        p.src.failWith = "something odd"; r = p.open("PLprivate0002"); check(r["error"] == Playlists.CANT_READ) { "$r" }
        p.src.failWith = "Unable to download webpage: [Errno 7] No address associated with hostname"; r = p.open("PLprivate0003"); check(r["error"] == "The connection dropped while downloading.") { "$r" }
        check(p.err("startPlaylist", """{"url":"https://www.youtube.com/playlist?list=RDmix123"}""") == Links.MIX)
        check(p.err("startPlaylist", """{"url":"https://www.youtube.com/watch?v=dQw4w9WgXcQ"}""") == Links.NOT_PLAYLIST)
        p.done(); null
    }
    test("playlist: rows come while it is still reading; a new start replaces the list; cancel clears it") {
        val p = P(rows("g1", "g2", "g3", "g4")); p.src.delayMs = 60
        p.data("startPlaylist", """{"url":"https://www.youtube.com/playlist?list=PLslow000001"}""")
        Thread.sleep(150); val early = p.data("getPlaylist")
        check(early["state"] == "loading" && (early["loaded"] as Long) in 1L..3L && early["count"] == 4L) { "$early" }
        p.src.rows = rows("h1"); p.src.delayMs = 0
        val r = p.open("PLsecond00002"); check(r["loaded"] == 1L && (r["rows"] as List<*>).size == 1) { "$r" }
        check(p.call("cancelPlaylist") == """{"ok":true,"data":true}""" && p.data("getPlaylist")["state"] == "none") { p.call("cancelPlaylist") }
        check(p.err("addPlaylist") == "Open a playlist first.")
        p.done(); null
    }
    test("queue revision: unchanged answers, bumps on add/finish/remove, not on progress; overview is small; plain listJobs still a list") {
        val e = Env(1); fun call(a: String) = (Json.parse(e.engine.bridge.call("listJobs", a)) as Map<*, *>)["data"]
        check(call("{}") is List<*>) { "plain listJobs must stay a list" }
        val first = call("""{"since":-1}""") as Map<*, *>; val r0 = first["rev"] as Long
        check(first["jobs"] is List<*> && (call("""{"since":$r0}""") as Map<*, *>).let { it["unchanged"] == true && it["rev"] == r0 && !it.containsKey("jobs") })
        val id = e.q.add(url("rv1", extra = "&ms=60"))
        check((call("""{"since":$r0}""") as Map<*, *>)["jobs"] is List<*>) { "add must change the revision" }
        repeat(400) { if (e.q.get(id)!!.phase != "download") Thread.sleep(5) }
        val a = e.q.rev(); Thread.sleep(150); val b = e.q.rev()
        val ov = call("""{"active":true}""") as Map<*, *>
        check(a == b && e.q.get(id)!!.state == JobState.RUNNING) { "progress changed the revision ($a -> $b) or job not running" }
        check((ov["counts"] as Map<*, *>)["running"] == 1L && (ov["running"] as List<*>).size == 1 && ov["rev"] == b) { "$ov" }
        check(e.q.awaitIdle(10_000)); val c = e.q.rev(); check(c > b) { "finishing must change the revision" }
        for (i in 1..30) e.q.add(url("rw$i")); check(e.q.awaitIdle(20_000))
        val ov2 = call("""{"active":true}""") as Map<*, *>
        check((ov2["counts"] as Map<*, *>)["done"] == 31L && (ov2["running"] as List<*>).isEmpty() && e.engine.bridge.call("listJobs", """{"active":true}""").length < 600) { "$ov2" }
        val d0 = e.q.rev(); e.q.remove(id); check(e.q.rev() > d0 && (call("""{"since":$d0}""") as Map<*, *>)["jobs"] is List<*>)
        e.cleanup(); null
    }
    test("playlist: 600 videos are queued in one save and listed; a restart keeps the folder") {
        var saves = 0; val hook = CrashHook { if (it == "renamed") saves++ }
        val ids = (1..600).map { "v$it" }.toTypedArray(); val p = P(rows(*ids), hook); p.e.state.set("concurrency", 1L)
        p.e.queue.pauseForTimeout(); p.open(); val before = saves; val t0 = System.currentTimeMillis()
        val r = p.data("addPlaylist"); check(r["added"] == 600L && saves == before + 1) { "added=${r["added"]} saves=${saves - before}" }
        val ms = System.currentTimeMillis() - t0
        val e2 = Engine(File(p.d, "data"), FakeDownloader(), FakeMerger(), p.fs, FakeRunner())
        check(e2.queue.list().size == 600 && e2.queue.list().all { it["folder"] == "My Playlist" }); e2.shutdown()
        p.done(); "600 queued in ${ms}ms"
    }
}

fun main(args: Array<String>) {
    if (args.firstOrNull() == "crashchild") { crashChild(File(args[1]), args[2].toInt()); exitProcess(0) }
    args.firstOrNull { it.startsWith("only:") }?.let { H.only = it.removePrefix("only:") }
    val which = args.firstOrNull { !it.startsWith("only:") } ?: "all"
    if (which == "pauserepro") { pauseRepro(args.getOrNull(1)?.toInt() ?: 30); exitProcess(0) }
    val cp = System.getProperty("java.class.path")
    val t0 = System.currentTimeMillis()
    if (which == "all" || which == "unit") unitTests()
    if (which == "all" || which == "unit" || which == "playlist") playlistTests()
    if (which == "all" || which == "contract") {
        downloaderContract("fake", { FakeDownloader() }, url("g1"), url("b1", "fail"), url("s1", "hang"), url("h1", "hang"))
        mergerContract("fake", { FakeMerger() }, { d -> File(d, "v").also { it.writeBytes("VID".toByteArray() + ByteArray(100)) } to File(d, "a").also { it.writeBytes("AUD".toByteArray() + ByteArray(50)) } }, { v -> v.writeBytes("BAD".toByteArray() + ByteArray(100)) })
        storageContract()
    }
    if (which == "all" || which == "stress") stressTests()
    if (which == "all" || which == "crash") crashTest(cp)
    if (which == "real") {   // Linux only: needs python3 + yt_dlp + ffmpeg + /tmp/media, so never part of "all"
        val port = 18_000 + Random().nextInt(2000)
        val srv = ProcessBuilder("python3", "testkit/tests/server.py", port.toString(), "/tmp/media").inheritIO().start(); Thread.sleep(800)
        try { realTests(port) } finally { srv.destroyForcibly() }
    }
    val fails = H.results.count { !it.second }
    println("\n==== ${H.results.size - fails}/${H.results.size} passed in ${(System.currentTimeMillis() - t0) / 1000}s ====")
    File("build").mkdirs(); File("build/results.json").writeText(Json.write(H.results.map { mapOf("test" to it.first, "pass" to it.second, "note" to it.third) }))
    exitProcess(if (fails == 0) 0 else 1)
}
