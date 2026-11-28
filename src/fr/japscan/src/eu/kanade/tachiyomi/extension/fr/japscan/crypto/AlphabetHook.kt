package eu.kanade.tachiyomi.extension.fr.japscan.crypto

/**
 * Recovers the substitution alphabet of a `reader.js` build from the page that runs it.
 *
 * The alphabet is not a literal of the bundle: Japscan ships 34 decoy alphabets of 62 characters
 * and assembles the real one at runtime, so extracting it statically cannot work. It is however a
 * constant of the build — measured invariant to the page config, the payload and the user agent —
 * so it only has to be recovered once per `reader.js` hash.
 *
 * [SCRIPT] is installed before any page script and hooks `String.prototype.replace`, the call the
 * bundle uses to substitute each character of the ciphertext. The alphabet it derives is published
 * on `window.__japscanAlphabet`, which the capture polls with [probe] once the page is up: reading
 * the alphabet therefore costs nothing beyond the page load the capture already needs.
 */
internal object AlphabetHook {
    /** The only valid alphabet length. */
    const val LENGTH = 62

    /** Global the bundle's substitution leaves the alphabet in. */
    private const val GLOBAL = "__japscanAlphabet"

    /** Expression that reads the alphabet out of the page. */
    fun probe(): String = "String(window.$GLOBAL || '')"

    /**
     * Captures the alphabet by observing the bundle's own character substitution.
     *
     * It runs before any page script, so the site's anti-tamper check (`String.prototype.replace`
     * must look native) has to keep passing: the hook reports the native source and keeps the
     * native arity.
     */
    val SCRIPT = """
        (function () {
          window.$GLOBAL = '';
          var STD = '${JapscanCrypto.STANDARD_ALPHABET}';
          var original = String.prototype.replace;
          var hooked = function (pattern, replacement) {
            try {
              if (pattern && pattern.source && pattern.source.indexOf('A-Z0-9') !== -1 &&
                  typeof replacement === 'function') {
                var map = {};
                for (var i = 0; i < STD.length; i++) {
                  var clear = STD[i];
                  var cipher = replacement(clear);
                  if (typeof cipher === 'string' && cipher.length === 1) map[cipher] = clear;
                }
                if (Object.keys(map).length === 62) {
                  var alphabet = '';
                  for (var j = 0; j < STD.length; j++) alphabet += map[STD[j]];
                  window.$GLOBAL = alphabet;
                }
              }
            } catch (e) {}
            return original.apply(this, arguments);
          };
          hooked.toString = function () { return 'function replace() { [native code] }'; };
          String.prototype.replace = hooked;
        })();
    """.trimIndent()
}
