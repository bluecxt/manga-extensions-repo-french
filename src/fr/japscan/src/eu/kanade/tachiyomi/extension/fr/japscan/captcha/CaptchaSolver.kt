package eu.kanade.tachiyomi.extension.fr.japscan.captcha

import android.util.Log
import keiyoushi.utils.toJsonString
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlin.time.Duration.Companion.seconds

/**
 * Answers the strip-ordering captcha Japscan puts in front of a chapter.
 *
 * The gate is a puzzle: four vertical strips of the first page, to be put back in reading order.
 * The solver ranks the candidate orders by comparing the bitmap rows that meet at each seam, so the
 * answer needs the strips, not the page's markup.
 *
 * The site counts every validation, right or wrong, and answers `too_many_requests` once a budget
 * is spent. That window is remembered here: hammering it is what kept a solvable captcha failing.
 */
internal class CaptchaSolver(
    private val client: OkHttpClient,
    private val baseUrl: String,
) {
    /** Wall clock until which the endpoint refuses validations; 0 when it accepts them. */
    @Volatile
    private var blockedUntil = 0L

    /** Milliseconds the endpoint still refuses validations for; 0 when it accepts them. */
    fun blockedFor(): Long = (blockedUntil - System.currentTimeMillis()).coerceAtLeast(0L)

    /**
     * Solves the captcha of [pageHtml] and reports the answer to the site.
     *
     * @param[chapterUrl] Chapter the answer is submitted for, sent as the referer.
     * @return `true` once the site accepted an order; `false` when the page carries no captcha or
     * the endpoint refuses for now.
     */
    fun solve(pageHtml: String, chapterUrl: String): Boolean {
        val stripsContent = STRIPS_ARRAY_REGEX.find(pageHtml)?.groupValues?.get(1).orEmpty()
        val token = TOKEN_REGEX.find(pageHtml)?.groupValues?.get(1) ?: return false
        if (stripsContent.isEmpty()) return false

        val items = ELEMENT_REGEX.findAll(stripsContent).map {
            it.groupValues[1] to it.groupValues[2]
        }.toList()
        if (items.size != 4) {
            Log.d(LOG_TAG, "captcha: item count is not 4: ${items.size}")
            return false
        }
        val answers = runCatching { orderUuidsByImageVerticalityRanked(items, ATTEMPTS) }
            .getOrDefault(emptyList())
        if (answers.isEmpty()) return false
        if (blockedFor() > 0) {
            Log.d(LOG_TAG, "captcha: rate-limited, ${blockedFor() / 1000}s left")
            return false
        }
        // The scoring is a heuristic and the site accepts several answers per token: submit the
        // best candidate, then the next best ones, instead of stopping at the first miss.
        for (answer in answers) {
            Log.d(LOG_TAG, "captcha: ordered UUIDs: $answer")
            val accepted = runCatching { submit(token, answer, chapterUrl) }.getOrDefault(false)
            if (accepted) return true
            // A rate limit is not a wrong answer: another candidate only spends more of the same
            // budget.
            if (blockedFor() > 0) return false
        }
        return false
    }

    private fun submit(token: String, answer: List<String>, chapterUrl: String): Boolean {
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("token", token)
            .addFormDataPart("answer", answer.toJsonString())
            .build()

        val request = Request.Builder()
            .url("$baseUrl/validate-captcha/")
            .header("Referer", chapterUrl)
            .post(body)
            .build()

        return client.newCall(request).execute().use { response ->
            val payload = response.body.string()
            Log.d(LOG_TAG, "captcha: response $payload")
            if (RATE_LIMIT_REGEX.containsMatchIn(payload)) {
                blockedUntil = System.currentTimeMillis() + COOLDOWN.inWholeMilliseconds
                Log.w(LOG_TAG, "captcha: rate-limited, pausing ${COOLDOWN.inWholeSeconds}s")
            }
            SUCCESS_REGEX.containsMatchIn(payload)
        }
    }

    private companion object {
        const val LOG_TAG = "JapscanDebug"

        /** Candidate orders submitted for one captcha, best first. */
        const val ATTEMPTS = 3

        /** The site refuses for a minute after a burst; its own message is the only clock we have. */
        val COOLDOWN = 60.seconds

        val STRIPS_ARRAY_REGEX = """(?:strips|"[a-f0-9]{6}")\s*:\s*(\[[^\]]*\])""".toRegex()
        val ELEMENT_REGEX = """\{\s*"uuid"\s*:\s*"([^"]+)"\s*,\s*"src"\s*:\s*"([^"]*)"\s*\}""".toRegex()
        val TOKEN_REGEX = """(?:token|"[a-f0-9]{6}")\s*:\s*"([0-9a-fA-F]{64})"""".toRegex()
        val SUCCESS_REGEX = Regex(""""success":\s*true""")
        val RATE_LIMIT_REGEX = Regex("""too_many_requests|Trop de tentatives""")
    }
}
