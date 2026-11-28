package eu.kanade.tachiyomi.extension.fr.japscan.capture

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import eu.kanade.tachiyomi.extension.fr.japscan.CAPTURE_MODE
import eu.kanade.tachiyomi.extension.fr.japscan.CAPTURE_MODE_AUTO
import eu.kanade.tachiyomi.extension.fr.japscan.CAPTURE_MODE_WEBVIEW
import eu.kanade.tachiyomi.extension.fr.japscan.CDN_URL
import eu.kanade.tachiyomi.extension.fr.japscan.captcha.CaptchaSolver
import eu.kanade.tachiyomi.extension.fr.japscan.crypto.AlphabetStore
import eu.kanade.tachiyomi.extension.fr.japscan.crypto.JapscanCrypto
import eu.kanade.tachiyomi.extension.fr.japscan.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlin.time.Duration.Companion.seconds

/**
 * Reads the page list of a chapter, whichever way is fastest for it.
 *
 * Two captures exist and they are tried in this order:
 *
 * 1. **the page**: a WebView of the site reads the chapter's markup, Kotlin decrypts it, and the
 *    same page downloads the images. When a page is already loaded, the markup is fetched from it,
 *    so a chapter costs neither a navigation nor a render.
 * 2. **the reader**: the site's own reader is driven in the WebView and its pages are pumped out.
 *    Slower by an order of magnitude, but it is the only path that can survive a layout the
 *    capture does not understand.
 */
