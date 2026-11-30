package eu.kanade.tachiyomi.extension.fr.japscan

import android.util.Log
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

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
            val outcome = solveCaptcha(html, rounds - 1)
            Log.d("JapscanReader", "http: captcha round $rounds: $outcome")
            when (outcome) {
                // Every refusal kills the token, \`too_fast\` included: answering the same one again
                // is what made a chapter fail on \`expired\` right after a \`too_fast\`, on a page that
                // had not even changed. A refusal of any kind means a fresh page and a fresh puzzle.
                CaptchaOutcome.RateLimited, CaptchaOutcome.Unavailable -> {
                    // Every answer counts against a budget the site enforces, and a puzzle that
                    // could not even be read will not read better on the same page. Cloudflare is
                    // told apart from both: it is the one wall a browser can pass.
                    val gate = JapscanCrypto.isGate(html)
                    val handed = if (gate) "a gate" else "a failure"
                    Log.w("JapscanReader", "http: captcha $outcome on $chapterUrl, handed over as $handed")
                    return if (gate) Markup.Gate else Markup.Failed
                }
                CaptchaOutcome.Accepted, CaptchaOutcome.TooFast, CaptchaOutcome.Expired, CaptchaOutcome.Wrong -> Unit
            }
            // A refused token is dead — the site says so itself — so the only way forward is a fresh
            // page, and with it a fresh puzzle.
            val again = runCatchingCancellable { text(chapterUrl) }
            html = again.getOrNull() ?: return failed(again.exceptionOrNull())
            if (stated == null) stated = JapscanCrypto.pageCount(html)
        }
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
     * next time instead of being reported as an unreadable chapter. The failure reaches this
     * function because [text] rethrows it rather than answering `null`: swallowing it here is what
     * once turned every Cloudflare refusal into "this chapter cannot be read", hints and all.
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
            message.contains("cloudflare", ignoreCase = true) ||
            message.contains("challenge", ignoreCase = true)
        return if (challenge) Markup.Gate else Markup.Failed
    }

    /** Reports whether [html] carries a chapter payload, which a gated page never does. */
    fun hasPage(html: String): Boolean = JapscanCrypto.config(html)?.payload?.isNotEmpty() == true

    /**
     * The body of [url], read as it arrives instead of all at once.
     *
     * Cloudflare does not refuse a challenger, it stops answering it: the request then sits until
     * the budget runs out, which is a quarter of a minute spent to say "blocked". The page it serves
     * while it guards a site says so in its first bytes — its title — so the read stops the moment
     * that title is in hand. A page of the site is recognised the same way, by the closing tag.
     *
     * A failure is rethrown rather than answered with `null`, because the caller is the one that can
     * tell a challenge from a page it cannot read: a challenge ends in the one instruction that
     * passes it, anything else in a chapter that cannot be read.
     */
    private suspend fun text(url: String): String? = runCatchingCancellable {
        val request = Request.Builder().url(url).headers(headers).build()
        client.newCall(request).execute().use { response ->
            val answered = "http: GET ${response.code} ${response.body.contentLength()}B ${request.url}"
            if (response.isSuccessful) {
                Log.d("JapscanReader", answered)
            } else {
                // A request the site would not answer is the first fact of a failure, and the only
                // one this layer knows: it is said at the level of a failure, not of a trace.
                Log.w("JapscanReader", answered)
            }
            if (!response.isSuccessful) return@use null

            val source = response.body.source()
            val buffer = okio.Buffer()
            val text = StringBuilder()
            val budget = TimeSource.Monotonic.markNow()
            while (true) {
                val read = source.read(buffer, CHUNK_SIZE)
                if (read == -1L) break
                text.append(buffer.readUtf8())
                if (JapscanCrypto.isGate(text.toString())) {
                    Log.w("JapscanReader", "http: the gate announced itself after ${text.length} chars")
                    break
                }
                if (text.endsWith(DOCUMENT_END)) break
                if (budget.elapsedNow() > BODY_BUDGET) {
                    Log.w("JapscanReader", "http: body budget spent after ${text.length} chars")
                    break
                }
            }
            text.toString().takeIf { it.isNotEmpty() }
        }
    }.onFailure { Log.w("JapscanReader", "http: GET $url failed: ${it.message}") }.getOrThrow()

    /**
     * Whether the CDN has the file at [path], or `null` when it would not say.
     *
     * Asked once per build, to check an entry this source is about to drop on the word of the
     * payload: a page that answers 200 is a page, and dropping it would cost the chapter an image.
     * A refusal answers nothing at all — Cloudflare holds those requests — and stays inconclusive.
     */
    suspend fun pageExists(path: String, buster: String): Boolean? = runCatchingCancellable {
        val request = Request.Builder()
            .url(url(path, buster))
            .headers(headers)
            .build()
        client.newCall(request).execute().use { response ->
            when {
                response.isSuccessful -> true
                response.code == 404 -> false
                else -> null
            }
        }
    }.onFailure { Log.w("JapscanReader", "http: the existence check failed: ${it.message}") }.getOrNull()

    /** Absolute CDN URL of a decrypted path, with the cache-busting parameter of this chapter. */
    fun url(path: String, cacheBuster: String): String {
        val absolute = when {
            path.startsWith("http") -> path
            path.startsWith("/") -> cdnUrl + path
            else -> "$cdnUrl/$path"
        }
        // The site's own reader asks for an image with the pair its config carries — `?p=v` — and the
        // image host is strict about it: a chapter whose pages answer the block page to a made-up
        // parameter answers an image to this one.
        val pair = chapterQuery
        return when {
            pair == null -> absolute
            absolute.contains('?') -> "$absolute&$pair"
            else -> "$absolute?$pair"
        }
    }

    /** `name=value` of the query the current chapter's config asks for, or `null` when it has none. */
    @Volatile
    private var chapterQuery: String? = null

    /** Remembers the pair of the chapter whose list is about to be handed out. */
    fun rememberQuery(name: String, value: String) {
        chapterQuery = name.takeIf { it.isNotEmpty() && value.isNotEmpty() }?.let { "$it=$value" }
    }

    private companion object {
        /** How many fresh puzzles one chapter is worth: each one costs a request and a validation. */
        const val CAPTCHA_ROUNDS = 3

        /** How long a body may take to arrive before what came is taken as the answer. */
        val BODY_BUDGET = 5.seconds

        /** Read size: big enough that a small page is one read, small enough to react quickly. */
        const val CHUNK_SIZE = 8L * 1024

        /** The end of a document the site served whole. */
        const val DOCUMENT_END = "</html>"

        val CACHE_BUSTER = java.util.Random()
    }
}
