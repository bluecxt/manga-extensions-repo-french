package eu.kanade.tachiyomi.extension.fr.japscan.capture

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import eu.kanade.tachiyomi.extension.fr.japscan.CDN_HOST
import eu.kanade.tachiyomi.extension.fr.japscan.LOOPBACK_HOST
import eu.kanade.tachiyomi.extension.fr.japscan.crypto.AlphabetHook
import eu.kanade.tachiyomi.extension.fr.japscan.crypto.JapscanCrypto
import eu.kanade.tachiyomi.extension.fr.japscan.reader.ACLIB_STUB
import eu.kanade.tachiyomi.extension.fr.japscan.reader.paginatedDriver
import eu.kanade.tachiyomi.extension.fr.japscan.reader.paginatedHook
import eu.kanade.tachiyomi.extension.fr.japscan.reader.webtoonDriver
import eu.kanade.tachiyomi.extension.fr.japscan.reader.webtoonHooks
import keiyoushi.utils.ui.topActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Headers
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.util.Collections
import kotlin.coroutines.resume
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The single WebView this source owns, and everything it can do with it.
 *
 * It is reused across chapters because destroying it after every one left Chromium handing the next
 * view a reader shell with no pages at all: only the first capture after a cold start ever worked.
 * Reusing it also keeps the renderer warm, and — once a page of the site is loaded — lets a chapter
 * be read without navigating at all: the page fetches its own markup and images.
 */