internal class ChapterCapture(
    private val client: OkHttpClient,
    private val headers: Headers,
    private val baseUrl: String,
    private val preferences: SharedPreferences,
    private val context: Context,
) {
    private val bridge = JsBridge(context.cacheDir)
    private val browser = ChapterBrowser(context, headers, bridge)
    private val captcha = CaptchaSolver(client, baseUrl)
    private val alphabets = AlphabetStore(preferences)
    private val store = PageStore(context.cacheDir)
    private val cdn = ImageCdn(CDN_URL)

    /**
     * Captures [chapterUrl] and returns the spooled pages in page order.
     *
     * @param[urlSegment] First path segment of the chapter (`manga`, `manhwa`, `manhua`...),
     * which hints the reader mode a fallback capture has to install.
     */
    suspend fun pageList(chapterUrl: String, urlSegment: String): List<String> {
        store.sweep()
        // A complete capture is reused: a chapter is read and then downloaded, and the second time
        // must not cost anything.
        store.get(chapterUrl)?.let {
            Log.d(LOG_TAG, "page list cache hit: ${it.size} pages for $chapterUrl")
            return it
        }

        if (captureMode() != CAPTURE_MODE_WEBVIEW) {
            val captured = fastCapture(chapterUrl)
            if (captured != null) {
                store.remember(chapterUrl, captured)
                return captured
            }
            Log.d(LOG_TAG, "page capture declined, falling back to the site's reader: $chapterUrl")
        }
        return readerCapture(chapterUrl, urlSegment)
    }

    /**
     * Reads the chapter from the page, with the alphabet of its `reader.js` build.
     *
     * @return The spooled pages, or `null` when this chapter has to go through the reader.
     */
    private suspend fun fastCapture(chapterUrl: String): List<String>? {
        val started = System.currentTimeMillis()

        // 1. A page of the site is already loaded: it reads the chapter for us, with the cookies
        //    and the Cloudflare clearance it earned. No navigation, no render.
        if (browser.holdsPageOf(chapterUrl.toHttpUrl().host)) {
            var markup = browser.fetchMarkup(chapterUrl)
            var paths = markup?.let { storedPaths(it) }
            if (paths == null && markup != null && captcha.solve(markup, chapterUrl)) {
                // The site answered with its gate: solve it and ask once more.
                markup = browser.fetchMarkup(chapterUrl)
                paths = markup?.let { storedPaths(it) }
            }
            if (paths != null) {
                fetched(paths)?.let {
                    logCapture(it.size, started)
                    return it
                }
            }
            Log.d(LOG_TAG, "fetch: no page list for $chapterUrl, loading the chapter instead")
        }

        // 2. One load of the chapter: the markup it serves and the alphabet of its build, together.
        //    The alphabet hook is installed before any page script, so the reader's own decryption
        //    is what publishes the alphabet: no second load is needed to learn a new build.
        var markup = browser.loadMarkup(chapterUrl) ?: return null
        if (JapscanCrypto.config(markup) == null) {
            // The reader is free to empty the element that carried the payload; the markup the
            // site served still has it, and the page can ask for it again on its own origin.
            markup = browser.fetchMarkup(chapterUrl) ?: markup
        }
        if (JapscanCrypto.config(markup) == null) {
            // Whether the clearance the browser earned is real is a question the browser cannot
            // answer: the client shares its cookies, so its own request is the proof — and when it
            // works it is also the fastest way to the chapter.
            httpMarkup(chapterUrl)?.let { served ->
                Log.d(
                    LOG_TAG,
                    "http: client got ${served.length} chars, payload=${JapscanCrypto.config(served) != null}",
                )
                if (JapscanCrypto.config(served) != null) markup = served
            }
        }
        if (JapscanCrypto.config(markup) == null) {
            if (!captcha.solve(markup, chapterUrl)) return null
            markup = browser.loadMarkup(chapterUrl) ?: return null
        }
        val paths = decrypted(markup) ?: return null
        return fetched(paths)?.also { logCapture(it.size, started) }
    }

    /**
     * Reads [chapterUrl] with the source's own client, whose cookies are the WebView's.
     *
     * It is both the check of a clearance and a way to skip the browser: the cookie the gate granted
     * is shared with this client, so a chapter it can read costs one request and no render at all.
     */
    private suspend fun httpMarkup(chapterUrl: String): String? = withContext(Dispatchers.IO) {
        runCatchingCancellable {
            val request = Request.Builder()
                .url(chapterUrl)
                .headers(headers)
                .build()
            client.newCall(request).execute().use { response ->
                Log.d(LOG_TAG, "http: GET ${response.code} ${response.body.contentLength()}B $chapterUrl")
                if (response.isSuccessful) response.body.string() else null
            }
        }.onFailure { Log.w(LOG_TAG, "http: GET $chapterUrl failed: ${it.message}") }.getOrNull()
    }

    /** The pages of [markup], decrypted with the alphabet already stored for its build. */
    private fun storedPaths(markup: String): List<String>? {
        val page = JapscanCrypto.config(markup) ?: return null
        val build = JapscanCrypto.build(markup) ?: return null
        val alphabet = alphabets.get(build) ?: return null
        return JapscanCrypto.decrypt(page, alphabet) ?: run {
            Log.w(LOG_TAG, "alphabet stored for $build does not fit, forgetting it")
            alphabets.forget(build)
            null
        }
    }

    /** The pages of [markup], learning the alphabet of its build when it is missing or stale. */
    private suspend fun decrypted(markup: String): List<String>? {
        val page = JapscanCrypto.config(markup) ?: run {
            Log.d(LOG_TAG, "no page config in ${markup.length} chars of markup")
            return null
        }
        val build = JapscanCrypto.build(markup) ?: return null
        alphabets.get(build)?.let { stored ->
            JapscanCrypto.decrypt(page, stored)?.let { return it }
            Log.w(LOG_TAG, "alphabet stored for $build does not fit, learning it again")
            alphabets.forget(build)
        }
        val learned = browser.awaitAlphabet(ALPHABET_WAIT) ?: run {
            Log.w(LOG_TAG, "the page never published the alphabet of $build")
            return null
        }
        alphabets.remember(build, learned)
        return JapscanCrypto.decrypt(page, learned).also {
            if (it == null) {
                Log.w(LOG_TAG, "decryption failed with the alphabet learned for $build")
                alphabets.forget(build)
            }
        }
    }

    /** Downloads [paths] from the page into the cache directory, or `null` when one is missing. */
    private suspend fun fetched(paths: List<String>): List<String>? {
        val buster = ImageCdn.cacheBuster()
        val urls = paths.map { cdn.url(it, buster) }
        val receiver = runCatching { PageReceiver(context.cacheDir) }.getOrNull() ?: return null
        try {
            val reported = browser.fetchPages(urls, receiver)
            val received = receiver.snapshot()
            if (!reported || received.size != paths.size) {
                Log.w(LOG_TAG, "page fetch got ${received.size}/${paths.size} pages")
                return null
            }
            return received
        } finally {
            receiver.close()
        }
    }

    /**
     * Drives the site's reader until it produced the chapter, then caches a complete capture.
     *
     * @throws Exception when the chapter cannot be read at all, with a message stating why.
     */
    private suspend fun readerCapture(chapterUrl: String, urlSegment: String): List<String> {
        // manhwa/manhua usually use the long-strip reader, everything else the paginated one, but
        // the URL segment is only a hint: some manhua chapters mount the paginated reader. The mode
        // decides which hooks are installed before the page loads, so a mismatch is retried once
        // with the other mode instead of returning an empty chapter.
        var isWebtoon = urlSegment == "manhwa" || urlSegment == "manhua"

        var (captured, completed) = browser.captureFromReader(chapterUrl, urlSegment, isWebtoon)
        // A captcha never clears itself, so it is handled before any retry budget is spent. Each
        // round solves the page the WebView saw; a failed solve reloads the chapter, which serves a
        // fresh set of strips, and a fresh captcha is what the heuristic is right about ~97% of the
        // time. Repeating on new captchas is stronger than insisting on the same one.
        var captchaRounds = 0
        while (captured.isEmpty() && bridge.captchaSeen && captchaRounds < CAPTCHA_REFRESH_ATTEMPTS) {
            captchaRounds++
            val captchaHtml = bridge.captchaPageHtml
            val solved = captchaHtml != null && captcha.solve(captchaHtml, chapterUrl)
            Log.w(LOG_TAG, "captcha round $captchaRounds: solved=$solved")
            val retry = browser.captureFromReader(chapterUrl, urlSegment, isWebtoon)
            captured = retry.first
            completed = retry.second
        }
        // A rate limit is not a captcha nobody can solve: the site refuses validations for a
        // minute, and waiting is both the transparent answer and the only one that does not spend
        // more of the same budget. Several rounds, because the window restarts on every refused
        // attempt and one wait rarely lands exactly on its end.
        var cooldownRound = 0
        while (captured.isEmpty() && bridge.captchaSeen && captcha.blockedFor() > 0 && cooldownRound < CAPTCHA_COOLDOWN_ROUNDS) {
            cooldownRound++
            Log.w(LOG_TAG, "captcha rate-limited, waiting ${captcha.blockedFor() / 1000}s (round $cooldownRound)")
            delay(captcha.blockedFor())
            val afterWait = browser.captureFromReader(chapterUrl, urlSegment, isWebtoon)
            captured = afterWait.first
            completed = afterWait.second
            val freshCaptcha = bridge.captchaPageHtml
            if (captured.isEmpty() && freshCaptcha != null && captcha.solve(freshCaptcha, chapterUrl)) {
                val afterSolve = browser.captureFromReader(chapterUrl, urlSegment, isWebtoon)
                captured = afterSolve.first
                completed = afterSolve.second
            }
        }
        if (captured.isEmpty() && bridge.cloudflareSeen) {
            // Nothing here opens a window: the retries below reload the chapter, and a challenge a
            // browser passes on its own is passed on the next load.
            Log.w(LOG_TAG, "Cloudflare challenge seen in the WebView, retrying")
        }
        if (captured.isEmpty() && bridge.captchaSeen) {
            Log.w(LOG_TAG, "captcha still up after $captchaRounds rounds, retrying the solver")
            val captchaHtml = bridge.captchaPageHtml
            if (captchaHtml != null && captcha.solve(captchaHtml, chapterUrl)) {
                val afterSolve = browser.captureFromReader(chapterUrl, urlSegment, isWebtoon)
                captured = afterSolve.first
                completed = afterSolve.second
            }
        }
        // The site intermittently serves the reader with an empty page list: the HTML is the real
        // chapter page, but it carries no pages and no third-party script. Nothing on our side
        // provokes it, and a later attempt gets a good page, so retry with a growing pause instead
        // of treating it as an empty chapter.
        for ((attempt, pause) in CAPTURE_BACKOFF.withIndex()) {
            if (captured.isNotEmpty()) break
            Log.w(
                LOG_TAG,
                "empty capture with webtoon=$isWebtoon, retry ${attempt + 1}/${CAPTURE_BACKOFF.size} in ${pause.inWholeSeconds}s",
            )
            delay(pause)
            val retry = browser.captureFromReader(chapterUrl, urlSegment, isWebtoon)
            captured = retry.first
            completed = retry.second
        }
        if (captured.isEmpty()) {
            Log.w(LOG_TAG, "still no page with webtoon=$isWebtoon, retrying with webtoon=${!isWebtoon}")
            isWebtoon = !isWebtoon
            val otherMode = browser.captureFromReader(chapterUrl, urlSegment, isWebtoon)
            captured = otherMode.first
            completed = otherMode.second
        }

        Log.d(LOG_TAG, "page list end: captured=${captured.size} webtoon=$isWebtoon url=$chapterUrl")
        if (captured.isNotEmpty()) {
            // A partial capture must never be cached: serving 168 pages of a 195-page chapter for
            // the next 15 minutes is worse than capturing it again.
            if (completed) {
                store.remember(chapterUrl, captured)
            } else {
                Log.w(LOG_TAG, "partial capture (${captured.size} pages, done=false), not cached: $chapterUrl")
            }
            return captured
        }

        Log.w(LOG_TAG, "no page for $chapterUrl (captcha=${bridge.captchaSeen})")
        // A captcha the solver could not answer looks nothing like an empty chapter, and saying so
        // is the difference between "retry" and "this chapter is gone".
        if (browser.challengeBlocked) {
            throw Exception(
                "Japscan est protégé par un contrôle Cloudflare que ce client n'a pas passé. " +
                    "Réessaie dans quelques minutes.",
            )
        }
        browser.redirectedTo?.let { finalUrl ->
            throw Exception("Ce chapitre n'existe plus sur Japscan : il redirige vers $finalUrl")
        }
        throw if (bridge.captchaSeen) {
            Exception(
                "Le captcha de Japscan n'a pas pu être résolu. Réessaie : la tentative suivante " +
                    "part souvent d'une nouvelle série d'images.",
            )
        } else {
            Exception("Aucune page trouvée pour ce chapitre (chapitre vide ou supprimé sur Japscan)")
        }
    }

    private fun logCapture(pages: Int, startedAt: Long) {
        Log.d(LOG_TAG, "capture: $pages pages in ${System.currentTimeMillis() - startedAt}ms")
    }

    /** Which capture the reader should try first; see the source preferences. */
    private fun captureMode(): String {
        val stored = preferences.getString(CAPTURE_MODE, CAPTURE_MODE_AUTO) ?: CAPTURE_MODE_AUTO
        return if (stored == CAPTURE_MODE_WEBVIEW) CAPTURE_MODE_WEBVIEW else CAPTURE_MODE_AUTO
    }

    private companion object {
        const val LOG_TAG = "JapscanReader"

        /** Fresh captchas tried (by reloading the chapter) before giving up on the solver. */
        const val CAPTCHA_REFRESH_ATTEMPTS = 3

        /** How many cooldowns a capture waits out before handing the chapter over to the reader. */
        const val CAPTCHA_COOLDOWN_ROUNDS = 3

        /** Pauses before re-capturing a chapter the site answered with an empty reader. */
        val CAPTURE_BACKOFF = listOf(5.seconds, 15.seconds, 45.seconds)

        /** How long the page is given to publish the alphabet of its build. */
        val ALPHABET_WAIT = 20.seconds
    }
}
