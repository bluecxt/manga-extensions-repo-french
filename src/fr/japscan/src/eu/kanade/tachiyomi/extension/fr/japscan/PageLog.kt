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
 * Appends one line per page the CDN does not serve, so the shape of a honeypot can be studied.
 *
 * Nothing about an address says whether it is a page: a chapter's list carries entries that answer
 * nothing, and only asking finds them. Asking about every page up front is what the CDN refuses, so
 * the answer is taken where it costs nothing — when the reader asks for the page itself — and
 * written here. After enough chapters, the addresses that were refused can be compared with the ones
 * that were served, and a rule that needs no request may come out of it.
 */
internal object PageLog {
    /** Turns the recording on. It writes one short line per page that turns out not to exist. */
    const val ENABLED = true

    private const val FILE_NAME = "japscan-honeypots.jsonl"
    private val LOCK = Any()
    private val STAMP = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)

    /**
     * One chapter as it was served, every entry in order.
     *
     * The list is not the same from one load to the next: the entry that is not a page is injected
     * when the chapter is rendered, with a name and a position that are drawn each time. Two loads
     * of one chapter, compared, therefore name it — the real entries are the ones both have.
     */
    fun chapter(context: Context, chapterUrl: String, stated: Int?, paths: List<String>) {
        if (!ENABLED || paths.isEmpty()) return
        val line = runCatching {
            val names = JSONArray()
            paths.forEach { names.put(it.substringAfterLast('/')) }
            JSONObject()
                .put("kind", "chapter")
                .put("at", STAMP.format(Date()))
                .put("chapter", chapterUrl)
                .put("stated", stated ?: JSONObject.NULL)
                .put("count", paths.size)
                .put("names", names)
                .toString()
        }.getOrNull() ?: return
        append(context, line)
    }

    fun honeypot(context: Context, chapterUrl: String, index: Int, total: Int, path: String) {
        if (!ENABLED) return
        val name = path.substringAfterLast('/')
        val line = runCatching {
            JSONObject()
                .put("kind", "page")
                .put("at", STAMP.format(Date()))
                .put("chapter", chapterUrl)
                .put("index", index)
                .put("total", total)
                .put("path", path)
                .put("name", name)
                .put("suffix", name.substringAfterLast('.', "(none)").lowercase(Locale.US))
                .put("nameLength", name.substringBeforeLast('.').length)
                .toString()
        }.getOrNull() ?: return
        append(context, line)
        Log.d("JapscanReader", "collect: recorded page $index/$total as not a page ($name)")
    }

    private fun append(context: Context, line: String) {
        runCatching {
            val dir = context.getExternalFilesDir(null) ?: return
            synchronized(LOCK) { File(dir, FILE_NAME).appendText(line + "\n") }
        }.onFailure { Log.w("JapscanReader", "collect: could not write: ${it.message}") }
    }
}
