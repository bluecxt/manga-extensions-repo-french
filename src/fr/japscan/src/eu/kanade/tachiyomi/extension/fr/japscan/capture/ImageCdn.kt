package eu.kanade.tachiyomi.extension.fr.japscan.capture

import java.util.Random

/**
 * Turns a decrypted page path into the CDN URL a browser can fetch.
 *
 * Cloudflare caches a 403 for a path the origin would accept, so every chapter tags its image URLs
 * with a fresh query parameter, exactly like the site's own reader does.
 */
internal class ImageCdn(private val cdnUrl: String) {
    /** Absolute URL of [path], tagged so a stale CDN entry is never reused. */
    fun url(path: String, cacheBuster: String): String {
        val absolute = when {
            path.startsWith("http") -> path
            path.startsWith("/") -> cdnUrl + path
            else -> "$cdnUrl/$path"
        }
        return if (absolute.contains('?')) "$absolute&be=$cacheBuster" else "$absolute?be=$cacheBuster"
    }

    companion object {
        private val RANDOM = Random()

        /** A fresh cache-busting tag; one per chapter, so its pages share the CDN entry. */
        fun cacheBuster(): String = Integer.toHexString(RANDOM.nextInt(0x10000))
    }
}
