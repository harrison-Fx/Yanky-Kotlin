// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package yanky.engine

import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** Thrown inside a port call when its job was cancelled. */
class Canceled(val reason: String = "canceled") : RuntimeException(reason)

/** A port failed: which one, and a short human message. Raised by the core around every adapter call. */
class PortError(val port: String, msg: String, val retryable: Boolean = true) : RuntimeException(msg)

class CancelToken {
    @Volatile var reason: String? = null; private set
    private val subs = CopyOnWriteArrayList<() -> Unit>()
    val isCanceled get() = reason != null
    fun cancel(why: String = "canceled") {
        if (reason != null) return
        reason = why
        subs.forEach { runCatching { it() } }
    }
    /** Runs cb now if already cancelled. Adapters use this to kill a child process. */
    fun onCancel(cb: () -> Unit) { subs.add(cb); if (isCanceled) runCatching { cb() } }
    fun check() { reason?.let { throw Canceled(it) } }
}

/**
 * [audioFormat] / [audioQuality] only matter when [audioOnly]. "original" means: keep the source stream, no conversion.
 * An adapter that converts calls [onPhase] with "converting" when it starts, then [beat] only while the output really grows
 * (conversion prints nothing for minutes, and the stall watchdog must not take that for a hang).
 */
data class DlRequest(
    val url: String, val audioOnly: Boolean, val quality: String, val outDir: File,
    val audioFormat: String = "original", val audioQuality: String = "standard",
    val onPhase: (String) -> Unit = {}, val beat: () -> Unit = {},
    /** This job's private cookie file for the site of [url], or null. */
    val cookies: File? = null,
    /** Called with the size in bytes of each stream yt-dlp is about to fetch, when it knows it (video, then audio). The core uses it to check free space. */
    val onSize: (Long) -> Unit = {},
)

val AUDIO_FORMATS = listOf("original", "m4a", "mp3", "opus", "flac", "wav")
val AUDIO_QUALITIES = listOf("standard", "high")
/** video and audio may be separate streams (needs the Merger) or one file in [video]. [audio] is set only when separate. */
data class DlResult(val id: String, val title: String, val ext: String, val video: File?, val audio: File?, val height: Int? = null)
/** [thumb] / [duration] (seconds) / [site] (the extractor's name, e.g. "Youtube", "TED") are filled when the tool knows them. */
data class MediaInfo(val id: String, val title: String, val note: String? = null, val thumb: String? = null, val duration: Long? = null, val site: String? = null)

interface Downloader {
    /**
     * [beat] must be called whenever the adapter sees real progress (e.g. a line of output from the extractor). The core counts it as
     * activity for the stall watchdog, so a slow-but-alive Info phase (75-86 s on a 32-bit phone) is not killed. Do NOT call it from a timer:
     * a hung call that keeps beating would never be detected as stalled.
     */
    fun info(url: String, cancel: CancelToken, beat: () -> Unit = {}, cookies: File? = null): MediaInfo
    fun download(req: DlRequest, log: (String) -> Unit, cancel: CancelToken): DlResult
}

interface Merger {
    /** Copy-merge [video] and [audio] into [out]. Must not leave [out] behind on failure or cancel. */
    fun merge(video: File, audio: File, out: File, cancel: CancelToken)
}

interface Storage {
    fun staging(jobId: Int): File
    fun cleanStaging(jobId: Int)
    /** [folder] is a sub-folder of the Yanky folder ("" = the main one). */
    fun exists(displayName: String, folder: String = ""): Boolean
    /** Make [src] visible under [displayName] in [folder]. All or nothing: a failure must not leave a visible file. Returns a uri/path. */
    fun publish(src: File, displayName: String, folder: String = ""): String
    fun stagingRoot(): File
    /** Free bytes where downloads are staged and saved (the smaller of the two places). Long.MAX_VALUE = unknown, never blocks. */
    fun freeBytes(): Long = Long.MAX_VALUE
    /** Deletes the saved file. true = removed, false = it was already gone; throws if it is there and cannot be removed. [uri] is what publish() returned. */
    fun delete(displayName: String, folder: String, uri: String?): Boolean = false
    /** A uri another app can open for the saved file, or null if it is gone. */
    fun locate(displayName: String, folder: String): String? = null
}

/** Hands a saved file to another app (share sheet, open with). Throws if that is not possible. */
interface FileActions {
    fun share(uri: String, mime: String, name: String)
    /** Opens the file in another app, through the system's "open with" chooser. */
    fun play(uri: String, mime: String)
    /** Apps that can open a file of this type (the person's own "default player" list). */
    fun players(mime: String): List<PlayerApp> = emptyList()
    /** Opens the file straight in one app ([app] = "package/class"). False when that app is not there or cannot open it. */
    fun playIn(uri: String, mime: String, app: String): Boolean = false
}

/** [icon] is a small PNG as a data: address, or null. */
class PlayerApp(val id: String, val label: String, val icon: String?)

/** What [Thumbnailer.make] found out about a saved file. [thumb] is the string the page uses as an image address (null = no picture, e.g. audio without cover art). */
class ThumbResult(val thumb: String?, val duration: Long?, val height: Int?)

/** Makes a small picture (and the length / height) from a saved file itself, without the network. Never changes the media file. Returns null when nothing could be read. */
interface Thumbnailer {
    fun make(uri: String, audioOnly: Boolean, key: String): ThumbResult?
    /** Forgets a picture made by [make] (ignores any other string). */
    fun discard(thumb: String?) {}
}

/** Whether the device can reach the internet right now, and a nudge when it can again. */
interface NetworkState {
    fun isOnline(): Boolean
    fun onOnline(cb: () -> Unit)
    /** Told when the connection is lost (for the log only). */
    fun onOffline(cb: () -> Unit) {}
    /** Wi-Fi or another connection that is not metered. Checks for app updates use only these. */
    fun isUnmetered(): Boolean = true
}

/** The latest link-like text the person copied, as the phone allows it to be read (only while the app has focus). null = nothing. */
interface ClipboardSource { fun read(): String? }

/** The open-source licence data shipped with the app: the list as JSON, and the full text of one licence by its id. */
interface LicenceSource {
    fun list(): String?
    fun text(id: String): String?
}

/** Hands the log text to the platform's share sheet. Throws if that is not possible. */
interface LogSharer { fun share(text: String) }

interface Runner {
    /** Keep the process alive (foreground service). Close to release. */
    fun hold(reason: String): AutoCloseable
    /** The OS says the time budget is spent (Android 15 dataSync): the core must stop cleanly. */
    fun onTimeout(cb: () -> Unit)
}
