package eu.kanade.tachiyomi.extension.fr.japscan

// Values shared by the source and the capture, kept in one place so no module has to import
// another module's private companion.

/** Host the spooled pages are served from by the client interceptor; never resolved. */
internal const val CACHE_HOST = "japscan-cache.local"

/** Host serving the chapter illustrations. */
internal const val CDN_HOST = "c4.japscan.foo"
internal const val CDN_URL = "https://$CDN_HOST"

/** Prefix of every file the capture spools into the cache directory. */
internal const val CACHE_FILE_PREFIX = "japscan-"

/** The page receiver listens here; the WebView also talks to it, so it must never be blocked. */
internal const val LOOPBACK_HOST = "127.0.0.1"

/** SharedPreferences key prefix of the substitution alphabet of a reader build. */
internal const val TABLE_PREFIX = "alphabet_"

/** Capture strategy: read the page, or drive the site's reader in a WebView. */
internal const val CAPTURE_MODE = "JAPSCAN_CAPTURE_MODE"
internal const val CAPTURE_MODE_AUTO = "auto"
internal const val CAPTURE_MODE_WEBVIEW = "webview"

internal const val SHOW_SPOILER_CHAPTERS = "JAPSCAN_SPOILER_CHAPTERS"
internal const val SHOW_SPOILER_CHAPTERS_TITLE =
    "Les chapitres en Anglais ou non traduit sont upload en tant que \" Spoilers \" sur Japscan"
