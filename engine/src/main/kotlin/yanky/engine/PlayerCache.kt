// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package yanky.engine

import java.io.File

/**
 * Housekeeping for the downloader's cache directory, which holds processed YouTube player scripts (about 5 MB each).
 * One sub-directory per version of the downloader ([source]), so an update starts empty; the [keep] most recently used
 * player files are kept. Holds public scripts only, no cookies.
 */
class PlayerCache(private val root: File, private val source: File, private val keep: Int = 3) {
    /** The cache directory for the downloader as it is now. */
    fun dir(): File = File(root, Integer.toHexString("${source.length()}/${source.lastModified()}".hashCode()))

    @Synchronized fun tidy() {
        val now = dir()
        root.listFiles()?.filter { it.name != now.name }?.forEach { it.deleteRecursively() }
        val players = File(now, SECTION).listFiles()?.filter { it.isFile }.orEmpty()
        players.filter { it.name.startsWith(PLAYER) }.sortedByDescending { it.lastModified() }.drop(keep).forEach { it.delete() }
    }

    @Synchronized fun clear() { root.deleteRecursively() }

    companion object {
        private const val SECTION = "challenge-solver"
        private const val PLAYER = "player"
        private val marker = Regex("YankyPlayerCache (hit|miss|unreadable)(?: (\\S+))?")

        /** The log line for what the plugin printed, or null if [line] is something else. */
        fun note(line: String): String? {
            val m = marker.find(line) ?: return null
            val id = m.groupValues[2].take(8)
            return when (m.groupValues[1]) {
                "hit" -> "Player cache: hit ($id)"
                "miss" -> "Player cache: miss ($id, first time for this player, slower)"
                else -> "Player cache: the saved player did not work, solving again"
            }
        }
    }
}
