// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package com.yanky.android.adapters

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import yanky.engine.NetworkState
import java.util.concurrent.CopyOnWriteArrayList

/** Engine `NetworkState` port: "online" means Android has validated that the default network reaches the internet. */
class AndroidNetworkState(app: Application) : NetworkState {
    private val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val lost = CopyOnWriteArrayList<() -> Unit>()

    init {
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (usable(caps)) listeners.forEach { it() }
            }
            override fun onLost(network: Network) { lost.forEach { it() } }
        })
    }

    private fun usable(c: NetworkCapabilities) =
        c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)

    // If Android cannot say, assume online: the normal retry rules then apply.
    override fun isOnline(): Boolean = runCatching {
        val n = cm.activeNetwork ?: return false
        cm.getNetworkCapabilities(n)?.let { usable(it) } ?: false
    }.getOrDefault(true)

    /** Not metered = ordinary Wi-Fi; a mobile-data plan or a hotspot flagged as metered is not. */
    override fun isUnmetered(): Boolean = runCatching {
        cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
    }.getOrDefault(false)

    override fun onOnline(cb: () -> Unit) { listeners.add(cb) }
    override fun onOffline(cb: () -> Unit) { lost.add(cb) }
}
