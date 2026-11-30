package eu.kanade.tachiyomi.extension.fr.japscan

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Appends one line per chapter to a file, so the shape of a chapter can be studied offline.
 *
 * A chapter's list carries entries the CDN does not serve, and nothing in an address says which.
 * What decides it is the answer of the CDN, so this records the answer rather than a guess: every
 * entry with its address, its suffix, and whether it was served. The lines are one JSON object each
 * and appended, so chapters repeat as often as they are opened, and a month of them can be read by
 * anything that reads JSON lines.
 */
internal object PageLog {
    /** Turns the recording on; the check is then always made, so there is something to record. */
    const val ENABLED = true

    private const val FILE_NAME = "japscan-pages.jsonl"
    private val LOCK = Any()
    private val STAMP = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)

    /** One entry of a chapter's list, as the CDN answered for it. */
    data class Entry(val path: String, val served: Boolean)

    fun record(
        context: Context,
        chapterUrl: String,
        stated: Int?,
        entries: List<Entry>,
    ) {
        if (!ENABLED || entries.isEmpty()) return
        val line = runCatching { line(chapterUrl, stated, entries) }.getOrNull() ?: return
        runCatching {
            val dir = context.getExternalFilesDir(null) ?: return
            synchronized(LOCK) {
                File(dir, FILE_NAME).appendText(line + "\n")
            }
            Log.d("JapscanReader", "collect: recorded ${entries.size} entries for $chapterUrl")
        }.onFailure { Log.w("JapscanReader", "collect: could not write: ${it.message}") }
    }

    private fun line(chapterUrl: String, stated: Int?, entries: List<Entry>): String {
        val pages = JSONArray()
        entries.forEachIndexed { index, entry ->
            pages.put(
                JSONObject()
                    .put("index", index + 1)
                    .put("path", entry.path)
                    .put("name", entry.path.substringAfterLast('/'))
                    .put("suffix", suffix(entry.path))
                    .put("served", entry.served),
            )
        }
        val bySuffix = entries.groupingBy { suffix(it.path) }.eachCount()
        return JSONObject()
            .put("at", STAMP.format(Date()))
            .put("chapter", chapterUrl)
            .put("stated", stated ?: JSONObject.NULL)
            .put("count", entries.size)
            .put("served", entries.count { it.served })
            .put("suffixes", JSONObject(bySuffix as Map<*, *>))
            .put("pages", pages)
            .toString()
    }

    /** What an address says the file is, which is the only thing about it that can be read. */
    private fun suffix(path: String): String = path.substringAfterLast('/').substringAfterLast('.', "(none)").lowercase(Locale.US)
}
