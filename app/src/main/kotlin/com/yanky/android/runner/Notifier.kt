// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package com.yanky.android.runner

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import com.yanky.android.MainActivity

/**
 * Lock-screen privacy: every notification is VISIBILITY_PRIVATE with a generic public version, so a locked screen shows only "Yanky -
 * Open to see details" (no title, URL or error). The unlocked version shows a short friendly sentence ([friendly]); the raw yt-dlp
 * error is never put in a notification, it stays in the engine log.
 *
 * Notifications that tell the user when a download needs them. Posting a notification is allowed from the background at any time
 * (unlike starting a foreground service), and a tap on it opens the app, which is also what lets Android start the service again.
 *  - alerts channel (default importance): a job failed for good, the Android time limit paused the queue, the service could not start.
 *  - done channel (low importance): a download finished.
 */
class Notifier(private val ctx: Context) {
    private val nm = ctx.getSystemService(NotificationManager::class.java)

    init {
        nm.createNotificationChannel(NotificationChannel(ALERTS, "Needs attention", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "A download failed or Yanky needs you to open it"
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        })
        nm.createNotificationChannel(NotificationChannel(DONE, "Finished downloads", NotificationManager.IMPORTANCE_LOW).apply {
            description = "A download finished"
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        })
    }

    /** False when the user denied POST_NOTIFICATIONS or switched the app's notifications off: nothing below will be visible. */
    fun enabled(): Boolean = nm.areNotificationsEnabled()

    /** Replaces the text of the ongoing (foreground) notification; the runner only calls this while the service is up. */
    fun ongoing(v: yanky.engine.NoteView) { runCatching { nm.notify(YankyService.NOTIFICATION_ID, YankyService.build(ctx, v)) } }

    fun failed(jobId: Int, label: String, error: String?) =
        post(ALERTS, 2000 + jobId, "Download failed", "${label.take(80)} - ${friendly(error)}")

    fun finished(jobId: Int, label: String) = post(DONE, 3000 + jobId, "Download finished", label.take(200))

    fun paused() = post(ALERTS, ID_PAUSED, "Downloads paused", "Android's time limit for background downloads was reached. Tap to continue.")

    fun cannotRunInBackground() =
        post(ALERTS, ID_NO_SERVICE, "Downloads are waiting", "Android would not let Yanky keep running in the background. Tap to continue.")

    fun clearPausedAndWaiting() { nm.cancel(ID_PAUSED); nm.cancel(ID_NO_SERVICE) }

    private fun post(channel: String, id: Int, title: String, text: String) {
        if (!enabled()) return
        val open = PendingIntent.getActivity(ctx, id, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val icon = if (channel == DONE) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error
        // What a locked screen may show: nothing about the download.
        val generic = Notification.Builder(ctx, channel).setSmallIcon(icon)
            .setContentTitle("Yanky").setContentText("Open to see details").build()
        val n = Notification.Builder(ctx, channel)
            .setSmallIcon(icon)
            .setContentTitle(title).setContentText(text).setStyle(Notification.BigTextStyle().bigText(text))
            .setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(generic)
            .setAutoCancel(true).setContentIntent(open).build()
        runCatching { nm.notify(id, n) }.onFailure { Log.w("YankyNotifier", "notify failed: $it") }
    }

    companion object {
        /** Short, non-technical sentence for a raw downloader/storage error. Unrecognised errors get a generic line. */
        fun friendly(raw: String?): String {
            val e = raw?.lowercase() ?: return GENERIC
            return when {
                "no space left" in e || "enospc" in e || "not enough space" in e || "disk full" in e -> "Not enough free storage space."
                "private video" in e || "video is private" in e || "video unavailable" in e || "this video is unavailable" in e ||
                    "has been removed" in e || "not available" in e || "http error 404" in e || "http error 410" in e -> "This video is private or no longer available."
                "403" in e || "forbidden" in e -> "The site refused the download (error 403). Yanky will have tried again; try later."
                "unable to download webpage" in e || "name resolution" in e || "unknownhost" in e || "network is unreachable" in e ||
                    "failed to resolve" in e || "timed out" in e || "connection reset" in e || "connection refused" in e ||
                    "no route to host" in e || "no network" in e || "no progress" in e -> "No working network connection."
                else -> GENERIC
            }
        }
        const val GENERIC = "The download failed. Open Yanky for details."

        const val ALERTS = "yanky_alerts"
        const val DONE = "yanky_done"
        const val ID_PAUSED = 1002
        const val ID_NO_SERVICE = 1003
    }
}
