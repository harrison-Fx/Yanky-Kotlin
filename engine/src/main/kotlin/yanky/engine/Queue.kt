// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package yanky.engine

import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

enum class JobState { QUEUED, RUNNING, DONE, FAILED, CANCELED }

class Job(
    val id: Int, val url: String, val audioOnly: Boolean, val quality: String,
    val audioFormat: String = "original", val audioQuality: String = "standard",
) {
    @Volatile var state = JobState.QUEUED
    @Volatile var phase = ""
    @Volatile var progress = 0.0
    @Volatile var title: String? = null
    @Volatile var error: String? = null
    @Volatile var uri: String? = null
    @Volatile var finalName: String? = null      // chosen before publish; lets a restart tell "published" from "not yet"
    @Volatile var attempts = 0
    @Volatile var notBefore = 0L
    @Volatile var lastActivity = 0L
    @Volatile var cancel = CancelToken()
    @Volatile var countedAttempt = false
    @Volatile var errorDetail: String? = null    // the raw tool text behind [error]
    @Volatile var speed = ""
    @Volatile var folder = ""                    // sub-folder of the Yanky folder ("" = the main one); playlists get their own
    @Volatile var skipped = false                // ended as "already downloaded"
    @Volatile var where = ""                     // where that earlier copy is, as shown to the person
    // Facts about a finished download, for the library. null = not known (downloads from before these were stored).
    @Volatile var thumb: String? = null
    @Volatile var duration: Long? = null         // seconds
    @Volatile var size: Long? = null             // bytes of the saved file
    @Volatile var finishedAt: Long? = null       // epoch milliseconds
    @Volatile var ext: String? = null
    @Volatile var height: Int? = null            // video only
    @Volatile var site: String? = null
    @Volatile var mediaId: String? = null        // the tool's id for the video; lets a delete forget the right history keys

    fun toMap(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "id" to id.toLong(), "url" to url, "audio_only" to audioOnly, "quality" to quality, "audio_format" to audioFormat, "audio_quality" to audioQuality, "state" to state.name,
        "phase" to phase, "progress" to progress, "title" to title, "error" to error, "uri" to uri,
        "final_name" to finalName, "attempts" to attempts.toLong(), "speed" to speed,
    ).apply {
        errorDetail?.let { put("error_detail", it) }
        if (state == JobState.FAILED) ArchiveLookup.goneKind(errorDetail).ifEmpty { ArchiveLookup.goneKind(error) }.let { k -> if (k.isNotEmpty() && ArchiveLookup.youtubeId(url).isNotEmpty()) put("gone", k) }
        if (folder.isNotEmpty()) put("folder", folder)
        if (skipped) { put("skipped", true); put("where", where) }
        if (state == JobState.RUNNING && thumb != null) put("thumb", thumb)
        if (state == JobState.DONE && !skipped) {
            put("thumb", thumb); put("duration", duration); put("size", this@Job.size); put("finished_at", finishedAt)
            put("ext", ext); put("height", height?.toLong()); put("site", site)
            mediaId?.let { put("media_id", it) }
        }
    }
}

/** "Already downloaded" key = media id (or "url:" + link). Audio-only adds "#audio", and "#audio.<format>" for a converted format,
 *  so the same video as video, as original audio and as MP3 are different things. Keys without a suffix mean "saved as video";
 *  "#audio" keys written before formats existed mean original audio. (Kept in one place so the rule is easy to revert.) */
fun seenKey(base: String, audioOnly: Boolean, audioFormat: String) = when {
    !audioOnly -> base
    audioFormat == "original" -> "$base#audio"
    else -> "$base#audio.$audioFormat"
}

/** What adding one link did: queued as [id], or not queued because it is already downloaded ([title] may be unknown for old downloads). */
class AddResult(val id: Int?, val title: String? = null, val where: String? = null, val folder: String? = null)

class Options(
    val retryDelayMs: Long = 200,
    val graceMs: Long = 500,          // how long a port may take to obey a cancel before the core abandons the call
    val stallCheckMs: Long = 50,
    val keepFinished: Int = 500,
    val clock: () -> Long = System::currentTimeMillis,
    val networkWaitMs: Long = 3_600_000,   // how long a job waits for the internet before giving up
    val saveCapMs: Long = 600_000,         // a save is never abandoned on cancel or pause, only if it takes this long
)

/** The queue: pulls jobs through info -> download -> merge -> publish, with every adapter call guarded. */
/** Safety margin kept free on top of twice the expected download (staged streams, merged file, saved copy). */
private const val FREE_MARGIN = 100_000_000L

