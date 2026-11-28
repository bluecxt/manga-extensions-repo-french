package eu.kanade.tachiyomi.extension.fr.japscan.capture

/**
 * Scripts the capture runs inside the page it holds.
 *
 * They are plain IIFEs evaluated with [android.webkit.WebView.evaluateJavascript] and report back
 * through [JsBridge]: nothing here parses HTML or knows about the site, so the page stays the only
 * thing that talks to Japscan.
 */
internal object BrowserScripts {
    /** Images downloaded at once: enough to saturate a mobile link without flooding the CDN. */
    private const val IMAGE_WORKERS = 6

    /** How long the alphabet is polled for before the page is given up on. */
    private const val ALPHABET_POLL_MS = 15_000

    /**
     * Posts the markup of the loaded page, then its alphabet as soon as the bundle computes it.
     *
     * The markup is posted first because it is available immediately: a chapter whose build is
     * already known is decrypted without waiting for the reader at all.
     */
    fun dumpMarkup(interfaceName: String): String = """
        (function () {
          try {
            var bridge = window['$interfaceName'];
            if (!bridge) return;
            var html = document.documentElement ? document.documentElement.outerHTML : '';
            if (html) bridge.pageMarkup(html);
            var waited = 0;
            var timer = setInterval(function () {
              var alphabet = String(window.__japscanAlphabet || '');
              if (alphabet.length === 62) {
                clearInterval(timer);
                bridge.alphabetFound(alphabet);
                return;
              }
              waited += 100;
              if (waited >= $ALPHABET_POLL_MS) clearInterval(timer);
            }, 100);
          } catch (error) {
            try { window['$interfaceName'].markupFailed(String(error)); } catch (ignored) {}
          }
        })();
    """.trimIndent()

    /**
     * Reads [chapterUrl] with the page's own credentials: same cookies, same Cloudflare clearance,
     * no navigation and no render.
     */
    fun fetchMarkup(interfaceName: String, chapterUrl: String): String = """
        (function () {
          var bridge = window['$interfaceName'];
          if (!bridge) return;
          fetch('${escape(chapterUrl)}', { credentials: 'include' })
            .then(function (response) {
              if (!response.ok) throw new Error('HTTP ' + response.status);
              return response.text();
            })
            .then(function (text) { bridge.pageMarkup(text); })
            .catch(function (error) {
              bridge.markupFailed(String(error && error.message ? error.message : error));
            });
        })();
    """.trimIndent()

    /**
     * Downloads [urls] with the page's own credentials, several at a time, and uploads each one to
     * [uploadBase] under its index: page order comes from the decrypted list, not from the order
     * the browser answered in.
     */
    fun fetchImages(interfaceName: String, urls: List<String>, uploadBase: String): String {
        val list = urls.joinToString(",", "[", "]") { "'${escape(it)}'" }
        return """
            (function () {
              var bridge = window['$interfaceName'];
              if (!bridge) return;
              try {
                var base = '${escape(uploadBase)}';
                var list = $list;
                var next = 0;
                var failed = [];
                function worker() {
                  return new Promise(function (done) {
                    function step() {
                      var index = next++;
                      if (index >= list.length) { done(); return; }
                      fetch(list[index], { credentials: 'include' })
                        .then(function (response) {
                          if (!response.ok) throw new Error('HTTP ' + response.status);
                          return response.blob();
                        })
                        .then(function (blob) {
                          if (!blob.size) throw new Error('empty');
                          return fetch(base + '/page/' + (index + 1), { method: 'POST', body: blob })
                            .then(function (upload) { if (!upload.ok) throw new Error('upload ' + upload.status); });
                        })
                        .then(function () { step(); })
                        .catch(function (error) { failed.push((index + 1) + ':' + error); step(); });
                    }
                    step();
                  });
                }
                var workers = [];
                for (var i = 0; i < $IMAGE_WORKERS; i++) workers.push(worker());
                Promise.all(workers).then(function () {
                  bridge.fetchStatus(failed.length
                    ? ('fail ' + failed.length + ' ' + failed.slice(0, 5).join(' | '))
                    : ('ok ' + list.length));
                }).catch(function (error) { bridge.fetchStatus('fail init ' + error); });
              } catch (error) {
                bridge.fetchStatus('fail script ' + error);
              }
            })();
        """.trimIndent()
    }

    /**
     * Makes the page's own answer to "is this a real browser" be yes.
     *
     * Turnstile reads the browser it runs in, and an Android WebView answers like an automation
     * surface: no `window.chrome`, `navigator.webdriver` present, plugins empty, and a document that
     * reports itself hidden because the view is not the app's focus. None of that is a property of
     * the *page*, so it is restored before the challenge's own scripts run. It is the same approach
     * the app's other sources take to a Cloudflare gate.
     */
    fun fingerprintShim(): String = """
        (function () {
          try {
            if ('webdriver' in navigator && navigator.webdriver) {
              Object.defineProperty(navigator, 'webdriver', { get: function () { return false; } });
            }
            Object.defineProperty(navigator, 'languages', { get: function () { return ['fr-FR', 'fr', 'en-US', 'en']; } });
            Object.defineProperty(navigator, 'plugins', { get: function () {
              return [{ description: 'Portable Document Format', filename: 'internal-pdf-viewer', name: 'Chromium PDF Viewer' }];
            } });
            if (!window.chrome) {
              window.chrome = { runtime: {}, loadTimes: function () {}, csi: function () {} };
            }
            Object.defineProperty(document, 'hidden', { get: function () { return false; } });
            Object.defineProperty(document, 'visibilityState', { get: function () { return 'visible'; } });
            Object.defineProperty(document, 'hasFocus', { get: function () { return function () { return true; }; } });
            window.hasFocus = function () { return true; };
          } catch (error) {}
        })();
    """.trimIndent()

