// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package com.yanky.android.runner

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.yanky.android.EngineHolder
import com.yanky.android.MainActivity
import yanky.engine.NoteView
import yanky.engine.ProgressNote

/**
 * Foreground service (type dataSync) that keeps the process alive while the engine has running jobs.
 * It does no work itself; [ForegroundRunner] starts and stops it.
 */
class YankyService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel(this)
        val n = build(this, EngineHolder.runner?.currentNote() ?: ProgressNote.PLAIN)
        // Must be called promptly after startForegroundService().
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(NOTIFICATION_ID, n)
        return START_NOT_STICKY
    }

    /** Android 15+: the dataSync time limit is up. The engine pauses its jobs; we must stop within a few seconds. Never fires on Android 12. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        EngineHolder.runner?.fireTimeout()
        stopSelf()
    }

    override fun onDestroy() {
        EngineHolder.runner?.onServiceDestroyed()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL = "yanky_downloads"
        const val NOTIFICATION_ID = 1001

        /** The one ongoing notification. Silent on every update; the lock screen only ever shows "Yanky / Working". */
        fun build(ctx: Context, v: NoteView): Notification {
            val open = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val b = Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(v.title)
                .setContentText(v.text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setPublicVersion(Notification.Builder(ctx, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download).setContentTitle("Yanky").setContentText("Working").build())
                .setContentIntent(open)
            if (v.bar) b.setProgress(100, v.percent ?: 0, v.percent == null)
            return b.build()
        }

        fun ensureChannel(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shown while Yanky is downloading in the background"
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                })
            }
        }
    }
}
