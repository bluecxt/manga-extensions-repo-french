package eu.kanade.tachiyomi.extension.fr.japscan.capture

import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import eu.kanade.tachiyomi.extension.fr.japscan.CACHE_FILE_PREFIX
import eu.kanade.tachiyomi.extension.fr.japscan.crypto.AlphabetHook
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import java.io.File
import java.util.Collections
import java.util.UUID

/**
 * The only channel between the page and the capture: every script reports here.
 *
 * A capture rearms this object before it starts, so the state it reads when the page answers always
 * belongs to the capture that is running — the WebView itself is reused across chapters.
 */
internal class JsBridge(private val cacheDir: File) {
    /** Completed when the site's reader finished pumping every page. */
    @Volatile
    var done = CompletableDeferred<Unit>()
        private set

    /** Signalled on every page or progress event; the reader capture waits on it. */
    val activity = Channel<Unit>(Channel.CONFLATED)

    /** Completed when a page posted its markup. */
    @Volatile
    var markupArrived = CompletableDeferred<Unit>()
        private set

    /** Completed with the alphabet the page's own bundle computed. */
    @Volatile
    var alphabetArrived = CompletableDeferred<String>()
        private set

    /** Completed with `ok <n>` or `fail <reason>` once the in-page download finished. */
    @Volatile
    var fetchFinished = CompletableDeferred<String>()
        private set

    /** Markup the page posted (`outerHTML` or the text of a fetch). */
    @Volatile
    var markup: String? = null
        private set

    /** Alphabet recovered from the page, when the hook saw the bundle substitute. */
    @Volatile
    var alphabet: String? = null
        private set

    /** Why the in-page markup fetch failed, for the log. */
    @Volatile
    var markupFailure: String? = null
        private set

    /** Set when the WebView landed on the site's own captcha page during this capture. */
    @Volatile
    var captchaSeen = false
        private set

    /** Set when the WebView was stopped by a Cloudflare challenge instead. */
    @Volatile
    var cloudflareSeen = false
        private set

    /** The captcha page as the WebView saw it, so the same solver can run on it. */
    @Volatile
    var captchaPageHtml: String? = null
        private set

    /** Socket the pages of the current capture are uploaded to, when one could be started. */
    @Volatile
    var receiver: PageReceiver? = null
        private set

    private val savedPaths: MutableList<String> = Collections.synchronizedList(mutableListOf())

    // Fresh per capture: reusing the previous tag would overwrite pages the reader or the
    // downloader still has open.
    @Volatile
    private var sessionTag = newSessionTag()

    /** Files the JS bridge received, in call order. */
    fun snapshot(): List<String> = synchronized(savedPaths) { savedPaths.toList() }

    /** Rearms the bridge for a capture that drives the site's reader. */
    fun beginReaderCapture(receiver: PageReceiver?) {
        done = CompletableDeferred()
        captchaSeen = false
        cloudflareSeen = false
        captchaPageHtml = null
        this.receiver = receiver
        sessionTag = newSessionTag()
        synchronized(savedPaths) { savedPaths.clear() }
        // Drop anything the previous chapter's driver left queued.
        while (activity.tryReceive().isSuccess) { }
        beginMarkup()
    }

    /** Rearms the bridge for a capture that only reads the page. */
    fun beginMarkup() {
        markupArrived = CompletableDeferred()
        alphabetArrived = CompletableDeferred()
        fetchFinished = CompletableDeferred()
        markup = null
        alphabet = null
        markupFailure = null
        captchaSeen = false
        cloudflareSeen = false
        captchaPageHtml = null
    }

    /** Rearms the in-page download state only, keeping what the page already reported. */
    fun beginFetch() {
        fetchFinished = CompletableDeferred()
    }

    @JavascriptInterface
    @Suppress("UNUSED")
    fun pageMarkup(html: String) {
        markup = html
        activity.trySend(Unit)
        markupArrived.complete(Unit)
    }

    @JavascriptInterface
    @Suppress("UNUSED")
    fun markupFailed(reason: String) {
        markupFailure = reason
        activity.trySend(Unit)
        markupArrived.complete(Unit)
    }

    @JavascriptInterface
    @Suppress("UNUSED")
    fun alphabetFound(alphabet: String) {
        if (alphabet.length != AlphabetHook.LENGTH) return
        this.alphabet = alphabet
        alphabetArrived.complete(alphabet)
    }

    @JavascriptInterface
    @Suppress("UNUSED")
    fun fetchStatus(status: String) {
        activity.trySend(Unit)
        fetchFinished.complete(status)
    }

    @JavascriptInterface
    @Suppress("UNUSED")
    fun savePage(payload: String) {
        activity.trySend(Unit)
        // The JS side strips the `data:image/…;base64,` header, so the payload is decoded as it
        // arrives: no ~700 KB copy per page on the Java heap. A data URI is still accepted.
        val base64 = if (payload.startsWith("data:")) payload.substring(payload.indexOf(',') + 1) else payload
        if (base64.isEmpty()) {
            Log.d(LOG_TAG, "savePage: empty payload")
            return
        }
        runCatching {
            val startedAt = System.nanoTime()
            val bytes = Base64.decode(base64, Base64.DEFAULT)
            val decodedAt = System.nanoTime()
            synchronized(savedPaths) {
                val file = File(cacheDir, "$sessionTag-${savedPaths.size}.bin")
                file.writeBytes(bytes)
                val writtenAt = System.nanoTime()
                savedPaths.add(file.absolutePath)
                // One line per 25 pages: the driver logs the aggregate at the end.
                if (savedPaths.size % 25 == 0) {
                    Log.d(
                        LOG_TAG,
                        "savePage: page ${savedPaths.size} (${bytes.size} bytes, " +
                            "decode=${(decodedAt - startedAt) / 1_000_000}ms " +
                            "write=${(writtenAt - decodedAt) / 1_000_000}ms " +
                            "chars=${payload.length})",
                    )
                }
            }
        }.onFailure { Log.w(LOG_TAG, "savePage failed: ${it.message}") }
    }

    @JavascriptInterface
    @Suppress("UNUSED")
    fun resetPages() {
        synchronized(savedPaths) {
            savedPaths.forEach { runCatching { File(it).delete() } }
            savedPaths.clear()
        }
        receiver?.clear()
        Log.d(LOG_TAG, "resetPages: cache cleared")
    }

    @JavascriptInterface
    @Suppress("UNUSED")
    fun captchaNeeded() {
        captchaSeen = true
        activity.trySend(Unit)
    }

    @JavascriptInterface
    @Suppress("UNUSED")
    fun cloudflareNeeded() {
        cloudflareSeen = true
        activity.trySend(Unit)
    }

    @JavascriptInterface
    @Suppress("UNUSED")
    fun captchaPage(html: String) {
        captchaPageHtml = html
        activity.trySend(Unit)
    }

    @JavascriptInterface
    @Suppress("UNUSED")
    fun keepAlive() {
        activity.trySend(Unit)
    }

    @JavascriptInterface
    @Suppress("UNUSED")
    fun log(message: String) {
        Log.d(LOG_TAG, message)
    }

    @JavascriptInterface
    @Suppress("UNUSED")
    fun passDone() {
        done.complete(Unit)
        activity.trySend(Unit)
    }

    private fun newSessionTag(): String = "$CACHE_FILE_PREFIX${System.currentTimeMillis()}-${UUID.randomUUID()}"

    private companion object {
        const val LOG_TAG = "JapscanReader"
    }
}
