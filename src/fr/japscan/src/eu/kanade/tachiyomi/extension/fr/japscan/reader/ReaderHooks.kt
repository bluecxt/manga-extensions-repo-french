package eu.kanade.tachiyomi.extension.fr.japscan.reader

// Desktop Chrome UA matching what the descrambler's working code path expects (the source's
// own UA is Android-mobile flavored, which makes the descrambler take a one-tile-per-page path).
private const val DESKTOP_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/148.0.0.0 Safari/537.36"

// Satisfies the reader's anti-adblock check (`window.aclib`) before it runs; without it the
// reader wipes the descrambled canvases because the real ad script is blocked.
internal val ACLIB_STUB = """
                            (function(){
                                if (window.aclib) return;
                                window.aclib = {
                                    runPop: function runPop(){},
                                    runBanner: function runBanner(){},
                                    runNative: function runNative(){},
                                    runInPagePush: function runInPagePush(){},
                                    isShowingPop: false,
                                };
                            })();
""".trimIndent()

// Paginated mode: minimal createObjectURL capture. The descrambler surfaces each composited
// page as a `blob:` URL, capturing the latest one per page-click is enough.
internal fun paginatedHook(interfaceName: String) = $$"""
                                (function(){
                                    if (window.__japscanHooked) return;
                                    window.__japscanHooked = true;
                                    // Same logging channel as the long-strip hooks: without it every
                                    // diagnostic emitted by the paginated driver was swallowed.
                                    try {
                                        var jl = window.$$interfaceName && window.$$interfaceName.log;
                                        window.__jlog = jl
                                            ? function(){ try { var p = []; for (var i = 0; i < arguments.length; i++) p.push(String(arguments[i])); window.$$interfaceName.log(p.join(' ')); } catch(e) {} }
                                            : function(){ try { console.log.apply(console, arguments); } catch(e) {} };
                                    } catch(e) { window.__jlog = function(){}; }
                                    window.__japscanLastBlob = null;
                                    window.__japscanBlobs = window.__japscanBlobs || {};
                                    // Diagnose how the reader builds its page image: a canvas re-encode
                                    // would mean our capture inherits that quality loss.
                                    try {
                                        var _origToBlob = HTMLCanvasElement.prototype.toBlob;
                                        HTMLCanvasElement.prototype.toBlob = function(cb, type, quality){
                                            var self = this;
                                            var wrapped = function(b){
                                                try {
                                                    window.__jlog('[japscan] canvas.toBlob ' + self.width + 'x' + self.height +
                                                        ' type=' + (type || 'default') + ' q=' + (quality === undefined ? '-' : quality) +
                                                        ' size=' + (b ? b.size : -1));
                                                } catch(e) {}
                                                return cb ? cb(b) : undefined;
                                            };
                                            return _origToBlob.call(this, wrapped, type, quality);
                                        };
                                        try {
                                            HTMLCanvasElement.prototype.toBlob.toString = function(){
                                                return 'function toBlob() { [native code] }';
                                            };
                                        } catch(e) {}
                                    } catch(e) {}
                                    var _orig = URL.createObjectURL.bind(URL);
                                    URL.createObjectURL = function(obj){
                                        var u = _orig(obj);
                                        try {
                                            if (obj && obj.type && /^image\//.test(obj.type)) {
                                                window.__japscanLastBlob = u;
                                                // Keep the Blob itself: reading it directly skips the
                                                // ~150 ms blob: fetch before every page.
                                                window.__japscanLastBlobObj = obj;
                                                // Cheap page counter the driver can poll without
                                                // touching the Blob.
                                                window.__japscanCreated = (window.__japscanCreated || 0) + 1;
                                                // Hand the page over the moment it exists: the driver
                                                // encodes it and the Blob is released, so a 195-page
                                                // chapter never sits on the JS heap. Until the driver
                                                // arms the pump, the blob is parked for it to drain.
                                                try {
                                                    if (window.__japscanPump) window.__japscanPump(obj);
                                                    else window.__japscanBlobs[u] = obj;
                                                } catch(e) {}
                                                try {
                                                    window.__japscanSeen = (window.__japscanSeen || 0) + 1;
                                                    if (window.__japscanSeen <= 3 || window.__japscanSeen % 25 === 0) {
                                                        window.__jlog('[japscan] page ' + window.__japscanSeen +
                                                            ' blob type=' + obj.type + ' size=' + obj.size);
                                                    }
                                                } catch(e) {}
                                            }
                                        } catch(e) {}
                                        return u;
                                    };
                                    try {
                                        URL.createObjectURL.toString = function(){
                                            return 'function createObjectURL() { [native code] }';
                                        };
                                    } catch(e) {}
                                })();
""".trimIndent()

