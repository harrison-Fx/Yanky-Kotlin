// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package com.yanky.android.adapters

import android.app.Application
import yanky.engine.LicenceSource

/** The licence list and texts shipped in assets/licences. "@VERSION@" in the list is replaced by this build's version name. */
class AssetLicences(private val app: Application) : LicenceSource {
    private fun read(name: String): String? = try { app.assets.open("licences/$name").use { it.readBytes().toString(Charsets.UTF_8) } } catch (t: java.io.IOException) { null }

    override fun list(): String? = read("licences.json")?.replace("@VERSION@", version())

    /** Only a plain id is read (the engine already checks it); the file name is never built from anything else. */
    override fun text(id: String): String? = if (id.contains('/') || id.contains('\\') || id.contains("..")) null else read("$id.txt")

    private fun version(): String = try { app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: "" } catch (t: Exception) { "" }
}
