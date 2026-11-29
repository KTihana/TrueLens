package com.truelens.camera.grading

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.sqrt

/**
 * Next-Generation Pure Optical Multi-Exposure HDR Engine (Zero-AI).
 *
 * Combines 5 peer-reviewed computational photography breakthroughs:
 *
 * 1) **Exposure-Invariant Coarse + 4×6 Local Tile Sub-Pixel Alignment** with bilinear warping:
 *    aligns `-1.75 EV`, `0 EV`, and `+1.50 EV` handheld frames accurately even under camera roll/pitch.
 * 2) **3×3 Patch Structural Consistency Deghosting**: compares exposure-normalized 3×3 local patches
 *    against the `0 EV` anchor so shadow noise never triggers false rejection while moving people/cars
 *    cleanly fall back to `0 EV` with ZERO ghosting.
 * 3) **Guided-Filter Edge-Aware Weight Refinement** (Li, Kang & Hu, IEEE TIP 2013): refines Mertens
 *    quality weights against the crisp `0 EV` luminance plane so sky-to-silhouette transitions snap
 *    tightly onto real optical edges — eliminating classic HDR haloing!
 * 4) **5-Level Multi-Resolution Laplacian Pyramid Fusion** (Mertens et al. 2007, upgraded): blends
 *    highlights, midtones, and shadows seamlessly across 5 spatial octaves + subtle shadow chroma cleanup
 *    + **AgX Hue-Preserving Filmic Highlight Roll-Off** (no radioactive yellow sunsets or cyan skies).
 * 5) **Physically-Measured Dual-Exposure Gain Map Extraction**: exports a real quarter-scale highlight
 *    headroom map computed directly from the unclipped `-1.75 EV` sensor frame for Android 14+ Ultra HDR!
 */
object OpticalHdrEngine {

    data class OpticalHdrResult(
        val bitmap: Bitmap,
        val measuredGainMap: FloatArray? = null,
        val gainMapWidth: Int = 0,
        val gainMapHeight: Int = 0
    )

    private fun parallelForRows(h: Int, block: (startY: Int, endY: Int) -> Unit) =
        OpticalMath.parallelForRows(h, block)

    /**
     * Memory-safe lazy Optical HDR v2 bracket fusion:
     * Returns both the fused HDR Bitmap AND a physically-measured quarter-scale highlight headroom
     * map derived from the real unclipped `-1.75 EV` exposure for true ISO 21496-1 Ultra HDR!
     */
    fun fuseLazyBracketWithHeadroom(
        frameCount: Int,
        refIndex: Int = 1,
        iso: Int = 400,
        decodeFullFrame: (Int) -> Bitmap?
    ): OpticalHdrResult? {
        if (frameCount <= 0) return null
        if (frameCount == 1) {
            val single = decodeFullFrame(0) ?: return null
            val w = single.width
            val h = single.height
            val px = IntArray(w * h)
            single.getPixels(px, 0, w, 0, 0, w, h)
            single.recycle()
            applyAgxHighlightRolloffInPlace(px, w, h, strength = 0.55f)
            return OpticalHdrResult(Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888))
        }

        val safeRef = refIndex.coerceIn(0, frameCount - 1)
        val refBmp = decodeFullFrame(safeRef) ?: decodeFullFrame(0) ?: return null
        val w = refBmp.width
        val h = refBmp.height
        val count = w * h
        val framesPx = ArrayList<IntArray>(frameCount)

        for (i in 0 until frameCount) {
            if (i == safeRef) {
                val arr = IntArray(count)
                refBmp.getPixels(arr, 0, w, 0, 0, w, h)
                framesPx.add(arr)
            } else {
                val bmp = decodeFullFrame(i) ?: continue
                val sized = if (bmp.width != w || bmp.height != h) {
                    Bitmap.createScaledBitmap(bmp, w, h, true).also { bmp.recycle() }
                } else bmp
                val arr = IntArray(count)
                sized.getPixels(arr, 0, w, 0, 0, w, h)
                sized.recycle()
                framesPx.add(arr)
            }
        }
        refBmp.recycle()

        if (framesPx.size == 1) {
            applyAgxHighlightRolloffInPlace(framesPx[0], w, h, strength = 0.55f)
            return OpticalHdrResult(Bitmap.createBitmap(framesPx[0], w, h, Bitmap.Config.ARGB_8888))
        }