internal class ChapterBrowser(
    private val context: Context,
    private val headers: Headers,
    private val bridge: JsBridge,
) {
    /** What the page that is being loaded is expected to do. */
    private enum class Mode {
        /** Loaded only to let Cloudflare check this client; nothing is expected from it. */
        CLEARANCE,

        /** Loaded to read the chapter's markup and the alphabet of its build. */
        PAGE,

        /** Loaded with the paginated reader hooks, so the reader pumps the pages out. */
        READER_PAGINATED,

        /** Loaded with the long-strip reader hooks. */
        READER_WEBTOON,
        ;

        val isReader: Boolean get() = this == READER_PAGINATED || this == READER_WEBTOON
        val isWebtoon: Boolean get() = this == READER_WEBTOON
    }

    /**
     * What the page is currently expected to do.
     *
     * @property chapterUrl URL that was loaded, compared against the final one to spot a chapter
     * that no longer exists.
     * @property urlSegment First path segment (`manga`, `manhwa`, `manhua`...), used by the hooks.
     * @property mode Hooks to install and what to read from the page.
     * @property uploadUrl Loopback receiver the reader uploads its pages to, empty when there is none.
     */
    private class Request(
        val chapterUrl: String,
        val urlSegment: String,
        val mode: Mode,
        val uploadUrl: String,
    )

    private val cacheDir = context.cacheDir
    private val idleHandler = Handler(Looper.getMainLooper())

    // Which same-origin requests the page makes: the page list has to come from one of them, so
    // seeing them (or not) tells a dead script from a blocked endpoint.
    private val seenRequests: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())

    @Volatile
    private var view: WebView? = null

    @Volatile
    private var request: Request? = null

    /** Origin of the page currently loaded, the one an in-page fetch can start from. */
    @Volatile
    private var residentHost: String? = null

    /** Final URL when the chapter redirected elsewhere, which means it no longer exists. */
    @Volatile
    var redirectedTo: String? = null
        private set

    /** Whether this session already answered a Cloudflare challenge. */
    @Volatile
    private var cleared = false

    /** Set when Cloudflare refused this client even after its gate was given time to clear. */
    @Volatile
    var challengeBlocked: Boolean = false
        private set

    /** The user agent this browser sends, for the log and for the client to match. */
    @Volatile
    var userAgent: String = ""
        private set

    /** Name the page calls the [JsBridge] by; fixed for the lifetime of the WebView. */
    private val interfaceName: String = buildString(INTERFACE_NAME_LENGTH) {
        repeat(INTERFACE_NAME_LENGTH) { append(INTERFACE_NAME_CHARS.random()) }
    }

    /** Whether a loaded page of [host] is available, so a fetch can run on its origin. */
    fun holdsPageOf(host: String): Boolean = view != null && residentHost == host

    /**
     * Reads [chapterUrl] from the page already loaded on its origin.
     *
     * @return The markup the site served, or `null` when the fetch failed or timed out.
     */
    suspend fun fetchMarkup(chapterUrl: String): String? {
        val target = currentView() ?: return null
        bridge.beginMarkup()
        evaluate(target, BrowserScripts.fetchMarkup(interfaceName, chapterUrl))
        val arrived = withTimeoutOrNull(MARKUP_FETCH_TIMEOUT) { bridge.markupArrived.await() } != null
        scheduleRelease()
        if (!arrived) {
            Log.d(LOG_TAG, "fetch: no markup for $chapterUrl within ${MARKUP_FETCH_TIMEOUT.inWholeSeconds}s")
            return null
        }
        bridge.markupFailure?.let { Log.d(LOG_TAG, "fetch: markup refused: $it") }
        return bridge.markup
    }

    /**
     * Loads [chapterUrl] as a page, with the alphabet hook installed before its scripts run.
     *
     * A challenged answer is not the chapter: the gate is passed on a bare page (no hooks, a real
     * viewport, the challenge allowed to run to completion) and the chapter is loaded again, which
     * the clearance cookie issued in the meantime lets through.
     *
     * @return The markup of the loaded page, or `null` when it never finished loading.
     */
    suspend fun loadMarkup(chapterUrl: String): String? {
        var markup = loadPage(chapterUrl) ?: return null
        if (!isGated(markup)) return markup
        // Being challenged again means whatever clearance this session had is not valid any more.
        cleared = false
        Log.d(
            LOG_TAG,
            "load: gated (${markup.length} chars, title=${titleOf(markup)}, " +
                "markers=${CHALLENGE_MARKERS.filter(markup::contains)}, cookies=${cookieNames(chapterUrl)})",
        )
        if (!clearChallenge(chapterUrl)) return null
        // The gate reloads the page it was guarding as soon as it lets us through: that page is the
        // chapter, and navigating again would only ask Cloudflare a second time.
        currentMarkup()?.let { served ->
            if (!isGated(served)) {
                Log.d(LOG_TAG, "load: the gate served the chapter (${served.length} chars, title=${titleOf(served)})")
                return served
            }
            Log.d(LOG_TAG, "load: the gate handed over ${served.length} chars, title=${titleOf(served)}")
        }
        markup = loadPage(chapterUrl) ?: return null
        Log.d(
            LOG_TAG,
            "load: after clearance ${if (isGated(markup)) "still gated" else "served"} " +
                "(${markup.length} chars, title=${titleOf(markup)}, cookies=${cookieNames(chapterUrl)})",
        )
        return markup
    }

    /** Reads the markup of the page as it stands, without navigating anywhere. */
    private suspend fun currentMarkup(): String? {
        val target = currentView() ?: return null
        // Read through `evaluateJavascript` rather than the bridge: the gate this page just left ran
        // with no bridge at all, and a page that is being read is no reason to give it one.
        val raw = evaluateForResult(target, "document.documentElement.outerHTML") ?: return null
        return runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull()
    }

    /**
     * Whether [markup] is the gate rather than the site.
     *
     * Cloudflare names itself all over a page it serves, but a real chapter page mentions it too —
     * in the protection it embeds on every page. What no gate ever carries is a chapter payload, so
     * that is what decides: a page with a payload is the chapter, whatever it says.
     */
    fun isGated(markup: String): Boolean = isChallenge(markup) && JapscanCrypto.config(markup) == null

    /** The `<title>` of [markup], for the log. */
    private fun titleOf(markup: String): String? = TITLE_REGEX.find(markup)?.groupValues?.get(1)?.trim()?.take(60)

    private suspend fun loadPage(chapterUrl: String): String? {
        bridge.beginMarkup()
        val target = prepare(chapterUrl, urlSegment = "", mode = Mode.PAGE, uploadUrl = "")
        withContext(Dispatchers.Main) { target.loadUrl(chapterUrl, headers.toMap()) }
        val arrived = withTimeoutOrNull(PAGE_LOAD_TIMEOUT) { bridge.markupArrived.await() } != null
        scheduleRelease()
        if (!arrived) {
            Log.d(LOG_TAG, "load: no markup for $chapterUrl within ${PAGE_LOAD_TIMEOUT.inWholeSeconds}s")
            return null
        }
        return bridge.markup
    }

    // Passes the gate by showing it, and nothing else.
    //
    // This is the same thing the app does for every other source: a plain WebView, in a plain
    // window, with a person in front of it. Everything this source used to add to that — a claimed
    // user agent, a patched fingerprint, taps aimed at the checkbox — is a difference the gate can
    // see, and a difference is all it needs to keep refusing. The clearance it grants is a cookie,
    // so one answered gate covers every later chapter of the session.
    suspend fun clearChallenge(chapterUrl: String): Boolean {
        if (cleared) return true
        challengeBlocked = false
        val target = prepare(chapterUrl, urlSegment = "", mode = Mode.CLEARANCE, uploadUrl = "")
        // A clearance left over from a challenge that was refused is one the site will refuse again,
        // and the retry marker next to it is what makes it keep asking: both are dropped before the
        // gate, the way the app does it, so what is earned here is the only one on the jar.
        Log.d(LOG_TAG, "gate: showing it for $chapterUrl (cookies=${cookieNames(chapterUrl)})")
        val shown = showGate(target)
        try {
            withContext(Dispatchers.Main) { target.loadUrl(chapterUrl, headers.toMap()) }
            val started = TimeSource.Monotonic.markNow()
            while (started.elapsedNow() < CLEARANCE_TIMEOUT) {
                delay(GATE_POLL)
                // The gate reloads the page it guards as soon as it lets a client through, so the
                // page itself is the proof; the cookie alone is not, it is rotated while refusing.
                when (gateState(target)) {
                    "solved", "gone" -> {
                        cleared = true
                        Log.d(
                            LOG_TAG,
                            "gate: passed after ${started.elapsedNow().inWholeMilliseconds}ms " +
                                "(shown=$shown, cookies=${cookieNames(chapterUrl)})",
                        )
                        return true
                    }
                    "verifying" -> continue
                    else -> if (started.elapsedNow().inWholeMilliseconds % 10_000 < GATE_POLL.inWholeMilliseconds) {
                        Log.d(LOG_TAG, "gate: still waiting (${started.elapsedNow().inWholeSeconds}s)")
                    }
                }
            }
            Log.w(LOG_TAG, "gate: not passed after ${CLEARANCE_TIMEOUT.inWholeSeconds}s (cookies=${cookieNames(chapterUrl)})")
            challengeBlocked = true
            return false
        } finally {
            dismissGate(target)
            scheduleRelease()
        }
    }

    /** Shows [target] over the app, in a window the page can be a browser in. */
    // Shows the gate by bringing the page in front of the app, and nothing else: the view has been
    // in the app's own window since it was created, at the size of that window.
    private suspend fun showGate(target: WebView): Boolean = withContext(Dispatchers.Main) {
        runCatching {
            val content = attachToWindow(target) ?: return@runCatching false
            content.bringChildToFront(target)
            target.alpha = 1f
            target.requestFocus()
            target.onResume()
            target.resumeTimers()
            true
        }.onFailure {
            Log.w(LOG_TAG, "gate: no window to show it in: ${it.message}")
        }.getOrDefault(false)
    }

    private suspend fun dismissGate(target: WebView) = withContext(Dispatchers.Main) {
        runCatching {
            // Back behind the app: still attached, still rendering, but out of sight and out of the
            // way of the app's own touches.
            val content = target.parent as? ViewGroup ?: return@runCatching
            content.removeView(target)
            content.addView(target, 0, ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            target.alpha = 0f
        }
    }

    /**
     * Puts [target] in the app's window, behind everything the app draws, and leaves it there.
     *
     * This is the one thing that cannot be imitated later: a browser is a view in a window from its
     * first request, so a page loaded while detached — before there is any window to speak of — is a
     * page a gate can tell apart from the browser next to it. Attached from creation, the page a
     * challenge sees is the page the app itself would have shown.
     */
    private fun attachToWindow(target: WebView): ViewGroup? {
        val existing = target.parent as? ViewGroup
        if (existing != null) return existing
        val content = runCatching { topActivity().findViewById<ViewGroup>(android.R.id.content) }.getOrNull()
            ?: return null
        content.addView(target, 0, ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        target.alpha = 0f
        return content
    }

    /** The names of every cookie the WebView holds for [chapterUrl]; names say what state it is in. */
    private fun cookieNames(chapterUrl: String): String = runCatching {
        CookieManager.getInstance().getCookie(chapterUrl)
            .orEmpty()
            .split(';')
            .map { it.trim().substringBefore('=') }
            .filter { it.isNotEmpty() }
            .joinToString(",")
    }.getOrDefault("unreadable")

    /** `solved`, `verifying`, `present`, or `gone` when the site's own page is served. */
    private suspend fun gateState(target: WebView): String {
        val raw = withTimeoutOrNull(5.seconds) {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine<String?> { continuation ->
                    target.evaluateJavascript(BrowserScripts.gateState()) { result -> continuation.resume(result) }
                }
            }
        } ?: return "present"
        return raw.trim('"')
    }

    /** Evaluates [script] in [target] and returns its result, `null` when it never answered. */
    private suspend fun evaluateForResult(target: WebView, script: String): String? = withTimeoutOrNull(5.seconds) {
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine<String?> { continuation ->
                target.evaluateJavascript(script) { result -> continuation.resume(result) }
            }
        }
    }

    /** Whether [markup] is Cloudflare's interstitial rather than the page that was asked for. */
    fun isChallenge(markup: String): Boolean = CHALLENGE_MARKERS.any { markup.contains(it) }

    /** Waits for the alphabet of the `reader.js` build the loaded page runs. */
    suspend fun awaitAlphabet(timeout: Duration): String? {
        bridge.alphabet?.let { return it }
        return withTimeoutOrNull(timeout) { bridge.alphabetArrived.await() }
    }

    /**
     * Downloads [urls] from the page, with the credentials it earned.
     *
     * @return `true` when the page reported every download as done.
     */
    suspend fun fetchPages(urls: List<String>, receiver: PageReceiver): Boolean {
        val target = currentView() ?: return false
        bridge.beginFetch()
        receiver.onPage = { bridge.activity.trySend(Unit) }
        evaluate(target, BrowserScripts.fetchImages(interfaceName, urls, receiver.baseUrl))
        val status = withTimeoutOrNull(BROWSER_FETCH_TIMEOUT) { bridge.fetchFinished.await() }
        scheduleRelease()
        Log.d(LOG_TAG, "page fetch said: ${status ?: "nothing"}")
        return status != null && status.startsWith("ok")
    }

    /**
     * Loads [chapterUrl] with the hooks of one reader mode and collects the pages it renders.
     *
     * @return Saved page paths, and whether the reader reported the chapter as complete.
     */
    suspend fun captureFromReader(chapterUrl: String, urlSegment: String, webtoon: Boolean): Pair<List<String>, Boolean> {
        val mode = if (webtoon) Mode.READER_WEBTOON else Mode.READER_PAGINATED
        val result = captureOnce(chapterUrl, urlSegment, mode)
        // The reader cannot render a page the gate is sitting on: pass the gate, then let it run
        // again on the real chapter, which the clearance cookie now lets through.
        if (result.first.isEmpty() && bridge.cloudflareSeen) {
            // The reader saw the gate, so whatever clearance this session had is not valid any more.
            cleared = false
            if (clearChallenge(chapterUrl)) return captureOnce(chapterUrl, urlSegment, mode)
        }
        return result
    }

    private suspend fun captureOnce(chapterUrl: String, urlSegment: String, mode: Mode): Pair<List<String>, Boolean> {
        // Pages travel over a loopback socket when it can be started; the bridge stays the
        // fallback for every page the socket does not take.
        val receiver = runCatching { PageReceiver(cacheDir) }
            .onFailure { Log.w(LOG_TAG, "page receiver unavailable: ${it.message}") }
            .getOrNull()
        bridge.beginReaderCapture(receiver)
        // Without this the socket capture looks idle to the watchdog and gets cut short.
        receiver?.onPage = { bridge.activity.trySend(Unit) }
        Log.d(LOG_TAG, "reader capture: mode=$mode url=$chapterUrl")

        val target = prepare(chapterUrl, urlSegment, mode, uploadUrl = receiver?.baseUrl.orEmpty())
        withContext(Dispatchers.Main) { target.loadUrl(chapterUrl, headers.toMap()) }
        try {
            // Progress-based budget: a 160-page chapter legitimately takes minutes, so the run is
            // only stopped after IDLE_TIMEOUT without a new page. A generous hard cap still guards
            // against a reader that keeps emitting forever.
            val hardDeadline = TimeSource.Monotonic.markNow() + READER_CAPTURE_CAP
            while (!bridge.done.isCompleted && hardDeadline.hasNotPassedNow()) {
                withTimeoutOrNull(IDLE_TIMEOUT) { bridge.activity.receive() } ?: break
            }
        } finally {
            probePage(target, mode.isWebtoon)
            scheduleRelease()
            receiver?.close()
        }
        // A challenge cancels the clearance this session had: the next navigation has to earn one.
        if (bridge.cloudflareSeen) cleared = false

        // A redirect is treated as an empty capture, not as a verdict: the site also redirects
        // transiently (rate limiting, challenge), and one more attempt usually lands on the real
        // page. The coordinator only reports the chapter as gone once every attempt hit it.
        redirectedTo?.let { Log.w(LOG_TAG, "capture redirected to $it, treating it as empty") }
        val captured = receiver?.snapshot().orEmpty() + bridge.snapshot()
        val completed = bridge.done.isCompleted
        Log.d(LOG_TAG, "reader capture end: captured=${captured.size} done=$completed mode=$mode")
        return captured to completed
    }

    /** Rearms the capture state and returns the WebView to load [chapterUrl] in. */
    private suspend fun prepare(
        chapterUrl: String,
        urlSegment: String,
        mode: Mode,
        uploadUrl: String,
    ): WebView = withContext(Dispatchers.Main) {
        idleHandler.removeCallbacksAndMessages(null)
        redirectedTo = null
        seenRequests.clear()
        residentHost = null
        request = Request(chapterUrl, urlSegment, mode, uploadUrl)
        val target = view ?: createView().also { view = it }
        applyViewport(target, mode.isWebtoon)
        // The gate runs with no bridge at all: a page that can enumerate `window` and find an object
        // with methods on it is a page that is being driven.
        if (mode == Mode.CLEARANCE) {
            runCatching { target.removeJavascriptInterface(interfaceName) }
        } else {
            runCatching { target.addJavascriptInterface(bridge, interfaceName) }
        }
        target
    }

    /** The Activity the WebView is created in, because a window is part of what a browser is. */
    private fun viewContext(): Context = runCatching { topActivity() }.getOrNull() ?: context

    /**
     * Claims [userAgent] together with the client hints Chromium derives from it.
     *
     * A WebView sends `Sec-CH-UA` with the engine's own brand and version whatever its user agent
     * says, so a page claiming the source's agent announces two browsers at once — and a clearance
     * earned under one identity is refused to the other. The hints can only be rewritten through
     * `androidx.webkit`, which this module cannot bundle: the extension is loaded by a class loader
     * that sees its own APK and nothing else, and the library cannot be added either, since the
     * extension library already ships the boundary stubs it defines. The app in the same process has
     * it loaded, though, and the Activity's class loader reaches it — so it is called from there.
     */
    private fun claimUserAgent(target: WebView, userAgent: String) {
        target.settings.userAgentString = userAgent
        val loader = runCatching { viewContext().classLoader }.getOrNull() ?: return
        runCatching {
            val feature = loader.loadClass("androidx.webkit.WebViewFeature")
            val key = feature.getField("USER_AGENT_METADATA").get(null) as String
            val supported = feature.getMethod("isFeatureSupported", String::class.java).invoke(null, key) as Boolean
            if (!supported) {
                Log.d(LOG_TAG, "ua: this WebView cannot describe itself, hints stay the engine's")
                return@runCatching
            }
            val compat = loader.loadClass("androidx.webkit.WebSettingsCompat")
            val metadataType = loader.loadClass("androidx.webkit.UserAgentMetadata")
            val brandType = loader.loadClass("androidx.webkit.UserAgentMetadata\$BrandVersion")
            val brandBuilderType = loader.loadClass("androidx.webkit.UserAgentMetadata\$BrandVersion\$Builder")
            val metadataBuilderType = loader.loadClass("androidx.webkit.UserAgentMetadata\$Builder")

            val match = CHROME_VERSION_REGEX.find(userAgent) ?: return@runCatching
            val version = match.groupValues[1]
            val fullVersion = version + match.groupValues[2].ifEmpty { ".0.0.0" }

            val current = compat.getMethod("getUserAgentMetadata", WebSettings::class.java)
                .invoke(null, target.settings)
            val brandVersionList = metadataType.getMethod("getBrandVersionList").invoke(current) as List<*>
            val brands = brandVersionList.map { entry ->
                val brand = brandType.getMethod("getBrand").invoke(entry) as String
                val builder = brandBuilderType.getConstructor().newInstance()
                brandBuilderType.getMethod("setBrand", String::class.java)
                    .invoke(builder, if (brand == WEBVIEW_BRAND) CHROME_BRAND else brand)
                brandBuilderType.getMethod("setMajorVersion", String::class.java).invoke(builder, version)
                brandBuilderType.getMethod("setFullVersion", String::class.java).invoke(builder, fullVersion)
                brandBuilderType.getMethod("build").invoke(builder)
            }
            val metadataBuilder = metadataBuilderType.getConstructor(metadataType).newInstance(current)
            metadataBuilderType.getMethod("setBrandVersionList", List::class.java)
                .invoke(metadataBuilder, brands)
            metadataBuilderType.getMethod("setFullVersion", String::class.java)
                .invoke(metadataBuilder, fullVersion)
            val rebuilt = metadataBuilderType.getMethod("build").invoke(metadataBuilder)
            compat.getMethod("setUserAgentMetadata", WebSettings::class.java, metadataType)
                .invoke(null, target.settings, rebuilt)
            Log.d(LOG_TAG, "ua: claimed $userAgent with matching client hints ($fullVersion)")
        }.onFailure { Log.w(LOG_TAG, "ua: client hints not rewritten: ${it.message}") }
    }

    private suspend fun currentView(): WebView? = withContext(Dispatchers.Main) { view }

    private suspend fun evaluate(target: WebView, script: String) = withContext(Dispatchers.Main) {
        target.evaluateJavascript(script, null)
    }

    // Only the long-strip reader needs a viewport of its own: below ~1280px wide it lazy-loads its
    // tiles on scroll, which a view no one scrolls never triggers. Everything else is laid out the
    // way the app lays out a WebView — by its window — because a size no screen has is a difference
    // a gate can measure.
    private fun applyViewport(target: WebView, webtoon: Boolean) {
        target.settings.useWideViewPort = webtoon
        target.settings.loadWithOverviewMode = false
        if (!webtoon) return
        target.measure(
            View.MeasureSpec.makeMeasureSpec(WEBTOON_VIEWPORT_WIDTH, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(WEBTOON_VIEWPORT_HEIGHT, View.MeasureSpec.EXACTLY),
        )
        target.layout(0, 0, WEBTOON_VIEWPORT_WIDTH, WEBTOON_VIEWPORT_HEIGHT)
    }

    // The WebView is kept for the next chapter and released once nothing asks for it: destroying
    // it eagerly is what made every other capture come back as an empty shell, but holding it
    // forever would keep a renderer alive for a source nobody reads any more.
    private suspend fun scheduleRelease() {
        val finished = request
        withContext(NonCancellable + Dispatchers.Main) {
            idleHandler.removeCallbacksAndMessages(null)
            idleHandler.postDelayed(
                {
                    if (request === finished) {
                        runCatching { view?.destroy() }
                        view = null
                        request = null
                        residentHost = null
                        Log.d(LOG_TAG, "reader WebView released after inactivity")
                    }
                },
                WEBVIEW_IDLE_MS,
            )
        }
    }

    // Japscan sets window.__poisoned when it spots a patched built-in. Log it before the WebView
    // goes away: a poisoned page explains a silent zero-page capture.
    private suspend fun probePage(target: WebView, webtoon: Boolean) {
        // Every WebView method must run on the thread that created it. Missing the Main switch
        // here threw out of the caller's `finally`, which discarded a perfectly captured chapter.
        val probe = withTimeoutOrNull(2.seconds) {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine<String?> { continuation ->
                    target.evaluateJavascript(
                        "JSON.stringify({poisoned:!!window.__poisoned," +
                            "imgs:document.images.length," +
                            "data:Array.prototype.filter.call(document.images,function(i){" +
                            "return (i.currentSrc||i.src||'').indexOf('data:image/')===0;}).length," +
                            "blob:Array.prototype.filter.call(document.images,function(i){" +
                            "return (i.currentSrc||i.src||'').indexOf('blob:')===0;}).length})",
                    ) { value -> continuation.resume(value) }
                }
            }
        }
        Log.w(LOG_TAG, "page probe: $probe (webtoon=$webtoon)")
    }

    // A manual WebView instead of runWebView: the long-strip reader needs a forced desktop-sized
    // viewport, and the capture needs the request it is running to be visible to every callback.
    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private fun createView(): WebView = WebView(viewContext()).apply {
        // The settings the app itself gives a WebView before it hands one to a challenge: a page
        // that behaves like a browser, popups allowed, and third-party cookies accepted — the
        // clearance a gate grants is set from its own frame, so a browser that refuses those cookies
        // never holds the clearance it just earned.
        with(settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            cacheMode = WebSettings.LOAD_DEFAULT
            setSupportMultipleWindows(true)
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
        }
        // The clearance a gate grants is set from its own frame, so a browser that refuses
        // third-party cookies never holds the clearance it just earned.
        runCatching { CookieManager.getInstance().acceptThirdPartyCookies(this) }
            .onFailure { Log.w(LOG_TAG, "cookies: third-party not accepted: ${it.message}") }
        // The source's user agent, exactly as the app's own WebView claims it, together with the
        // client hints that have to agree with it.
        userAgent = headers["User-Agent"]?.takeIf { it.isNotBlank() } ?: settings.userAgentString
        claimUserAgent(this, userAgent)
        Log.d(LOG_TAG, "view: created with $userAgent")
        // A WebView that is never attached to a window gets a waived renderer, and the reader's
        // bootstrap is throttled hard enough that it never mounts within the capture window.
        setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
        addJavascriptInterface(bridge, interfaceName)
        // In the window before the first request, exactly like the page the app itself shows.
        Log.d(LOG_TAG, "view: attached=${attachToWindow(this) != null}")

        // The renderer's own explanation of a failed request (CSP, mixed content, ...) is the only
        // way to tell those apart from a socket that is simply not listening. The gate's console is
        // the only place it explains why it refused a client, so it is kept whole.
        webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                val text = message.message()
                // Turnstile writes its diagnostic table to the console as styled text: useful to no
                // one here, and it buries the lines that matter.
                val noise = text.contains("color:transparent") || text.contains("Permissions-Policy")
                if (request?.mode == Mode.CLEARANCE && !noise) {
                    Log.d(LOG_TAG, "gate console: $text")
                } else if (text.contains("Mixed Content", true) || text.contains("Refused to", true) ||
                    text.contains("127.0.0.1", true) || text.contains("localhost", true)
                ) {
                    Log.w(LOG_TAG, "console: $text")
                }
                return true
            }
        }

        webViewClient = object : WebViewClient() {
            // The reader pulls rotating ad hosts whose modals break the detached descrambler, so
            // only the origins the reader needs are allowed. Every blocked host is logged once: an
            // over-eager allowlist is invisible otherwise, and it looks exactly like a chapter
            // whose reader never mounts.
            private val blockedHosts = Collections.synchronizedSet(mutableSetOf<String>())

            override fun shouldInterceptRequest(view: WebView?, webRequest: WebResourceRequest): WebResourceResponse? {
                val host = webRequest.url.host ?: return null
                // The page receiver lives on loopback; blocking it would break our own uploads.
                if (host == LOOPBACK_HOST) return null
                val current = request
                // Nothing at all is filtered while the gate is up. Turnstile probes a set of
                // Cloudflare hosts to decide that the browser is not behind something rewriting its
                // traffic, and answering those with an empty body is exactly what a rewritten
                // browser looks like: the challenge then issues a clearance and refuses every
                // request anyway.
                if (current?.mode == Mode.CLEARANCE) return null
                val allowed = ALLOWED_HOSTS.any { host == it || host.endsWith(".$it") }
                if (!allowed) {
                    if (blockedHosts.add(host)) {
                        Log.d(LOG_TAG, "blocked host: $host${webRequest.url.path}")
                    }
                    // A null body keeps some WebView builds pending, stalling the capture.
                    return emptyResponse()
                }
                // The page only has to serve its markup: the capture downloads its own copies of
                // the images, and letting the reader load all of them first is pure contention.
                if (current?.mode == Mode.PAGE && host == CDN_HOST) return emptyResponse()
                val path = webRequest.url.encodedPath ?: ""
                if (!webRequest.isForMainFrame && path.isNotEmpty() && !path.startsWith("/uploads/") &&
                    seenRequests.size < 40 && seenRequests.add(path)
                ) {
                    Log.d(LOG_TAG, "req: $path")
                }
                return null
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                val current = request ?: return
                val script = when (current.mode) {
                    // Nothing is installed on the gate: it is a page like any other, in a window
                    // like any other, and that is precisely what makes it passable.
                    Mode.CLEARANCE -> return
                    Mode.READER_PAGINATED, Mode.READER_WEBTOON -> {
                        view?.evaluateJavascript(ACLIB_STUB, null)
                        if (current.mode.isWebtoon) webtoonHooks(interfaceName) else paginatedHook(interfaceName)
                    }
                    // Installed before any page script: the bundle's own substitution is what
                    // publishes the alphabet of the build it decrypts with.
                    Mode.PAGE -> AlphabetHook.SCRIPT
                }
                view?.evaluateJavascript(script, null)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                // Keep the detached WebView's JS timers running
                view?.onResume()
                view?.resumeTimers()
                val current = request ?: return
                if (url != null) {
                    residentHost = Uri.parse(url).host
                    // The browser is the only thing that follows the site's redirects, so this is
                    // where a dead chapter (whose URL lands on the manga page) is detected.
                    if (!url.trimEnd('/').equals(current.chapterUrl.trimEnd('/'), ignoreCase = true)) {
                        redirectedTo = url
                    }
                }
                when (current.mode) {
                    // The gate has nothing to install: it is read, not driven.
                    Mode.CLEARANCE -> Unit
                    Mode.PAGE -> view?.evaluateJavascript(BrowserScripts.dumpMarkup(interfaceName), null)
                    Mode.READER_PAGINATED -> view?.evaluateJavascript(
                        paginatedDriver(interfaceName, current.uploadUrl),
                        null,
                    )
                    Mode.READER_WEBTOON -> view?.evaluateJavascript(
                        webtoonDriver(interfaceName, current.urlSegment),
                        null,
                    )
                }
            }
        }

        // No load here: the caller starts the navigation so it can rearm the state first.
    }

    private companion object {
        const val LOG_TAG = "JapscanReader"
        const val INTERFACE_NAME_LENGTH = 10

        /** Last resort when neither the engine nor the source names a browser. */

        const val INTERFACE_NAME_CHARS = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"

        val CHROME_VERSION_REGEX = Regex("""Chrome/(\d+)(\.[\d.]+)?""")

        // The brand a WebView announces in its client hints, and the one a Chrome claims.
        const val WEBVIEW_BRAND = "Android WebView"
        const val CHROME_BRAND = "Google Chrome"

        /** How long an in-page fetch of a chapter's markup may take. */
        val MARKUP_FETCH_TIMEOUT = 20.seconds

        /** How long a navigation may take before the page is given up on. */
        val PAGE_LOAD_TIMEOUT = 45.seconds

        /** How long the in-page download of a whole chapter may take. */
        val BROWSER_FETCH_TIMEOUT = 4.minutes

        /** Hard cap of a reader capture, whatever the reader keeps emitting. */
        val READER_CAPTURE_CAP = 20.minutes

        /** Silence after which a reader capture is considered stuck. */
        val IDLE_TIMEOUT = 10.seconds

        /** How long the shared WebView is kept once no capture is using it. */
        const val WEBVIEW_IDLE_MS = 5 * 60 * 1000L

        /** How long a Cloudflare challenge is given to clear before the chapter is abandoned. */
        val CLEARANCE_TIMEOUT = 90.seconds

        /** How often the gate is looked at. */
        val GATE_POLL = 1200.milliseconds

        /** The `<title>` of a page, for the log. */
        val TITLE_REGEX = Regex("<title[^>]*>([^<]*)</title>", RegexOption.IGNORE_CASE)

        // Under ~1280px wide the long-strip reader lazy-loads tiles on scroll, which a view no one
        // scrolls never triggers; above it every tile host is created upfront.
        const val WEBTOON_VIEWPORT_WIDTH = 1920
        const val WEBTOON_VIEWPORT_HEIGHT = 16384

        /** What a page Cloudflare serves as a gate says, in any of its variants. */
        val CHALLENGE_MARKERS = listOf(
            "__cf_chl_opt",
            "cf-browser-verification",
            "Just a moment...",
            "Attention Required!",
        )

        val ALLOWED_HOSTS = listOf(
            "japscan.foo",
            "cdnjs.cloudflare.com",
            "code.jquery.com",
            "cdn.jsdelivr.net",
            "fonts.googleapis.com",
            "fonts.gstatic.com",
            "challenges.cloudflare.com",
            // Hosts Cloudflare's own integrity probes reach for, on any page of the site.
            "cloudflarecaptcha.com",
            "dnstest.dev",
        )

        fun emptyResponse() = WebResourceResponse(
            "text/plain",
            "utf-8",
            ByteArrayInputStream(ByteArray(0)),
        )
    }
}
