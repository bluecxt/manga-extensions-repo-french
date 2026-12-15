package eu.kanade.tachiyomi.extension.fr.japscan

import android.os.SystemClock
import android.util.Base64
import android.util.Log
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.asJsoup
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.toJsonString
import keiyoushi.utils.tryParseDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * [runCatching] with coroutine cancellation rethrown.
 *
 * Swallowing a [CancellationException] turns a cancelled job into a silent failure: the capture
 * keeps running against a WebView that is being destroyed, and the caller never learns that its
 * job was cancelled.
 */
internal inline fun <T> runCatchingCancellable(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Throwable) {
    Result.failure(e)
}

@Source
abstract class Japscan :
    KeiSource(),
    ConfigurableSource {

    private val preferences by getPreferencesLazy()

    /** How many pages the current list holds, for the lines the page interceptor writes. */
    @Volatile
    private var servedPageCount: Int = 0

    /** The chapter whose pages are being read, so a page the CDN lacks is recorded against it. */
    @Volatile
    private var currentChapter: String = ""

    /** The position of each address this source handed out, by path. */
    private val servedPages: MutableMap<String, Int> = mutableMapOf()

    /** Monotonic instant until which the captcha endpoint refuses validations; 0 when it accepts them. */
    @Volatile
    private var captchaBlockedUntil: Long = 0L

    /** The window this source waits for, in milliseconds, as the site last taught it. */
    @Volatile
    private var cooldownMs: Long = 0L

    /** Whether the window a previous run left behind has been read back yet. */
    @Volatile
    private var windowLoaded: Boolean = false

    /**
     * The HTTP side of the source: the chapter markup, the captcha that sometimes guards it, and
     * the URL a decrypted page path turns into.
     */
    private val httpCapture by lazy {
        HttpCapture(
            client = client,
            headers = headers,
            baseUrl = baseUrl,
            cdnUrl = CDN_URL,
        )
    }

    /**
     * The client every request of this source goes through.
     *
     * The session the site hands out lives in the process-wide cookie jar, so it has to be carried
     * both ways or every chapter answers with a fresh captcha. The chapter images are plain files on
     * a CDN and are read one at a time as the reader shows them, so they get a rule of their own —
     * matched on the site's domain, because the CDN is served from a `c<N>` host that rotates — and
     * the courtesy delay below stays on everything else.
     */
    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = apply {
        // A page is the only request this source makes that carries the marker below, and everything
        // a page needs — retries, a blank answer, a line in the log — is decided in one function.
        addInterceptor(::interceptPage)
        addInterceptor { chain -> CookieSync.intercept(chain) }
        rateLimit(permits = FAST_CONCURRENCY, period = 1.seconds) { it.host.endsWith(SITE_DOMAIN) }
        rateLimit(1, 2.seconds)
    }

    // Sometimes an adblock blocker will pop up, preventing the user from opening
    // a cloudflare protected page
    override fun getHomeUrl() = "$baseUrl/mangas/?sort=popular&p=1"

    override suspend fun getPopularMangaList(page: Int) = parseMangaList(client.get("$baseUrl/mangas/?sort=popular&p=$page", Fetch.NONE).asJsoup())

    override suspend fun getLatestMangaList(page: Int) = parseMangaList(client.get("$baseUrl/mangas/?sort=updated&p=$page", Fetch.NONE).asJsoup())

    private fun parseMangaList(document: Document): MangasPage {
        val mangas = document.select(".manga()-block:not(:has(a[href='']))").map { element ->
            SManga.create().apply {
                element.selectFirst("a")!!.let {
                    setUrlWithoutDomain(it.absUrl("href"))
                    title = it.text()
                    thumbnailUrl = it.selectFirst("img")?.absUrl("data-src")
                }
            }
        }
        val hasNextPage = document.selectFirst(".pagination > li:last-child:not(.disabled)") != null
        return MangasPage(mangas, hasNextPage)
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        if (query.isBlank()) return getPopularMangaList(page)

        // The site answers its live search with JSON on `POST /ls/`, and that is the only search
        // route open to a plain client: the paginated catalogue (`/mangas/?search=`) sits behind
        // Cloudflare. The endpoint caps at 30 results and has no pagination, so a search is
        // exactly one request and one page.
        if (page > 1) return MangasPage(emptyList(), false)

        val request = Request.Builder()
            .url("$baseUrl/ls/")
            .header("X-Requested-With", "XMLHttpRequest")
            .post(FormBody.Builder().add("search", query).build())
            .build()

        val payload = runCatchingCancellable {
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) response.body.string() else null
            }
        }.getOrNull() ?: return MangasPage(emptyList(), false)

        val results = runCatching { JSONArray(payload) }.getOrNull() ?: return MangasPage(emptyList(), false)
        val mangas = (0 until results.length()).mapNotNull { index ->
            val item = results.optJSONObject(index) ?: return@mapNotNull null
            val url = item.optString("url").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            SManga.create().apply {
                setUrlWithoutDomain(url)
                title = item.optString("name")
                thumbnailUrl = item.optString("image").takeIf { it.isNotEmpty() }?.let { baseUrl + it }
            }
        }
        return MangasPage(mangas, false)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrl.toHttpUrl().host) return null
        val segments = url.pathSegments.filter(String::isNotEmpty)
        if (segments.size < 2 || segments[0] !in CHAPTER_PATH_TYPES) return null
        val mangaUrl = "/${segments[0]}/${segments[1]}/"
        val document = client.get(baseUrl + mangaUrl, Fetch.NONE).asJsoup()
        return parseMangaDetails(document).apply {
            this.url = mangaUrl
            title = document.selectFirst("#main .card-body h1")!!.text()
        }
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val response = client.get(baseUrl + manga.url, Fetch.NONE)
        val mangaSlug = extractMangaSlug(response.request.url)
        val document = response.asJsoup()
        val details = parseMangaDetails(document).apply {
            url = manga.url
            title = manga.title
        }
        val chapterList = document.select(chapterListSelector()).mapNotNull { el ->
            runCatching { parseChapter(el, mangaSlug) }.getOrNull()
        }
        return SMangaUpdate(details, filterOutlierChapters(chapterList))
    }

    private fun parseMangaDetails(document: Document) = SManga.create().apply {
        val infoElement = document.selectFirst("#main .card-body")!!
        thumbnailUrl = infoElement.selectFirst("img")?.absUrl("src")
        infoElement.select(".row, .d-flex").select("p").forEach { el ->
            when (el.select("span").text()) {
                "Auteur(s):" -> author = el.text().removePrefix("Auteur(s):").trim()
                "Artiste(s):" -> artist = el.text().removePrefix("Artiste(s):").trim()
                "Genre(s):" -> genres = el.text().removePrefix("Genre(s):").trim().split(",").map { it.trim() }.filter { it.isNotEmpty() }
                "Statut:" -> status = parseStatus(el.text().removePrefix("Statut:"))
            }
        }
        description = infoElement.selectFirst("div:contains(Synopsis) + p")?.ownText()
    }

    private fun parseStatus(status: String) = status.lowercase().let {
        when {
            it.contains("en cours") -> SManga.Status.ONGOING
            it.contains("terminé") -> SManga.Status.COMPLETED
            else -> SManga.Status.UNKNOWN
        }
    }

    // JapScan sometimes uploads some "spoiler preview" chapters, containing 2 or 3 untranslated pictures taken from a raw. Sometimes they also upload full RAWs/US versions and replace them with a translation as soon as available.
    // Those have a span.badge "SPOILER" or "RAW". The additional pseudo selector makes sure to exclude these from the chapter list.
    private fun chapterListSelector() = "#list_chapters > div.collapse > div.list_chapters" +
        if (preferences.getString(SHOW_SPOILER_CHAPTERS, "hide") == "hide") {
            ":not(:has(.badge:contains(SPOILER),.badge:contains(RAW),.badge:contains(VUS)))"
        } else {
            ""
        }

    // Backstop for a honeypot that clears the slug/number binding in parseChapter: its number
    // comes out wildly out of range (observed: 483181 among real 1174..1181), so cap on the median.
    // Compare chapterNumber, not the URL id: "Chapitre 1100.5" is /11005/.
    private fun filterOutlierChapters(chapters: List<SChapter>): List<SChapter> {
        val nums = chapters.map { it.chapterNumber }.filter { it >= 0f }.sorted()
        if (nums.size < 3) return chapters
        val ceiling = nums[nums.size / 2] * 10 + 100
        return chapters.filter { it.chapterNumber <= ceiling }
    }

    private fun extractMangaSlug(url: HttpUrl): String? {
        val segments = url.pathSegments.filter { it.isNotEmpty() }
        val typeIdx = segments.indexOfFirst { it in CHAPTER_PATH_TYPES }
        if (typeIdx == -1 || typeIdx + 1 >= segments.size) return null
        return segments[typeIdx + 1]
    }

    private fun isHidden(el: Element): Boolean {
        if (el.hasClass("d-none")) return true
        if (el.hasAttr("hidden")) return true
        if (el.attr("aria-hidden").equals("true", ignoreCase = true)) return true
        if (!el.hasAttr("style")) return false
        val style = el.attr("style").replace(" ", "").lowercase()
        return HIDDEN_STYLE_TOKENS.any { style.contains(it) } || HIDDEN_STYLE_REGEX.containsMatchIn(style)
    }

    private fun isHiddenWithin(el: Element, root: Element): Boolean {
        var cur: Element? = el
        while (cur != null && cur !== root) {
            if (isHidden(cur)) return true
            cur = cur.parent()
        }
        return false
    }

    // Japscan hides honeypot links in each row (d-none, zero size, off-screen, ...) and puts the
    // real URL in a random non-href attribute. Only visible elements are considered, and the URL
    // must be /<type>/<mangaSlug>/<N>/ with N matching the chapter number in the name.
    private fun parseChapter(element: Element, mangaSlug: String?): SChapter {
        val allUrlPairs = (element.getElementsContainingText("Chapitre") + element.getElementsContainingText("Volume"))
            .filterNot { isHiddenWithin(it, element) }
            .mapNotNull { el ->
                val attrMatch = el.attributes().asList().firstOrNull { attr ->
                    CHAPTER_PATH_TYPES.any { attr.value.startsWith("/$it/") }
                }
                attrMatch?.let { Pair(el.ownText().ifBlank { el.text() }, it.value) }
            }
            .distinctBy { it.second }

        val filtered = allUrlPairs.filter { (name, url) ->
            val segments = url.split('/').filter { it.isNotEmpty() }
            if (segments.size != 3) return@filter false
            if (segments[0] !in CHAPTER_PATH_TYPES) return@filter false
            if (mangaSlug != null && segments[1] != mangaSlug) return@filter false
            val urlNum = segments[2]
            if (!urlNum.all { it.isDigit() }) return@filter false
            if (urlNum.length > 1 && urlNum.startsWith('0')) return@filter false
            val chapterNum = CHAPTER_NUM_REGEX.find(name)?.groupValues?.get(1)?.replace(".", "")
                ?: name.split(NON_NUMBER_REGEX).lastOrNull { it.isNotEmpty() }?.replace(".", "")
                ?: return@filter false
            chapterNum == urlNum
        }

        // Fall back to the unfiltered list in case the heuristics are too aggressive, preferring
        // the longest URL: real slugs are usually longer than honeypot slugs (e.g. "cv").
        val (name, url) = filtered.firstOrNull()
            ?: allUrlPairs.maxByOrNull { it.second.length }
            ?: throw Exception("Impossible de trouver l'URL du chapitre")

        return SChapter.create().apply {
            this.url = url
            this.name = name
            chapterNumber = CHAPTER_NUM_REGEX.find(name)?.groupValues?.get(1)?.toFloatOrNull() ?: -1f
            dateUpload = DATE_FORMAT.tryParseDate(element.selectFirst("span.float-right")?.text(), PARIS)
        }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val chapterUrl = baseUrl + chapter.url
        currentChapter = chapterUrl
        Log.d("JapscanReader", "getPageList start: url=$chapterUrl")

        // The page list is published, encrypted, in the markup the site serves: a chapter costs one
        // request for the list and one per image as it is read — no navigation, no render, nothing
        // downloaded ahead of being looked at. The captcha the markup may carry is answered first,
        // and a window the site is still holding shut is waited out before it, not after it — once
        // more when the capture itself ran into that window, because a chapter lost there is a
        // chapter the user has to find and retry by hand.
        var attempt = 0
        while (true) {
            awaitCaptchaWindow()
            when (val fast = runCatchingCancellable { fastCapture(chapterUrl) }.getOrNull()) {
                is FastPages.Paths -> {
                    // The count the reader is given, next to the count the payload holds: the two differ
                    // by the entry the list carries that is not a page, and seeing both makes that
                    // difference a fact in the log instead of a suspicion.
                    Log.d("JapscanReader", "getPageList end: ${fast.paths.size} pages for $chapterUrl")
                    // The pages are ordinary files on the CDN and the client carries the session that
                    // earns them, so the reader is handed their addresses: it downloads the page it is
                    // showing, and the next one when that is read.
                    return pagesOf(fast.paths)
                }
                FastPages.Gate -> {
                    // Cloudflare answered instead of the site. The reader is pointed at the one screen
                    // that can pass it: the WebView, which loads the chapter with this source's own
                    // headers and shares the cookie jar, so the clearance it earns serves the retry.
                    Log.w("JapscanReader", "http: Cloudflare gate on the markup, asking for the WebView")
                    throw Exception(GATE_HINT)
                }
                else -> {
                    // The site refuses validations once its budget is spent, for a window of up to two
                    // minutes, and saying so is the difference between "wait a moment" and "this
                    // chapter is broken".
                    val wait = remainingCooldown()
                    if (wait > Duration.ZERO && attempt < CAPTCHA_RETRIES) {
                        attempt++
                        Log.w(
                            "JapscanReader",
                            "captcha: window closed under $chapterUrl, reading it again after it",
                        )
                        continue
                    }
                    if (wait > Duration.ZERO) {
                        Log.w("JapscanReader", "http: captcha rate-limited for ${wait.secondsUp()}s: $chapterUrl")
                        throw Exception(captchaWaitMessage(wait))
                    }
                    Log.w("JapscanReader", "http: the chapter could not be read: $chapterUrl")
                    throw Exception("Erreur de lecture")
                }
            }
        }
    }

    /**
     * Waits out the window the site closes over its captcha, before a request is spent on it.
     *
     * The site counts every validation, right or wrong, and answers `too_many_requests` once the
     * budget is spent. A chapter asked for during that window is served the same gate: the request
     * costs a page and teaches nothing. Waiting here makes the chapter that meets a closed window
     * pay for it, and the chapters queued behind it find the window open — a bulk download then
     * costs one window instead of one refused chapter per file. A reader opened inside the window
     * waits it out too, which is the price of not answering with an error for a window. The wait is
     * a coroutine delay, so closing the reader or cancelling the download stops it.
     *
     * The whole wait is capped at one window plus the jitter, however many times the site re-arms
     * it: a single chapter must not be able to hold a reader for more than that, and a window that
     * keeps reopening is a refusal to answer rather than something worth waiting out again.
     */
    private suspend fun awaitCaptchaWindow() {
        var remaining = remainingCooldown()
        var waited = Duration.ZERO
        while (remaining > Duration.ZERO && waited + remaining <= CAPTCHA_COOLDOWN_MAX) {
            Log.w("JapscanReader", "captcha: window closed for ${remaining.secondsUp()}s, waiting it out")
            // A reader and a download can be waiting on the same window: waking on the same
            // millisecond would spend its budget twice, so one of them comes a little later.
            val pause = remaining + Random.nextLong(WAKE_JITTER.inWholeMilliseconds).milliseconds
            delay(pause)
            waited += pause
            remaining = remainingCooldown()
        }
        // The window was re-armed while the last wait was running, or it never opened: asking now
        // would cost a page to be refused by the same window, so the chapter is handed back with the
        // wait it needs instead.
        if (remaining > Duration.ZERO) {
            Log.w(
                "JapscanReader",
                "captcha: window still closed for ${remaining.secondsUp()}s, leaving the chapter for a retry",
            )
            throw Exception(captchaWaitMessage(remaining))
        }
    }

    /**
     * How long the site's captcha window still has to run.
     *
     * Both ends are read from the monotonic clock the deadline was written with, so a clock that
     * jumps, a timezone or a daylight-saving change cannot shorten or stretch the window. The clamp
     * is a guard rather than the rule: the sentinel 0 means "no window", and this source never arms
     * one longer than [CAPTCHA_COOLDOWN_MAX]. It is not clamped to the window currently believed in,
     * because a window already running is older than a belief that may just have narrowed.
     */
    private fun remainingCooldown(): Duration {
        loadWindow()
        return (captchaBlockedUntil - SystemClock.elapsedRealtime())
            .milliseconds
            .coerceIn(Duration.ZERO, CAPTCHA_COOLDOWN_MAX)
    }

    /** How many whole seconds a wait is worth, counted up: a wait is never announced shorter. */
    private fun Duration.secondsUp(): Long = (this + 999.milliseconds).inWholeSeconds

    /** What a chapter says when the site's budget, rather than its markup, is what refuses it. */
    private fun captchaWaitMessage(wait: Duration) = "Japscan limite les tentatives : réessaie dans ${wait.secondsUp()}s"

    /**
     * The window this source waits for, as the site last taught it.
     *
     * The site never states its budget, only that it is spent: the window is therefore learned
     * rather than written down — a refusal widens it by one step, a run of accepted validations
     * narrows it back, and a refusal older than a day is forgotten at the next start. It is bounded
     * at both ends because a number that only grew would one day turn a minute into two, and one
     * that only shrank would hammer the endpoint that is refusing it.
     */
    private fun cooldown(): Duration {
        loadWindow()
        return cooldownMs.milliseconds
    }

    /** Reads back what a previous run left behind, once per process. */
    @Synchronized
    private fun loadWindow() {
        if (windowLoaded) return
        cooldownMs = storedCooldown()
        // A window this run already opened is newer than anything on disk: it is only filled in when
        // nothing has been armed yet.
        if (captchaBlockedUntil == 0L) captchaBlockedUntil = storedDeadline()
        windowLoaded = true
    }

    /** The window the site last taught this source, or the default when nothing usable was kept. */
    private fun storedCooldown(): Long {
        val stored = preferences.getLong(COOLDOWN_KEY, 0L)
        val refusedAt = preferences.getLong(REFUSED_AT_KEY, 0L)
        val fresh = refusedAt > 0L && System.currentTimeMillis() - refusedAt < CAPTCHA_DECAY.inWholeMilliseconds
        if (stored <= 0L || !fresh) return CAPTCHA_COOLDOWN_BASE.inWholeMilliseconds
        return stored.coerceIn(CAPTCHA_COOLDOWN_BASE.inWholeMilliseconds, CAPTCHA_COOLDOWN_MAX.inWholeMilliseconds)
    }

    /**
     * The window a previous run left open, as a monotonic deadline again.
     *
     * Only what is left of it is worth restoring, and only while that remainder has not already run
     * out: the process that wrote it is gone, and a window found a day later was never about this
     * session. A clock that moved backwards is read as "no window" rather than as a wait.
     */
    private fun storedDeadline(): Long {
        val remaining = preferences.getLong(WINDOW_KEY, 0L)
        val savedAt = preferences.getLong(SAVED_AT_KEY, 0L)
        if (remaining <= 0L || savedAt <= 0L) return 0L
        val age = System.currentTimeMillis() - savedAt
        if (age < 0L || age >= remaining) return 0L
        return SystemClock.elapsedRealtime() + (remaining - age)
    }

    /** Opens the window the site just asked for, and remembers it for the next run. */
    @Synchronized
    private fun armCooldown(window: Duration) {
        captchaBlockedUntil = SystemClock.elapsedRealtime() + window.inWholeMilliseconds
        preferences.edit()
            .putLong(WINDOW_KEY, window.inWholeMilliseconds)
            .putLong(SAVED_AT_KEY, System.currentTimeMillis())
            .apply()
    }

    /**
     * Counts an accepted validation, and narrows a widened window once enough of them in a row say
     * the site is comfortable with this pace again.
     */
    @Synchronized
    private fun noteAccepted() {
        // At the default window there is nothing to narrow: the counter only speaks for a window
        // that was widened, and a refusal resets it.
        if (cooldown().inWholeMilliseconds <= CAPTCHA_COOLDOWN_BASE.inWholeMilliseconds) return
        val successes = preferences.getInt(SUCCESSES_KEY, 0) + 1
        if (successes < CAPTCHA_DECAY_SUCCESSES) {
            preferences.edit().putInt(SUCCESSES_KEY, successes).apply()
            return
        }
        cooldownMs = (cooldown().inWholeMilliseconds - CAPTCHA_STEP.inWholeMilliseconds)
            .coerceAtLeast(CAPTCHA_COOLDOWN_BASE.inWholeMilliseconds)
        preferences.edit()
            .putLong(COOLDOWN_KEY, cooldownMs)
            .putInt(SUCCESSES_KEY, 0)
            .apply()
    }

    /**
     * Counts a refusal: widens the window by one step, forgets the successes that said the pace was
     * fine, and opens the window the site just asked for.
     */
    @Synchronized
    private fun noteRefused() {
        cooldownMs = (cooldown().inWholeMilliseconds + CAPTCHA_STEP.inWholeMilliseconds)
            .coerceIn(CAPTCHA_COOLDOWN_BASE.inWholeMilliseconds, CAPTCHA_COOLDOWN_MAX.inWholeMilliseconds)
        preferences.edit()
            .putLong(COOLDOWN_KEY, cooldownMs)
            .putLong(REFUSED_AT_KEY, System.currentTimeMillis())
            .putInt(SUCCESSES_KEY, 0)
            .apply()
        armCooldown(cooldown())
    }

    /** What the HTTP attempt produced: the pages, Cloudflare's gate, or nothing usable. */
    private sealed interface FastPages {
        class Paths(val paths: List<String>) : FastPages
        object Gate : FastPages
        object Failed : FastPages
    }

    private suspend fun fastCapture(chapterUrl: String): FastPages? {
        val started = TimeSource.Monotonic.markNow()
        // Cloudflare's interceptor can spend thirty seconds before giving up, and the page fetch
        // below is the path that actually works: wait a short while for the markup and move on.
        val markup = withTimeoutOrNull(HTTP_MARKUP_TIMEOUT) {
            httpCapture.chapterHtml(chapterUrl) { html, attempt ->
                solveChallengeFromHtml(html, chapterUrl, attempt)
            }
        }
        // The count the site stated for this chapter, when it stated one. It is what can make the
        // check below unnecessary — and it is free, since it comes with a page already fetched.
        val stated = (markup as? HttpCapture.Markup.Ok)?.pageCount
        val html = when (markup) {
            is HttpCapture.Markup.Ok -> markup.html
            HttpCapture.Markup.Gate -> {
                Log.w("JapscanReader", "http: Cloudflare gate on the markup of $chapterUrl")
                return FastPages.Gate
            }
            // Nothing at all after the budget: a challenge is exactly what a request that never
            // lands looks like from here, because the app retries it internally until it gives up.
            // Saying so is what turns "this chapter is unreadable" into the one instruction that
            // works, and a chapter that is merely slow costs a retry.
            null -> {
                Log.w(
                    "JapscanReader",
                    "http: no markup for $chapterUrl within ${HTTP_MARKUP_TIMEOUT.inWholeSeconds}s, reading it as a gate",
                )
                return FastPages.Gate
            }
            else -> {
                // The markup arrived and carries no page: the gate was served again, or the site sent
                // something this source cannot read. "From" covers the third case, a request that
                // threw before there was a markup at all; which of the three it was is in the log
                // where it is decided, in HttpCapture, next to what the site answered.
                Log.w("JapscanReader", "http: no page from the markup of $chapterUrl")
                return FastPages.Failed
            }
        }
        val htmlMs = started.elapsedNow().inWholeMilliseconds

        val page = JapscanCrypto.config(html) ?: run {
            Log.w("JapscanReader", "http: no page config in ${html.length} chars of markup")
            return FastPages.Failed
        }
        var learnedMs = 0L
        var table = preferences.getString(TABLE_PREFIX + ALPHABET_KEY, null)
        if (table == null) {
            val learnStarted = TimeSource.Monotonic.markNow()
            table = learnTable(chapterUrl)
            learnedMs = learnStarted.elapsedNow().inWholeMilliseconds
            if (table == null) {
                Log.w("JapscanReader", "http: could not learn the alphabet")
                return FastPages.Failed
            }
        }

        var payload = JapscanCrypto.decrypt(page, table)
        if (payload == null) {
            // One alphabet fits one build: a stale one is dropped, captured again from the page and
            // retried once. It is the only state this source keeps about the site.
            preferences.edit().remove(TABLE_PREFIX + ALPHABET_KEY).apply()
            Log.w("JapscanReader", "http: decryption failed, capturing the alphabet again")
            val relearned = learnTable(chapterUrl)
            payload = relearned?.let { JapscanCrypto.decrypt(page, it) }
            if (payload == null) {
                preferences.edit().remove(TABLE_PREFIX + ALPHABET_KEY).apply()
                Log.w("JapscanReader", "http: decryption still failed, giving up")
                return FastPages.Failed
            }
        }

        httpCapture.rememberQuery(page.queryName, page.queryValue)
        val paths = payload.paths
        // The page publishes the chapter's length in its own page selector. Comparing it with the
        // list is what tells an entry of the payload that is not a page from a page the list is
        // missing, without guessing from the address.
        // A chapter does not write all of its pages the same way, and the entry that is not a page
        // stands out by its address: one chapter is all `.png`, another has a single `.png` among
        // thirty that are not. Which suffix is the minority is what says where to look.
        val bySuffix = paths.groupingBy { it.substringAfterLast('/').substringAfterLast('.', "(none)") }
            .eachCount()
            .entries
            .sortedByDescending { it.value }
            .joinToString(" ") { "${it.key}×${it.value}" }
        Log.d("JapscanReader", "http: page addresses: $bySuffix")

        // The list is served as it was decrypted. Asking the CDN about every page first is what the
        // site refuses — a refusal that arrives as a 403 and, read as an absence, once emptied a
        // whole chapter. The entry that is not a page is met when the reader asks for it, answered
        // with a blank there, and recorded; nothing is spent finding it in advance.
        // The length the site itself states for this chapter, next to what the payload holds: the
        // difference is the number of entries that are not pages.
        if (stated != null) {
            // The two counts agreeing is the normal case. Disagreeing is what a chapter carrying an
            // entry that is not a page looks like, so it is said as a warning.
            if (stated == paths.size) {
                Log.d("JapscanReader", "http: pages match: the site states $stated, the list holds ${paths.size}")
            } else {
                Log.w("JapscanReader", "http: pages differ: the site states $stated, the list holds ${paths.size}")
            }
        }
        // The payload names the entry that is not a page, counted from zero. That name belongs to
        // the build — `p461` today, `p4c8` for the advertisement slot before it — so a name that no
        // longer matches costs the rule, not the chapter: the suffix is then the only hint left.
        // The count the site states is the one fact this rule can be checked against, and it is
        // free once the page has carried it: a chapter whose list holds exactly that many entries
        // has nothing to drop, whatever the payload says — removing one there would cost a page.
        val marked = markedIndex(payload.numbers, paths)
        val lone = loneSuffixIndex(paths)
        val pages = when {
            // The site states the length and the list already holds it: there is nothing to drop,
            // and dropping on the payload's word would cost a page.
            stated != null && stated == paths.size -> {
                Log.d("JapscanReader", "http: the list matches the stated count, nothing dropped")
                paths
            }
            // A chapter may hold a page of another file type — one did, a `.png` among `.jpg` —
            // so the type only says where to look when the payload says nothing at all. The payload
            // is what names the entry; a disagreement is worth a line, and the payload is followed.
            marked != null && lone != null && lone != marked -> {
                Log.w(
                    "JapscanReader",
                    "http: the payload marks $marked where the lone type sits at $lone: " +
                        "the payload wins, it names the entry",
                )
                dropAt(paths, marked)
            }
            // Nothing named by the payload, but one entry is alone in its type: that is the draw
            // landing on a type the chapter does not use, which is the only free hint left — and a
            // guess, so the drop it leads to is said as a warning.
            marked == null && lone != null -> {
                Log.w("JapscanReader", "http: dropped the entry alone in its type at ${lone + 1}")
                dropAt(paths, lone)
            }
            // Nothing free to go on: the payload's word is checked once per build by asking the CDN
            // whether that entry exists at all. Only a 404 allows the drop; a page, or a refusal,
            // keeps the entry — a blank page costs less than a page of the chapter.
            marked != null -> verifyMarked(paths, marked, payload.paths[marked])
            else -> paths
        }

        // Nothing is downloaded here. The pages are ordinary files on the CDN and the reader fetches
        // the one it displays, so the list is the whole cost of opening a chapter — the images are
        // paid for page by page, as they are read, which is also what keeps a 165-page chapter from
        // spending a hundred megabytes before its first page shows.
        Log.d(
            "JapscanReader",
            "http: ${pages.size} pages, markup=${htmlMs}ms learn=${learnedMs}ms " +
                "total=${started.elapsedNow().inWholeMilliseconds}ms",
        )
        return FastPages.Paths(pages)
    }

    /**
     * Captures the substitution alphabet of the reader build the chapter page runs.
     *
     * The page decrypts its own payload, so the alphabet it uses is produced there and nowhere else:
     * the hook watches the substitution happen as the page loads, and reports the alphabet it used.
     * It is the only thing this source needs from the page, and one capture serves every chapter.
     *
     * @return The 62-character alphabet, or `null` when the page never substituted anything.
     */
    private suspend fun learnTable(chapterUrl: String): String? {
        val table = TableLearning.learn(chapterUrl, headers.toMap()) ?: return null
        preferences.edit().putString(TABLE_PREFIX + ALPHABET_KEY, table).apply()
        Log.d("JapscanReader", "learn: alphabet captured from the page")
        return table
    }

    /**
     * Solves the strip-ordering captcha from any page HTML: the copy the HTTP client got, or the one
     * the WebView fetched for itself when the captcha is only shown to a real browser.
     */
    private suspend fun solveChallengeFromHtml(
        pageHtml: String,
        chapterUrl: String,
        attempt: Int = 0,
    ): HttpCapture.CaptchaOutcome {
        val stripsContent = STRIPS_ARRAY_REGEX.find(pageHtml)?.groupValues?.get(1).orEmpty()
        val token = TOKEN_REGEX.find(pageHtml)?.groupValues?.get(1) ?: run {
            Log.w("JapscanReader", "captcha: no token in ${pageHtml.length} chars of page")
            return HttpCapture.CaptchaOutcome.Unavailable
        }
        if (stripsContent.isEmpty()) {
            Log.w("JapscanReader", "captcha: no strips in ${pageHtml.length} chars of page")
            return HttpCapture.CaptchaOutcome.Unavailable
        }

        val items = ELEMENT_REGEX.findAll(stripsContent).map {
            it.groupValues[1] to it.groupValues[2]
        }.toList()
        if (items.size != 4) {
            Log.w("JapscanReader", "captcha: ${items.size} strips in the page, expected 4")
            return HttpCapture.CaptchaOutcome.Unavailable
        }
        val ordered = runCatching { orderUuidsByImageVerticalityRanked(items, CAPTCHA_ATTEMPTS) }
        ordered.exceptionOrNull()?.let {
            Log.w("JapscanReader", "captcha: ordering threw ${it::class.java.simpleName}: ${it.message}")
        }
        val answers = ordered.getOrDefault(emptyList())
        if (answers.isEmpty()) {
            // The only silent failure there was: the strips arrived, and could not be read or ranked.
            Log.w("JapscanReader", "captcha: the 4 strips could not be ordered")
            return HttpCapture.CaptchaOutcome.Unavailable
        }
        // The site counts every validation, right or wrong, and answers `too_many_requests` once a
        // budget is spent. Hammering it is what kept a solvable captcha failing.
        val wait = remainingCooldown()
        if (wait > Duration.ZERO) {
            Log.w("JapscanReader", "captcha: rate-limited, ${wait.secondsUp()}s left")
            return HttpCapture.CaptchaOutcome.RateLimited
        }
        // The site takes three answers per token and says how many are left — `Ordre incorrect. (2
        // essai(s) restant(s))` — so a wrong order is not the end of the puzzle: the next candidate
        // goes on the same token. Only an expired token needs another page.
        for (candidate in answers.indices) {
            val answer = answers[(attempt + candidate) % answers.size]
            Log.d("JapscanReader", "captcha: ordered $answer (try ${candidate + 1}/${answers.size})")
            // The site calls an answer too fast when it arrives sooner than a person could have read
            // the strips, so the wait sits between seeing them and answering.
            delay(CAPTCHA_READ_DELAY)
            val outcome = submit(token, answer, chapterUrl)
            if (outcome != HttpCapture.CaptchaOutcome.Wrong) return outcome
        }
        return HttpCapture.CaptchaOutcome.Wrong
    }

    /**
     * Sends one order for one token, and reports what the site said about it.
     *
     * Everything the site knows is in its answer: `success`, `wrong` with the attempts left,
     * `too_fast`, `expired`, or too many requests. Those are the five outcomes the caller acts on.
     */
    private fun submit(
        token: String,
        answer: List<String>,
        chapterUrl: String,
    ): HttpCapture.CaptchaOutcome = runCatching {
        val multipartBody = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("token", token)
            .addFormDataPart("answer", answer.toJsonString())
            .build()

        val captchaRequest = Request.Builder()
            .url("$baseUrl/validate-captcha/")
            .header("Referer", chapterUrl)
            .post(multipartBody)
            .build()

        client.newCall(captchaRequest).execute().use { response ->
            val body = response.body.string()
            Log.d("JapscanReader", "captcha: answer said ${body.take(160)}")
            when {
                CAPTCHA_SUCCESS_REGEX.containsMatchIn(body) -> {
                    noteAccepted()
                    HttpCapture.CaptchaOutcome.Accepted
                }
                CAPTCHA_TOO_FAST_REGEX.containsMatchIn(body) -> HttpCapture.CaptchaOutcome.TooFast
                CAPTCHA_EXPIRED_REGEX.containsMatchIn(body) -> HttpCapture.CaptchaOutcome.Expired
                CAPTCHA_RATE_LIMIT_REGEX.containsMatchIn(body) -> {
                    // A refusal is the only measurement of the budget there is: widen the window, then
                    // open it so the chapters behind this one wait it out instead of asking into it.
                    noteRefused()
                    Log.w("JapscanReader", "captcha: rate-limited, pausing ${cooldown().inWholeSeconds}s")
                    HttpCapture.CaptchaOutcome.RateLimited
                }
                else -> HttpCapture.CaptchaOutcome.Wrong
            }
        }
    }.getOrElse {
        Log.w("JapscanReader", "captcha: validation failed: ${it.message}")
        HttpCapture.CaptchaOutcome.Unavailable
    }

    private fun dropAt(paths: List<String>, index: Int): List<String> {
        Log.d(
            "JapscanReader",
            "http: dropped ${paths[index].substringAfterLast('/')} at ${index + 1} " +
                "(${paths.size - 1} pages kept)",
        )
        return paths.filterIndexed { position, _ -> position != index }
    }

    /**
     * Drops the entry the payload marks, once the CDN has said it does not exist.
     *
     * The name of the field belongs to the site's build, and a build is free to give that name to
     * something else: a remembered name that lies would remove a page of the chapter, silently. The
     * question is therefore asked once per build — the answer is kept — and only a 404 drops
     * anything. A page keeps itself, and a refusal keeps it too.
     */
    private suspend fun verifyMarked(paths: List<String>, index: Int, path: String): List<String> {
        if (preferences.getBoolean(HONEYPOT_VERIFIED, false)) return dropAt(paths, index)
        val exists = httpCapture.pageExists(path, cacheBuster())
        Log.d("JapscanReader", "http: checking the entry the payload marks: exists=$exists")
        if (exists == false) {
            preferences.edit().putBoolean(HONEYPOT_VERIFIED, true).apply()
            return dropAt(paths, index)
        }
        Log.w(
            "JapscanReader",
            "http: the marked entry ${if (exists == true) "is a page" else "could not be checked"}, " +
                "keeping it",
        )
        return paths
    }

    /**
     * Which entry the payload marks as not being a page, or `null` when it marks none.
     *
     * The payload names it under a key whose name belongs to the site's build — `p461` today,
     * `p6cc` in an earlier one — so the name is learned instead of written down. A chapter whose
     * list is alone in its file type tells both the index and, among the numbers the payload holds,
     * which keys could be carrying it. The index is drawn afresh for every load, so a key that is
     * wrong stops matching on the next chapter: the candidates are narrowed until one is left.
     */
    private fun markedIndex(numbers: Map<String, Int>, paths: List<String>): Int? {
        val lone = loneSuffixIndex(paths)

        // The name the payload gives the entry to drop is the shortest of its keys, and the only one
        // of four characters: every other key has five, or starts with `_` and carries something
        // else. Narrowed to the numbers, then to the ones that can be a position, it is alone.
        val fourChar = numbers.keys
            .filter { it.length == FOUR_CHAR && it.first() != '_' }
            .filter { numbers.getValue(it) >= 0 && numbers.getValue(it) < paths.size }
        Log.d(
            "JapscanReader",
            "http: four-char rule: ${numbers.size} numbers, ${fourChar.size} of four characters " +
                "in range${fourChar.joinToString("") { " $it=${numbers.getValue(it)}" }}",
        )
        if (fourChar.size == 1) {
            val name = fourChar.single()
            val value = numbers.getValue(name)
            if (lone != null && lone != value) {
                Log.w("JapscanReader", "http: four-char rule says $value, the lone type says $lone")
            }
            preferences.edit().putString(HONEYPOT_KEY, name).apply()
            return value
        }
        // Nothing, or more than one: the rule has failed for this build. While it is being tried, the
        // chapter fails with the numbers that broke it — a fallback that works quietly is exactly
        // what would hide a broken rule for months.
        val detail = numbers.entries.joinToString(" ") { "${it.key}=${it.value}" }
        val message = "Japscan: the four-char rule left ${fourChar.size} candidate(s) — $detail"
        Log.e("JapscanReader", "http: $message")
        if (FOUR_CHAR_STRICT) throw IllegalStateException(message)

        preferences.getString(HONEYPOT_KEY, null)?.let { learned ->
            val value = numbers[learned]?.takeIf { it >= 0 && it < paths.size }
            if (value != null) {
                if (lone != null && lone != value) {
                    Log.w("JapscanReader", "http: the payload marks $value but the lone type marks $lone")
                }
                return value
            }
            preferences.edit().remove(HONEYPOT_KEY).remove(HONEYPOT_CANDIDATES).apply()
            Log.w("JapscanReader", "http: the payload no longer carries $learned, learning again")
        }

        if (lone != null) {
            val inRange = numbers.filterValues { it >= 0 && it < paths.size }
            val matching = inRange.filterValues { it == lone }.keys
                .sortedWith(compareBy<String> { it.length }.thenBy { it })
            if (matching.isNotEmpty()) {
                val known = preferences.getStringSet(HONEYPOT_CANDIDATES, emptySet()).orEmpty()
                val settled = if (known.isEmpty()) matching.take(1).toSet() else matching intersect known
                if (settled.size == 1) {
                    val name = settled.single()
                    preferences.edit()
                        .putString(HONEYPOT_KEY, name)
                        .putStringSet(HONEYPOT_CANDIDATES, settled)
                        .apply()
                    Log.d("JapscanReader", "http: the entry of the lone type is named by $name, remembered")
                    return numbers.getValue(name)
                }
                preferences.edit().putStringSet(HONEYPOT_CANDIDATES, settled).apply()
            }
        }
        return numbers[HONEYPOT_INDEX]?.takeIf { it >= 0 && it < paths.size }
    }

    /**
     * The entry that is alone in its file type, or `null`.
     *
     * A chapter's pages are all the same type — six loads of one chapter, thirty-three pages each,
     * were `.jpg` every time. The entry the site injects is written with a type drawn at random, so
     * when the draw lands on another one that entry is the only one of its kind, and the only one
     * that ever is. It is the free half of the rule: the other half is the draw landing on the type
     * the chapter already uses, which nothing in the list gives away.
     */
    private fun loneSuffixIndex(paths: List<String>): Int? {
        if (paths.size < 3) return null
        val bySuffix = paths.groupBy { it.substringAfterLast('/').substringAfterLast('.', "") }
        if (bySuffix.size != 2) return null
        val lone = bySuffix.entries.firstOrNull { it.value.size == 1 } ?: return null
        return paths.indexOf(lone.value.single()).takeIf { it >= 0 }
    }

    /**
     * Turns a page list into the pages the reader shows.
     *
     * A fresh buster per open: the CDN caches a 403 per path, and the site's own reader asks for a
     * new one each time for exactly that reason.
     */
    private fun pagesOf(paths: List<String>): List<Page> {
        val buster = cacheBuster()
        servedPageCount = paths.size
        synchronized(servedPages) {
            servedPages.clear()
            paths.forEachIndexed { index, path -> servedPages[path] = index + 1 }
        }
        return paths.mapIndexed { index, path -> Page(index, imageUrl = httpCapture.url(path, buster)) }
    }

    /**
     * Everything one page request needs, in one place.
     *
     * A chapter announces one entry the CDN does not serve — the site shows that chapter with a
     * page less. A downloader reads the 404 as a broken chapter and stops, the reader as a page
     * that will not load and waits. Retrying first, then answering with an empty page, keeps both
     * going; the empty page costs one blank sheet, which is what the site itself shows.
     */
    private fun interceptPage(chain: Interceptor.Chain): Response {
        val request = chain.request()
        // A page is recognised by its address, not by the host that serves it: the paths of a chapter
        // are the only ones this source hands out, whichever `c1.`-to-`c9.` host the site is using
        // today. A request for anything else is left alone.
        val number = pageNumber(request.url.encodedPath) ?: return chain.proceed(request)

        // The image host answers its 403 page to a request that does not say where it comes from:
        // every page of a chapter is served only to a reader of that chapter. The referer is the
        // chapter itself, which is what the site's own reader sends.
        val page = request.newBuilder()
            .header("Referer", currentChapter)
            // What a browser sends for an image in a page. Without them the request is a bare client
            // fetch to a host that guards its images, and it is answered with Cloudflare's block page
            // — `cf-csp-endpoint` in the headers is that page, not the site's own 403.
            .header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
            .header("Sec-Fetch-Dest", "image")
            .header("Sec-Fetch-Mode", "no-cors")
            .header("Sec-Fetch-Site", "same-site")
            .build()

        val total = servedPageCount
        var attempt = 0
        var response = chain.proceed(page)
        // The CDN serves a miss it keeps for a short while, and the first 404 of a chapter is usually
        // not the entry the list carries: a page that answers nothing once answers the next time.
        while (response.code == 404 && attempt < PAGE_RETRIES) {
            attempt++
            response.close()
            // The interceptor runs on an OkHttp worker: a short blocking pause is the honest way to
            // space two attempts out.
            Thread.sleep((PAGE_RETRY_PAUSE * attempt).inWholeMilliseconds)
            // The 404 is one Cloudflare kept: `cf-cache-status: HIT` with an eight-day lifetime, so
            // asking for the same address again answers the same thing. A new token asks origin.
            val retried = page.newBuilder()
                .url(page.url.newBuilder().setQueryParameter(CACHE_BUSTER_PARAM, cacheBuster()).build())
                .build()
            Log.w("JapscanReader", "http: page $number/$total answered 404, retry $attempt on a new token")
            response = chain.proceed(retried)
        }
        if (PAGE_TRACE) tracePage(number, total, request.url.encodedPath, response)
        if (response.isSuccessful) return response

        // Anything that is not an image is worth saying out loud: a page the CDN refuses is the one
        // failure the reader shows and the log used to hide.
        Log.w(
            "JapscanReader",
            "http: page $number/$total answered ${response.code} " +
                "(${request.url.encodedPath.substringAfterLast('/')}, ${request.url.encodedQuery})",
        )
        // A page that does not exist is replaced by an empty image: the chapter is complete, the
        // entry was never one of its pages. A refusal is another matter — the page exists, the site
        // would not answer — and an empty image there would pass for a real page. The refusal is
        // returned as it stands, so the reader shows it and the download retries it.
        if (response.code != 404) {
            Log.w(
                "JapscanReader",
                "http: page $number/$total refused (${response.code}), left as an error",
            )
            return response
        }
        Log.w("JapscanReader", "http: page $number/$total does not exist, blank instead")
        return blankPage(response)
    }

    /**
     * Replaces a body the CDN does not have with an empty image.
     *
     * The headers of the 404 describe the body of the 404: kept, they announce a length and an
     * encoding the replacement does not have, and the reader chokes on the stream.
     */
    private fun blankPage(response: Response): Response = response.newBuilder()
        .code(200)
        .message("OK")
        .removeHeader("Content-Length")
        .removeHeader("Content-Encoding")
        .removeHeader("Transfer-Encoding")
        .header("Content-Type", "image/png")
        .header("Content-Length", BLANK_PAGE.size.toString())
        .body(BLANK_PAGE.toResponseBody("image/png".toMediaType()))
        .build()

    /** The number of the page at [path], or `null` when this source never handed that address out. */
    private fun pageNumber(path: String): Int? = synchronized(servedPages) {
        servedPages.entries.firstOrNull { (known, _) -> path.endsWith(known) || known.endsWith(path) }?.value
    }

    /**
     * One line per page the reader asks for.
     *
     * A chapter that stops mid-way has to be diagnosable from the log alone: which page, what the
     * CDN answered, how big it was, and every header it came with — the extension of the address
     * included, because a chapter does not write all of its pages the same way.
     */
    private fun tracePage(number: Int, total: Int, path: String, response: Response) {
        val suffix = path.substringAfterLast('/').substringAfterLast('.', "(none)")
        Log.d(
            "JapscanReader",
            "http: page $number/$total .$suffix -> ${response.code} " +
                "${response.header("Content-Type") ?: "?"} ${response.body.contentLength()}B " +
                "headers={${response.headers.joinToString("; ") { "${it.first}=${it.second}" }}}",
        )
    }

    /** A per-request token the CDN uses to keep its own cache out of the way. */
    private fun cacheBuster(): String = Integer.toHexString(CACHE_BUSTER.nextInt(0x10000))

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = SHOW_SPOILER_CHAPTERS
            title = SHOW_SPOILER_CHAPTERS_TITLE
            entries = arrayOf("Montrer uniquement les chapitres traduit en Français", "Montrer les chapitres spoiler")
            entryValues = arrayOf("hide", "show")
            summary = "%s"
            setDefaultValue("hide")
        }.let(screen::addPreference)
    }

    companion object {
        private val CHAPTER_PATH_TYPES = setOf("manga", "manhua", "manhwa", "bd", "comic")
        private val HIDDEN_STYLE_TOKENS = listOf(
            "display:none",
            "visibility:hidden",
            "visibility:collapse",
            "content-visibility:hidden",
            "pointer-events:none",
            "clip-path:inset(100%",
            "clip-path:circle(0",
            "clip-path:ellipse(0",
            "clip-path:polygon(0,0,0,0",
            "clip:rect(0,0,0,0",
            "font-size:0",
            "line-height:0",
            "text-indent:-",
        )

        // Styles that visually remove an element while leaving it in the DOM: zero opacity/size,
        // 3+ digit off-screen offsets or translations, and collapsed transforms. Zero values are
        // anchored so visible values like `opacity:0.9` or `min-width:0` don't match.
        private val HIDDEN_STYLE_REGEX = Regex(
            """(?:^|;)opacity:0(?![.\d])""" +
                """|filter:opacity\(0(?![.\d])""" +
                """|(?:^|;)(?:width|height):0(?![.\d])""" +
                """|max-(?:width|height):0(?![.\d])""" +
                """|(?:top|bottom|left|right|inset):-?\d{3,}""" +
                """|transform:translate(?:3d|x|y)?\([^)]*-?\d{3,}""" +
                """|transform:scale(?:3d|x|y)?\(0[,)]""" +
                """|transform:matrix\(0,0,0,0""",
        )
        private val CHAPTER_NUM_REGEX = Regex("""(?i)chapitre\s+([\d.]+)""")
        private val NON_NUMBER_REGEX = Regex("[^0-9.]+")
        private val CAPTCHA_SUCCESS_REGEX = Regex(""""success":\s*true""")
        private val CAPTCHA_TOO_FAST_REGEX = Regex("""too_fast|Trop rapide""")
        private val CAPTCHA_EXPIRED_REGEX = Regex("""expired|expir""")
        private val CAPTCHA_RATE_LIMIT_REGEX = Regex("""too_many_requests|Trop de tentatives""")

        /**
         * Where the learned window starts: the minute the site states in its own answer.
         *
         * Anything below that probes inside the window the site describes, and a refused probe is
         * what lengthens the punishment it applies — a start under the minute turns a wait into a
         * chase that never catches up. Starting at the minute costs at most one refused attempt, the
         * margin the site keeps on its own clock, and the learned value only climbs from there when
         * the site turns out to be stricter than it says.
         */
        private val CAPTCHA_COOLDOWN_BASE = 60.seconds

        /**
         * The most this source waits, for one window plus the jitter and for a whole wait.
         *
         * A window that grew past this was not the site's, and a reader must not be held longer than
         * this for a chapter: the cap is what keeps a re-armed window from becoming a hang.
         */
        private val CAPTCHA_COOLDOWN_MAX = 120.seconds

        /** What one refusal adds to the window, and what a run of accepted validations takes back. */
        private val CAPTCHA_STEP = 5.seconds

        /** How many accepted validations in a row narrow a widened window back by one step. */
        private const val CAPTCHA_DECAY_SUCCESSES = 20

        /** How long a refusal is remembered: a window that grew on a bad day does not last for ever. */
        private val CAPTCHA_DECAY = 24.hours

        /** How many times a chapter that ran into the window is read again before it is given up. */
        private const val CAPTCHA_RETRIES = 1

        /** How far two callers waiting on the same window are spread apart. */
        private val WAKE_JITTER = 1.seconds
        private val DATE_FORMAT = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.US)
        private val PARIS = ZoneId.of("Europe/Paris")

        private const val SHOW_SPOILER_CHAPTERS_TITLE = "Les chapitres en Anglais ou non traduit sont upload en tant que \" Spoilers \" sur Japscan"
        private const val SHOW_SPOILER_CHAPTERS = "JAPSCAN_SPOILER_CHAPTERS"

        /**
         * The pause between seeing the strips and answering them.
         *
         * The site refuses an answer that comes too soon after the page — the source used to answer
         * in under a hundred milliseconds and was refused every time. Three hundred is enough for the
         * site and short enough that a chapter is not held up by it.
         */
        private val CAPTCHA_READ_DELAY = 700.milliseconds

        /** Candidate orders submitted for one captcha, best first. */
        private const val CAPTCHA_ATTEMPTS = 3

        private val STRIPS_ARRAY_REGEX = """(?:strips|"[a-f0-9]{6}")\s*:\s*(\[[^\]]*\])""".toRegex()
        private val ELEMENT_REGEX = """\{\s*"uuid"\s*:\s*"([^"]+)"\s*,\s*"src"\s*:\s*"([^"]*)"\s*\}""".toRegex()
        private val TOKEN_REGEX = """(?:token|"[a-f0-9]{6}")\s*:\s*"([0-9a-fA-F]{64})"""".toRegex()

        /** The site's domain; the image CDN is a `c<N>` host on it, and that host rotates. */
        private const val SITE_DOMAIN = "japscan.foo"

        /** Host serving the chapter illustrations. */
        private const val CDN_HOST = "c4.japscan.foo"
        private const val CDN_URL = "https://$CDN_HOST"

        /** Requests the client may hold open at once against the site. */
        private const val FAST_CONCURRENCY = 8

        /**
         * How long the markup of a chapter may take before it is reported as a gate.
         *
         * Measured against the site: a chapter costs 300 to 600 ms, and one that meets a captcha
         * another half second, three rounds included. The budget is only there to bound a request
         * Cloudflare holds open — that one never answers — so it is set as tight as the site
         * allows: waiting twenty-five seconds to say "blocked" is a quarter of a minute lost.
         */
        private val HTTP_MARKUP_TIMEOUT = 10.seconds

        /**
         * The smallest transparent PNG there is.
         *
         * A chapter's list contains one entry the CDN does not serve, and a download fails on it
         * while the reader waits on it forever. A blank page keeps both going.
         */
        private val BLANK_PAGE: ByteArray by lazy {
            Base64.decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYAAAAAYAAjCB0C8AAAAASUVORK5CYII=",
                Base64.DEFAULT,
            )
        }

        /** The query parameter that carries the token a page is asked for with. */
        private const val CACHE_BUSTER_PARAM = "be"

        /** Attempts a page gets before it is answered with a blank one. */
        private const val PAGE_RETRIES = 1

        /** Pause before each of those attempts, multiplied by the attempt number. */
        private val PAGE_RETRY_PAUSE = 300.milliseconds

        /**
         * Logs every page request with its headers.
         *
         * On while the CDN refuses pages while they are read: without it a refusal leaves no trace,
         * because nothing in the source answered it.
         */
        private const val PAGE_TRACE = false

        /**
         * Name the payload gives the position of the entry that is not a page, counted from zero.
         *
         * It belongs to the site's build, like the tag and the attributes: `p461` carries it today
         * and `p4c8` carried the advertisement slot before it. A build that renames it only costs
         * the rule — the suffix check still applies, and the log says the two disagree.
         */
        private const val HONEYPOT_INDEX = "p461"

        /** Characters of the key that names the entry to drop, in every build seen. */
        private const val FOUR_CHAR = 4

        /**
         * Whether a failed rule stops the chapter instead of falling back.
         *
         * On while the rule is being tried: a fallback that works quietly is what would hide a rule
         * that no longer holds. Turn it off once the rule is trusted, and a failing one costs the
         * drop instead of the chapter.
         */
        private const val FOUR_CHAR_STRICT = true

        /** Where the name learned from the payload is kept, and the candidates still in the running. */
        private const val HONEYPOT_KEY = "honeypot_key"
        private const val HONEYPOT_CANDIDATES = "honeypot_candidates"

        /** Whether the marked entry has been seen answering nothing, which makes the drop final. */
        private const val HONEYPOT_VERIFIED = "honeypot_verified"

        /** Where the window the site taught this source is kept: what it costs, and when it last refused. */
        private const val COOLDOWN_KEY = "captcha_cooldown_ms"
        private const val REFUSED_AT_KEY = "captcha_refused_at"
        private const val SUCCESSES_KEY = "captcha_successes"

        /** Where a window a run left open is kept: how long it was, and when it was opened. */
        private const val WINDOW_KEY = "captcha_window_ms"
        private const val SAVED_AT_KEY = "captcha_saved_at"

        /** Per-open tokens for the CDN's own cache, which remembers a 403 per path. */
        private val CACHE_BUSTER = java.util.Random()

        /**
         * What the user is told when only a browser can open the gate.
         *
         * The reader has a WebView button that loads the chapter with this source's headers; the
         * clearance it earns is shared with the client used here, so retrying afterwards works
         * without anything else being done. Worded as an instruction, not as a diagnosis: what a
         * user can act on is the button, not the name of what blocked the request.
         */
        private const val GATE_HINT = "Cloudflare : ouvre le chapitre dans la WebView, puis relance"

        /** Key the alphabet is cached under: one build is live at a time, and it rotates. */
        private const val ALPHABET_KEY = "current"

        /** SharedPreferences key prefix of the substitution alphabet of a reader build. */
        private const val TABLE_PREFIX = "alphabet_"
    }
}
