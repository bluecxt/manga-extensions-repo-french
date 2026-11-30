package eu.kanade.tachiyomi.extension.fr.japscan

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/**
 * The chapter-page parameters that Japscan regenerates on every single request: the custom element
 * that carries the ciphertext, the two rotating attribute names and the cipher offset.
 *
 * @property tagName Tag of the custom element holding the payload (`d-1aa17`).
 * @property payloadAttribute Suffix of the `data-` attribute holding the ciphertext (`afe733`).
 * @property indicatorAttribute Suffix of the `data-` attribute holding the base64 JSON key
 * (`k2d2a5`).
 * @property offset Characters to drop from the front of the ciphertext before decoding.
 * @property payload The ciphertext itself.
 * @property indicator The base64 JSON key the page list is stored under.
 * @property serial A number the page carries next to the list, `sn`.
 * @property checksum A second number, `sc`. Both are only read to be logged: the site's own reader
 * is the only thing that knows what they mean, and the list they sit beside is one entry too long.
 */
internal data class ReaderPage(
    val tagName: String,
    val payloadAttribute: String,
    val indicatorAttribute: String,
    val offset: Int,
    val payload: String,
    val indicator: String,
    val serial: Int? = null,
    val checksum: Long? = null,
)

/**
 * Reads a Japscan chapter page without a browser.
 *
 * The reader decrypts its own page list in JavaScript: it slices the ciphertext, maps every
 * character through a 62-character substitution alphabet, base64-decodes the result and reads the
 * JSON array named by the indicator attribute. Porting those steps to Kotlin is what makes a
 * chapter cost one HTML request plus the images instead of a full WebView render.
 *
 * The only secret is the alphabet, which belongs to the `reader.js` build and is constant for it —
 * see [TableLearning].
 */
internal object JapscanCrypto {
    /**
     * The number of pages the chapter page states, or `null` when it states none.
     *
     * Only the page a captcha guards carries the line — `Nombre De Pages: 33` — and that is the page
     * this source receives first, before the captcha is answered. The page served afterwards, the one
     * whose payload is decrypted, has no count at all.
     */
    fun pageCount(html: String): Int? = PAGE_COUNT.find(html)?.groupValues?.get(1)?.toIntOrNull()