class Queue(
    private val dl: Downloader, private val merger: Merger, private val storage: Storage, private val runner: Runner,
    private val state: State, private val archive: Archive, private val log: Log, private val opt: Options = Options(),
    private val cookies: CookieStore? = null, private val network: NetworkState? = null, private val saved: Saved = Saved(null),
    private val thumbs: Thumbnailer? = null, private val history: History? = null, private val library: Library? = null,
) {
    private val lock = Object()
    private val jobs = LinkedHashMap<Int, Job>()
    private var nextId = 1
    private var running = 0
    private var paused = false
    private var maintenance = false   // the download tool is being replaced: start nothing
    @Volatile private var stopping = false
    private var hold: AutoCloseable? = null
    /** "Already downloaded" key = media id (or "url:" + link). Audio-only adds "#audio", and "#audio.<format>" for a converted format,
     *  so the same video as video, as original audio and as MP3 are different things. Keys without a suffix mean "saved as video";
     *  "#audio" keys written before formats existed mean original audio. (Kept in one place so the rule is easy to revert.) */
    // skip_seen is internal behaviour ("already downloaded" links are skipped), not a user-facing feature of its own.
    private fun seenKey(base: String, j: Job) = seenKey(base, j.audioOnly, j.audioFormat)
    private val inFlight = HashMap<String, Int>()   // media id -> job id currently downloading it
    private val workers = ArrayList<Thread>()
    private val portPool: ExecutorService = Executors.newCachedThreadPool { r -> Thread(r, "port").apply { isDaemon = true } }
    private val watchdog = Thread({ watch() }, "watchdog").apply { isDaemon = true }
    val abandoned = AtomicInteger()
    private val revision = AtomicLong()
    /** Goes up whenever a job is added or removed, or one changes state, title, result or error. NOT for progress, speed or phase: [overview] carries those. */
    fun rev(): Long = revision.get()
    private fun bump() { revision.incrementAndGet() }
    val holdsOpened = AtomicLong()
    val holdsClosed = AtomicLong()

    init {
        runner.onTimeout { pauseForTimeout() }
        state.onChange = { wake() }
        log.ownLink = { id -> jobs[id]?.url }
        var down = false
        network?.onOnline { if (down) { down = false; log.add("Network is back", "info") }; wake() }
        network?.onOffline { if (!down) { down = true; log.add("Network is down", "warn") } }
        history?.onDrop = { t -> dropPicture(t) }
        library?.onDrop = { t -> dropPicture(t) }
        recover()
        seedHistory()
        seedLibrary()
    }

    // ---------- lifecycle ----------

    private fun recover() {
        synchronized(lock) {
            for (m in state.loadJobs()) {
                val id = (m["id"] as? Long)?.toInt() ?: continue
                val url = m["url"] as? String ?: continue
                if (jobs.containsKey(id)) continue
                val j = Job(id, url, m["audio_only"] as? Boolean ?: false, m["quality"] as? String ?: "best",
                    (m["audio_format"] as? String)?.takeIf { it in AUDIO_FORMATS } ?: "original",
                    (m["audio_quality"] as? String)?.takeIf { it in AUDIO_QUALITIES } ?: "standard")
                j.title = m["title"] as? String; j.error = m["error"] as? String; j.errorDetail = m["error_detail"] as? String; j.uri = m["uri"] as? String
                j.finalName = m["final_name"] as? String; j.attempts = (m["attempts"] as? Long)?.toInt() ?: 0
                j.folder = (m["folder"] as? String).orEmpty(); j.skipped = m["skipped"] == true; j.where = (m["where"] as? String).orEmpty()
                j.thumb = m["thumb"] as? String; j.duration = (m["duration"] as? Number)?.toLong(); j.size = (m["size"] as? Number)?.toLong()
                j.finishedAt = (m["finished_at"] as? Number)?.toLong(); j.ext = m["ext"] as? String; j.height = (m["height"] as? Number)?.toInt()
                j.site = m["site"] as? String; j.mediaId = m["media_id"] as? String
                j.state = runCatching { JobState.valueOf(m["state"] as String) }.getOrDefault(JobState.QUEUED)
                if (j.state == JobState.QUEUED || j.state == JobState.RUNNING) {
                    j.state = JobState.QUEUED
                    // A crash after publish but before DONE was persisted: the final file is already there.
                    val fn = j.finalName
                    if (fn != null && storage.exists(fn, j.folder)) {
                        j.state = JobState.DONE; j.phase = "recovered"; j.uri = j.uri ?: fn
                        runCatching { archive.add(seenKey("url:" + j.url, j)); saved.add(seenKey("url:" + j.url, j), Saved.Rec(j.title ?: fn, j.folder, fn)) }
                        log.add("#$id was already saved before the restart: $fn", "info", id)
                        if (history?.fresh == false) record(j)
                        if (library?.fresh == false) keep(j)
                    } else {
                        j.phase = ""; j.finalName = null
                        log.add("#$id resumes after restart", "info", id)
                    }
                }
                jobs[id] = j
                if (id >= nextId) nextId = id + 1
            }
            sweepStaging()
            persist()
        }
    }

    // ---------- the permanent history ----------

    /** First run with the history: the finished downloads already in the list become its first entries (oldest first). */
    private fun seedHistory() {
        val h = history ?: return
        if (!h.fresh) return
        synchronized(lock) { jobs.values.filter { it.state == JobState.DONE && !it.skipped }.sortedBy { it.finishedAt ?: 0L }.forEach { h.add(it, it.finishedAt ?: opt.clock()) } }
    }

    /** First run with the library: the finished downloads already in the list become its first entries (oldest first). */
    private fun seedLibrary() {
        val l = library ?: return
        if (!l.fresh) return
        synchronized(lock) { jobs.values.filter { it.state == JobState.DONE && !it.skipped && it.finalName != null }.sortedBy { it.finishedAt ?: 0L }.forEach { runCatching { l.add(it, it.finishedAt ?: opt.clock()) } } }
    }

    /** A download was saved: it joins the library, which nothing but deleting it or the library's own remove takes it out of. */
    private fun keep(j: Job) { library?.let { runCatching { it.add(j, j.finishedAt ?: opt.clock()) } } }

    private fun record(j: Job) { history?.let { runCatching { it.add(j, if (j.state == JobState.DONE) j.finishedAt ?: opt.clock() else opt.clock()) } } }

    /** A local picture file goes only when neither a job nor a history entry still shows it. */
    private fun dropPicture(t: String?) {
        if (t == null) return
        val used = synchronized(lock) { jobs.values.any { it.thumb == t } } || history?.holds(t) == true || library?.holds(t) == true
        if (!used) thumbs?.discard(t)
    }

    // ---------- pictures for finished downloads that have none ----------

    private val thumbTried = HashSet<Int>()
    private var thumbWorker: Thread? = null
    private fun lacksPicture(j: Job) = j.state == JobState.DONE && !j.skipped && j.uri != null && (j.thumb == null || j.duration == null || (j.height == null && !j.audioOnly))

    /** In the background, one job at a time: makes the missing picture / length / height from the saved file. Each job is tried once per run; nothing else about it changes. */
    private fun backfillThumbs() {
        val t = thumbs ?: return
        synchronized(lock) {
            if (thumbWorker != null || stopping) return
            thumbWorker = Thread({
                while (true) {
                    val j = synchronized(lock) {
                        jobs.values.firstOrNull { lacksPicture(it) && thumbTried.add(it.id) } ?: run { thumbWorker = null; return@Thread }
                    }
                    val r = runCatching { t.make(j.uri!!, j.audioOnly, "${j.id}-${j.finishedAt ?: 0}") }
                        .onFailure { log.add("#${j.id} could not make a picture: ${it.javaClass.simpleName}", "warn", j.id) }.getOrNull()
                    synchronized(lock) {
                        if (jobs[j.id] !== j || r == null) { t.discard(r?.thumb); return@synchronized }
                        if (j.thumb == null) j.thumb = r.thumb
                        if (j.duration == null) j.duration = r.duration
                        if (j.height == null && !j.audioOnly) j.height = r.height
                        j.finishedAt?.let { ts -> history?.patch(j.url, ts, j.thumb, j.duration, j.height); j.finalName?.let { n -> library?.patch(n, j.folder, ts, j.thumb, j.duration, j.height) } }
                        bump(); persist()
                    }
                    if (stopping) { synchronized(lock) { thumbWorker = null }; return@Thread }
                }
            }, "thumbs").apply { isDaemon = true; start() }
        }
    }

    fun start() {
        synchronized(lock) {
            if (workers.isNotEmpty()) return
            repeat(8) { i -> workers.add(Thread({ workerLoop() }, "worker-$i").apply { isDaemon = true; start() }) }
            watchdog.start()
            backfillThumbs()
            checkLibrary()
        }
    }

    fun shutdown() {
        synchronized(lock) {
            stopping = true
            jobs.values.filter { it.state == JobState.RUNNING }.forEach { it.cancel.cancel("shutdown") }
            lock.notifyAll()
        }
        workers.forEach { it.join(3000) }
        // A file being saved is waited for: cutting it off could leave it half there, or store it again on the next start.
        val until = System.currentTimeMillis() + opt.saveCapMs
        while (synchronized(lock) { jobs.values.any { it.state == JobState.RUNNING && it.phase == "publish" } } && System.currentTimeMillis() < until) Thread.sleep(20)
        synchronized(lock) { persist() }
        log.flush()
        portPool.shutdownNow()
    }

    // ---------- public API ----------

    private fun validLink(url: String): String {
        val u = url.trim()
        require(u.isNotEmpty()) { "empty link" }
        Links.refusal(u)?.let { throw IllegalArgumentException(it) }
        require(u.length <= 4096) { "link too long" }
        require(u.none { it < ' ' || it == '\u007f' }) { "link has control characters" }
        require(u.startsWith("http://") || u.startsWith("https://")) { "not a web link" }
        return u
    }

    private fun newJob(u: String, audioOnly: Boolean?, quality: String?, audioFormat: String?, audioQuality: String?, folder: String = "", title: String? = null): Job =
        Job(nextId++, u, audioOnly ?: (state.get("audio_only") as? Boolean ?: false), quality ?: (state.get("quality") as? String ?: "best"),
            audioFormat ?: (state.get("audio_format") as? String ?: "original"),
            audioQuality ?: (state.get("audio_quality") as? String ?: "standard")).also { it.folder = folder; it.title = title }

    private fun checkOptions(audioFormat: String?, audioQuality: String?) {
        require(audioFormat == null || audioFormat in AUDIO_FORMATS) { "unknown audio format" }
        require(audioQuality == null || audioQuality in AUDIO_QUALITIES) { "unknown audio quality" }
    }

    fun add(url: String, audioOnly: Boolean? = null, quality: String? = null, audioFormat: String? = null, audioQuality: String? = null): Int {
        checkOptions(audioFormat, audioQuality)
        val u = validLink(url)
        synchronized(lock) {
            val j = newJob(u, audioOnly, quality, audioFormat, audioQuality)
            jobs[j.id] = j
            log.add("#${j.id} queued: ${j.url}", "info", j.id)
            trimFinished()
            persist()
            lock.notifyAll()
            return j.id
        }
    }

    /**
     * Like [add], but a link that is already in the "already downloaded" history (the setting is on) is not queued: the answer says where it is.
     * Only links this app has seen can be recognised here (the link itself, or the YouTube video id in it); the rest is caught after the info step.
     */
    fun addChecked(url: String, audioOnly: Boolean? = null, quality: String? = null, audioFormat: String? = null, audioQuality: String? = null): AddResult {
        checkOptions(audioFormat, audioQuality)
        val u = validLink(url)
        if (state.get("skip_seen") as? Boolean ?: true) {
            val ao = audioOnly ?: (state.get("audio_only") as? Boolean ?: false)
            val fmt = audioFormat ?: (state.get("audio_format") as? String ?: "original")
            val keys = listOfNotNull(Links.videoId(u), "url:$u").map { seenKey(it, ao, fmt) }
            val hit = keys.firstOrNull { archive.contains(it) }
            if (hit != null) {
                val rec = keys.firstNotNullOfOrNull { saved.get(it) }
                log.add("Not added, already downloaded: $u", "info")
                return AddResult(null, rec?.title, Saved.shown(rec?.folder ?: ""), rec?.folder?.ifEmpty { null })
            }
        }
        return AddResult(add(u, audioOnly, quality, audioFormat, audioQuality))
    }

    /** Queues many videos with ONE save of the queue file (adding them one by one rewrites the whole file each time). Returns their ids. */
    fun addMany(items: List<NewJob>, what: String = "list", audioOnly: Boolean? = null, quality: String? = null, audioFormat: String? = null, audioQuality: String? = null): List<Int> {
        checkOptions(audioFormat, audioQuality)
        val links = items.map { validLink(it.url) }
        if (items.isEmpty()) return emptyList()
        synchronized(lock) {
            val ids = items.mapIndexed { i, it ->
                val j = newJob(links[i], audioOnly, quality, audioFormat, audioQuality, it.folder, it.title)
                jobs[j.id] = j
                j.id
            }
            log.add("Queued ${ids.size} videos from $what: #${ids.first()} to #${ids.last()}", "info")
            trimFinished()
            persist()
            lock.notifyAll()
            return ids
        }
    }

    fun list(): List<Map<String, Any?>> = synchronized(lock) { jobs.values.map { it.toMap() } }

    /** The whole list with the revision it belongs to, or null for the list when [since] is still the current revision. */
    fun listSince(since: Long): Pair<Long, List<Map<String, Any?>>?> = synchronized(lock) {
        val r = revision.get()
        r to (if (since == r) null else jobs.values.map { it.toMap() })
    }

    /** Small and cheap to poll: the revision, a count per state, and only the RUNNING jobs (with progress, speed, phase). */
    fun overview(): Map<String, Any?> = synchronized(lock) {
        val counts = linkedMapOf<String, Any?>("queued" to 0L, "running" to 0L, "done" to 0L, "failed" to 0L, "canceled" to 0L)
        for (j in jobs.values) { val k = j.state.name.lowercase(); counts[k] = (counts[k] as Long) + 1 }
        linkedMapOf("rev" to revision.get(), "counts" to counts, "running" to jobs.values.filter { it.state == JobState.RUNNING }.map { it.toMap() })
    }
    fun get(id: Int): Job? = synchronized(lock) { jobs[id] }

    fun cancel(id: Int): Boolean = synchronized(lock) {
        val j = jobs[id] ?: return false
        when (j.state) {
            JobState.QUEUED -> { j.state = JobState.CANCELED; log.add("#$id canceled", "info", id); persist(); lock.notifyAll(); true }
            JobState.RUNNING -> { j.cancel.cancel("user"); true }
            else -> false
        }
    }

    fun retry(id: Int): Boolean = synchronized(lock) {
        val j = jobs[id] ?: return false
        if (j.state != JobState.FAILED && j.state != JobState.CANCELED) return false
        j.state = JobState.QUEUED; j.attempts = 0; j.error = null; j.errorDetail = null; j.phase = ""; j.progress = 0.0; j.notBefore = 0
        persist(); lock.notifyAll(); true
    }

    fun remove(id: Int): Boolean = synchronized(lock) {
        val j = jobs[id] ?: return false
        if (j.state == JobState.RUNNING || j.state == JobState.QUEUED) return false
        jobs.remove(id); persist(); dropPicture(j.thumb)
        log.add("#$id removed from the list${j.title?.let { " (\"$it\")" } ?: ""}", "info", id)
        true
    }

    /** The saved file of a finished download, as another app can open it. Plain-text errors for the page. */
    fun locate(id: Int): Triple<Job, String, String> {
        val j = synchronized(lock) { jobs[id] } ?: throw IllegalArgumentException("That download was not found.")
        val name = j.finalName
        if (j.state != JobState.DONE || j.skipped || name == null) throw IllegalArgumentException("That download has no file.")
        val uri = try { storage.locate(name, j.folder) } catch (t: Throwable) { null } ?: throw IllegalArgumentException("The file is gone.")
        return Triple(j, uri, name)
    }

    /** A saved file as another app can open it. */
    class Located(val title: String, val ext: String?, val audioOnly: Boolean, val uri: String, val name: String)

    fun locateJob(id: Int): Located = locate(id).let { (j, uri, name) -> Located(j.title ?: name, j.ext ?: name.substringAfterLast('.', ""), j.audioOnly, uri, name) }

    /** Stars or un-stars the Library entry of a finished job. */
    fun favouriteJob(id: Int, on: Boolean) {
        val j = synchronized(lock) { jobs[id] } ?: throw IllegalArgumentException("That download was not found.")
        val name = j.finalName
        if (j.state != JobState.DONE || j.skipped || name == null) throw IllegalArgumentException("Only a finished download can be a favourite.")
        if (library?.setFavouriteByFile(name, j.folder, on) != true) throw IllegalArgumentException("That download is not in the Library.")
    }

    /** The same for a Library entry. A file that is not there marks the entry exists=false (it is never dropped silently). */
    fun locateLibrary(id: Long): Located {
        val e = library?.get(id) ?: throw IllegalArgumentException("That download was not found.")
        val name = e["final_name"] as? String ?: throw IllegalArgumentException("That download has no file.")
        val folder = e["folder"] as? String ?: ""
        // Only a clean "not found" marks the entry missing; a storage error (provider busy, permission) says nothing about the file.
        val uri = try { storage.locate(name, folder) } catch (t: Throwable) {
            log.add("could not look up \"$name\": ${t.javaClass.simpleName}", "warn")
            throw IllegalArgumentException("Could not check the file just now. Try again.")
        }
        if (uri == null) { library.mark(id, false); throw IllegalArgumentException("The file is gone.") }
        library.mark(id, true)
        return Located(e["title"] as? String ?: name, (e["ext"] as? String) ?: name.substringAfterLast('.', ""), e["audio_only"] == true, uri, name)
    }

    /** Deletes the file of a Library entry, drops the entry, and forgets the "already downloaded" keys so the link can be downloaded again. */
    fun deleteLibraryDownload(id: Long): Map<String, Any?> {
        val e = library?.get(id) ?: throw IllegalArgumentException("That download was not found.")
        val name = e["final_name"] as? String ?: throw IllegalArgumentException("That download has no file.")
        val folder = e["folder"] as? String ?: ""
        val removed = try { storage.delete(name, folder, e["uri"] as? String) } catch (t: Throwable) {
            log.add("could not delete \"$name\": ${t.javaClass.simpleName}: ${t.message}", "warn")
            throw IllegalArgumentException("Could not delete the file.")
        }
        forgetFile(name, folder, e["url"] as? String, e["media_id"] as? String, e["audio_only"] == true, e["audio_format"] as? String ?: "original")
        log.add(if (removed) "deleted \"$name\"" else "removed \"$name\" (the file was already gone)", "info")
        return linkedMapOf("deleted" to removed, "already_gone" to !removed)
    }

    /** After a saved file was deleted: its Library entries, its finished job cards and its "already downloaded" keys go. */
    private fun forgetFile(name: String, folder: String, url: String?, mediaId: String?, audioOnly: Boolean, audioFormat: String) {
        library?.removeFile(name, folder)
        val pics = ArrayList<String?>()
        synchronized(lock) {
            val gone = jobs.values.filter { it.state == JobState.DONE && it.finalName == name && it.folder == folder }
            gone.forEach { jobs.remove(it.id); pics.add(it.thumb) }
            if (gone.isNotEmpty()) { persist(); bump() }
        }
        pics.forEach { dropPicture(it) }
        if (url != null) runCatching {
            val vid = mediaId ?: Links.videoId(url)
            for (base in listOfNotNull(vid, "url:$url")) { val k = seenKey(base, audioOnly, audioFormat); archive.remove(k); saved.remove(k) }
        }.onFailure { log.add("could not update the history list", "warn") }
    }

    private var libraryCheck: Thread? = null
    /** In the background: marks each Library entry by whether its file is still there. Safe to call often; one check runs at a time. */
    fun checkLibrary() {
        val l = library ?: return
        synchronized(lock) {
            if (libraryCheck != null || stopping) return
            libraryCheck = Thread({
                try {
                    for ((id, name, folder) in l.files()) {
                        if (stopping) break
                        val there = runCatching { storage.exists(name, folder) }.getOrNull() ?: continue
                        l.mark(id, there)
                    }
                } finally { synchronized(lock) { libraryCheck = null } }
            }, "library-check").apply { isDaemon = true; start() }
        }
    }

    /** Deletes the saved file and removes the job and its "already downloaded" history, so the link can be downloaded again. A file that is already gone still removes the job. */
    fun deleteDownload(id: Int): Map<String, Any?> {
        val j = synchronized(lock) { jobs[id] } ?: throw IllegalArgumentException("That download was not found.")
        val name = j.finalName
        if (j.state != JobState.DONE || j.skipped || name == null) throw IllegalArgumentException("Only a finished download can be deleted.")
        val removed = try { storage.delete(name, j.folder, j.uri) } catch (t: Throwable) {
            log.add("#$id could not delete \"$name\": ${t.javaClass.simpleName}: ${t.message}", "warn", id)
            throw IllegalArgumentException("Could not delete the file.")
        }
        synchronized(lock) { jobs.remove(id); persist() }
        dropPicture(j.thumb)
        library?.removeFile(name, j.folder)
        runCatching {
            val vid = j.mediaId ?: Links.videoId(j.url)
            for (base in listOfNotNull(vid, "url:" + j.url)) { val k = seenKey(base, j); archive.remove(k); saved.remove(k) }
        }.onFailure { log.add("#$id could not update the history list", "warn", id) }
        log.add(if (removed) "#$id deleted \"$name\"" else "#$id removed (the file \"$name\" was already gone)", "info", id)
        return linkedMapOf("deleted" to removed, "already_gone" to !removed)
    }

    fun pauseForTimeout() {
        synchronized(lock) {
            if (paused) return
            paused = true
            log.add("Paused: Android's time limit for background downloads was reached. Open Yanky to continue.", "warn")
            jobs.values.filter { it.state == JobState.RUNNING }.forEach { it.cancel.cancel("paused") }
            log.add("Queue held: paused by Android", "warn")
            log.flush()
        }
    }

    /** True if nothing is running: from then until [releaseMaintenance], queued jobs wait. */
    fun holdForMaintenance(): Boolean = synchronized(lock) {
        if (running > 0 || maintenance) false else { maintenance = true; log.add("Queue held: update running", "info"); true }
    }
    /** Nothing is running or about to start. */
    fun isIdle(): Boolean { val paused = isPaused(); return synchronized(lock) { running == 0 && !maintenance && (paused || jobs.values.none { it.state == JobState.QUEUED }) } }
    fun releaseMaintenance() = synchronized(lock) { maintenance = false; lock.notifyAll() }

    fun resume() { synchronized(lock) { if (paused) { paused = false; log.add("Resumed", "info"); lock.notifyAll() } } }
    fun isPaused() = synchronized(lock) { paused }

    /** Test helper: wait until nothing is queued or running (ignoring jobs waiting only because we are paused). */
    fun awaitIdle(timeoutMs: Long): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        synchronized(lock) {
            while (true) {
                val busy = running > 0 || jobs.values.any { it.state == JobState.RUNNING || (it.state == JobState.QUEUED && !paused) }
                if (!busy) return true
                val left = end - System.currentTimeMillis()
                if (left <= 0) return false
                lock.wait(minOf(left, 100))
            }
        }
    }

    fun runningCount() = synchronized(lock) { running }

    /** Something a sleeping worker might care about changed. */
    private fun wake() = synchronized(lock) { lock.notifyAll() }

    // ---------- workers ----------

    private fun trimFinished() {
        val fin = jobs.values.filter { it.state == JobState.DONE || it.state == JobState.FAILED || it.state == JobState.CANCELED }
        if (fin.size > opt.keepFinished) fin.take(fin.size - opt.keepFinished).forEach { jobs.remove(it.id) }
    }

    private fun takeNext(): Job? {
        synchronized(lock) {
            while (true) {
                if (stopping) return null
                val limit = (state.get("concurrency") as? Long ?: 1L).toInt()
                if (!paused && !maintenance && running < limit) {
                    val now = opt.clock()
                    val j = jobs.values.firstOrNull { it.state == JobState.QUEUED && it.notBefore <= now }
                    if (j != null) {
                        j.state = JobState.RUNNING; j.cancel = CancelToken(); j.lastActivity = now; bump()
                        j.countedAttempt = true; j.attempts++
                        if (running == 0) { hold = runner.hold("downloading"); holdsOpened.incrementAndGet() }
                        running++
                        lock.notifyAll()          // the watchdog sleeps while nothing runs
                        return j
                    }
                }
                // Sleep until something changes, or until the earliest delayed retry is due. An idle queue does not wake at all.
                val due = if (!paused && !maintenance && running < limit) jobs.values.filter { it.state == JobState.QUEUED }.minOfOrNull { it.notBefore } else null
                lock.wait(if (due == null) 0L else (due - opt.clock()).coerceIn(1L, 60_000L))
            }
        }
    }

    private fun workerLoop() {
        while (true) {
            val j = takeNext() ?: return
            // runJob returns true to go again in the same slot (after waiting for the internet), so the foreground service is never dropped in between.
            try { while (runJob(j)) { } } catch (t: Throwable) { fail(j, ErrorText.UNKNOWN, retryable = false, detail = "unexpected: ${t.javaClass.simpleName}: ${t.message}") }
            finally { release(j) }
        }
    }

    private fun release(j: Job) {
        synchronized(lock) {
            running--
            if (running == 0) {
                runCatching { hold?.close() }; hold = null; holdsClosed.incrementAndGet()
                sweepStaging()
            }
            lock.notifyAll()
        }
    }

    private fun watch() {
        while (!stopping) {
            synchronized(lock) { while (running == 0 && !stopping) lock.wait() }
            try { Thread.sleep(opt.stallCheckMs) } catch (_: InterruptedException) { return }
            val stall = (state.get("stall_ms") as? Long) ?: 120_000L
            val now = opt.clock()
            synchronized(lock) {
                for (j in jobs.values) if (j.state == JobState.RUNNING && j.phase != "waiting_network" && j.phase != "publish" && !j.cancel.isCanceled && now - j.lastActivity > stall) {
                    log.add("#${j.id} no progress for ${duration(stall)}, stopping", "warn", j.id)
                    j.cancel.cancel("stalled")
                }
            }
        }
    }

    /** Run an adapter call on a pool thread. If the job is cancelled and the adapter ignores it past the grace period, abandon the call. */
    /**
     * Runs a port call, abandoning it if it ignores a cancel. With [saving] it is never abandoned for a cancel or pause:
     * a save that has started finishes by itself, and abandoning it would only queue the job to save the file again.
     */
    private fun <T> guard(port: String, j: Job, saving: Boolean = false, block: () -> T): T {
        val tok = j.cancel
        tok.check()
        val f: Future<T> = portPool.submit(Callable { block() })
        val startedAt = System.currentTimeMillis()
        var cancelAt = 0L
        while (true) {
            try { return f.get(20, java.util.concurrent.TimeUnit.MILLISECONDS) }
            catch (_: java.util.concurrent.TimeoutException) {}
            catch (e: java.util.concurrent.ExecutionException) {
                if (saving && tok.isCanceled) throw Canceled(tok.reason ?: "canceled")     // nothing was saved: do what was asked
                throw wrap(port, e.cause ?: e)
            }
            catch (e: java.util.concurrent.CancellationException) { throw Canceled(tok.reason ?: "canceled") }
            if (saving) {
                if (System.currentTimeMillis() - startedAt > opt.saveCapMs) {
                    f.cancel(true); abandoned.incrementAndGet()
                    throw PortError(port, ErrorText.SAVE_STUCK)
                }
                continue
            }
            if (tok.isCanceled) {
                if (cancelAt == 0L) cancelAt = System.currentTimeMillis()
                if (System.currentTimeMillis() - cancelAt > opt.graceMs) {
                    f.cancel(true); abandoned.incrementAndGet()
                    throw Canceled(tok.reason ?: "canceled")
                }
            }
            if (stopping && !tok.isCanceled) tok.cancel("shutdown")
        }
    }

    private fun wrap(port: String, t: Throwable): Throwable = when (t) {
        is Canceled, is PortError -> t
        else -> PortError(port, "${t.javaClass.simpleName}: ${(t.message ?: "").take(200)}")
    }

    private fun touch(j: Job) { j.lastActivity = opt.clock() }
    private val progressLine = Regex("^\\[download\\]\\s+(\\d{1,3}(?:\\.\\d+)?)% of ")
    private val speedIn = Regex("\\bat\\s+((?:[\\d.]+\\s?[KMG]?i?B/s)|Unknown B/s)")

    private fun runJob(j: Job): Boolean {
        val id = j.id
        var again = false
        var claimed: String? = null
        var settled = false
        // A saved sign-in is used only for its own site, through a copy that lives as long as this attempt.
        val site = Sites.forUrl(j.url)
        var cookieFile: File? = null
        var signedInAt = ""
        var noSpaceDetail = ""      // set when the free-space check stops this attempt
        // End this attempt: drop the in-flight claim and wipe staging. Must happen BEFORE the job can become eligible again
        // (requeue after pause/timeout/retry), otherwise the next attempt of the same job starts writing into staging/<id>
        // and this attempt's late cleanup deletes it from under it (FileNotFoundException).
        fun settle() {
            if (settled) return
            settled = true
            synchronized(lock) { claimed?.let { if (inFlight[it] == id) inFlight.remove(it) } }
            runCatching { storage.cleanStaging(id) }
            cookieFile?.delete()
        }
        try {
            log.add("#$id started, try ${j.attempts} of ${maxAttempts()}", "info", id)
            j.phase = "info"; j.speed = ""; touch(j)
            val startedAt = opt.clock()
            if (site != null) cookies?.let { store ->
                runCatching {
                    signedInAt = store.status(site).savedAt
                    cookieFile = store.copy(site)
                }.onFailure { log.add("#$id could not read your saved sign-in", "warn", id) }
                if (cookieFile != null) log.add("#$id Using your saved ${Sites.label(site)} sign-in", "info", id)
            }
            val info = guard("downloader", j) { dl.info(j.url, j.cancel, { touch(j) }, cookieFile) }
            j.title = info.title; j.thumb = if (info.site == "Youtube") "https://i.ytimg.com/vi/${info.id}/mqdefault.jpg" else info.thumb; bump()
            log.add("#$id \"${info.title}\"", "info", id)
            log.add("#$id info ready in ${duration(opt.clock() - startedAt)}", "info", id)
            info.note?.let { log.add("#$id $it", "info", id) }
            synchronized(lock) {
                val fk = seenKey(info.id, j)
                val other = inFlight[fk]
                if (other != null && other != id) {
                    // Same video is already being fetched by another job: wait, then the archive check below will skip it (or we run if that one failed).
                    settled = true   // nothing claimed or staged yet for this attempt
                    j.state = JobState.QUEUED; j.attempts--; j.phase = ""; j.notBefore = opt.clock() + opt.retryDelayMs; bump()
                    return false
                }
                inFlight[fk] = id; claimed = fk
            }
            if ((state.get("skip_seen") as? Boolean ?: true) && (archive.contains(seenKey(info.id, j)) || archive.contains(seenKey("url:" + j.url, j)))) {
                val rec = saved.get(seenKey(info.id, j)) ?: saved.get(seenKey("url:" + j.url, j))
                j.skipped = true; j.where = Saved.shown(rec?.folder ?: "")
                log.add("#$id skipped: already downloaded (${j.where})", "info", id); finish(j); return false
            }
            j.phase = "download"; touch(j)
            val dir = storage.staging(id)
            var convertingSince = 0L
            var milestone = 0
            var streamBytes = 0L     // sizes of the streams announced so far
            var streams = 1          // yt-dlp says "137+140" when video and audio come separately
            var stream = 0
            val res = guard("downloader", j) {
                dl.download(DlRequest(j.url, j.audioOnly, j.quality, dir, j.audioFormat, j.audioQuality, cookies = cookieFile,
                    onSize = { n ->
                        // staged streams + the merged file + the saved copy: about twice the download, plus a margin
                        streamBytes += n
                        val need = streamBytes * 2 + FREE_MARGIN
                        val free = storage.freeBytes()
                        if (free < need && !j.cancel.isCanceled) {
                            noSpaceDetail = "needs about ${need / 1_000_000} MB, ${free / 1_000_000} MB free"
                            log.add("#$id not enough free storage: $noSpaceDetail", "error", id)
                            j.cancel.cancel("nospace")
                        }
                    },
                    onPhase = { p ->
                        if (!j.cancel.isCanceled) {
                            if (p == "converting" && convertingSince == 0L) { convertingSince = opt.clock(); j.speed = ""; log.add("#$id converting to ${j.audioFormat.uppercase()}", "info", id) }
                            j.phase = p; touch(j)
                        }
                    }, beat = { touch(j) }), { line ->
                    touch(j)
                    val percent = progressLine.find(line)?.groupValues?.get(1)?.toDoubleOrNull()
                    when {
                        // yt-dlp's notes about its own files: they steer the labels and are not logged.
                        line.startsWith("[info] ") && line.contains(" format(s): ") -> streams = line.substringAfter(" format(s): ").split('+').size
                        line.startsWith("[download] Destination:") -> { stream++; milestone = 0; j.progress = 0.0 }
                        line.startsWith("[Merger] Merging formats into") || line.startsWith("Deleting original file") || line.startsWith("[ExtractAudio] Destination:") || line.startsWith("[Fixup") -> {}
                        PlayerCache.note(line) != null -> log.add("#$id ${PlayerCache.note(line)}", "info", id)
                        // Progress is not a log line: it updates the job, and only the quarters are recorded.
                        percent != null -> {
                            if (percent in 0.0..100.0) {
                                if (percent < j.progress - 50) milestone = 0          // the next stream (audio after video) starts over
                                j.progress = percent
                                val reached = (percent / 25).toInt() * 25
                                val what = if (streams != 2) "" else if (stream <= 1) "video " else "audio "
                                while (milestone < reached) { milestone += 25; log.add("#$id downloading $what$milestone%", "download", id) }
                            }
                            j.speed = speedIn.find(line)?.groupValues?.get(1)?.takeUnless { it.startsWith("Unknown") } ?: ""
                        }
                        line.startsWith("RESULT\t") -> {}
                        line.startsWith("format: ") -> log.add("#$id $line", "info", id)
                        line.startsWith("WARNING") -> log.add(line, "warn", id)
                        line.startsWith("ERROR") -> log.add(line, "error", id)
                        else -> log.add(line, "info", id)
                    }
                }, j.cancel)
            }
            j.speed = ""
            if (convertingSince != 0L) log.add("#$id converted in ${duration(opt.clock() - convertingSince)}", "info", id)
            val v = res.video
            if (v == null || !v.isFile || v.length() == 0L) throw PortError("downloader", "no output file", retryable = true)
            var src: File = v
            if (res.audio != null) {
                if (!res.audio.isFile || res.audio.length() == 0L) throw PortError("downloader", "no audio file", retryable = true)
                j.phase = "merge"; touch(j); log.add("#$id merging audio and video", "merge", id)
                val out = File(dir, "merged." + res.ext)
                guard("merger", j) { merger.merge(v, res.audio, out, j.cancel) }
                if (!out.isFile || out.length() == 0L) throw PortError("merger", "merge produced nothing")
                src = out
            }
            j.phase = "publish"; touch(j)
            val bytes = src.length()
            var attemptName = 0
            while (true) {
                val name = Naming.safeName(res.title, res.ext) { storage.exists(it, j.folder) }
                synchronized(lock) { j.finalName = name; persist() }          // intent first: a restart can then tell "published" from "not yet"
                try {
                    j.uri = guard("storage", j, saving = true) { storage.publish(src, name, j.folder) }
                    j.finalName = name
                    break
                } catch (e: PortError) {
                    if (e.message?.startsWith("exists") == true && ++attemptName < 5) continue
                    throw e
                }
            }
            runCatching {
                archive.add(seenKey(info.id, j)); archive.add(seenKey("url:" + j.url, j))
                val rec = Saved.Rec(res.title, j.folder, j.finalName ?: "")
                saved.add(seenKey(info.id, j), rec); saved.add(seenKey("url:" + j.url, j), rec)
            }.onFailure { log.add("#$id could not update the history list", "warn", id) }
            synchronized(lock) {
                j.size = bytes; j.ext = j.finalName?.substringAfterLast('.', "")?.ifEmpty { null } ?: res.ext; j.height = if (j.audioOnly) null else res.height
                j.duration = info.duration; j.site = info.site; j.mediaId = info.id; j.finishedAt = opt.clock()
                j.thumb = if (info.site == "Youtube") "https://i.ytimg.com/vi/${info.id}/mqdefault.jpg" else info.thumb
            }
            log.add("#$id saved \"${j.finalName}\" (${size(bytes)}, ${duration(opt.clock() - startedAt)})", "info", id)
            if (j.cancel.reason == "user") log.add("#$id Cancel arrived too late, the file was already being saved", "info", id)
            settle()
            finish(j)
        } catch (c: Canceled) {
            settle()
            if (c.reason == "stalled" && offline()) again = waitForNetwork(j)
            else if (c.reason == "nospace") fail(j, ErrorText.NO_SPACE, retryable = false, detail = "storage: $noSpaceDetail")
            else stopped(j, c.reason)
        } catch (e: PortError) {
            val usedSignIn = cookieFile != null
            settle()
            val msg = e.message.orEmpty()
            when {
                // With no internet, waiting costs no attempt.
                e.port == "downloader" && e.retryable && offline() -> { log.add("#$id ${e.port}: $msg", "warn", id); again = waitForNetwork(j) }
                msg.contains(ErrorText.SAVE_STUCK) -> fail(j, ErrorText.SAVE_STUCK, retryable = false, detail = "${e.port}: no answer for ${duration(opt.saveCapMs)}")
                msg.contains("No space left", ignoreCase = true) || msg.contains("ENOSPC") -> fail(j, ErrorText.NO_SPACE, retryable = false, detail = "${e.port}: $msg")
                site != null && usedSignIn && SignInErrors.signInBroken(msg) -> {
                    runCatching { cookies?.markExpired(site, signedInAt) }
                    fail(j, "Your ${Sites.label(site)} sign-in has expired. Sign in again in Settings.", retryable = false, detail = "${e.port}: $msg")
                }
                site != null && !usedSignIn && cookies != null && SignInErrors.needsSignIn(msg) -> {
                    fail(j, "This video needs you to sign in. Open Settings, Accounts.", retryable = false, detail = "${e.port}: $msg")
                }
                else -> fail(j, ErrorText.plain(msg), e.retryable, detail = "${e.port}: $msg")
            }
        } finally {
            settle()   // safety net for paths that did not settle explicitly (skip, unexpected errors)
        }
        return again
    }

    private fun offline() = network != null && !network.isOnline()

    /** A cancelled attempt, by reason. */
    private fun stopped(j: Job, reason: String?) {
        val id = j.id
        when (reason) {
            "user" -> synchronized(lock) { j.state = JobState.CANCELED; j.phase = ""; log.add("#$id canceled", "info", id); persist() }
            "paused", "shutdown" -> synchronized(lock) {
                j.state = JobState.QUEUED; j.attempts--; j.phase = ""; j.progress = 0.0; j.finalName = null; bump()
                log.add("#$id stopped; it will start again later", "info", id)
            }
            "stalled" -> fail(j, ErrorText.STALLED, retryable = true)
            else -> fail(j, ErrorText.UNKNOWN, retryable = false, detail = "canceled: $reason")
        }
    }

    /** The job stays RUNNING (phase "waiting_network") until the internet is back (true: try again), it is stopped, or the wait runs out. */
    private fun waitForNetwork(j: Job): Boolean {
        val tok = synchronized(lock) {
            if (j.cancel.reason == "stalled") j.cancel = CancelToken()
            j.phase = "waiting_network"; j.progress = 0.0; j.finalName = null; j.speed = ""
            log.add("#${j.id} no internet connection; waiting for it to come back", "warn", j.id)
            if (jobs.values.count { it.phase == "waiting_network" } == 1) log.add("Queue held: waiting for the internet", "warn")
            persist()
            j.cancel
        }
        tok.onCancel { wake() }
        val end = System.currentTimeMillis() + opt.networkWaitMs
        synchronized(lock) {
            while (!stopping && !tok.isCanceled) {
                if (!offline()) {
                    j.cancel = CancelToken(); j.phase = ""; touch(j)
                    log.add("#${j.id} back online; starting again", "info", j.id)
                    return true
                }
                val left = end - System.currentTimeMillis()
                if (left <= 0) break
                lock.wait(minOf(left, 30_000L))
            }
        }
        val reason = tok.reason ?: if (stopping) "shutdown" else null
        if (reason != null) stopped(j, reason) else fail(j, ErrorText.NO_INTERNET, retryable = false)
        return false
    }

    private fun finish(j: Job) = synchronized(lock) {
        j.state = JobState.DONE; j.phase = "done"; j.progress = 100.0; j.error = null; j.errorDetail = null; j.speed = ""
        persist()
        if (!j.skipped) { record(j); keep(j) }
        if (lacksPicture(j)) backfillThumbs()
    }

    private fun maxAttempts() = (state.get("max_attempts") as? Long ?: 3L).toInt()

    /** [why] is the sentence for the card; [detail] the raw text behind it, which only the log and error_detail get. */
    /** Told when a site asked for a login or blocked the request: an outdated yt-dlp is a likely cause, so the engine looks for a newer one. */
    @Volatile var onSiteTrouble: () -> Unit = {}

    private fun fail(j: Job, why: String, retryable: Boolean, detail: String? = null) = synchronized(lock) {
        j.finalName = null; j.speed = ""
        val max = maxAttempts()
        @Suppress("NAME_SHADOWING") val detail = detail?.let { Log.redact(it, j.url) }
        j.error = why; j.errorDetail = detail; j.phase = ""
        if (retryable && j.attempts < max) {
            j.state = JobState.QUEUED; j.notBefore = opt.clock() + opt.retryDelayMs; bump()
            log.add("#${j.id} retry ${j.attempts + 1} of $max in ${duration(opt.retryDelayMs)}: $why", "warn", j.id)
            detail?.let { log.add("#${j.id} $it", "warn", j.id) }
        } else {
            j.state = JobState.FAILED
            record(j)
            log.add("#${j.id} failed: $why", "error", j.id)
            detail?.let { log.add("#${j.id} $it", "error", j.id) }
            persist()
        }
        if (why == ErrorText.NEEDS_SIGN_IN || why == ErrorText.BLOCKED) Thread({ runCatching(onSiteTrouble) }, "site-trouble").apply { isDaemon = true }.start()
        lock.notifyAll()
    }

    private fun duration(ms: Long): String {
        val s = (ms + 500) / 1000
        return if (s < 60) "$s s" else "${s / 60} min ${s % 60} s"
    }
    private fun size(bytes: Long) = String.format(java.util.Locale.US, "%.1f MB", bytes / 1_000_000.0)

    private fun persist() {
        bump()
        val keep = jobs.values.filter { it.state != JobState.RUNNING || true }.map { it.toMap() }
        runCatching { state.saveJobs(keep) }.onFailure { log.add("could not save the queue: ${it.message}", "error") }
    }

    private fun sweepStaging() {
        val root = storage.stagingRoot()
        root.listFiles()?.forEach { d ->
            val id = d.name.toIntOrNull()
            if (id == null || jobs[id]?.state != JobState.RUNNING) d.deleteRecursively()
        }
    }
}