    /**
     * Reads where the gate stands.
     *
     * The gate reports its progress in its own DOM, not in its title, so the states are read from
     * the markers it leaves: a filled response input or a visible success box means it is through,
     * a spinner means it is checking, and everything else that still carries its scripts means the
     * checkbox is still waiting.
     *
     * @return `solved`, `verifying`, `present`, or `gone` when the site's own page is served.
     */
    fun gateState(): String = """
        (function () {
          try {
            var input = document.querySelector('input[name="cf-turnstile-response"]') ||
                        document.querySelector('input[id*="cf-chl-widget"]');
            if (input && input.value && input.value.length > 10) return 'solved';

            var success = document.getElementById('challenge-success-text');
            if (success) {
              var box = success.closest('div[id]');
              if (box && window.getComputedStyle(box).display !== 'none') return 'solved';
            }

            var title = String(document.title || '');
            var html = document.documentElement ? document.documentElement.outerHTML : '';
            var gated = html.indexOf('__cf_chl_opt') !== -1 ||
              html.indexOf('cf-browser-verification') !== -1 ||
              title.indexOf('Just a moment') !== -1 ||
              title.indexOf('Attention Required') !== -1 ||
              !!document.querySelector('#challenge-stage') ||
              !!document.querySelector('#turnstile-wrapper') ||
              !!document.querySelector('.lds-ring') ||
              !!document.querySelector('script[src*="/cdn-cgi/challenge-platform/"]');
            if (!gated && !input) return 'gone';

            var loading = document.querySelector('.loading-verifying');
            if (loading) {
              var style = window.getComputedStyle(loading);
              if (style.display !== 'none' && style.visibility !== 'hidden') return 'verifying';
            }
            if (document.querySelector('.lds-ring')) return 'verifying';
            var heading = document.querySelector('.ch-title');
            if (heading && String(heading.textContent || '').toLowerCase().indexOf('verif') !== -1) {
              return 'verifying';
            }
            return 'present';
          } catch (error) {
            return 'present';
          }
        })();
    """.trimIndent()

    /**
     * Locates the checkbox of the gate.
     *
     * Cloudflare mounts its widget in a frame, sometimes behind a closed shadow root and sometimes
     * behind one that can be walked. When neither is reachable, the widget is still declared by the
     * hidden input it fills, so its enclosing box is used instead — the widget is a fixed-size
     * button, so that box is enough to aim at and does not depend on the screen.
     *
     * @return `left,top,width,height` in CSS pixels, or `'0'` when the gate shows no widget yet.
     */
    fun gateBounds(): String = """
        (function () {
          var found = null;
          function box(el) {
            var r = el.getBoundingClientRect();
            if (r.width >= 100 && r.height >= 30) {
              found = { left: r.left, top: r.top, width: r.width, height: r.height };
            }
          }
          function walk(root, depth) {
            if (!root || depth > 5 || found) return;
            var frames = root.querySelectorAll('iframe');
            for (var i = 0; i < frames.length && !found; i++) {
              var src = String(frames[i].src || '');
              if (src.indexOf('challenges.cloudflare.com') !== -1 ||
                  src.indexOf('cdn-cgi/challenge-platform') !== -1) box(frames[i]);
            }
            var all = root.querySelectorAll('*');
            for (var j = 0; j < all.length && !found; j++) {
              if (all[j].shadowRoot) walk(all[j].shadowRoot, depth + 1);
            }
          }
          try {
            walk(document, 0);
            if (!found) {
              var input = document.querySelector('input[name="cf-turnstile-response"]') ||
                          document.querySelector('input[id*="cf-chl-widget"]');
              if (input) {
                var current = input;
                while (current && current !== document.body && !found) {
                  box(current);
                  current = current.parentElement;
                }
                if (!found && input.parentElement) box(input.parentElement);
              }
            }
            if (!found) {
              var wrapper = document.querySelector('#turnstile-wrapper, #challenge-stage, [data-sitekey]');
              if (wrapper) box(wrapper);
            }
            if (!found) return '0';
            return [found.left, found.top, found.width, found.height].join(',');
          } catch (error) {
            return '0';
          }
        })();
    """.trimIndent()

    /**
     * Tells the user what the gate is waiting for, in their language, over Cloudflare's own page.
     *
     * The gate is a blank page with a checkbox, and nothing says a person has to click it.
     */
    fun gateHint(): String = """
        (function () {
          try {
            if (document.getElementById('japscan-gate-hint')) return;
            var hint = document.createElement('div');
            hint.id = 'japscan-gate-hint';
            hint.textContent = 'Japscan : coche la case pour débloquer le chapitre';
            hint.style.cssText = 'position:fixed;left:0;right:0;top:0;padding:16px;' +
              'background:#111;color:#fff;text-align:center;z-index:2147483647;' +
              'font:16px/1.4 sans-serif';
            document.documentElement.appendChild(hint);
          } catch (error) {}
        })();
    """.trimIndent()

    /** Quotes [value] as a JS single-quoted string literal. */
    private fun escape(value: String): String = value.replace("\\", "\\\\").replace("'", "\\'")
}
