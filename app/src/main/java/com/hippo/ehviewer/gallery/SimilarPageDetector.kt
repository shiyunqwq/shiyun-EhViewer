/*
 * Per-gallery downloaded similar/duplicate page detector.
 * Scans ONLY the currently opened downloaded gallery on a background IO thread
 * using tiny downsampled thumbnails (never pre-scans other galleries).
 */
package com.hippo.ehviewer.gallery

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import com.hippo.ehviewer.spider.SpiderDen
import com.hippo.unifile.UniFile
import com.hippo.unifile.openInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.Collections
import java.util.Locale
import kotlin.math.abs

object SimilarPageDetector {

    const val SENSITIVITY_CONSERVATIVE = 0 // Mainly textless / near-identical pages
    const val SENSITIVITY_STANDARD = 1     // Textless + light clothing/expression diffs
    const val SENSITIVITY_AGGRESSIVE = 2   // More clothing/outfit diffs

    private data class PageFingerprint(
        val index: Int,
        val lumHash: Long,
        val edgeHash: Long,
        val aspectRatio: Float,
    )

    private val cache = LruCache<String, Set<Int>>(6)

    suspend fun detectForCurrentGallery(
        gid: Long,
        pageCount: Int,
        sensitivity: Int,
    ): Set<Int> = withContext(Dispatchers.IO) {
        if (gid <= 0L || pageCount <= 1) return@withContext emptySet()
        val cacheKey = "${gid}_${pageCount}_${sensitivity}"
        synchronized(cache) {
            cache.get(cacheKey)?.let { return@withContext it }
        }

        val dir = SpiderDen.getGalleryDownloadDir(gid) ?: return@withContext emptySet()
        if (!dir.isDirectory) return@withContext emptySet()

        currentCoroutineContext().ensureActive()
        val files = dir.listFiles() ?: return@withContext emptySet()
        val pageFiles = HashMap<Int, UniFile>(files.size)
        for (f in files) {
            val name = f.name ?: continue
            val dot = name.lastIndexOf('.')
            if (dot <= 0) continue
            val stem = name.substring(0, dot)
            val ext = name.substring(dot).lowercase(Locale.ROOT)
            if (ext !in IMAGE_EXTENSIONS) continue
            val num = stem.toIntOrNull() ?: continue
            val idx = num - 1
            if (idx in 0 until pageCount) {
                pageFiles[idx] = f
            }
        }
        if (pageFiles.isEmpty()) {
            for (idx in 0 until pageCount) {
                currentCoroutineContext().ensureActive()
                val f = SpiderDen.findImageFile(dir, idx)
                if (f != null) {
                    pageFiles[idx] = f
                }
            }
        }
        if (pageFiles.size <= 1) return@withContext emptySet()

        val kept = ArrayList<PageFingerprint>(pageFiles.size)
        val skipped = HashSet<Int>()

        for (index in 0 until pageCount) {
            currentCoroutineContext().ensureActive()
            val file = pageFiles[index] ?: continue
            val fp = computeFingerprint(file, index) ?: continue

            var isDup = false
            for (prev in kept) {
                if (isSimilar(prev, fp, sensitivity)) {
                    isDup = true
                    break
                }
            }
            if (isDup) {
                skipped.add(index)
            } else {
                kept.add(fp)
            }
        }

        val result = Collections.unmodifiableSet(skipped)
        synchronized(cache) {
            cache.put(cacheKey, result)
        }
        result
    }

