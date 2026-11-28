package eu.kanade.tachiyomi.extension.fr.japscan.capture

/**
 * Scripts the capture runs inside the page it holds.
 *
 * They are plain IIFEs evaluated with [android.webkit.WebView.evaluateJavascript] and report back
 * through [JsBridge]. Nothing here parses HTML or knows about the site: the page stays the only
 * thing that talks to Japscan.
 */
internal object BrowserScripts {
    /** Images downloaded at once: enough to saturate a mobile link without flooding the CDN. */
    private const val IMAGE_WORKERS = 6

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
              if (waited >= 15000) clearInterval(timer);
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

    /** Quotes [value] as a JS single-quoted string literal. */
    private fun escape(value: String): String = value.replace("\\", "\\\\").replace("'", "\\'")
}
