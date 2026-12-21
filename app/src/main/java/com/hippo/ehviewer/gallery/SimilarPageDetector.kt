/*
 * Per-gallery downloaded similar/duplicate page detector.
 * Scans ONLY the currently opened downloaded gallery on a background IO thread
 * using fast single-pass downsampled thumbnails and streams skipped pages live
 * as they are discovered (never pre-scans other galleries).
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

    data class ScanResult(
        val downloaded: Boolean,
        val scannedFiles: Int,
        val skippedPages: Set<Int>,
    )

    private data class PageFingerprint(
        val index: Int,
        val lumHash: Long,
        val edgeHash: Long,
        val aspectRatio: Float,
    )

    private val cache = LruCache<String, ScanResult>(6)

    suspend fun detectForCurrentGallery(
        gid: Long,
        pageCount: Int,
        sensitivity: Int,
        onPartialUpdate: (Set<Int>) -> Unit = {},
    ): ScanResult = withContext(Dispatchers.IO) {
        if (gid <= 0L || pageCount <= 1) {
            return@withContext ScanResult(downloaded = false, scannedFiles = 0, skippedPages = emptySet())
        }
        val cacheKey = "${gid}_${pageCount}_${sensitivity}"
        synchronized(cache) {
            cache.get(cacheKey)?.let {
                onPartialUpdate(it.skippedPages)
                return@withContext it
            }
        }

        val dir = SpiderDen.getGalleryDownloadDir(gid)
            ?: return@withContext ScanResult(downloaded = false, scannedFiles = 0, skippedPages = emptySet())
        if (!dir.isDirectory) {
            return@withContext ScanResult(downloaded = false, scannedFiles = 0, skippedPages = emptySet())
        }

        currentCoroutineContext().ensureActive()
        val files = dir.listFiles()
        val pageFiles = HashMap<Int, UniFile>(files?.size ?: 0)
        if (files != null) {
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
        if (pageFiles.size <= 1) {
            return@withContext ScanResult(downloaded = pageFiles.isNotEmpty(), scannedFiles = pageFiles.size, skippedPages = emptySet())
        }

        val kept = ArrayList<PageFingerprint>(pageFiles.size)
        val skipped = HashSet<Int>()
        var lastPublishedCount = 0

        for (index in 0 until pageCount) {
            currentCoroutineContext().ensureActive()
            val file = pageFiles[index] ?: continue
            val fp = computeFingerprintFast(file, index) ?: continue

            var isDup = false
            for (prev in kept) {
                if (isSimilar(prev, fp, sensitivity)) {
                    isDup = true
                    break
                }
            }
            if (isDup) {
                skipped.add(index)
                // Stream live updates immediately so large galleries start skipping right away
                if (skipped.size - lastPublishedCount >= 1) {
                    lastPublishedCount = skipped.size
                    onPartialUpdate(Collections.unmodifiableSet(HashSet(skipped)))
                }
            } else {
                kept.add(fp)
            }
        }

        val finalSet = Collections.unmodifiableSet(HashSet(skipped))
        onPartialUpdate(finalSet)
        val result = ScanResult(downloaded = true, scannedFiles = pageFiles.size, skippedPages = finalSet)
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
                lumDist <= 4 || (lumDist <= 6 && edgeDist <= 8)
            }
            SENSITIVITY_AGGRESSIVE -> {
                (lumDist <= 12 && edgeDist <= 14) || (edgeDist <= 9 && lumDist <= 16)
            }
            else -> {
                // SENSITIVITY_STANDARD
                (lumDist <= 9 && edgeDist <= 11) || (lumDist <= 6 && edgeDist <= 13)
            }
        }
    }

    /**
     * Single-pass fast thumbnail decode (1 openInputStream per file instead of 2)
     * so even 500+ page Fanbox compilations on Android SAF scan rapidly.
     */
    private fun computeFingerprintFast(file: UniFile, index: Int): PageFingerprint? {
        return try {
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = 8
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            var rawBmp = file.openInputStream().use { input ->
                BitmapFactory.decodeStream(input, null, decodeOpts)
            }
            if (rawBmp == null || rawBmp.width < 16 || rawBmp.height < 16) {
                rawBmp?.recycle()
                val fallbackOpts = BitmapFactory.Options().apply {
                    inSampleSize = 2
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                rawBmp = file.openInputStream().use { input ->
                    BitmapFactory.decodeStream(input, null, fallbackOpts)
                } ?: return null
            }

            val aspect = rawBmp.width.toFloat() / rawBmp.height.toFloat().coerceAtLeast(1f)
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
                aspectRatio = aspect,
            )
        } catch (_: Throwable) {
            null
        }
    }

    private val IMAGE_EXTENSIONS = setOf(".jpg", ".jpeg", ".png", ".webp", ".gif", ".bmp", ".avif", ".heic", ".heif")
}
