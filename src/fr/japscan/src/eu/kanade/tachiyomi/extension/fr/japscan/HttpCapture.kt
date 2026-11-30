package eu.kanade.tachiyomi.extension.fr.japscan

import android.util.Log
import keiyoushi.network.Fetch
import keiyoushi.network.get
import kotlinx.coroutines.delay
import okhttp3.Headers
import okhttp3.OkHttpClient
import java.io.File
import kotlin.time.Duration.Companion.seconds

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
    /** What the site said about an answer, which is what decides the next move. */
    enum class CaptchaOutcome {
        /** The answer was taken; the chapter page is one request away. */
        Accepted,

        /** The token is good but the answer came sooner than a person could read the strips. */
        TooFast,

        /** The token is dead: another answer needs another puzzle. */
        Expired,

        /** The order was not the one the site expected. */
        Wrong,

        /** Validations are paused for a while; insisting spends the budget that is left. */
        RateLimited,

        /** The puzzle could not be read, so there is nothing to answer. */
        Unavailable,
    }

    /** What [chapterHtml] came back with. */
    sealed interface Markup {
        /** The chapter page, ready to decrypt, with the length the site stated if it stated one. */
        class Ok(val html: String, val pageCount: Int? = null) : Markup

        /** Cloudflare answered instead of the site: only a browser can pass it. */
        object Gate : Markup

        /** Anything else: refused, timed out, or a page without a payload. */
        object Failed : Markup
    }

    /**
     * Fetches the chapter markup, clearing the captcha when the site asks for one.
     *
     * @param solveCaptcha Called with the served HTML and the number of the attempt; returns what the
     * site answered, which decides whether the answer is worth another try.
     * @return The markup of the real chapter page, or why there is none.
     */
    suspend fun chapterHtml(
        chapterUrl: String,
        solveCaptcha: suspend (String, Int) -> CaptchaOutcome,
    ): Markup {
        val first = runCatchingCancellable { text(chapterUrl) }
        var html = first.getOrNull() ?: return failed(first.exceptionOrNull())
        // The page that carries the captcha also states the chapter's length, and it is this one
        // that arrives first: it is worth keeping, because the page served after the captcha has no
        // count at all.
        var stated = JapscanCrypto.pageCount(html)
        var rounds = 0
        // The gate is decided by the markup itself, not by the captcha markers: the real chapter
        // page ships the captcha bundle too, with `window.__captcha = { needed: false }`.
        while (!hasPage(html) && rounds < CAPTCHA_ROUNDS) {
            rounds++
            dump(html, "captcha-$rounds")
            val outcome = solveCaptcha(html, rounds - 1)
            Log.d("JapscanReader", "http: captcha round $rounds: $outcome")
            when (outcome) {
                // The site answered a puzzle it had just served: it wants a slower reader, and the
                // token is still good, so the wait happens here and the answer is sent again.
                CaptchaOutcome.TooFast -> {
                    delay(TOO_FAST_PAUSE)
                    continue
                }
                CaptchaOutcome.RateLimited, CaptchaOutcome.Unavailable -> {
                    // Every answer counts against a budget the site enforces, and a puzzle that
                    // could not even be read will not read better on the same page. Cloudflare is
                    // told apart from both: it is the one wall a browser can pass.
                    return if (JapscanCrypto.isGate(html)) Markup.Gate else Markup.Failed
                }
                CaptchaOutcome.Accepted, CaptchaOutcome.Expired, CaptchaOutcome.Wrong -> Unit
            }
            // A refused token is dead — the site says so itself — so the only way forward is a fresh
            // page, and with it a fresh puzzle.
            val again = runCatchingCancellable { text(chapterUrl) }
            html = again.getOrNull() ?: return failed(again.exceptionOrNull())
            if (stated == null) stated = JapscanCrypto.pageCount(html)
        }
        if (hasPage(html)) dump(html, "chapter")
        return if (hasPage(html)) {
            Markup.Ok(html, stated)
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
        /** How many fresh puzzles one chapter is worth: each one costs a request and a validation. */
        const val CAPTCHA_ROUNDS = 3

        /**
         * The wait the site wants between serving the strips and being answered.
         *
         * Every validation counts against a minute-long budget, so waiting longer than the strict
         * minimum is what keeps a chapter to one attempt instead of three.
         */
        val TOO_FAST_PAUSE = 3.seconds

        const val SPOOL_BUFFER = 64 * 1024
        val CACHE_BUSTER = java.util.Random()
    }
}
