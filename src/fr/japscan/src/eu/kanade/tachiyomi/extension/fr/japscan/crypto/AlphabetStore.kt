package eu.kanade.tachiyomi.extension.fr.japscan.crypto

import android.content.SharedPreferences
import android.util.Log
import eu.kanade.tachiyomi.extension.fr.japscan.TABLE_PREFIX

/**
 * Stores the substitution alphabet of each `reader.js` build, so a build is only learned once.
 *
 * A stored alphabet is only valid for the build it was learned from, and the site rotates builds:
 * an entry that no longer decrypts is dropped by [forget] and learned again on the next capture.
 */
internal class AlphabetStore(private val preferences: SharedPreferences) {
    /** The alphabet of [build], or `null` when it has never been learned. */
    fun get(build: String): String? = preferences.getString(TABLE_PREFIX + build, null)

    fun remember(build: String, alphabet: String) {
        preferences.edit().putString(TABLE_PREFIX + build, alphabet).apply()
        Log.d(LOG_TAG, "alphabet learned for build $build")
    }

    fun forget(build: String) {
        preferences.edit().remove(TABLE_PREFIX + build).apply()
    }

    private companion object {
        const val LOG_TAG = "JapscanReader"
    }
}
