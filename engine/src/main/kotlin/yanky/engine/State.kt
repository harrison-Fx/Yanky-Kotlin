// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 harrison-Fx
package yanky.engine

import java.io.File

/** Settings and the persisted job list. Both survive damaged files: bad content falls back to .bak, then to defaults. */
class State(val dir: File, hook: CrashHook? = null) {
    companion object {
        val DEFAULTS: Map<String, Any?> = linkedMapOf(
            "quality" to "best", "audio_only" to false, "concurrency" to 2L,
            "skip_seen" to true, "max_attempts" to 3L, "stall_ms" to 120_000L,
            "audio_format" to "original", "audio_quality" to "standard",
            "theme" to "system", "clipboard_links" to true, "update_check" to true,
            "debug_mode" to false, "beta_note_seen" to false, "archive_lookup" to true, "archive_ask" to true, "archive_remember" to true, "player_video" to "", "player_audio" to "",
        )
        /** The colours the app follows: the phone's own setting, or a fixed choice. */
        val THEMES = listOf("system", "light", "dark")
        /** An app as the person chose it to play files: "package/class", or "" for "ask each time". */
        val APP_ID = Regex("[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+")
        private val isObj = { t: String -> Json.parse(t) is Map<*, *> }
    }
    private val settingsFile = AtomicFile(File(dir, "settings.json"), hook)
    private val jobsFile = AtomicFile(File(dir, "jobs.json"), hook)
    private var settings: MutableMap<String, Any?> = load()

    private fun load(): MutableMap<String, Any?> {
        val raw = settingsFile.read(isObj)?.let { Json.parse(it) as Map<*, *> } ?: emptyMap<Any?, Any?>()
        val out = LinkedHashMap<String, Any?>(DEFAULTS)
        for ((k, v) in raw) {
            val key = k as? String ?: continue
            val d = DEFAULTS[key]
            // Known keys must keep their default's type; unknown keys are kept as-is (forward compatibility).
            if (d == null || (sameType(d, v) && allowed(key, v))) out[key] = if (d is Long && v is Double) v.toLong() else v
        }
        return out
    }
    private fun sameType(d: Any?, v: Any?) = when (d) {
        is String -> v is String
        is Boolean -> v is Boolean
        is Long -> v is Long || (v is Double && v == Math.floor(v))
        else -> false
    }

    /** Settings that only take a fixed list of words. */
    private fun allowed(key: String, v: Any?) = when (key) {
        "audio_format" -> v in AUDIO_FORMATS
        "audio_quality" -> v in AUDIO_QUALITIES
        "theme" -> v in THEMES
        "player_video", "player_audio" -> v is String && (v.isEmpty() || (v.length <= 200 && APP_ID.matches(v)))
        "concurrency" -> (v as? Number)?.toLong() in 1L..8L
        "max_attempts" -> (v as? Number)?.toLong() in 1L..10L
        else -> true
    }

    @Synchronized fun get(key: String): Any? = settings[key]
    @Synchronized fun all(): Map<String, Any?> = LinkedHashMap(settings)
    /** Told after a setting changed (outside the lock), so sleeping workers can look again. */
    @Volatile var onChange: () -> Unit = {}

    fun set(key: String, value: Any?): Boolean = store(key, value).also { if (it) onChange() }

    @Synchronized private fun store(key: String, value: Any?): Boolean {
        val d = DEFAULTS[key]
        if (d != null && !sameType(d, value)) return false
        if (!allowed(key, value)) return false
        if (key.isEmpty() || key.length > 64) return false
        val v = if (d is Long && value is Double) value.toLong() else value
        settings[key] = v
        settingsFile.write(Json.write(settings), isObj)
        return true
    }

    fun loadJobs(): List<Map<String, Any?>> {
        val t = jobsFile.read { Json.parse(it).let { j -> j is Map<*, *> && j["jobs"] is List<*> } } ?: return emptyList()
        @Suppress("UNCHECKED_CAST")
        return ((Json.parse(t) as Map<*, *>)["jobs"] as List<*>).filterIsInstance<Map<String, Any?>>()
    }
    fun saveJobs(jobs: List<Map<String, Any?>>) =
        jobsFile.write(Json.write(mapOf("v" to 1L, "jobs" to jobs))) { Json.parse(it).let { j -> j is Map<*, *> && j["jobs"] is List<*> } }
}
