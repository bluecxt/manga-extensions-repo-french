package eu.kanade.tachiyomi.extension.fr.japscan

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.time.Duration.Companion.seconds

/**
 * Fetches a chapter page the way the site's own reader fetches it.
 *
 * The CDN answers Cloudflare's block page to every client that is not a browser — the same address
 * that a page fetch refuses opens fine as an `<img>` in a page of the site. So the bytes are taken
 * from such a page: a single hidden WebView, kept loaded on the site so the clearance and the origin
 * are the right ones, draws the image into a canvas and hands it back.
 *
 * The list of a chapter still comes from the markup, in a third of a second: only the pages the CDN
 * refuses travel through here.
 */
@SuppressLint("SetJavaScriptEnabled")
internal class ImageBridge(
    private val context: Context,
    private val userAgent: String?,
    private val siteUrl: String,
) {
    private val main = Handler(Looper.getMainLooper())

    /**
     * One page at a time.
     *
     * The reader prefetches five pages at once, and five of them refused at once used to reach the
     * WebView together: five loads raced on the same page, one timed out and the others inherited
     * its failure. Each question is asked in turn, and the answer is the same.
     */
    private val turn = Mutex()

    @Volatile
    private var webView: WebView? = null

    @Volatile
    private var siteReady = false

    /** Bytes of one page, or `null` when the browser could not produce them. */
    fun page(url: String): ByteArray? = runBlocking {
        withTimeoutOrNull(TIMEOUT) { turn.withLock { fetch(url) } }
    }

    private suspend fun fetch(url: String): ByteArray? {
        val view = ensureLoaded() ?: return null
        val done = CompletableDeferred<String?>()
        withContext(Dispatchers.Main) {
            // The script draws the image into a canvas and leaves a data URL behind; reading it is
            // then a plain expression, which is what `evaluateJavascript` can answer.
            view.evaluateJavascript(String.format(SCRIPT, url.toJs()), null)
            val tick = withTimeoutOrNull(CANVAS_TIMEOUT) {
                while (true) {
                    val value = CompletableDeferred<String>()
                    view.evaluateJavascript("String(window.$CALLBACK_RESULT || '')") { result ->
                        value.complete(result)
                    }
                    val text = value.await().trim().trim('"')
                    if (text.startsWith("data:image/")) {
                        done.complete(text)
                        break
                    }
                    if (text == "fail") {
                        done.complete(null)
                        break
                    }
                    kotlinx.coroutines.delay(POLL)
                }
            }
            if (tick == null) done.complete(null)
        }
        val value = done.await() ?: return null
        return decode(value)
    }

    /** A WebView on the site itself, so the image is asked from an origin the CDN accepts. */
    private suspend fun ensureLoaded(): WebView? {
        webView?.let { if (siteReady) return it }
        return withContext(Dispatchers.Main) {
            val view = webView ?: create().also { webView = it }
            if (siteReady) return@withContext view
            val loaded = CompletableDeferred<Boolean>()
            view.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    Log.d(TAG, "bridge: page finished $url")
                    if (!loaded.isCompleted) loaded.complete(true)
                }

                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: android.webkit.WebResourceError,
                ) {
                    // The main frame failing is the one error that explains a bridge that never
                    // loads: everything else is an asset the page can live without.
                    if (request.isForMainFrame) {
                        Log.w(TAG, "bridge: main frame failed ${error.errorCode} ${error.description}")
                        if (!loaded.isCompleted) loaded.complete(false)
                    }
                }

                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = false
            }
            view.loadUrl(siteUrl, emptyMap())
            val ok = withTimeoutOrNull(LOAD_TIMEOUT) { loaded.await() } ?: false
            // A timeout is not a failure: the page may still be on its way, and the next question
            // can use it. Only a main frame that errored gives up on this site.
            if (ok) siteReady = true
            Log.d(TAG, "bridge: site loaded=$ok")
            view.takeIf { ok || siteReady }
        }
    }

    private fun create(): WebView = WebView(context).apply {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.blockNetworkImage = false
        userAgent?.let { settings.userAgentString = it }
        setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        // A WebView never attached to a window is throttled to the point of never rendering.
        setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
    }

    private fun decode(dataUrl: String): ByteArray? = runCatching {
        val base64 = dataUrl.substringAfter(',')
        android.util.Base64.decode(base64, android.util.Base64.DEFAULT)
    }.getOrNull()

    fun close() {
        main.post {
            webView?.runCatching {
                stopLoading()
                destroy()
            }
            webView = null
            siteReady = false
        }
    }

    private companion object {
        const val TAG = "JapscanReader"
        val TIMEOUT = 25.seconds
        val LOAD_TIMEOUT = 20.seconds
        val CANVAS_TIMEOUT = 20.seconds
        val POLL = 120L

        /** Where the script leaves its answer; read back as a string. */
        const val CALLBACK_RESULT = "__japscanImage"

        /** The name the script writes to when it has an answer. */
        const val CALLBACK = CALLBACK_RESULT

        /**
         * `crossOrigin` is what makes the canvas readable: the CDN allows the site's origin, and the
         * page is loaded from it. Without it the canvas is tainted and `toDataURL` throws.
         */
        val SCRIPT = """
            (function(){
              window.$CALLBACK_RESULT = '';
              var img = new Image();
              img.crossOrigin = 'anonymous';
              img.onload = function(){
                try {
                  var c = document.createElement('canvas');
                  c.width = img.naturalWidth; c.height = img.naturalHeight;
                  var ctx = c.getContext('2d');
                  ctx.drawImage(img, 0, 0);
                  window.$CALLBACK_RESULT = c.toDataURL('image/jpeg', 0.98);
                } catch (e) { window.$CALLBACK_RESULT = 'fail'; }
              };
              img.onerror = function(){ window.$CALLBACK_RESULT = 'fail'; };
              img.src = '%s';
            })();
        """.trimIndent()

        fun String.toJs(): String = replace("\\", "\\\\").replace("'", "\\'")
    }
}

/** Keeps the bytes of the pages already fetched here, so a re-read costs nothing. */
internal class ImageCache(dir: File) {
    private val root = File(dir, "japscan-bridge").apply { mkdirs() }

    fun get(url: String): ByteArray? = runCatching {
        val file = File(root, name(url))
        if (file.exists() && file.length() > 0) file.readBytes() else null
    }.getOrNull()

    fun put(url: String, bytes: ByteArray) {
        runCatching { File(root, name(url)).writeBytes(bytes) }
    }

    private fun name(url: String): String = Integer.toHexString(url.hashCode()) + "-" + url.substringAfterLast('/').takeLast(24)

    fun trim(maxFiles: Int = 400) {
        runCatching {
            root.listFiles()?.sortedByDescending { it.lastModified() }?.drop(maxFiles)?.forEach { it.delete() }
        }
    }
}
