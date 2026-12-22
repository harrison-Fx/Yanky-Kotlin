// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package com.yanky.android.adapters

import android.app.Application
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.DocumentsContract
import yanky.engine.FolderOpener

/** Opens Download/Yanky (or a folder inside it) in the system file app; if that app cannot show the folder, the Downloads list opens instead. */
class AndroidFolderOpener(private val app: Application) : FolderOpener {
    override fun open(folder: String) {
        val rel = "Download/Yanky" + if (folder.isEmpty()) "" else "/$folder"
        val uri = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:$rel")
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try { app.startActivity(view) } catch (_: ActivityNotFoundException) {
            app.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}
