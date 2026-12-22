// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package com.yanky.android.runner

import android.content.Context
import android.net.wifi.WifiManager
import android.os.PowerManager

/**
 * A partial wake lock and a Wi-Fi lock, held only while a download is really moving. Without them the phone may sleep the CPU or the Wi-Fi
 * radio during a long download with the screen off. Both are released as soon as nothing runs, the queue is held (no internet, paused) or
 * the service goes away. Every call is safe to repeat. Two locks, one switch: [set].
 */
class WorkLocks(ctx: Context) {
    private val power = ctx.applicationContext.getSystemService(PowerManager::class.java)
    private val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val cpu: PowerManager.WakeLock? = runCatching { power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Yanky:download").apply { setReferenceCounted(false) } }.getOrNull()
    @Suppress("DEPRECATION")
    private val radio: WifiManager.WifiLock? = runCatching { wifi?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "Yanky:download")?.apply { setReferenceCounted(false) } }.getOrNull()
    @Volatile var held = false; private set

    @Synchronized fun set(on: Boolean) {
        if (on == held) return
        held = on
        // A wake lock must never outlive its need: the timeout is a safety net, the watcher renews it every few seconds while jobs run.
        if (on) { runCatching { cpu?.acquire(SAFETY_MS) }; runCatching { radio?.acquire() } }
        else { runCatching { if (cpu?.isHeld == true) cpu.release() }; runCatching { if (radio?.isHeld == true) radio.release() } }
    }

    /** Called on every watcher tick while locks are wanted, so the safety timeout never expires during a real download. */
    @Synchronized fun renew() { if (held) runCatching { cpu?.acquire(SAFETY_MS) } }

    private companion object { const val SAFETY_MS = 60_000L }
}
