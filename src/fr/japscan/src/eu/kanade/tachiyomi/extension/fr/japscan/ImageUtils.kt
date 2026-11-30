package eu.kanade.tachiyomi.extension.fr.japscan

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import kotlin.math.abs

/**
 * Decodes a base64 strip, or `null` when it is not an image.
 *
 * The caller orders four of them by what their edges show; a strip that will not decode makes that
 * impossible, and saying so is what lets the solver try another answer instead of crashing.
 */
fun decodeBase64ToImage(b64: String): Bitmap? {
    // One scan for the header separator instead of contains() + substringAfter().
    val comma = b64.indexOf(',')
    val cleanB64 = if (comma >= 0) b64.substring(comma + 1) else b64
    val bytes = Base64.decode(cleanB64.replace("\\", ""), Base64.DEFAULT)
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
}

private const val NOISE_THRESHOLD = 45.0

/**
 * Mean absolute per-channel difference between two rows of [bitmap].
 *
 * Both rows are read with a single [Bitmap.getPixels] call: [Bitmap.getPixel] is a bounds-checked
 * JNI call per pixel, and this probe used to make ~6000 of them per image.
 */
private fun rowDifference(
    bitmap: Bitmap,
    firstRow: Int,
    secondRow: Int,
    width: Int,
    first: IntArray,
    second: IntArray,
): Double {
    bitmap.getPixels(first, 0, width, 0, firstRow, width, 1)
    bitmap.getPixels(second, 0, width, 0, secondRow, width, 1)
    var diffSum = 0L
    for (x in 0 until width) {
        val p1 = first[x]
        val p2 = second[x]
        diffSum += abs(((p1 shr 16) and 0xFF) - ((p2 shr 16) and 0xFF))
        diffSum += abs(((p1 shr 8) and 0xFF) - ((p2 shr 8) and 0xFF))
        diffSum += abs((p1 and 0xFF) - (p2 and 0xFF))
    }
    return diffSum.toDouble() / (width * 3)
}

// Detect thickness of random rainbow noise border (typically 3-7px)
fun detectNoiseBorder(bitmap: Bitmap): Pair<Int, Int> {
    val h = bitmap.height
    val w = bitmap.width
    val scan = minOf(10, h - 1)
    val first = IntArray(w)
    val second = IntArray(w)

    var topNoise = 0
    for (r in 0 until scan) {
        if (rowDifference(bitmap, r, r + 1, w, first, second) > NOISE_THRESHOLD) {
            topNoise = r + 1
        } else {
            break
        }
    }

    var botNoise = 0
    for (r in 0 until scan) {
        if (rowDifference(bitmap, h - 1 - r, h - 2 - r, w, first, second) > NOISE_THRESHOLD) {
            botNoise = r + 1
        } else {
            break
        }
    }

    return Pair(topNoise.coerceIn(4, 7), botNoise.coerceIn(4, 7))
}

fun edgeDifference(top: Bitmap, bottom: Bitmap): Long {
    val (_, b1) = detectNoiseBorder(top)
    val (t2, _) = detectNoiseBorder(bottom)

    val topY = top.height - 1 - b1
    val bottomY = t2
    val w = minOf(top.width, bottom.width)

    val topRow = IntArray(w)
    val botRow = IntArray(w)
    top.getPixels(topRow, 0, w, 0, topY, w, 1)
    bottom.getPixels(botRow, 0, w, 0, bottomY, w, 1)

    var colorDiff: Long = 0
    val topGrad = LongArray(w - 1)
    val botGrad = LongArray(w - 1)

    var prevTopR = 0
    var prevTopG = 0
    var prevTopB = 0
    var prevBotR = 0
    var prevBotG = 0
    var prevBotB = 0

    for (x in 0 until w) {
        val pxTop = topRow[x]
        val pxBottom = botRow[x]

        val r1 = (pxTop shr 16) and 0xFF
        val g1 = (pxTop shr 8) and 0xFF
        val b1Val = pxTop and 0xFF

        val r2 = (pxBottom shr 16) and 0xFF
        val g2 = (pxBottom shr 8) and 0xFF
        val b2Val = pxBottom and 0xFF

        colorDiff += abs(r1 - r2) + abs(g1 - g2) + abs(b1Val - b2Val)

        if (x > 0) {
            val gTop = abs(r1 - prevTopR) + abs(g1 - prevTopG) + abs(b1Val - prevTopB)
            val gBot = abs(r2 - prevBotR) + abs(g2 - prevBotG) + abs(b2Val - prevBotB)
            topGrad[x - 1] = gTop.toLong()
            botGrad[x - 1] = gBot.toLong()
        }

        prevTopR = r1
        prevTopG = g1
        prevTopB = b1Val
        prevBotR = r2
        prevBotG = g2
        prevBotB = b2Val
    }

    var gradDiff: Long = 0
    for (x in 0 until w - 1) {
        gradDiff += abs(topGrad[x] - botGrad[x])
    }

    return colorDiff + gradDiff
}

