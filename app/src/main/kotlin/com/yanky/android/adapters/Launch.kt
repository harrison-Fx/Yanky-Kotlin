// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package com.yanky.android.adapters

import android.app.Activity
import android.content.Context
import android.content.Intent
import java.lang.ref.WeakReference

/**
 * Starts a system sheet (share / "open with" chooser). From the visible screen it is started as part of that screen, so it slides over it;
 * started from the app context with NEW_TASK, Android animates a task switch and the page jerks up and back down behind the sheet.
 */
object Launch {
    @Volatile private var front: WeakReference<Activity>? = null
    fun resumed(a: Activity) { front = WeakReference(a) }
    fun paused(a: Activity) { if (front?.get() === a) front = null }

    fun sheet(app: Context, intent: Intent) {
        val a = front?.get()
        if (a != null && !a.isFinishing) a.startActivity(intent) else app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
