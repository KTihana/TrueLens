package com.truelens.camera.grading

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.math.pow

/**
 * Shared Pure-JVM Optical Signal-Processing Primitives (Zero-AI, Zero Android-Framework Dependencies).
 *
 * Centralizes battle-tested math previously duplicated across [OpticalHdrEngine],
 * [ComputationalDenoiser], [PortraitBokehEngine], and [UltraHdrEncoder]:
 * - Multi-threaded row-parallelism ([parallelForRows])
 * - O(N) sliding-window separable box mean filter ([boxMeanFloat])
 * - He, Sun & Tang (ECCV 2010) O(N) Guided Filter ([guidedFilter])
 * - AgX-inspired hue-preserving filmic highlight roll-off ([applyAgxHighlightRolloffInPlace])
 * - Exact aspect-ratio center-crop geometry ([computeAspectCropBounds])
 */
object OpticalMath {

    private val workerCount = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
    private val workerPool = Executors.newFixedThreadPool(workerCount) { r ->
        Thread(r, "TrueLensOpticalWorker").apply { isDaemon = true }
    }

    // Precomputed sRGB <-> linear LUTs shared across all engines (zero per-call allocation!)
    val srgbToLin22: FloatArray = FloatArray(256) { i -> (i / 255f).pow(2.2f) }
    val lin22ToSrgb4096: IntArray = IntArray(4096) { i ->
        val v = (i / 4095f).pow(1f / 2.2f)
        (v * 255f + 0.5f).toInt().coerceIn(0, 255)
    }

