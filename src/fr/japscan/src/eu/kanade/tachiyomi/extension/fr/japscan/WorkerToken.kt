package eu.kanade.tachiyomi.extension.fr.japscan

/**
 * Reads the token the site's own reader sends with every image.
 *
 * The image host answers Cloudflare's block page to a request that does not carry it, chapter by
 * chapter, so it is not optional. The token belongs to the reader's build — `a8f3d2e1b9c4f7a2` in
 * one, `odmZmta5r2P2Exz3` in the next — which is why it is read out of the script instead of being
 * written down here.
 *
 * Two shapes have been seen, and both are tried: the token sits next to its own name in the string
 * table of the newer builds, and stood alone as the only sixteen-character hexadecimal literal in
 * the older one.
 */
internal object WorkerToken {
    /** `'CF-Worker-Token','odmZmta5r2P2Exz3'`, as the string table of the newer builds holds it. */
    private val ADJACENT = Regex("""["']CF-Worker-Token["']\s*,\s*["']([A-Za-z0-9]{6,40})["']""")

    /** The lone sixteen-hexadecimal token of the older builds. */
    private val HEXADECIMAL = Regex("""["']([0-9a-f]{16})["']""")

    /** The token of the build that served [script], or `null` when the build writes it in no shape. */
    fun read(script: String): String? = ADJACENT.find(script)?.groupValues?.get(1)
        ?: HEXADECIMAL.findAll(script).map { it.groupValues[1] }.distinct().singleOrNull()
}