    /** `Nombre De Pages</span>: 33`, as the page writes it. */
    private val PAGE_COUNT = Regex("""Nombre\s+De\s+Pages\s*</span>\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)

    /**
     * Whether [html] is Cloudflare's gate rather than the site's page.
     *
     * The gate is recognised by its title, which is what the browser shows and what the site's own
     * pages never carry.
     */
    fun isGate(html: String): Boolean {
        val title = GATE_TITLE.find(html)?.groupValues?.get(1) ?: return false
        return GATE_TITLES.any { title.contains(it, ignoreCase = true) }
    }

    /** The `<title>` of a document. */
    private val GATE_TITLE = Regex("""<title[^>]*>([^<]*)</title>""", RegexOption.IGNORE_CASE)

    /** Titles a page carries while Cloudflare is guarding it instead of serving the site. */
    private val GATE_TITLES = listOf(
        "Just a moment",
        "Attention Required",
        "Un instant",
        "Checking your browser",
        "Performing security verification",
    )

    /** `var <random> = ["eyJkIj...", ...]`: config chunks that concatenate into JSON. */
    private val CONFIG_ARRAY = Regex("""var\s+\w+\s*=\s*\[((?:"[^"]*"\s*,?\s*)+)]""")

    /**
     * Advertisement slot index. Only `p4c8` marks one: the `_d*` keys of recent payloads are
     * counters (`_d3` currently sits on a real page index, so reading it would drop a page).
     */
    private val AD_INDEX = Regex(""""(?:p4c8)"\s*:\s*(\d+)""")

    /** Quotes, commas and whitespace that separate the config chunks. */
    private val CHUNK_NOISE = Regex("""["',\s]""")

    /** Base64 alphabet order, the target of the substitution. */
    const val STANDARD_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"

    /**
     * Reads the encryption parameters of a chapter page.
     *
     * @return `null` when the page is a captcha or a degraded copy: both carry no config array.
     */
    fun config(html: String): ReaderPage? {
        val chunks = CONFIG_ARRAY.find(html)?.groupValues?.get(1) ?: return null
        val json = runCatching {
            String(Base64.decode(chunks.replace(CHUNK_NOISE, ""), Base64.DEFAULT), Charsets.UTF_8)
        }.getOrNull() ?: return null
        val config = runCatching { JSONObject(json) }.getOrNull() ?: return null
        val tagName = config.optString("t").takeIf { it.isNotEmpty() } ?: return null
        val payloadAttribute = config.optString("d").takeIf { it.isNotEmpty() } ?: return null
        val indicatorAttribute = config.optString("ia").takeIf { it.isNotEmpty() } ?: return null

        val markup = Regex("<" + Regex.escape(tagName) + """\b[^>]*>""").find(html)?.value ?: return null
        return ReaderPage(
            tagName = tagName,
            payloadAttribute = payloadAttribute,
            indicatorAttribute = indicatorAttribute,
            // A negative drop would index before the start of the payload, which is a broken config
            // rather than a payload to decrypt.
            offset = config.optInt("s", 0).coerceAtLeast(0),
            payload = attribute(markup, "data-$payloadAttribute"),
            indicator = attribute(markup, "data-$indicatorAttribute"),
            serial = config.optString("sn").toIntOrNull(),
            checksum = config.optString("sc").toLongOrNull(),
        )
    }

    /**
     * Decrypts the ordered page list of a chapter.
     *
     * @param page Config and ciphertext read from the chapter HTML.
     * @param alphabet The 62-character substitution alphabet of the page's `reader.js` build.
     * @return The CDN paths as published, or `null` when the alphabet does not belong to this build
     * (the decoded bytes then stop being JSON) or the payload is truncated.
     */
    // A decrypted payload: the addresses, and the numbers the payload carries beside them. One of
    // those numbers is the position of the entry that is not a page, counted from zero; it sits
    // under a name that belongs to the site's build — `p461` today, `p4c8` for the advertisement slot
    // before it — so the name is a constant of the build, not of the format.
    data class Payload(val paths: List<String>, val numbers: Map<String, Int>)

    fun decrypt(page: ReaderPage, alphabet: String): Payload? {
        val json = rawJson(page, alphabet) ?: return null
        val body = runCatching { JSONObject(json) }.getOrNull() ?: return null

        val key = runCatching {
            String(Base64.decode(page.indicator, Base64.DEFAULT), Charsets.UTF_8)
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null
        val array = body.optJSONArray(key) ?: return null
        // What else the payload carries is written down once: the list is one entry longer than the
        // chapter, and if anything in the payload knows the real length or the entry that is not a
        // page, it can only be a key sitting next to the array.
        runCatching {
            val others = body.keys().asSequence().filter { it != key }.toList()
            if (others.isNotEmpty()) {
                // The shape of each value, not its content: a number is shown, an array by its
                // size, a string by its length. That is what tells the fields apart at a glance.
                val shown = others.joinToString(" ") { name ->
                    when (val value = body.opt(name)) {
                        is Number -> "$name=$value"
                        is JSONArray -> "$name=[${value.length()}]"
                        is Boolean -> "$name=$value"
                        else -> "$name=\"${value.toString().length}\""
                    }
                }
                android.util.Log.d("JapscanReader", "crypto: payload also carries $shown (array=$key)")
            }
        }
        AD_INDEX.find(json)?.let {
            android.util.Log.d("JapscanReader", "crypto: payload names an entry to skip: ${it.value}")
        }

        val adIndex = AD_INDEX.find(json)?.groupValues?.get(1)?.toIntOrNull() ?: -1
        val paths = ArrayList<String>(array.length())
        for (index in 0 until array.length()) {
            if (index == adIndex) continue
            val path = array.optString(index, "")
            // Anything but an empty entry is a page to fetch. How the list writes a page is not a
            // rule: some chapters are all `.png`, others carry a single `.png` among thirty that are
            // not, so asking what a page *ends* in says nothing about which entries are pages.
            if (path.isBlank()) continue
            paths += path
        }
        val numbers = buildMap {
            body.keys().forEach { name ->
                val value = body.opt(name)
                if (value is Number) put(name, value.toInt())
            }
        }
        return Payload(paths, numbers).takeIf { paths.isNotEmpty() }
    }

    /** The decrypted JSON document, for diagnostics; `null` when the alphabet does not fit. */
    fun rawJson(page: ReaderPage, alphabet: String): String? {
        if (alphabet.length != 62) return null
        if (page.payload.length <= page.offset) return null
        val base64 = unsubstituted(page, alphabet)
        return runCatching {
            String(Base64.decode(base64, Base64.DEFAULT), Charsets.UTF_8)
        }.getOrNull()?.takeIf { it.startsWith("{") }
    }

    /** Maps the ciphertext back to the standard base64 alphabet. */
    private fun unsubstituted(page: ReaderPage, alphabet: String): String {
        val map = IntArray(128) { -1 }
        for (index in alphabet.indices) {
            val code = alphabet[index].code
            if (code < 128) map[code] = STANDARD_ALPHABET[index].code
        }
        val source = page.payload
        val buffer = StringBuilder(source.length - page.offset)
        for (index in page.offset until source.length) {
            val char = source[index]
            val code = char.code
            buffer.append(if (code < 128 && map[code] >= 0) map[code].toChar() else char)
        }
        return buffer.toString()
    }

    /** Reads one attribute value out of a start tag, without building a DOM for it. */
    private fun attribute(markup: String, name: String): String {
        val match = Regex(Regex.escape(name) + """\s*=\s*"([^"]*)"""").find(markup) ?: return ""
        return match.groupValues[1]
    }
}
