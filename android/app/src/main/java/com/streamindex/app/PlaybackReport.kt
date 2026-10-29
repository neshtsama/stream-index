package com.streamindex.app

/**
 * Hands "where did the user stop watching" from the native player to the web pages
 * (they save it as Continue Watching). Kept in memory only: the pages collect it as soon as
 * the app comes back to the foreground. Only the newest report per file is kept.
 */
object PlaybackReport {
    class Entry(
        val fileName: String,
        val positionMs: Long,
        val durationMs: Long,
        val finished: Boolean,
        val at: Long
    )

    private const val MAX_ENTRIES = 50
    private val latest = LinkedHashMap<String, Entry>()

    @Synchronized
    fun add(fileName: String, positionMs: Long, durationMs: Long, finished: Boolean) {
        latest.remove(fileName) // re-insert so the newest report is also the last one
        latest[fileName] = Entry(fileName, positionMs, durationMs, finished, System.currentTimeMillis())
        while (latest.size > MAX_ENTRIES) latest.remove(latest.keys.first())
    }

    /** Returns everything collected so far, oldest first, and empties the list. */
    @Synchronized
    fun drain(): List<Entry> {
        val out = latest.values.toList()
        latest.clear()
        return out
    }
}