internal fun webtoonHooks(interfaceName: String) = $$"""
                            (function(){
                                // Pin a logging channel through the Java bridge BEFORE the
                                // site has a chance to silence `console.log` (some pages do
                                // `console.log = function(){}` once their reader scripts run,
                                // which would swallow every diagnostic the rest of the driver
                                // emits via `console.log`).
                                try {
                                    var jl = window.$$interfaceName && window.$$interfaceName.log;
                                    if (jl) {
                                        window.__jlog = function(){
                                            try {
                                                var parts = [];
                                                for (var i = 0; i < arguments.length; i++) parts.push(String(arguments[i]));
                                                window.$$interfaceName.log(parts.join(' '));
                                            } catch(e) {}
                                        };
                                    } else {
                                        window.__jlog = function(){ try { console.log.apply(console, arguments); } catch(e) {} };
                                    }
                                } catch(e) {
                                    window.__jlog = function(){};
                                }
                                window.__jlog('[japscan] onPageStarted JS entered, alreadyHooked=' + (window.__japscanHooked === true) + ' url=' + location.href);
                                if (window.__japscanHooked) return;
                                window.__japscanHooked = true;

                                // Patch table: maps each patched function to the canonical
                                // native-code string for its name. We override
                                // Function.prototype.toString so the site sees the original
                                // native source whenever it stringifies one of our hooks —
                                // the reader trips `__poisoned = true` if it spots a
                                // tampered built-in (it explicitly checks `replace`,
                                // `atob` and friends, and likely checks `attachShadow`
                                // and the `shadowRoot` getter as well).
                                var masked = new WeakMap();
                                var origFnToString = Function.prototype.toString;
                                function mask(fn, name){
                                    try { masked.set(fn, 'function ' + name + '() { [native code] }'); } catch(e) {}
                                    return fn;
                                }
                                var patchedToString = function toString(){
                                    var m = masked.get(this);
                                    if (m !== undefined) return m;
                                    return origFnToString.call(this);
                                };
                                Function.prototype.toString = patchedToString;
                                mask(patchedToString, 'toString');

                                // Force every shadow root open at attach time so we can
                                // read its canvases later — but track which ones the
                                // caller *requested* be closed, and hide those from the
                                // public `Element.prototype.shadowRoot` getter. The site
                                // sees `el.shadowRoot === null` for its `<w-f1db5>` hosts
                                // (matching the unpatched behavior); only our compositor,
                                // via `window.__japscanShadowRootFor(el)`, can reach them.
                                try {
                                    var closedRoots = new WeakMap();
                                    var _attach = Element.prototype.attachShadow;
                                    var newAttach = function attachShadow(init){
                                        var requested = (init && init.mode) || 'open';
                                        var opts = {};
                                        if (init) { for (var k in init) opts[k] = init[k]; }
                                        opts.mode = 'open';
                                        var sr = _attach.call(this, opts);
                                        if (requested === 'closed') {
                                            try { closedRoots.set(this, sr); } catch(e) {}
                                        }
                                        return sr;
                                    };
                                    Element.prototype.attachShadow = newAttach;
                                    mask(newAttach, 'attachShadow');

                                    var origDesc = Object.getOwnPropertyDescriptor(Element.prototype, 'shadowRoot');
                                    var origGetter = origDesc && origDesc.get;
                                    var newGetter = function get(){
                                        if (closedRoots.has(this)) return null;
                                        return origGetter ? origGetter.call(this) : null;
                                    };
                                    Object.defineProperty(Element.prototype, 'shadowRoot', {
                                        get: newGetter,
                                        configurable: true,
                                    });
                                    mask(newGetter, 'get shadowRoot');

                                    window.__japscanShadowRootFor = function(el){
                                        try {
                                            if (closedRoots.has(el)) return closedRoots.get(el);
                                            return origGetter ? origGetter.call(el) : el.shadowRoot;
                                        } catch(e) { return null; }
                                    };
                                } catch(e) {
                                    window.__jlog('[japscan] shadow hook failed: ' + e);
                                }

                                // Android throttles requestAnimationFrame for non-visible WebViews
                                // (our WebView is detached, so it's never visible). The reader
                                // drives its tile-creation loop on RAF; without ticks it renders
                                // only the first tile per page and stalls. Force RAF to fire via
                                // setTimeout so the loop keeps progressing.
                                try {
                                    var _rAF = window.requestAnimationFrame;
                                    var newRAF = function requestAnimationFrame(cb){
                                        return setTimeout(function(){
                                            try { cb(performance.now()); } catch(e) {}
                                        }, 16);
                                    };
                                    window.requestAnimationFrame = newRAF;
                                    mask(newRAF, 'requestAnimationFrame');
                                } catch(e) {
                                    window.__jlog('[japscan] rAF hook failed: ' + e);
                                }

                                // Track canvas drawing activity so the compositor can wait for
                                // descrambling to settle before reading pixels. Wrapping
                                // drawImage is detectable via .toString — masked above.
                                try {
                                    window.__japscanLastDraw = 0;
                                    var _drawImage = CanvasRenderingContext2D.prototype.drawImage;
                                    var newDrawImage = function drawImage(){
                                        try {
                                            window.__japscanLastDraw = Date.now();
                                        } catch(e) {}
                                        return _drawImage.apply(this, arguments);
                                    };
                                    CanvasRenderingContext2D.prototype.drawImage = newDrawImage;
                                    mask(newDrawImage, 'drawImage');
                                } catch(e) {
                                    window.__jlog('[japscan] draw hook failed: ' + e);
                                }

                                // Spoof JS-side environment to match a desktop Chrome on this
                                // chapter. The WebView's native viewport/screen/touch signals
                                // tell the descrambler "you're a phone" and it takes the
                                // single-tile-per-page mobile path. Override the values that
                                // the differential probe identified:
                                //   innerWidth/innerHeight, devicePixelRatio,
                                //   screen.width/height, navigator.platform/maxTouchPoints,
                                //   matchMedia for (pointer: fine), (hover: hover),
                                //   and (min-width: <N>px).
                                //
                                // The UA is spoofed HERE, not at the WebSettings level:
                                // WebSettings keeps the Android UA on purpose so Cloudflare
                                // doesn't issue a fresh challenge for this request, and only
                                // the JS-visible navigator.userAgent reads as desktop.
                                // Anything not in the list above was tried and dropped —
                                // don't re-add fake plugins/chrome/webdriver on spec.
                                try {
                                    var defineGetter = function(obj, name, val){
                                        try {
                                            Object.defineProperty(obj, name, {
                                                get: function(){ return val; },
                                                configurable: true,
                                            });
                                        } catch(e) { window.__jlog('[japscan] defineGetter ' + name + ' failed: ' + e); }
                                    };
                                    defineGetter(window, 'innerWidth', 2560);
                                    defineGetter(window, 'innerHeight', 1214);
                                    defineGetter(window, 'devicePixelRatio', 0.75);
                                    defineGetter(window.screen, 'width', 1920);
                                    defineGetter(window.screen, 'height', 1080);
                                    defineGetter(window.screen, 'availWidth', 1920);
                                    defineGetter(window.screen, 'availHeight', 1040);
                                    defineGetter(navigator, 'userAgent', '$$DESKTOP_USER_AGENT');
                                    defineGetter(navigator, 'appVersion', '$$DESKTOP_USER_AGENT'.substring(8));
                                    defineGetter(navigator, 'platform', 'Win32');
                                    defineGetter(navigator, 'maxTouchPoints', 0);
                                    defineGetter(navigator, 'hardwareConcurrency', 12);
                                    // Remove ontouchstart so feature-detect-based mobile
                                    // branches see a non-touch device.
                                    try { delete window.ontouchstart; } catch(e) {}

                                    var _mm = window.matchMedia.bind(window);
                                    var newMM = function matchMedia(q){
                                        var orig = _mm(q);
                                        var shouldForceTrue = (
                                            q === '(pointer: fine)' ||
                                            q === '(hover: hover)' ||
                                            /\(min-width:\s*\d+px\)/.test(q) ||
                                            /\(min-device-width:\s*\d+px\)/.test(q)
                                        );
                                        if (!shouldForceTrue) return orig;
                                        return new Proxy(orig, {
                                            get: function(t, k){
                                                if (k === 'matches') return true;
                                                var v = t[k];
                                                return typeof v === 'function' ? v.bind(t) : v;
                                            },
                                        });
                                    };
                                    window.matchMedia = newMM;
                                    mask(newMM, 'matchMedia');
                                } catch(e) {
                                    window.__jlog('[japscan] env spoof failed: ' + e);
                                }

                                window.__jlog('[japscan] hooks installed');
                            })();
""".trimIndent()
