package eu.kanade.tachiyomi.extension.fr.japscan

import android.util.Base64
import android.util.Log
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.source.SMangaUpdate
import keiyoushi.utils.applicationContext
import keiyoushi.utils.asJsoup
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.toJsonString
import keiyoushi.utils.tryParseDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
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
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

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

    /** The position of each address this source handed out, by path. */
    private val servedPages: MutableMap<String, Int> = mutableMapOf()

    /** Wall clock until which the captcha endpoint refuses validations; 0 when it accepts them. */
    @Volatile
    private var captchaBlockedUntil: Long = 0L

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
            debugDir = applicationContext.getExternalFilesDir(null),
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

    override suspend fun getPopularManga(page: Int) = parseMangaList(client.get("$baseUrl/mangas/?sort=popular&p=$page", Fetch.NONE).asJsoup())

    override suspend fun getLatestUpdates(page: Int) = parseMangaList(client.get("$baseUrl/mangas/?sort=updated&p=$page", Fetch.NONE).asJsoup())

    private fun parseMangaList(document: Document): MangasPage {
        val mangas = document.select(".manga-block:not(:has(a[href='']))").map { element ->
            SManga.create().apply {
                element.selectFirst("a")!!.let {
                    setUrlWithoutDomain(it.absUrl("href"))
                    title = it.text()
                    thumbnail_url = it.selectFirst("img")?.absUrl("data-src")
                }
            }
        }
        val hasNextPage = document.selectFirst(".pagination > li:last-child:not(.disabled)") != null
        return MangasPage(mangas, hasNextPage)
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        if (query.isBlank()) return getPopularManga(page)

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
                thumbnail_url = item.optString("image").takeIf { it.isNotEmpty() }?.let { baseUrl + it }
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

    override suspend fun fetchMangaUpdate(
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
        thumbnail_url = infoElement.selectFirst("img")?.absUrl("src")
        infoElement.select(".row, .d-flex").select("p").forEach { el ->
            when (el.select("span").text()) {
                "Auteur(s):" -> author = el.text().removePrefix("Auteur(s):").trim()
                "Artiste(s):" -> artist = el.text().removePrefix("Artiste(s):").trim()
                "Genre(s):" -> genre = el.text().removePrefix("Genre(s):").trim()
                "Statut:" -> status = parseStatus(el.text().removePrefix("Statut:"))
            }
        }
        description = infoElement.selectFirst("div:contains(Synopsis) + p")?.ownText()
    }

    private fun parseStatus(status: String) = status.lowercase().let {
        when {
            it.contains("en cours") -> SManga.ONGOING
            it.contains("terminé") -> SManga.COMPLETED
            else -> SManga.UNKNOWN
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
    // Compare chapter_number, not the URL id: "Chapitre 1100.5" is /11005/.
    private fun filterOutlierChapters(chapters: List<SChapter>): List<SChapter> {
        val nums = chapters.map { it.chapter_number }.filter { it >= 0f }.sorted()
        if (nums.size < 3) return chapters
        val ceiling = nums[nums.size / 2] * 10 + 100
        return chapters.filter { it.chapter_number <= ceiling }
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
            chapter_number = CHAPTER_NUM_REGEX.find(name)?.groupValues?.get(1)?.toFloatOrNull() ?: -1f
            date_upload = DATE_FORMAT.tryParseDate(element.selectFirst("span.float-right")?.text(), PARIS)
        }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val chapterUrl = baseUrl + chapter.url
        Log.d("JapscanReader", "getPageList start: url=$chapterUrl")

        // Only a full list is ever stored, and it holds addresses rather than pages, so a hit costs
        // nothing but the page objects.
        cachedPageList(chapterUrl)?.let { entry ->
            Log.d("JapscanReader", "getPageList cache hit: ${entry.paths.size} pages for $chapterUrl")
            return pagesOf(entry.paths)
        }

        // The page list is published, encrypted, in the markup the site serves: a chapter costs one
        // request for the list and one per image as it is read — no navigation, no render, nothing
        // downloaded ahead of being looked at.
        when (val fast = runCatchingCancellable { fastCapture(chapterUrl) }.getOrNull()) {
            is FastPages.Paths -> {
                // The count the reader is given, next to the count the payload holds: the two differ
                // by the entry the list carries that is not a page, and seeing both makes that
                // difference a fact in the log instead of a suspicion.
                Log.d("JapscanReader", "getPageList end: ${fast.paths.size} pages for $chapterUrl")
                rememberPageList(chapterUrl, fast.paths)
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
                // The site refuses validations for a minute once its budget is spent, and saying so
                // is the difference between "wait a moment" and "this chapter is broken".
                val wait = (captchaBlockedUntil - System.currentTimeMillis()) / 1000
                if (wait > 0) {
                    Log.w("JapscanReader", "http: captcha rate-limited for ${wait}s: $chapterUrl")
                    throw Exception("Japscan limite les tentatives : réessaie dans ${wait}s")
                }
                Log.w("JapscanReader", "http: the chapter could not be read: $chapterUrl")
                throw Exception("Impossible de lire ce chapitre (voir le journal JapscanReader)")
            }
        }
    }

    /** What the HTTP attempt produced: the pages, Cloudflare's gate, or nothing usable. */
    private sealed interface FastPages {
        class Paths(val paths: List<String>) : FastPages
        object Gate : FastPages
        object Failed : FastPages
    }

    private suspend fun fastCapture(chapterUrl: String): FastPages? {
        val started = System.currentTimeMillis()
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
                Log.d("JapscanReader", "http: no markup for $chapterUrl within ${HTTP_MARKUP_TIMEOUT.inWholeSeconds}s")
                return FastPages.Failed
            }
        }
        val htmlMs = System.currentTimeMillis() - started

        val page = JapscanCrypto.config(html) ?: run {
            Log.d("JapscanReader", "http: no page config in ${html.length} chars of markup")
            return FastPages.Failed
        }
        var learnedMs = 0L
        var table = preferences.getString(TABLE_PREFIX + ALPHABET_KEY, null)
        if (table == null) {
            val learnStarted = System.currentTimeMillis()
            table = learnTable(chapterUrl)
            learnedMs = System.currentTimeMillis() - learnStarted
            if (table == null) {
                Log.w("JapscanReader", "http: could not learn the alphabet")
                return FastPages.Failed
            }
        }

        var paths = JapscanCrypto.decrypt(page, table)
        if (paths == null) {
            // One alphabet fits one build: a stale one is dropped, captured again from the page and
            // retried once. It is the only state this source keeps about the site.
            preferences.edit().remove(TABLE_PREFIX + ALPHABET_KEY).apply()
            Log.w("JapscanReader", "http: decryption failed, capturing the alphabet again")
            val relearned = learnTable(chapterUrl)
            paths = relearned?.let { JapscanCrypto.decrypt(page, it) }
            if (paths == null) {
                preferences.edit().remove(TABLE_PREFIX + ALPHABET_KEY).apply()
                Log.w("JapscanReader", "http: decryption still failed, giving up")
                return FastPages.Failed
            }
        }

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

        // The site states a length on the captcha page, and knows its own chapter: when the list
        // holds exactly that many entries, there is nothing to check — the entries the CDN does not
        // serve only exist because the list is longer than the chapter.
        // The check is what tells a page from an entry that is not one, and it is also what records
        // it: while the recording is on, every chapter is checked so the file has the answer for the
        // chapters whose length already matched.
        val entries = if (stated != null && stated == paths.size) {
            Log.d("JapscanReader", "http: the site states $stated pages, the list matches: not checked")
            paths.map { PageLog.Entry(it, served = true) }
        } else {
            if (stated != null && stated != paths.size) {
                Log.d("JapscanReader", "http: the site states $stated pages, the list holds ${paths.size}: checking")
            }
            servedOnly(paths)
        }
        PageLog.record(applicationContext, chapterUrl, stated, entries)
        val pages = entries.filter { it.served }.map { it.path }

        // Nothing is downloaded here. The pages are ordinary files on the CDN and the reader fetches
        // the one it displays, so the list is the whole cost of opening a chapter — the images are
        // paid for page by page, as they are read, which is also what keeps a 165-page chapter from
        // spending a hundred megabytes before its first page shows.
        Log.d(
            "JapscanReader",
            "http: ${pages.size} pages, markup=${htmlMs}ms learn=${learnedMs}ms " +
                "total=${System.currentTimeMillis() - started}ms",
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
        if (System.currentTimeMillis() < captchaBlockedUntil) {
            Log.w(
                "JapscanReader",
                "captcha: rate-limited, ${(captchaBlockedUntil - System.currentTimeMillis()) / 1000}s left",
            )
            return HttpCapture.CaptchaOutcome.RateLimited
        }
        // The scoring is a heuristic, and the site takes one answer per token: the best candidate is
        // submitted, and a refusal means the token is spent — another candidate would be answered
        // `expired`, which is what kept this failing. What the refusal was decides the next move.
        // The scoring is a heuristic, and a refused answer kills its token: each round submits a
        // different order on a fresh one, so three rounds try three orders instead of the same one.
        val answer = answers[attempt % answers.size]
        Log.d("JapscanReader", "captcha: ordered $answer")
        val outcome = runCatching {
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

            client.newCall(captchaRequest).execute().use { resp ->
                val body = resp.body.string()
                Log.d("JapscanReader", "captcha: answer said ${body.take(160)}")
                when {
                    CAPTCHA_SUCCESS_REGEX.containsMatchIn(body) -> HttpCapture.CaptchaOutcome.Accepted
                    CAPTCHA_TOO_FAST_REGEX.containsMatchIn(body) -> HttpCapture.CaptchaOutcome.TooFast
                    CAPTCHA_EXPIRED_REGEX.containsMatchIn(body) -> HttpCapture.CaptchaOutcome.Expired
                    CAPTCHA_RATE_LIMIT_REGEX.containsMatchIn(body) -> {
                        captchaBlockedUntil = System.currentTimeMillis() + CAPTCHA_COOLDOWN.inWholeMilliseconds
                        Log.w(
                            "JapscanReader",
                            "captcha: rate-limited, pausing ${CAPTCHA_COOLDOWN.inWholeSeconds}s",
                        )
                        HttpCapture.CaptchaOutcome.RateLimited
                    }
                    else -> HttpCapture.CaptchaOutcome.Wrong
                }
            }
        }.getOrElse {
            Log.w("JapscanReader", "captcha: validation failed: ${it.message}")
            HttpCapture.CaptchaOutcome.Unavailable
        }

        return outcome
    }

    /** Short-lived page list of a chapter, so a read followed by a download captures it once. */
    private data class CachedChapterPages(val paths: List<String>, val savedAt: Long)

    private val pageListCache = object : LinkedHashMap<String, CachedChapterPages>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedChapterPages>): Boolean = size > PAGE_LIST_CACHE_SIZE
    }

    /** Returns the cached page list of [chapterUrl], dropping the entry when it has gone stale. */
    private fun cachedPageList(chapterUrl: String): CachedChapterPages? = synchronized(pageListCache) {
        val entry = pageListCache[chapterUrl] ?: return null
        // The entry holds the addresses the pages live at, not files spooled beside them: the pages
        // are downloaded by the reader as it shows them, so only the addresses can go stale.
        val expired = System.currentTimeMillis() - entry.savedAt > PAGE_LIST_CACHE_TTL_MS
        if (expired) {
            pageListCache.remove(chapterUrl)
            return null
        }
        entry
    }

    /** Remembers a page list, never at the cost of a longer one still being served. */
    private fun rememberPageList(chapterUrl: String, paths: List<String>) = synchronized(pageListCache) {
        val existing = pageListCache[chapterUrl]
        if (existing != null) {
            val fresh = System.currentTimeMillis() - existing.savedAt <= PAGE_LIST_CACHE_TTL_MS
            if (fresh && paths.size < existing.paths.size) {
                Log.d("JapscanReader", "keeping the ${existing.paths.size}-page list over ${paths.size}")
                return@synchronized
            }
        }
        pageListCache[chapterUrl] = CachedChapterPages(paths, System.currentTimeMillis())
        Log.d("JapscanReader", "page list cached for $chapterUrl (${paths.size} pages)")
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
        // Pages are the only requests of this source that go to the CDN; the site answers on its own
        // host. The marker is the address, so nothing about it can be lost on the way.
        if (request.url.host != CDN_HOST) return chain.proceed(request)
        val number = pageNumber(request.url.encodedPath) ?: return chain.proceed(request)

        val total = servedPageCount
        var attempt = 0
        var response = chain.proceed(request)
        // The CDN serves a miss it keeps for a short while, and the first 404 of a chapter is usually
        // not the entry the list carries: a page that answers nothing once answers the next time.
        while (response.code == 404 && attempt < PAGE_RETRIES) {
            attempt++
            response.close()
            // The interceptor runs on an OkHttp worker: a short blocking pause is the honest way to
            // space two attempts out.
            Thread.sleep(300L * attempt)
            // The 404 is one Cloudflare kept: `cf-cache-status: HIT` with an eight-day lifetime, so
            // asking for the same address again answers the same thing. A new token asks origin.
            val retried = request.newBuilder()
                .url(request.url.newBuilder().setQueryParameter(CACHE_BUSTER_PARAM, cacheBuster()).build())
                .build()
            Log.d("JapscanReader", "http: page $number/$total answered 404, retry $attempt on a new token")
            response = chain.proceed(retried)
        }
        if (PAGE_TRACE) tracePage(number, total, request.url.encodedPath, response)
        if (response.code != 404) return response

        Log.w(
            "JapscanReader",
            "http: page $number/$total not served after $PAGE_RETRIES retries " +
                "(${request.url.encodedPath.substringAfterLast('/')}), blank instead",
        )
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

    /**
     * Keeps only the pages the CDN actually serves.
     *
     * A chapter's list carries entries that are not pages: the site shows a chapter of 33 while the
     * list holds 34, and one of those addresses answers 404 on every token — a decoy, not a page.
     * Nothing in an address says which, so the only way to know is to ask, and asking costs one
     * kilobyte per page.
     *
     * The request is a range of one byte: the CDN keeps the images for months, so the reader's own
     * downloads are served from its cache afterwards. A page that fails for any reason other than a
     * refusal is kept — a flaky network must not remove a real page.
     */
    private suspend fun servedOnly(paths: List<String>): List<PageLog.Entry> = coroutineScope {
        val buster = cacheBuster()
        val gate = Semaphore(PROBE_CONCURRENCY)
        // A refusal is not an absence. The CDN answers 403 when it does not want to be asked — too
        // many at once, a block, a bad minute — and only 404 means the object is not there. Both were
        // read as "not a page" once, which emptied a whole chapter.
        val refused = AtomicInteger()
        val kept = paths.map { path ->
            async(Dispatchers.IO) {
                gate.withPermit {
                    // Once the CDN has refused a few times it is going to keep refusing: the rest of
                    // the list is taken as it is rather than asked about, because a chapter whose
                    // pages were never told apart must still be readable.
                    if (refused.get() >= PROBE_REFUSALS_BEFORE_BACKING_OFF) {
                        return@withPermit PageLog.Entry(path, served = true)
                    }
                    val result = probe(path, buster, refused)
                    // Asking about a chapter's pages is not reading it: the pause keeps the shape of
                    // the traffic well under the site's own reader.
                    delay(PROBE_PAUSE_MS)
                    result
                }
            }
        }.awaitAll()
        kept.also {
            val served = it.count { entry -> entry.served }
            if (served != paths.size) Log.d("JapscanReader", "http: ${paths.size} entries, $served pages")
            if (refused.get() >= PROBE_REFUSALS_BEFORE_BACKING_OFF) {
                Log.w("JapscanReader", "http: the CDN refused the check, keeping every entry")
            }
        }
    }

    /**
     * Asks the CDN whether one entry is a page.
     *
     * A ranged `GET`, one byte: the question is only whether the object exists. `HEAD` would be
     * cheaper still, and the CDN refuses it outright — the answer was 403 for every page. A refusal
     * is counted and the entry is kept: the list is never shortened on one, only on a 404.
     */
    private fun probe(path: String, buster: String, refused: AtomicInteger): PageLog.Entry {
        val request = Request.Builder()
            .url(httpCapture.url(path, buster))
            .headers(headers)
            .header("Range", "bytes=0-0")
            .build()
        return runCatchingCancellable {
            client.newCall(request).execute().use { response ->
                when {
                    response.code == 404 -> {
                        Log.d("JapscanReader", "http: not a page (404): ${path.substringAfterLast('/')}")
                        PageLog.Entry(path, served = false)
                    }
                    response.code == 403 || response.code == 429 || response.code >= 500 -> {
                        refused.incrementAndGet()
                        PageLog.Entry(path, served = true)
                    }
                    else -> PageLog.Entry(path, served = true)
                }
            }
        }.getOrElse { PageLog.Entry(path, served = true) }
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

        /** The site refuses for a minute after a burst; its own message is the only clock we have. */
        private val CAPTCHA_COOLDOWN = 60.seconds

        /** How many cooldowns getPageList waits out before handing the chapter over to the reader. */
        private const val CAPTCHA_COOLDOWN_ROUNDS = 3
        private val DATE_FORMAT = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.US)
        private val PARIS = ZoneId.of("Europe/Paris")

        private const val SHOW_SPOILER_CHAPTERS_TITLE = "Les chapitres en Anglais ou non traduit sont upload en tant que \" Spoilers \" sur Japscan"
        private const val SHOW_SPOILER_CHAPTERS = "JAPSCAN_SPOILER_CHAPTERS"

        /** How long a chapter's page list is reused: reading then downloading costs one capture. */
        private const val PAGE_LIST_CACHE_TTL_MS = 15 * 60 * 1000L

        /** Maximum number of chapters kept in the page list cache. */
        private const val PAGE_LIST_CACHE_SIZE = 30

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

        /** Pages checked at once: half the parallelism the site's own reader uses. */
        private const val PROBE_CONCURRENCY = 3

        /** The pause between two questions, so a chapter does not look like a burst. */
        private const val PROBE_PAUSE_MS = 150L

        /** Refusals after which the check gives up and the list is served as it is. */
        private const val PROBE_REFUSALS_BEFORE_BACKING_OFF = 3

        /** Requests the client may hold open at once against the site. */
        private const val FAST_CONCURRENCY = 8

        /** How long the markup of a chapter may take before the chapter is reported unreadable. */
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
        private const val PAGE_RETRIES = 2

        /**
         * Logs every page request with its headers.
         *
         * Off: the list is checked before the reader sees it, so a page that fails is already
         * explained by the line that dropped it. Worth turning on when a chapter misbehaves.
         */
        private const val PAGE_TRACE = false

        /** Per-open tokens for the CDN's own cache, which remembers a 403 per path. */
        private val CACHE_BUSTER = java.util.Random()

        /** The one message a Cloudflare gate produces, worded like the app's own. */
        private const val GATE_MESSAGE = "Failed to bypass Cloudflare"

        /**
         * What the user is told when only a browser can open the gate.
         *
         * The reader has a WebView button that loads the chapter with this source's headers; the
         * clearance it earns is shared with the client used here, so retrying afterwards works
         * without anything else being done.
         */
        private const val GATE_HINT = GATE_MESSAGE +
            " : ouvrez le chapitre dans la WebView (bouton WebView du lecteur), " +
            "passez la vérification, puis relancez la lecture"

        /** Key the alphabet is cached under: one build is live at a time, and it rotates. */
        private const val ALPHABET_KEY = "current"

        /** SharedPreferences key prefix of the substitution alphabet of a reader build. */
        private const val TABLE_PREFIX = "alphabet_"
    }
}
