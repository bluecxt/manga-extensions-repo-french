package eu.kanade.tachiyomi.extension.fr.japscan.capture

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import eu.kanade.tachiyomi.extension.fr.japscan.CDN_HOST
import eu.kanade.tachiyomi.extension.fr.japscan.LOOPBACK_HOST
import eu.kanade.tachiyomi.extension.fr.japscan.crypto.AlphabetHook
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
import java.io.ByteArrayInputStream
import java.util.Collections
import kotlin.coroutines.resume
import kotlin.random.Random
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

    /** The app view the gate is shown in, while it is up. */
    @Volatile
    private var gate: ViewGroup? = null

    /**
     * The engine's own version, claimed as a plain Chrome.
     *
     * Every request a WebView sends also carries `Sec-CH-UA` client hints, which report the engine's
     * real version whether the `User-Agent` agrees or not. A gate reads both, so a page claiming an
     * older Chrome than the hints announce is a page whose identity contradicts itself — and the
     * clearance it earns is one the site then refuses. The gate therefore claims the engine.
     */
    @Volatile
    private var engineVersionUserAgent: String? = null

    /** The user agent the source itself sends, which every non-gate page keeps using. */
    private val sourceUserAgent: String? get() = headers["User-Agent"]?.takeIf { it.isNotBlank() }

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
        if (!isChallenge(markup)) return markup
        // Being challenged again means whatever clearance this session had is not valid any more.
        cleared = false
        Log.d(
            LOG_TAG,
            "load: challenged again (${markup.length} chars, cookie=${cookiePrefix(clearanceCookie(chapterUrl))})",
        )
        if (!clearChallenge(chapterUrl)) return null
        // The gate page is on the chapter's own origin, holding the clearance it just earned: the
        // chapter read from it costs one request, where navigating again is a new chance to be
        // challenged.
        fetchMarkup(chapterUrl)?.let { fetched ->
            if (!isChallenge(fetched) && fetched.length > markup.length / 2) {
                Log.d(LOG_TAG, "load: read the chapter from the gate page (${fetched.length} chars)")
                return fetched
            }
        }
        markup = loadPage(chapterUrl) ?: return null
        Log.d(
            LOG_TAG,
            "load: after clearance ${if (isChallenge(markup)) "still challenged" else "served"} " +
                "(${markup.length} chars, cookie=${cookiePrefix(clearanceCookie(chapterUrl))})",
        )
        return markup
    }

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

    /**
     * Passes the Cloudflare gate of [chapterUrl], showing it to the user.
     *
     * The gate is an interactive Turnstile widget, and a WebView that is not in a window gets no
     * input at all — synthetic taps are dropped and the challenge's own scripts are throttled. So
     * the page is put in a transparent full-screen dialog for as long as the gate is up: the widget
     * becomes real, the taps below land on it, and if that is not enough the user can simply tap the
     * checkbox themselves. The clearance it grants is a cookie, so this covers every later chapter
     * of the session.
     *
     * @return `true` once the site serves the real page instead of the challenge.
     */
    suspend fun clearChallenge(chapterUrl: String): Boolean {
        if (cleared) return true
        challengeBlocked = false
        val before = clearanceCookie(chapterUrl)
        val target = prepare(chapterUrl, urlSegment = "", mode = Mode.CLEARANCE, uploadUrl = "")
        Log.d(LOG_TAG, "clearance: gate shown=${showGate(target)} cookie=${cookiePrefix(before)} for $chapterUrl")
        try {
            withContext(Dispatchers.Main) { target.loadUrl(chapterUrl, headers.toMap()) }
            val started = TimeSource.Monotonic.markNow()
            var taps = 0
            var widget: Widget? = null
            while (started.elapsedNow() < CLEARANCE_TIMEOUT) {
                delay(WIDGET_POLL)
                // The clearance is the cookie, not the page: Cloudflare can serve the chapter while
                // its own boxes are still on screen, and it can also drop them without a cookie.
                val granted = clearanceCookie(chapterUrl)
                if (granted != before) {
                    // A cookie issued mid-challenge is not a granted one: Cloudflare deletes it
                    // again when the verification it belongs to does not go through.
                    delay(COOKIE_SETTLE)
                    val settled = clearanceCookie(chapterUrl)
                    if (settled != null) {
                        cleared = true
                        Log.d(
                            LOG_TAG,
                            "clearance: cookie ${cookiePrefix(settled)} granted after " +
                                "${started.elapsedNow().inWholeMilliseconds}ms",
                        )
                        return true
                    }
                    Log.w(LOG_TAG, "clearance: cookie was withdrawn, the challenge is still up")
                }
                // The widget only exists once the gate has mounted its frame, so it is looked for
                // again on every round until it is found.
                widget = widget ?: gateBounds(target)
                when (gateState(target)) {
                    "solved", "gone" -> {
                        cleared = true
                        Log.d(LOG_TAG, "clearance: page cleared after ${started.elapsedNow().inWholeMilliseconds}ms")
                        return true
                    }
                    "verifying" -> continue
                    else -> {
                        if (widget == null || taps >= MAX_CHALLENGE_TAPS) continue
                        taps++
                        Log.d(LOG_TAG, "clearance: tap $taps → ${tapGate(target, widget, taps)}")
                    }
                }
            }
            Log.w(LOG_TAG, "clearance: still challenged after ${CLEARANCE_TIMEOUT.inWholeSeconds}s")
            challengeBlocked = true
            return false
        } finally {
            dismissGate(target)
            scheduleRelease()
        }
    }

    /** The `cf_clearance` value the WebView holds for [chapterUrl], `null` when it holds none. */
    private fun clearanceCookie(chapterUrl: String): String? = runCatching {
        CookieManager.getInstance().getCookie(chapterUrl)
            ?.split(';')
            ?.map { it.trim() }
            ?.firstOrNull { it.startsWith("$CLEARANCE_COOKIE=") }
            ?.substringAfter('=')
    }.getOrNull()

    /** Enough of a cookie to tell two of them apart in the log, without writing a secret to it. */
    private fun cookiePrefix(value: String?) = value?.take(10) ?: "none"

    // The gate is put in the app's own window, at a phone's size and fully opaque: without a window
    // the page gets no input at all, and an invisible or zero-sized page is what a challenge refuses
    // to pass. It is removed as soon as the gate is behind us.
    private suspend fun showGate(target: WebView): Boolean = withContext(Dispatchers.Main) {
        runCatching {
            (target.parent as? ViewGroup)?.removeView(target)
            val activity = topActivity()
            val content = activity.findViewById<ViewGroup>(android.R.id.content)
            content.addView(target, 0, ViewGroup.LayoutParams(GATE_WIDTH, GATE_HEIGHT))
            target.alpha = 1f
            target.requestFocus()
            target.onResume()
            target.resumeTimers()
            gate = content
            true
        }.onFailure {
            Log.w(LOG_TAG, "clearance: no window to show the gate in: ${it.message}")
        }.getOrDefault(false)
    }

    private suspend fun dismissGate(target: WebView) = withContext(Dispatchers.Main) {
        gate = null
        runCatching { (target.parent as? ViewGroup)?.removeView(target) }
    }

    /** Taps the checkbox of the gate; returns what was done, for the log. */
    @Suppress("DEPRECATION")
    private suspend fun tapGate(target: WebView, widget: Widget, attempt: Int): String {
        // The scale the page is rendered at, which is what turns CSS pixels into view pixels: the
        // widget is a fixed-size button, so its own box is all the geometry this needs.
        val scale = withContext(Dispatchers.Main) {
            target.scale.takeIf { it > 0f } ?: context.resources.displayMetrics.density
        }
        val cssX = widget.left + CHECKBOX_OFFSET_X + (attempt % 2) * JITTER_X
        val cssY = widget.top + if (widget.height > WIDE_WIDGET_HEIGHT) CHECKBOX_OFFSET_Y else widget.height / 2f
        val handled = dispatchTap(target, cssX * scale, cssY * scale)
        return "box=${widget.left},${widget.top},${widget.width}x${widget.height} scale=$scale" +
            " at ${(cssX * scale).toInt()},${(cssY * scale).toInt()} handled=$handled"
    }

    /** Sends one real touch down/up pair at [x], [y] view pixels. */
    private suspend fun dispatchTap(target: WebView, x: Float, y: Float): Boolean = withContext(Dispatchers.Main) {
        target.onResume()
        target.resumeTimers()
        val downTime = SystemClock.uptimeMillis()
        val pointer = arrayOf(
            MotionEvent.PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_FINGER
            },
        )
        val start = arrayOf(
            MotionEvent.PointerCoords().apply {
                this.x = x
                this.y = y
                pressure = 1f
                size = 1f
            },
        )
        val down = MotionEvent.obtain(
            downTime, downTime, MotionEvent.ACTION_DOWN, 1, pointer, start,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
        )
        target.dispatchTouchEvent(down)
        down.recycle()
        delay(TAP_HOLD_MIN_MS + RANDOM.nextLong(TAP_HOLD_RANDOM_MS))
        val end = arrayOf(
            MotionEvent.PointerCoords().apply {
                this.x = x
                this.y = y
                pressure = 0f
                size = 1f
            },
        )
        val up = MotionEvent.obtain(
            downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, 1, pointer, end,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
        )
        val handled = target.dispatchTouchEvent(up)
        up.recycle()
        handled
    }

    /** `solved`, `verifying`, `present`, or `gone` when the site's own page is served. */
    private suspend fun gateState(target: WebView): String = evaluateForResult(target, BrowserScripts.gateState())?.trim('"') ?: "present"

    /** The gate's checkbox box in CSS pixels, `null` while it has no widget. */
    private suspend fun gateBounds(target: WebView): Widget? {
        val raw = evaluateForResult(target, BrowserScripts.gateBounds())?.trim('"') ?: return null
        val values = raw.split(',').mapNotNull { it.trim().toFloatOrNull() }
        if (values.size != 4) return null
        val (left, top, width, height) = values
        return Widget(left, top, width, height).takeIf { width >= 100f && height >= 30f }
    }

    /** Box of the gate's widget, in CSS pixels of the page. */
    private class Widget(val left: Float, val top: Float, val width: Float, val height: Float)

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
        // The gate is the one page whose identity has to agree with itself, because it is the one
        // that hands out a clearance bound to that identity.
        val userAgent = if (mode == Mode.CLEARANCE) {
            engineVersionUserAgent ?: sourceUserAgent
        } else {
            sourceUserAgent ?: engineVersionUserAgent
        }
        if (userAgent != null && target.settings.userAgentString != userAgent) {
            target.settings.userAgentString = userAgent
            Log.d(LOG_TAG, "ua: ${if (mode == Mode.CLEARANCE) "gate" else "page"} claims $userAgent")
        }
        target
    }

    private suspend fun currentView(): WebView? = withContext(Dispatchers.Main) { view }

    private suspend fun evaluate(target: WebView, script: String) = withContext(Dispatchers.Main) {
        target.evaluateJavascript(script, null)
    }

    // Every page gets a real size: a view measured at zero makes the browser report a viewport of
    // zero, which is exactly what a bot looks like to the Cloudflare gate. Below ~1280px wide the
    // long-strip reader lazy-loads its tiles on scroll, so webtoon chapters keep a desktop-sized
    // viewport instead of a phone-sized one.
    private fun applyViewport(target: WebView, webtoon: Boolean) {
        val width = if (webtoon) WEBTOON_VIEWPORT_WIDTH else PHONE_VIEWPORT_WIDTH
        val height = if (webtoon) WEBTOON_VIEWPORT_HEIGHT else PHONE_VIEWPORT_HEIGHT
        target.settings.useWideViewPort = webtoon
        target.settings.loadWithOverviewMode = false
        target.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        target.layout(0, 0, width, height)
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
    private fun createView(): WebView = WebView(context).apply {
        settings.domStorageEnabled = true
        settings.javaScriptEnabled = true
        settings.blockNetworkImage = false
        // One user agent for the whole source. A clearance is granted to a browser, not to a
        // process: claiming a different agent here than the one the HTTP client sends would earn a
        // cookie that the next request throws away. The engine's own agent is only a fallback, and
        // it has to lose its WebView markers first — "; wv" and "Version/4.0" name it as one.
        val sourceUserAgent = headers["User-Agent"]?.takeIf { it.isNotBlank() }
        val engineUserAgent = settings.userAgentString
        val claimed = sourceUserAgent ?: reducedChromeUserAgent(engineUserAgent)
        Log.d(LOG_TAG, "ua: source=$sourceUserAgent engine=$engineUserAgent claimed=$claimed")
        settings.userAgentString = claimed
        engineVersionUserAgent = reducedChromeUserAgent(engineUserAgent)
        setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        // A WebView that is never attached to a window gets a waived renderer, and the reader's
        // bootstrap is throttled hard enough that it never mounts within the capture window.
        setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
        addJavascriptInterface(bridge, interfaceName)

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
                    // The gate is only asked about the browser it runs in, so only that is patched.
                    Mode.CLEARANCE -> BrowserScripts.fingerprintShim()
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
                    Mode.CLEARANCE -> view?.evaluateJavascript(BrowserScripts.gateHint(), null)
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

        // A const string instead of ('a'..'z') + ('A'..'Z'): a CharRange is an Iterable, not a
        // Collection, so the plus fell back to the iterating overload.
        const val INTERFACE_NAME_CHARS = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"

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
        val CLEARANCE_TIMEOUT = 45.seconds

        /** How often the gate is inspected, and a tap attempted. */
        val WIDGET_POLL = 1200.milliseconds

        /** Taps tried on the checkbox; each one waits for the previous to be answered. */
        const val MAX_CHALLENGE_TAPS = 6

        /** Randomised press duration, in milliseconds, so the taps look nothing alike. */
        const val TAP_HOLD_MIN_MS = 55L
        const val TAP_HOLD_RANDOM_MS = 90L

        /** Cookie the gate grants, the only proof that a chapter will not be challenged again. */
        const val CLEARANCE_COOKIE = "cf_clearance"

        /** How long a granted cookie is watched before it is believed. */
        val COOKIE_SETTLE = 1500.milliseconds

        // The widget is a fixed-size button: its checkbox sits 33 CSS pixels from its left edge and
        // 32.5 from the top, or on the vertical middle when the widget is a tall one.
        const val CHECKBOX_OFFSET_X = 33f
        const val CHECKBOX_OFFSET_Y = 32.5f
        const val WIDE_WIDGET_HEIGHT = 80f

        /** A couple of pixels of variance, so two taps never land on the same spot. */
        const val JITTER_X = 1.5f

        /** Size the gate's page is laid out at, a phone's own. */
        const val GATE_WIDTH = 1080
        const val GATE_HEIGHT = 1920

        val RANDOM = Random(System.nanoTime())

        // Under ~1280px wide the long-strip reader lazy-loads tiles on scroll, which a detached
        // WebView can't trigger; above it every tile host is created upfront.
        const val WEBTOON_VIEWPORT_WIDTH = 1920
        const val WEBTOON_VIEWPORT_HEIGHT = 16384

        /** A phone-sized viewport, so the page behaves the way the mobile site expects. */
        const val PHONE_VIEWPORT_WIDTH = 1080
        const val PHONE_VIEWPORT_HEIGHT = 1920

        /** What the interstitial Cloudflare answers with looks like, in any of its variants. */
        val CHALLENGE_MARKERS = listOf(
            "__cf_chl_opt",
            "cf-browser-verification",
            "Just a moment...",
            "Attention Required!",
        )

        // The WebView's own UA carries "; wv" and "Version/4.0"; real Chrome sends this reduced form.
        fun reducedChromeUserAgent(engineUserAgent: String?): String? {
            val major = Regex("""Chrome/(\d+)""").find(engineUserAgent ?: return null)?.groupValues?.get(1) ?: return null
            return "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/$major.0.0.0 Mobile Safari/537.36"
        }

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