fun computeCostMatrix(segments: List<Bitmap>): Array<LongArray> {
    val n = segments.size
    val inf = Long.MAX_VALUE / 4
    val cost = Array(n) { LongArray(n) { inf } }
    for (i in 0 until n) {
        for (j in 0 until n) {
            if (i == j) continue
            cost[i][j] = edgeDifference(segments[i], segments[j])
        }
    }
    return cost
}

fun generatePermutations(n: Int): List<List<Int>> {
    val results = mutableListOf<List<Int>>()
    val arr = IntArray(n) { it }
    fun swap(i: Int, j: Int) {
        val t = arr[i]
        arr[i] = arr[j]
        arr[j] = t
    }
    fun backtrack(k: Int) {
        if (k == n) {
            results.add(arr.toList())
            return
        }
        for (i in k until n) {
            swap(k, i)
            backtrack(k + 1)
            swap(k, i)
        }
    }
    backtrack(0)
    return results
}

/**
 * The [limit] most plausible vertical orders, best first.
 *
 * The site accepts a few wrong answers per token, and the scoring above is a heuristic, so trying
 * the next best candidates beats giving up on the first miss.
 */
fun rankVerticalOrders(cost: Array<LongArray>, heights: List<Int>, limit: Int = 1): List<List<Int>> {
    val n = cost.size
    require(n == 4) { "Exactly four segments were expected." }
    val allPerms = generatePermutations(n)

    // Japscan splits 250px into 62, 62, 62 and 64 px (the 64px slice is placed at the bottom in 94% of cases)
    val maxH = heights.maxOrNull() ?: 0
    val maxHIdx = heights.indexOf(maxH)
    val candidatePerms = if (heights.count { it == maxH } == 1) {
        allPerms.filter { it.last() == maxHIdx }
    } else {
        allPerms
    }

    val scored = candidatePerms.map { perm ->
        var score: Long = 0
        for (k in 0 until n - 1) score += cost[perm[k]][perm[k + 1]]
        perm to score
    }
    return scored.sortedBy { it.second }.take(limit).map { it.first }
        .ifEmpty { listOf(allPerms.first()) }
}

/** The [limit] most plausible orders, best first. Decodes and scores the slices only once. */
fun orderUuidsByImageVerticalityRanked(items: List<Pair<String, String>>, limit: Int): List<List<String>> {
    require(items.size == 4) { "Exactly 4 Base64 segments are required." }
    // A strip that does not decode makes the ordering impossible: saying so lets the captcha solver
    // try another answer instead of ordering four images that are not four images.
    val bitmaps = items.map { (uuid, src) ->
        decodeBase64ToImage(src) ?: run {
            android.util.Log.w("JapscanReader", "captcha: strip $uuid does not decode (${src.length} chars)")
            return emptyList()
        }
    }
    try {
        val heights = bitmaps.map { it.height }
        val cost = computeCostMatrix(bitmaps)
        return rankVerticalOrders(cost, heights, limit).map { order -> order.map { items[it].first } }
    } finally {
        // Each slice is ~0.6 MB of native memory and is dead once the ordering is known.
        bitmaps.forEach { it.recycle() }
    }
}
