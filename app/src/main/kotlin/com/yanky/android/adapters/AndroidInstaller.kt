// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package com.yanky.android.adapters

import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import yanky.engine.AppInstaller
import yanky.engine.AppVersion
import java.io.File
import java.security.MessageDigest

/** Installs a downloaded update of Yanky through Android's PackageInstaller. Android shows its own confirmation: nothing installs silently. */
class AndroidInstaller(private val app: Application) : AppInstaller {
    private val pm get() = app.packageManager

    override fun version(): AppVersion {
        val p = pm.getPackageInfo(app.packageName, 0)
        return AppVersion(p.longVersionCode, p.versionName ?: "", Build.SUPPORTED_ABIS.toList())
    }

    override fun canInstall() = pm.canRequestPackageInstalls()

    override fun askPermission() {
        val i = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        Launch.sheet(app, i)
    }

    private fun signers(p: android.content.pm.PackageInfo): Set<String> {
        val s = p.signingInfo ?: return emptySet()
        val list = if (s.hasMultipleSigners()) s.apkContentsSigners else s.signingCertificateHistory
        return list.map { MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).joinToString("") { b -> "%02x".format(b) } }.toSet()
    }

    override fun verify(apk: File, minCode: Long): String? = try {
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val theirs = pm.getPackageArchiveInfo(apk.path, flags) ?: return "The downloaded file is not a valid app."
        val mine = pm.getPackageInfo(app.packageName, flags)
        when {
            theirs.packageName != app.packageName -> "The downloaded file is not Yanky."
            theirs.longVersionCode <= minCode || theirs.longVersionCode <= mine.longVersionCode -> "The downloaded file is not a newer version."
            signers(theirs).intersect(signers(mine)).isEmpty() -> "The downloaded file is signed by someone else, so it was not installed."
            else -> null
        }
    } catch (t: Throwable) { "The downloaded file could not be checked." }

    override fun install(apk: File) {
        val inst = pm.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setAppPackageName(app.packageName) }
        val id = inst.createSession(params)
        inst.openSession(id).use { s ->
            apk.inputStream().use { i -> s.openWrite("yanky.apk", 0, apk.length()).use { o -> i.copyTo(o); s.fsync(o) } }
            val pi = PendingIntent.getBroadcast(app, id, Intent(app, UpdateResultReceiver::class.java).setPackage(app.packageName), PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            s.commit(pi.intentSender)
        }
    }
}

/** Android calls this with the installer's progress. When it needs the person's OK it hands over its own confirm screen. Not exported. */
class UpdateResultReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.getIntExtra(PackageInstaller.EXTRA_STATUS, -1) == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            @Suppress("DEPRECATION") val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
            runCatching { c.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
    }
}