    /** Executes [block] across [workerCount] horizontal row stripes for fast multi-core processing. */
    fun parallelForRows(height: Int, block: (startY: Int, endY: Int) -> Unit) {
        if (height < 128) {
            block(0, height)
            return
        }
        val chunks = workerCount.coerceAtMost(height)
        val latch = CountDownLatch(chunks)
        for (c in 0 until chunks) {
            val sy = (c * height) / chunks
            val ey = ((c + 1) * height) / chunks
            workerPool.execute {
                try {
                    block(sy, ey)
                } finally {
                    latch.countDown()
                }
            }
        }
        try {
            latch.await()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** Exact O(N) separable sliding-window box mean filter (radius [r]), C++17 accelerated on ARM64! */
    fun boxMeanFloat(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val radius = r.coerceAtLeast(1)
        val dst = FloatArray(w * h)
        if (NativeOpticalEngine.isAvailable && w * h >= 4096) {
            NativeOpticalEngine.nativeBoxMeanFloat(src, dst, w, h, radius)
            return dst
        }
        val tmp = FloatArray(w * h)
        val invDiv = 1f / (2 * radius + 1).toFloat()

        parallelForRows(h) { sy, ey ->
            for (y in sy until ey) {
                val row = y * w
                var sum = 0f
                for (k in -radius..radius) sum += src[row + k.coerceIn(0, w - 1)]
                for (x in 0 until w) {
                    tmp[row + x] = sum * invDiv
                    sum += src[row + (x + radius + 1).coerceIn(0, w - 1)] -
                        src[row + (x - radius).coerceIn(0, w - 1)]
                }
            }
        }

        for (x in 0 until w) {
            var sum = 0f
            for (k in -radius..radius) sum += tmp[k.coerceIn(0, h - 1) * w + x]
            for (y in 0 until h) {
                dst[y * w + x] = sum * invDiv
                sum += tmp[(y + radius + 1).coerceIn(0, h - 1) * w + x] -
                    tmp[(y - radius).coerceIn(0, h - 1) * w + x]
            }
        }
        return dst
    }

    /**
     * Fast O(N) Guided Filter (He, Sun & Tang, ECCV 2010 / Li, Kang & Hu, IEEE TIP 2013):
     * Refines [src] (exposure fusion weights or portrait alpha mask) so transitions snap tightly
     * onto real physical edges in [guide] (normalized 0..1 luminance) — eliminating halos and bleed.
     */
    fun guidedFilter(
        guide: FloatArray,
        src: FloatArray,
        w: Int,
        h: Int,
        radius: Int,
        eps: Float,
        clampMin: Float = 0f,
        clampMax: Float = 1f
    ): FloatArray {
        val count = w * h
        if (w < 8 || h < 8 || guide.size < count || src.size < count) return src

        val ii = FloatArray(count) { i -> guide[i] * guide[i] }
        val ip = FloatArray(count) { i -> guide[i] * src[i] }

        val meanI = boxMeanFloat(guide, w, h, radius)
        val meanP = boxMeanFloat(src, w, h, radius)
        val corrI = boxMeanFloat(ii, w, h, radius)
        val corrIP = boxMeanFloat(ip, w, h, radius)

        val a = FloatArray(count)
        val b = FloatArray(count)
        for (i in 0 until count) {
            val varI = (corrI[i] - meanI[i] * meanI[i]).coerceAtLeast(0f)
            val covIP = corrIP[i] - meanI[i] * meanP[i]
            val ai = covIP / (varI + eps)
            a[i] = ai
            b[i] = meanP[i] - ai * meanI[i]
        }

        val meanA = boxMeanFloat(a, w, h, radius)
        val meanB = boxMeanFloat(b, w, h, radius)
        return FloatArray(count) { i ->
            (meanA[i] * guide[i] + meanB[i]).coerceIn(clampMin, clampMax)
        }
    }

    /**
     * AgX-Inspired Hue-Preserving Filmic Highlight Roll-Off.
     * Operates in linear light (~gamma 2.2), compressing intense highlights gently toward pure
     * white while strictly preserving the original hue vector (no yellow sunsets or cyan sky twist).
     */
    fun applyAgxHighlightRolloffInPlace(
        pixels: IntArray,
        w: Int,
        h: Int,
        strength: Float = 0.55f
    ) {
        val s = strength.coerceIn(0f, 1f)
        if (s <= 0.01f || pixels.size < w * h) return
        if (NativeOpticalEngine.isAvailable && w * h >= 4096) {
            NativeOpticalEngine.nativeAgxHighlightRolloff(pixels, w, h, s)
            return
        }

        val sToL = srgbToLin22
        val lToS = lin22ToSrgb4096

        parallelForRows(h) { sy, ey ->
            for (y in sy until ey) {
                val row = y * w
                for (x in 0 until w) {
                    val idx = row + x
                    val c = pixels[idx]
                    val rLin = sToL[(c shr 16) and 0xFF]
                    val gLin = sToL[(c shr 8) and 0xFF]
                    val bLin = sToL[c and 0xFF]

                    val luma = 0.2126f * rLin + 0.7152f * gLin + 0.0722f * bLin
                    if (luma <= 0.42f) continue

                    val excess = (luma - 0.42f) / 0.58f
                    val shoulderLuma = 0.42f + 0.58f * (excess / (1f + 0.28f * s * excess)) * (1f + 0.28f * s)
                    val scale = (shoulderLuma / luma.coerceAtLeast(1e-4f)).coerceIn(0.6f, 1.15f)

                    var nr = rLin * scale
                    var ng = gLin * scale
                    var nb = bLin * scale

                    val peak = maxOf(nr, maxOf(ng, nb))
                    if (peak > 0.78f) {
                        val desatT = (((peak - 0.78f) / 0.28f).coerceIn(0f, 1f)) * 0.38f * s
                        val nl = (0.2126f * nr + 0.7152f * ng + 0.0722f * nb).coerceAtMost(1f)
                        nr = nr * (1f - desatT) + nl * desatT
                        ng = ng * (1f - desatT) + nl * desatT
                        nb = nb * (1f - desatT) + nl * desatT
                    }

                    val ri = lToS[(nr.coerceIn(0f, 1f) * 4095f + 0.5f).toInt()]
                    val gi = lToS[(ng.coerceIn(0f, 1f) * 4095f + 0.5f).toInt()]
                    val bi = lToS[(nb.coerceIn(0f, 1f) * 4095f + 0.5f).toInt()]
                    pixels[idx] = (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
                }
            }
        }
    }

    /**
     * Computes exact centered crop rectangle `(left, top, cropW, cropH)` to match an [AspectRatioMask]'s
     * [targetWidthOverHeight] on an image of size `[srcW] x [srcH]`.
     * Automatically adapts portrait masks (< 1.0) to landscape images (srcW > srcH) while keeping
     * panoramic masks like XPAN (65:24) wide in both orientations.
     */
    data class CropBounds(val left: Int, val top: Int, val width: Int, val height: Int)

    fun computeAspectCropBounds(
        srcW: Int,
        srcH: Int,
        targetWidthOverHeight: Float?
    ): CropBounds? {
        val rawTarget = targetWidthOverHeight ?: return null
        if (srcW < 16 || srcH < 16 || rawTarget <= 0f) return null

        val effectiveTarget = if (srcW > srcH && rawTarget < 1f) 1f / rawTarget else rawTarget
        val currentRatio = srcW.toFloat() / srcH.toFloat()
        if (kotlin.math.abs(currentRatio - effectiveTarget) < 0.015f) return null

        val cropW: Int
        val cropH: Int
        if (effectiveTarget > currentRatio) {
            // Wider target: keep full width, trim top & bottom
            cropW = srcW
            cropH = (srcW / effectiveTarget + 0.5f).toInt().coerceIn(16, srcH)
        } else {
            // Taller target: keep full height, trim left & right
            cropH = srcH
            cropW = (srcH * effectiveTarget + 0.5f).toInt().coerceIn(16, srcW)
        }
        val left = ((srcW - cropW) / 2).coerceAtLeast(0)
        val top = ((srcH - cropH) / 2).coerceAtLeast(0)
        return CropBounds(left, top, cropW, cropH)
    }
}