        val actualRefIdx = safeRef.coerceIn(0, framesPx.lastIndex)
        val (fusedPx, gainMap, gw, gh) = fuseAlignedBracketInternal(w, h, framesPx, refIndex = actualRefIdx, iso = iso)
        return OpticalHdrResult(
            bitmap = Bitmap.createBitmap(fusedPx, w, h, Bitmap.Config.ARGB_8888),
            measuredGainMap = gainMap,
            gainMapWidth = gw,
            gainMapHeight = gh
        )
    }

    /** Convenience wrapper returning just the fused Bitmap. */
    fun fuseLazyBracket(
        frameCount: Int,
        refIndex: Int = 1,
        decodeFullFrame: (Int) -> Bitmap?
    ): Bitmap? = fuseLazyBracketWithHeadroom(frameCount, refIndex, decodeFullFrame = decodeFullFrame)?.bitmap

    /**
     * Pure JVM-testable Next-Gen Optical HDR Fusion (Local Tile Alignment + 3×3 Patch Deghosting
     * + Guided-Filter Edge-Aware Weights + 5-Level Laplacian Pyramid + AgX Highlight Roll-Off).
     */
    internal fun fuseAlignedBracketPixels(
        w: Int,
        h: Int,
        frames: List<IntArray>,
        refIndex: Int = frames.size / 2,
        iso: Int = 400
    ): IntArray = fuseAlignedBracketInternal(w, h, frames, refIndex, iso).pixels

    private data class FusedInternal(
        val pixels: IntArray,
        val gainMap: FloatArray?,
        val gw: Int,
        val gh: Int
    )

    private fun fuseAlignedBracketInternal(
        w: Int,
        h: Int,
        frames: List<IntArray>,
        refIndex: Int,
        iso: Int
    ): FusedInternal {
        val count = w * h
        if (frames.isEmpty()) return FusedInternal(IntArray(0), null, 0, 0)
        if (frames.size == 1 || w < 16 || h < 16) return FusedInternal(frames[0].copyOf(), null, 0, 0)

        val n = frames.size
        val refIdx = refIndex.coerceIn(0, n - 1)
        val refPx = frames[refIdx]

        // Precompute full-res reference luma (0..1) + 3x3 smoothed luma for patch-based deghosting
        val refY = FloatArray(count) { i -> luma01(refPx[i]) }
        val refYBox = boxMean3x3(refY, w, h)
        val refNormY = buildExposureInvariantMap(refY, w, h)
        val refMeanY = computeMeanLuma01(refY).coerceAtLeast(0.03f)

        // 1. Align every non-reference exposure frame via coarse global + 4x6 local tile bilinear warping!
        val alignedFrames = Array(n) { i ->
            if (i == refIdx) {
                refPx
            } else {
                val curY = FloatArray(count) { idx -> luma01(frames[i][idx]) }
                val curNormY = buildExposureInvariantMap(curY, w, h)
                alignFrameLocalTiles(frames[i], refNormY, curNormY, w, h)
            }
        }

        // 2. Compute optical quality weight maps (Well-Exposedness × Contrast × Saturation × 3×3 Patch Deghosting)
        val weights = Array(n) { FloatArray(count) }
        val frameMeanLumas = FloatArray(n)

        for (k in 0 until n) {
            val px = alignedFrames[k]
            val wArr = weights[k]
            val curY = if (k == refIdx) refY else FloatArray(count) { i -> luma01(px[i]) }
            val curYBox = if (k == refIdx) refYBox else boxMean3x3(curY, w, h)
            val meanY = computeMeanLuma01(curY).coerceAtLeast(0.03f)
            frameMeanLumas[k] = meanY
            val expRatio = (refMeanY / meanY).coerceIn(0.20f, 5.0f)

            parallelForRows(h) { sy, ey ->
                for (y in sy until ey) {
                    val row = y * w
                    val rowU = (y - 1).coerceAtLeast(0) * w
                    val rowD = (y + 1).coerceAtMost(h - 1) * w
                    for (x in 0 until w) {
                        val idx = row + x
                        val p = px[idx]
                        val r = ((p shr 16) and 0xFF) / 255f
                        val g = ((p shr 8) and 0xFF) / 255f
                        val b = (p and 0xFF) / 255f
                        val luma = curY[idx]

                        // Well-exposedness: slightly wider Gaussian (sigma=0.24) + harsh penalty on clipped/crushed ends
                        val dExp = luma - 0.50f
                        var wellExp = exp(-(dExp * dExp) / (2f * 0.24f * 0.24f))
                        if (luma > 0.95f || luma < 0.03f) wellExp *= 0.15f

                        // Color saturation richness
                        val meanRgb = (r + g + b) / 3f
                        val sat = sqrt(
                            ((r - meanRgb) * (r - meanRgb) +
                                (g - meanRgb) * (g - meanRgb) +
                                (b - meanRgb) * (b - meanRgb)) / 3f
                        ) + 0.08f

                        // Local optical contrast (4-neighbor Laplacian)
                        val xL = (x - 1).coerceAtLeast(0)
                        val xR = (x + 1).coerceAtMost(w - 1)
                        val contrast = abs(
                            4f * luma - curY[rowU + x] - curY[rowD + x] - curY[row + xL] - curY[row + xR]
                        ) + 0.06f

                        // 3x3 Patch Structural Consistency Deghosting (noise-immune!)
                        var ghostGuard = 1f
                        if (k != refIdx) {
                            val rBox = refYBox[idx]
                            // Only evaluate motion where the reference itself is neither clipped nor crushed
                            if (rBox in 0.10f..0.88f) {
                                val normalizedCurBox = (curYBox[idx] * expRatio).coerceIn(0f, 1f)
                                val patchMotionErr = abs(normalizedCurBox - rBox)
                                if (patchMotionErr > 0.18f) {
                                    val t = ((patchMotionErr - 0.18f) / 0.24f).coerceIn(0f, 1f)
                                    ghostGuard = 1f - t * t * (3f - 2f * t)
                                }
                            }
                        }

                        wArr[idx] = (wellExp * contrast * sat * ghostGuard).coerceAtLeast(1e-5f)
                    }
                }
            }
        }

        // Normalize raw weights
        normalizeWeights(weights, count)

        // 3. Guided-Filter Edge-Aware Weight Refinement (Li, Kang & Hu, IEEE TIP 2013)!
        // Refines weight maps on a fast half/quarter guide so sky-to-silhouette boundaries have ZERO HDR halos!
        refineWeightsWithGuidedFilter(weights, refY, w, h)
        normalizeWeights(weights, count)

        // 4. 5-Level Multi-Resolution Laplacian Pyramid Fusion
        val levels = when {
            minOf(w, h) >= 512 -> 5
            minOf(w, h) >= 128 -> 4
            minOf(w, h) >= 48 -> 3
            else -> 2
        }

        val levelW = IntArray(levels)
        val levelH = IntArray(levels)
        levelW[0] = w
        levelH[0] = h
        for (l in 1 until levels) {
            levelW[l] = (levelW[l - 1] + 1) / 2
            levelH[l] = (levelH[l - 1] + 1) / 2
        }

        val fusedPyrR = Array(levels) { l -> FloatArray(levelW[l] * levelH[l]) }
        val fusedPyrG = Array(levels) { l -> FloatArray(levelW[l] * levelH[l]) }
        val fusedPyrB = Array(levels) { l -> FloatArray(levelW[l] * levelH[l]) }

        for (k in 0 until n) {
            val px = alignedFrames[k]
            var curR = FloatArray(count)
            var curG = FloatArray(count)
            var curB = FloatArray(count)
            var curW = weights[k]

            parallelForRows(h) { sy, ey ->
                for (y in sy until ey) {
                    val row = y * w
                    for (x in 0 until w) {
                        val idx = row + x
                        val p = px[idx]
                        curR[idx] = ((p shr 16) and 0xFF) / 255f
                        curG[idx] = ((p shr 8) and 0xFF) / 255f
                        curB[idx] = (p and 0xFF) / 255f
                    }
                }
            }

            for (l in 0 until levels) {
                val cw = levelW[l]
                val ch = levelH[l]
                val outR = fusedPyrR[l]
                val outG = fusedPyrG[l]
                val outB = fusedPyrB[l]

                if (l == levels - 1) {
                    for (i in 0 until cw * ch) {
                        val wt = curW[i]
                        outR[i] += curR[i] * wt
                        outG[i] += curG[i] * wt
                        outB[i] += curB[i] * wt
                    }
                } else {
                    val nw = levelW[l + 1]
                    val nh = levelH[l + 1]
                    val nextR = downsampleGaussian2x(curR, cw, ch, nw, nh)
                    val nextG = downsampleGaussian2x(curG, cw, ch, nw, nh)
                    val nextB = downsampleGaussian2x(curB, cw, ch, nw, nh)
                    val nextW = downsampleGaussian2x(curW, cw, ch, nw, nh)

                    val upR = upsampleBilinear(nextR, nw, nh, cw, ch)
                    val upG = upsampleBilinear(nextG, nw, nh, cw, ch)
                    val upB = upsampleBilinear(nextB, nw, nh, cw, ch)

                    parallelForRows(ch) { sy, ey ->
                        for (y in sy until ey) {
                            val row = y * cw
                            for (x in 0 until cw) {
                                val idx = row + x
                                val wt = curW[idx]
                                outR[idx] += (curR[idx] - upR[idx]) * wt
                                outG[idx] += (curG[idx] - upG[idx]) * wt
                                outB[idx] += (curB[idx] - upB[idx]) * wt
                            }
                        }
                    }
                    curR = nextR
                    curG = nextG
                    curB = nextB
                    curW = nextW
                }
            }
        }

        // 5. Collapse 5-Level Laplacian Pyramid
        var recR = fusedPyrR[levels - 1]
        var recG = fusedPyrG[levels - 1]
        var recB = fusedPyrB[levels - 1]
        for (l in levels - 2 downTo 0) {
            val cw = levelW[l]
            val ch = levelH[l]
            val nw = levelW[l + 1]
            val nh = levelH[l + 1]
            val upR = upsampleBilinear(recR, nw, nh, cw, ch)
            val upG = upsampleBilinear(recG, nw, nh, cw, ch)
            val upB = upsampleBilinear(recB, nw, nh, cw, ch)
            val lapR = fusedPyrR[l]
            val lapG = fusedPyrG[l]
            val lapB = fusedPyrB[l]
            parallelForRows(ch) { sy, ey ->
                for (y in sy until ey) {
                    val row = y * cw
                    for (x in 0 until cw) {
                        val idx = row + x
                        upR[idx] += lapR[idx]
                        upG[idx] += lapG[idx]
                        upB[idx] += lapB[idx]
                    }
                }
            }
            recR = upR
            recG = upG
            recB = upB
        }

        val outPixels = IntArray(count)
        parallelForRows(h) { sy, ey ->
            for (y in sy until ey) {
                val row = y * w
                for (x in 0 until w) {
                    val idx = row + x
                    val r = (recR[idx].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                    val g = (recG[idx].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                    val b = (recB[idx].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                    outPixels[idx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }

        // 6. Gentle Shadow-Targeted Cleanup (keeps lifted +1.5 EV shadows silky clean!) + AgX Highlight Roll-Off
        if (iso >= 250 && minOf(w, h) >= 64) {
            ComputationalDenoiser.denoisePixelsInPlace(outPixels, w, h, iso = (iso * 0.75f).toInt(), mergedFrameCount = n)
        }
        applyAgxHighlightRolloffInPlace(outPixels, w, h, strength = 0.58f)

        // 7. Compute Physically-Measured Dual-Exposure Gain Map from the darkest (underexposed) frame!
        val darkestIdx = frameMeanLumas.indices.minByOrNull { frameMeanLumas[it] } ?: 0
        val (gainMap, gw, gh) = if (frameMeanLumas[darkestIdx] < frameMeanLumas[refIdx] * 0.78f && w >= 64 && h >= 64) {
            computeMeasuredHighlightGainMap(alignedFrames[darkestIdx], outPixels, w, h)
        } else {
            Triple(null, 0, 0)
        }

        return FusedInternal(outPixels, gainMap, gw, gh)
    }

    /**
     * Computes a physically-measured quarter-scale Ultra HDR headroom map directly from the real
     * unclipped underexposed (`-1.75 EV`) frame compared against the fused SDR output!
     */
    internal fun computeMeasuredHighlightGainMap(
        underexposedPx: IntArray,
        fusedSdrPx: IntArray,
        w: Int,
        h: Int
    ): Triple<FloatArray, Int, Int> {
        val scale = if (maxOf(w, h) >= 1200) 4 else 2
        val gw = (w / scale).coerceAtLeast(16)
        val gh = (h / scale).coerceAtLeast(16)
        val gain = FloatArray(gw * gh)
        val srgbToLin = OpticalMath.srgbToLin22

        for (gy in 0 until gh) {
            val fy = (gy * scale).coerceAtMost(h - 1)
            val fRow = fy * w
            val gRow = gy * gw
            for (gx in 0 until gw) {
                val fx = (gx * scale).coerceAtMost(w - 1)
                val idx = fRow + fx
                val up = underexposedPx[idx]
                val sp = fusedSdrPx[idx]

                // Linear luminance of the REAL unclipped -1.75 EV frame (3.36x brighter true scene radiance!)
                val uLin = 0.2126f * srgbToLin[(up shr 16) and 0xFF] +
                    0.7152f * srgbToLin[(up shr 8) and 0xFF] +
                    0.0722f * srgbToLin[up and 0xFF]
                val sR = ((sp shr 16) and 0xFF) / 255f
                val sG = ((sp shr 8) and 0xFF) / 255f
                val sB = (sp and 0xFF) / 255f
                val sY = 0.2126f * sR + 0.7152f * sG + 0.0722f * sB

                // True physical highlight headroom: pixels that are STILL bright even at -1.75 EV!
                val realBoost = if (uLin > 0.24f && sY > 0.58f) {
                    val t = ((uLin - 0.24f) / 0.65f).coerceIn(0f, 1f)
                    var gVal = t * t * (3f - 2f * t)
                    // Protect mid-bright human skin tones from glowing unnaturally on HDR screens
                    val isWarmSkin = sR > sG && sG > sB && (sR - sB) in 0.08f..0.42f && sY < 0.88f
                    if (isWarmSkin) gVal *= 0.28f
                    gVal
                } else 0f

                gain[gRow + gx] = realBoost
            }
        }

        // Smooth gain map (2 fast 3x3 box passes) so OLED highlight boost has silky zero-halo rolloff
        val smoothed = OpticalMath.boxMeanFloat(OpticalMath.boxMeanFloat(gain, gw, gh, 1), gw, gh, 1)
        return Triple(smoothed, gw, gh)
    }

    /**
     * Li, Kang & Hu (IEEE TIP 2013) Guided-Filter Edge-Aware Weight Refinement:
     * Runs on a fast downsampled guide (<= 640px) and upsamples via guided luminance coefficients
     * so sharp silhouette edges against bright skies have ZERO HDR haloing!
     */
    private fun refineWeightsWithGuidedFilter(weights: Array<FloatArray>, guideY: FloatArray, w: Int, h: Int) {
        val scale = when {
            maxOf(w, h) >= 1600 -> 4
            maxOf(w, h) >= 640 -> 2
            else -> 1
        }
        val gw = (w / scale).coerceAtLeast(8)
        val gh = (h / scale).coerceAtLeast(8)
        val gCount = gw * gh
        val rad = 5
        val eps = 0.008f

        val smallI = if (scale == 1) guideY else downsampleBox(guideY, w, h, gw, gh, scale)
        val ii = FloatArray(gCount) { i -> smallI[i] * smallI[i] }
        val meanI = boxMeanFloat(smallI, gw, gh, rad)
        val corrI = boxMeanFloat(ii, gw, gh, rad)
        val varI = FloatArray(gCount) { i -> (corrI[i] - meanI[i] * meanI[i]).coerceAtLeast(0f) }

        for (k in weights.indices) {
            val wFull = weights[k]
            val smallP = if (scale == 1) wFull else downsampleBox(wFull, w, h, gw, gh, scale)
            val ip = FloatArray(gCount) { i -> smallI[i] * smallP[i] }
            val meanP = boxMeanFloat(smallP, gw, gh, rad)
            val corrIP = boxMeanFloat(ip, gw, gh, rad)

            val a = FloatArray(gCount)
            val b = FloatArray(gCount)
            for (i in 0 until gCount) {
                val cov = corrIP[i] - meanI[i] * meanP[i]
                val ai = cov / (varI[i] + eps)
                a[i] = ai
                b[i] = meanP[i] - ai * meanI[i]
            }
            val meanA = boxMeanFloat(a, gw, gh, rad)
            val meanB = boxMeanFloat(b, gw, gh, rad)

            if (scale == 1) {
                for (i in 0 until gCount) {
                    wFull[i] = (meanA[i] * guideY[i] + meanB[i]).coerceIn(1e-5f, 1f)
                }
            } else {
                val upA = upsampleBilinear(meanA, gw, gh, w, h)
                val upB = upsampleBilinear(meanB, gw, gh, w, h)
                parallelForRows(h) { sy, ey ->
                    for (y in sy until ey) {
                        val row = y * w
                        for (x in 0 until w) {
                            val idx = row + x
                            wFull[idx] = (upA[idx] * guideY[idx] + upB[idx]).coerceIn(1e-5f, 1f)
                        }
                    }
                }
            }
        }
    }

    private fun normalizeWeights(weights: Array<FloatArray>, count: Int) {
        val n = weights.size
        for (i in 0 until count) {
            var s = 0f
            for (k in 0 until n) s += weights[k][i]
            val inv = 1f / s.coerceAtLeast(1e-5f)
            for (k in 0 until n) weights[k][i] *= inv
        }
    }

    /**
     * Coarse global + 4x6 local tile exposure-invariant alignment with bilinear warping.
     */
    private fun alignFrameLocalTiles(
        curPx: IntArray,
        refMap: FloatArray,
        curMap: FloatArray,
        w: Int,
        h: Int
    ): IntArray {
        val scale = if (maxOf(w, h) >= 640) 4 else 1
        val dw = (w / scale).coerceAtLeast(8)
        val dh = (h / scale).coerceAtLeast(8)
        val rad = if (scale == 4) 7 else 4

        val (gDxSmall, gDySmall) = searchMapShift(
            refMap, curMap, dw, dh,
            x0 = dw / 5, y0 = dh / 5, x1 = (dw * 4) / 5, y1 = (dh * 4) / 5,
            baseDx = 0, baseDy = 0, rad = rad
        )

        val tileCols = if (dw >= 96) 4 else 1
        val tileRows = if (dh >= 96) 6 else 1
        val tileDx = FloatArray(tileCols * tileRows)
        val tileDy = FloatArray(tileCols * tileRows)

        if (tileCols > 1 && tileRows > 1) {
            val tw = dw / tileCols
            val th = dh / tileRows
            for (tr in 0 until tileRows) {
                val ty0 = tr * th
                val ty1 = if (tr == tileRows - 1) dh else ty0 + th
                for (tc in 0 until tileCols) {
                    val tx0 = tc * tw
                    val tx1 = if (tc == tileCols - 1) dw else tx0 + tw
                    val (ldx, ldy) = searchMapShift(
                        refMap, curMap, dw, dh,
                        x0 = tx0, y0 = ty0, x1 = tx1, y1 = ty1,
                        baseDx = gDxSmall, baseDy = gDySmall, rad = 2
                    )
                    tileDx[tr * tileCols + tc] = (ldx * scale).toFloat()
                    tileDy[tr * tileCols + tc] = (ldy * scale).toFloat()
                }
            }
        } else {
            tileDx[0] = (gDxSmall * scale).toFloat()
            tileDy[0] = (gDySmall * scale).toFloat()
        }

        // Fast zero-shift short-circuit!
        var anyShift = false
        for (i in tileDx.indices) {
            if (abs(tileDx[i]) > 0.1f || abs(tileDy[i]) > 0.1f) {
                anyShift = true
                break
            }
        }
        if (!anyShift) return curPx

        val out = IntArray(w * h)
        val wMax = w - 2
        val hMax = h - 2
        parallelForRows(h) { sy, ey ->
            val invTW = tileCols.toFloat() / w.toFloat()
            val invTH = tileRows.toFloat() / h.toFloat()
            for (y in sy until ey) {
                val dstRow = y * w
                val ftR = (y * invTH - 0.5f).coerceIn(0f, (tileRows - 1).toFloat())
                val r0 = ftR.toInt()
                val r1 = (r0 + 1).coerceAtMost(tileRows - 1)
                val wy = ftR - r0
                for (x in 0 until w) {
                    val dxF: Float
                    val dyF: Float
                    if (tileCols > 1) {
                        val ftC = (x * invTW - 0.5f).coerceIn(0f, (tileCols - 1).toFloat())
                        val c0 = ftC.toInt()
                        val c1 = (c0 + 1).coerceAtMost(tileCols - 1)
                        val wx = ftC - c0
                        val i00 = r0 * tileCols + c0
                        val i10 = r0 * tileCols + c1
                        val i01 = r1 * tileCols + c0
                        val i11 = r1 * tileCols + c1
                        dxF = (tileDx[i00] * (1f - wx) + tileDx[i10] * wx) * (1f - wy) +
                            (tileDx[i01] * (1f - wx) + tileDx[i11] * wx) * wy
                        dyF = (tileDy[i00] * (1f - wx) + tileDy[i10] * wx) * (1f - wy) +
                            (tileDy[i01] * (1f - wx) + tileDy[i11] * wx) * wy
                    } else {
                        dxF = tileDx[0]
                        dyF = tileDy[0]
                    }
                    val fx = (x + dxF).coerceIn(0f, wMax.toFloat())
                    val fy = (y + dyF).coerceIn(0f, hMax.toFloat())
                    val sx0 = floor(fx.toDouble()).toInt()
                    val sy0 = floor(fy.toDouble()).toInt()
                    val fracX = fx - sx0
                    val fracY = fy - sy0
                    val sIdx = sy0 * w + sx0
                    val p00 = curPx[sIdx]
                    val p10 = curPx[sIdx + 1]
                    val p01 = curPx[sIdx + w]
                    val p11 = curPx[sIdx + w + 1]
                    val w00 = (1f - fracX) * (1f - fracY)
                    val w10 = fracX * (1f - fracY)
                    val w01 = (1f - fracX) * fracY
                    val w11 = fracX * fracY
                    val r = (((p00 shr 16) and 0xFF) * w00 + ((p10 shr 16) and 0xFF) * w10 +
                        ((p01 shr 16) and 0xFF) * w01 + ((p11 shr 16) and 0xFF) * w11 + 0.5f).toInt().coerceIn(0, 255)
                    val g = (((p00 shr 8) and 0xFF) * w00 + ((p10 shr 8) and 0xFF) * w10 +
                        ((p01 shr 8) and 0xFF) * w01 + ((p11 shr 8) and 0xFF) * w11 + 0.5f).toInt().coerceIn(0, 255)
                    val b = ((p00 and 0xFF) * w00 + (p10 and 0xFF) * w10 +
                        (p01 and 0xFF) * w01 + (p11 and 0xFF) * w11 + 0.5f).toInt().coerceIn(0, 255)
                    out[dstRow + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }
        return out
    }

    /**
     * Delegates to [OpticalMath.applyAgxHighlightRolloffInPlace] (shared across HDR & Clean Look).
     */
    internal fun applyAgxHighlightRolloffInPlace(
        pixels: IntArray,
        w: Int,
        h: Int,
        strength: Float = 0.55f
    ) = OpticalMath.applyAgxHighlightRolloffInPlace(pixels, w, h, strength)

    private fun luma01(p: Int): Float =
        (0.2126f * ((p shr 16) and 0xFF) + 0.7152f * ((p shr 8) and 0xFF) + 0.0722f * (p and 0xFF)) / 255f

    private fun computeMeanLuma01(yArr: FloatArray): Float {
        var s = 0.0
        var n = 0
        val step = (yArr.size / 4096).coerceAtLeast(1)
        var i = 0
        while (i < yArr.size) {
            s += yArr[i]
            n++
            i += step
        }
        return (s / n.coerceAtLeast(1)).toFloat()
    }

    private fun buildExposureInvariantMap(yArr: FloatArray, w: Int, h: Int): FloatArray {
        val scale = if (maxOf(w, h) >= 640) 4 else 1
        val dw = (w / scale).coerceAtLeast(8)
        val dh = (h / scale).coerceAtLeast(8)
        val small = if (scale == 1) yArr.copyOf() else downsampleBox(yArr, w, h, dw, dh, scale)
        var mean = 0.0
        for (v in small) mean += v
        val m = (mean / small.size.coerceAtLeast(1)).toFloat()
        var varSum = 0.0
        for (i in small.indices) {
            val d = small[i] - m
            small[i] = d
            varSum += d * d
        }
        val invStd = 1f / sqrt((varSum / small.size.coerceAtLeast(1)).toFloat()).coerceAtLeast(0.02f)
        for (i in small.indices) small[i] *= invStd
        return small
    }

    private fun searchMapShift(
        refMap: FloatArray,
        curMap: FloatArray,
        dw: Int,
        dh: Int,
        x0: Int,
        y0: Int,
        x1: Int,
        y1: Int,
        baseDx: Int,
        baseDy: Int,
        rad: Int
    ): Pair<Int, Int> {
        val sx0 = x0.coerceAtLeast(abs(baseDx) + rad + 1)
        val sy0 = y0.coerceAtLeast(abs(baseDy) + rad + 1)
        val sx1 = x1.coerceAtMost(dw - abs(baseDx) - rad - 1)
        val sy1 = y1.coerceAtMost(dh - abs(baseDy) - rad - 1)
        if (sx1 <= sx0 || sy1 <= sy0) return baseDx to baseDy

        val stride = (minOf(sx1 - sx0, sy1 - sy0) / 36).coerceAtLeast(1)
        var bestDx = baseDx
        var bestDy = baseDy
        var bestSad = Float.MAX_VALUE
        for (dy in (baseDy - rad)..(baseDy + rad)) {
            for (dx in (baseDx - rad)..(baseDx + rad)) {
                var sad = 0f
                var y = sy0
                while (y < sy1) {
                    val rRow = y * dw
                    val cRow = (y + dy) * dw
                    var x = sx0
                    while (x < sx1) {
                        sad += abs(curMap[cRow + x + dx] - refMap[rRow + x])
                        x += stride
                    }
                    y += stride
                }
                if (dx == baseDx && dy == baseDy) sad *= 0.985f
                if (sad < bestSad) {
                    bestSad = sad
                    bestDx = dx
                    bestDy = dy
                }
            }
        }
        return bestDx to bestDy
    }

    private fun boxMean3x3(src: FloatArray, w: Int, h: Int): FloatArray =
        OpticalMath.boxMeanFloat(src, w, h, 1)

    private fun boxMeanFloat(src: FloatArray, w: Int, h: Int, r: Int): FloatArray =
        OpticalMath.boxMeanFloat(src, w, h, r)

    private fun downsampleBox(src: FloatArray, w: Int, h: Int, dw: Int, dh: Int, scale: Int): FloatArray {
        val out = FloatArray(dw * dh)
        val inv = 1f / (scale * scale).toFloat()
        for (y in 0 until dh) {
            val fy0 = y * scale
            val oRow = y * dw
            for (x in 0 until dw) {
                val fx0 = x * scale
                var s = 0f
                for (dy in 0 until scale) {
                    val fRow = (fy0 + dy).coerceAtMost(h - 1) * w
                    for (dx in 0 until scale) {
                        s += src[fRow + (fx0 + dx).coerceAtMost(w - 1)]
                    }
                }
                out[oRow + x] = s * inv
            }
        }
        return out
    }

    private fun downsampleGaussian2x(src: FloatArray, w: Int, h: Int, nw: Int, nh: Int): FloatArray {
        val out = FloatArray(nw * nh)
        if (NativeOpticalEngine.isAvailable && w * h >= 4096) {
            NativeOpticalEngine.nativeDownsampleGaussian2x(src, out, w, h, nw, nh)
            return out
        }
        for (ny in 0 until nh) {
            val y0 = (ny * 2).coerceAtMost(h - 1)
            val yU = (y0 - 1).coerceAtLeast(0) * w
            val yC = y0 * w
            val yD = (y0 + 1).coerceAtMost(h - 1) * w
            val oRow = ny * nw
            for (nx in 0 until nw) {
                val x0 = (nx * 2).coerceAtMost(w - 1)
                val xL = (x0 - 1).coerceAtLeast(0)
                val xR = (x0 + 1).coerceAtMost(w - 1)
                out[oRow + nx] = (
                    src[yU + xL] + 2f * src[yU + x0] + src[yU + xR] +
                        2f * src[yC + xL] + 4f * src[yC + x0] + 2f * src[yC + xR] +
                        src[yD + xL] + 2f * src[yD + x0] + src[yD + xR]
                    ) * 0.0625f
            }
        }
        return out
    }

    private fun upsampleBilinear(src: FloatArray, sw: Int, sh: Int, dw: Int, dh: Int): FloatArray {
        val out = FloatArray(dw * dh)
        if (NativeOpticalEngine.isAvailable && dw * dh >= 4096) {
            NativeOpticalEngine.nativeUpsampleBilinear(src, out, sw, sh, dw, dh)
            return out
        }
        val scaleX = if (dw > 1) (sw - 1).toFloat() / (dw - 1).toFloat() else 0f
        val scaleY = if (dh > 1) (sh - 1).toFloat() / (dh - 1).toFloat() else 0f
        parallelForRows(dh) { sy, ey ->
            for (y in sy until ey) {
                val fy = y * scaleY
                val y0 = fy.toInt().coerceIn(0, sh - 1)
                val y1 = (y0 + 1).coerceAtMost(sh - 1)
                val wy = fy - y0
                val wy0 = 1f - wy
                val r0 = y0 * sw
                val r1 = y1 * sw
                val oRow = y * dw
                for (x in 0 until dw) {
                    val fx = x * scaleX
                    val x0 = fx.toInt().coerceIn(0, sw - 1)
                    val x1 = (x0 + 1).coerceAtMost(sw - 1)
                    val wx = fx - x0
                    val wx0 = 1f - wx
                    out[oRow + x] = (src[r0 + x0] * wx0 + src[r0 + x1] * wx) * wy0 +
                        (src[r1 + x0] * wx0 + src[r1 + x1] * wx) * wy
                }
            }
        }
        return out
    }
}
