package eu.kanade.tachiyomi.extension.fr.japscan.capture

import android.util.Log
import eu.kanade.tachiyomi.extension.fr.japscan.CACHE_FILE_PREFIX
import java.io.File
import kotlin.time.Duration.Companion.hours

/**
 * Keeps the page list of a chapter around for a short while, and reclaims old spooled pages.
 *
 * A chapter is captured twice in a row in normal use: once when the reader opens it, once when the
 * user downloads it. Reusing the list the second time is what makes a download cost nothing.
 */
internal class PageStore(private val cacheDir: File) {
    private data class Entry(val paths: List<String>, val savedAt: Long)

    private val entries = object : LinkedHashMap<String, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>): Boolean = size > CAPACITY
    }

    @Volatile
    private var lastSweepAt = 0L

    /** The spooled pages of [chapterUrl], or `null` when the entry is stale or its files are gone. */
    fun get(chapterUrl: String): List<String>? = synchronized(entries) {
        val entry = entries[chapterUrl] ?: return null
        val expired = System.currentTimeMillis() - entry.savedAt > TTL_MS
        val missing = entry.paths.any { !File(it).exists() }
        if (expired || missing) {
            entries.remove(chapterUrl)
            return null
        }
        entry.paths
    }

    /** Stores a **complete** capture for [chapterUrl]: a partial one must never be served again. */
    fun remember(chapterUrl: String, paths: List<String>) = synchronized(entries) {
        entries[chapterUrl] = Entry(paths, System.currentTimeMillis())
        Log.d(LOG_TAG, "page list cached for $chapterUrl (${paths.size} pages)")
    }

    /** Deletes the spooled pages of chapters nobody is reading any more. */
    fun sweep() {
        val now = System.currentTimeMillis()
        if (now - lastSweepAt < SWEEP_INTERVAL_MS) return
        lastSweepAt = now
        val cutoff = now - 24.hours.inWholeMilliseconds
        cacheDir.listFiles()?.forEach {
            if (it.name.startsWith(CACHE_FILE_PREFIX) && it.lastModified() < cutoff) it.delete()
        }
    }

    private companion object {
        const val LOG_TAG = "JapscanReader"

        /** How long a captured page list is reused (read then download). */
        const val TTL_MS = 15 * 60 * 1000L

        /** Number of chapters kept in the cache. */
        const val CAPACITY = 30

        /** Minimum delay between two sweeps of the spool directory. */
        const val SWEEP_INTERVAL_MS = 60 * 60 * 1000L
    }
}
