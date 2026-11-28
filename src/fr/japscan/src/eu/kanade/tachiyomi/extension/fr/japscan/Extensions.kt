package eu.kanade.tachiyomi.extension.fr.japscan

import kotlinx.coroutines.CancellationException

/**
 * [runCatching] with coroutine cancellation rethrown.
 *
 * Swallowing a [CancellationException] turns a cancelled job into a silent failure: the capture
 * keeps running against a WebView that is being destroyed, and the caller never learns that its
 * job was cancelled.
 */
internal inline fun <T> runCatchingCancellable(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Throwable) {
    Result.failure(e)
}
