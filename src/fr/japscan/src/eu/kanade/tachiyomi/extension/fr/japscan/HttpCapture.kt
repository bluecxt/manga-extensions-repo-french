package eu.kanade.tachiyomi.extension.fr.japscan

import android.util.Log
import keiyoushi.network.Fetch
import keiyoushi.network.get
import okhttp3.Headers
import okhttp3.OkHttpClient
import java.io.File

/**
 * Reads a chapter over HTTP instead of driving the site's reader in a WebView.
 *
 * Japscan publishes everything needed in the HTML it serves: the ciphertext, its parameters and,
 * on the CDN, plain JPEGs. One request for the markup and one per image, all in parallel, replace
 * a navigation, a script render and a blob upload per page.
 *
 * @param client The source client, so Cloudflare clearance and cookies are shared with the app.
 * @param headers Headers of the source, including the user agent the clearance was issued for.
 * @param baseUrl Site root, used for the image `Referer`.
 * @param cdnUrl Base URL of the image CDN.
 */
internal class HttpCapture(
    private val client: OkHttpClient,
    private val headers: Headers,
    private val baseUrl: String,
    private val cdnUrl: String,
    /** Directory a rejected markup is dumped to, for diagnosing the gate. */
    private val debugDir: File? = null,
) {
    /**
     * Outcome of [spool].
     *
     * @property paths Absolute paths of the spooled pages, in page order.
     * @property requested Pages the chapter announced.
     * @property elapsedMs Wall time of the whole download.
     */
    data class Spool(
        val paths: List<String>,
        val requested: Int,
        val elapsedMs: Long,
        /** The CDN refused the probe: this client has no business asking again right now. */
        val refused: Boolean = false,
    ) {
        val complete: Boolean get() = paths.size == requested
    }

    /** What [chapterHtml] came back with. */
    sealed interface Markup {
        /** The chapter page, ready to decrypt. */
        class Ok(val html: String) : Markup

        /** Cloudflare answered instead of the site: only a browser can pass it. */
        object Gate : Markup

        /** Anything else: refused, timed out, or a page without a payload. */
        object Failed : Markup
    }

    /**
     * Fetches the chapter markup, clearing the captcha when the site asks for one.
     *
     * @param solveCaptcha Called with the served HTML; returns `true` once the site accepted an
     * answer, which is then followed by a fresh GET.
     * @return The markup of the real chapter page, or why there is none.
     */
    suspend fun chapterHtml(chapterUrl: String, solveCaptcha: (String) -> Boolean): Markup {
        val first = runCatchingCancellable { text(chapterUrl) }
        var html = first.getOrNull() ?: return failed(first.exceptionOrNull())
        var rounds = 0
        // The gate is decided by the markup itself, not by the captcha markers: the real chapter
        // page ships the captcha bundle too, with `window.__captcha = { needed: false }`.
        while (!hasPage(html) && rounds < CAPTCHA_ROUNDS) {
            rounds++
            dump(html, "captcha-$rounds")
            val solved = solveCaptcha(html)
            Log.d("JapscanReader", "http: gate round $rounds solved=$solved")
            if (!solved) {
                // A page the site will not hand over and no captcha to answer is Cloudflare's, and
                // no amount of asking again changes that: the caller is told, so it can point at the
                // WebView instead of spending a capture on the same wall.
                return if (JapscanCrypto.isGate(html)) Markup.Gate else Markup.Failed
            }
            val again = runCatchingCancellable { text(chapterUrl) }
            html = again.getOrNull() ?: return failed(again.exceptionOrNull())
        }
        return if (hasPage(html)) {
            Markup.Ok(html)
        } else if (JapscanCrypto.isGate(html)) {
            Markup.Gate
        } else {
            Markup.Failed
        }
    }

    /**
     * Classifies a markup request that never produced a body.
     *
     * A challenge is not always a page: the app interrupts the request before the body arrives, and
     * the ten seconds this source allows can run out while that retry loop is still going. Both look
     * exactly like "no markup", which is why the failure itself is read here — its name or message
     * says Cloudflare — and why it is logged, so a gate that arrives some other way is recognised
     * next time instead of being reported as an unreadable chapter.
     */
    private fun failed(cause: Throwable?): Markup {
        if (cause != null) {
            Log.w(
                "JapscanReader",
                "http: markup failed: ${cause::class.java.simpleName}: ${cause.message ?: "(no message)"}",
            )
        }
        val name = cause?.let { it::class.java.name } ?: ""
        val message = cause?.message ?: ""
        val challenge = name.contains("cloudflare", ignoreCase = true) ||
            message.contains("challenge", ignoreCase = true)
        return if (challenge) Markup.Gate else Markup.Failed
    }

    /** Reports whether [html] carries a chapter payload, which a gated page never does. */
    fun hasPage(html: String): Boolean = JapscanCrypto.config(html)?.payload?.isNotEmpty() == true

    /** Writes [html] next to the app's external files so it can be pulled with adb. */
    private fun dump(html: String, name: String) {
        val dir = debugDir ?: return
        runCatching {
            dir.mkdirs()
            File(dir, "japscan-http-$name.html").writeText(html)
            Log.d("JapscanReader", "http: dumped ${html.length} chars to ${File(dir, "japscan-http-$name.html")}")
        }
    }

    private suspend fun text(url: String): String? = runCatchingCancellable {
        client.get(url, headers, Fetch.NONE, ensureSuccess = false).use { response ->
            Log.d("JapscanReader", "http: GET ${response.code} ${response.body.contentLength()}B ${response.request.url}")
            if (response.isSuccessful) response.body.string() else null
        }
    }.onFailure { Log.w("JapscanReader", "http: GET $url failed: ${it.message}") }.getOrNull()

    /** Absolute CDN URL of a decrypted path, with the cache-busting parameter of this chapter. */
    fun url(path: String, cacheBuster: String): String {
        val absolute = when {
            path.startsWith("http") -> path
            path.startsWith("/") -> cdnUrl + path
            else -> "$cdnUrl/$path"
        }
        return if (absolute.contains('?')) "$absolute&be=$cacheBuster" else "$absolute?be=$cacheBuster"
    }

    private companion object {
        /** 8 in flight saturates a mobile link without hammering the CDN. */
        const val CAPTCHA_ROUNDS = 3

        const val SPOOL_BUFFER = 64 * 1024
        val CACHE_BUSTER = java.util.Random()
    }
}