    private fun isSimilar(a: PageFingerprint, b: PageFingerprint, sensitivity: Int): Boolean {
        val ratioDiff = abs(a.aspectRatio - b.aspectRatio) / maxOf(a.aspectRatio, b.aspectRatio, 0.01f)
        if (ratioDiff > 0.12f) return false

        val lumDist = java.lang.Long.bitCount(a.lumHash xor b.lumHash)
        val edgeDist = java.lang.Long.bitCount(a.edgeHash xor b.edgeHash)

        return when (sensitivity) {
            SENSITIVITY_CONSERVATIVE -> {
                lumDist <= 3 || (lumDist <= 5 && edgeDist <= 7)
            }
            SENSITIVITY_AGGRESSIVE -> {
                (lumDist <= 11 && edgeDist <= 13) || (edgeDist <= 8 && lumDist <= 15)
            }
            else -> {
                // SENSITIVITY_STANDARD
                (lumDist <= 8 && edgeDist <= 10) || (lumDist <= 5 && edgeDist <= 12)
            }
        }
    }

    private fun computeFingerprint(file: UniFile, index: Int): PageFingerprint? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            file.openInputStream().use { input ->
                BitmapFactory.decodeStream(input, null, bounds)
            }
            val origW = bounds.outWidth
            val origH = bounds.outHeight
            if (origW <= 0 || origH <= 0) return null

            var sample = 1
            val minDim = minOf(origW, origH)
            while (minDim / (sample * 2) >= 48) {
                sample *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val rawBmp = file.openInputStream().use { input ->
                BitmapFactory.decodeStream(input, null, decodeOpts)
            } ?: return null

            val small = Bitmap.createScaledBitmap(rawBmp, 18, 16, true)
            if (small != rawBmp) rawBmp.recycle()

            val w = 18
            val h = 16
            val pixels = IntArray(w * h)
            small.getPixels(pixels, 0, w, 0, 0, w, h)
            small.recycle()

            val gray = IntArray(w * h)
            for (i in pixels.indices) {
                val c = pixels[i]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                gray[i] = (r * 77 + g * 150 + b * 29) shr 8
            }

            // 1. 9x8 luminance dHash (64 bits)
            val lum9x8 = IntArray(9 * 8)
            for (y in 0 until 8) {
                val sy = y * 2
                for (x in 0 until 9) {
                    val sx = x * 2
                    val sum = gray[sy * w + sx] +
                        gray[sy * w + sx + 1] +
                        gray[(sy + 1) * w + sx] +
                        gray[(sy + 1) * w + sx + 1]
                    lum9x8[y * 9 + x] = sum shr 2
                }
            }
            var lumHash = 0L
            var bit = 0
            for (y in 0 until 8) {
                val row = y * 9
                for (x in 0 until 8) {
                    if (lum9x8[row + x] > lum9x8[row + x + 1]) {
                        lumHash = lumHash or (1L shl bit)
                    }
                    bit++
                }
            }

            // 2. 9x8 edge/gradient magnitude dHash (64 bits)
            val edge9x8 = IntArray(9 * 8)
            for (y in 0 until 8) {
                val sy = y * 2
                for (x in 0 until 9) {
                    val sx = x * 2
                    val c00 = gray[sy * w + sx]
                    val c01 = gray[sy * w + sx + 1]
                    val c10 = gray[(sy + 1) * w + sx]
                    val c11 = gray[(sy + 1) * w + sx + 1]
                    val gx = abs(c01 - c00) + abs(c11 - c10)
                    val gy = abs(c10 - c00) + abs(c11 - c01)
                    edge9x8[y * 9 + x] = gx + gy
                }
            }
            var edgeHash = 0L
            bit = 0
            for (y in 0 until 8) {
                val row = y * 9
                for (x in 0 until 8) {
                    if (edge9x8[row + x] > edge9x8[row + x + 1]) {
                        edgeHash = edgeHash or (1L shl bit)
                    }
                    bit++
                }
            }

            PageFingerprint(
                index = index,
                lumHash = lumHash,
                edgeHash = edgeHash,
                aspectRatio = origW.toFloat() / origH.toFloat(),
            )
        } catch (_: Throwable) {
            null
        }
    }

    private val IMAGE_EXTENSIONS = setOf(".jpg", ".jpeg", ".png", ".webp", ".gif", ".bmp")
}
