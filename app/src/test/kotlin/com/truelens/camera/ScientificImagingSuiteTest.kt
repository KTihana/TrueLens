package com.truelens.camera

import com.truelens.camera.grading.ComputationalDenoiser
import com.truelens.camera.grading.OpticalHdrEngine
import com.truelens.camera.modes.PortraitBokehEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ScientificImagingSuiteTest {

    private fun packRgb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)

    private fun luma(p: Int): Double =
        0.2126 * ((p shr 16) and 0xFF) + 0.7152 * ((p shr 8) and 0xFF) + 0.0722 * (p and 0xFF)

    @Test
    fun mertensOpticalHdrRecoversBothBlownHighlightsAndCrushedShadows() {
        val w = 128
        val h = 128

        // Frame 0 (-1.5 EV): sky has rich blue gradient (80, 140, 220), shadows crushed near 8
        val under = IntArray(w * h) { idx ->
            val y = idx / w
            if (y < h / 2) packRgb(70, 135, 220) else packRgb(8, 10, 12)
        }
        // Frame 1 (0 EV): sky blown out to 252, midtones ok, shadows dim (30)
        val normal = IntArray(w * h) { idx ->
            val y = idx / w
            if (y < h / 2) packRgb(252, 252, 252) else packRgb(30, 34, 38)
        }
        // Frame 2 (+1.0 EV): sky clipped to 255, shadows richly exposed (115, 125, 135)
        val over = IntArray(w * h) { idx ->
            val y = idx / w
            if (y < h / 2) packRgb(255, 255, 255) else packRgb(115, 125, 135)
        }

        val fused = OpticalHdrEngine.fuseAlignedBracketPixels(
            w = w,
            h = h,
            frames = listOf(under, normal, over),
            refIndex = 1
        )

        val skyPx = fused[(h / 4) * w + (w / 2)]
        val skyR = (skyPx shr 16) and 0xFF
        val skyB = skyPx and 0xFF
        val shadowPx = fused[(h * 3 / 4) * w + (w / 2)]
        val shadowLuma = luma(shadowPx)

        // Sky must recover genuine blue color (B > R) instead of blown-out flat white!
        assertTrue("Expected HDR sky to recover blue channel (R=$skyR, B=$skyB)", skyB > skyR + 25)
        assertTrue("Expected HDR sky not to clip flat white (luma=${luma(skyPx)})", luma(skyPx) < 225.0)
        // Shadows must be lifted well above crushed normal exposure (33)!
        assertTrue("Expected HDR shadows to lift richly above 33 (got $shadowLuma)", shadowLuma > 65.0)
    }

    @Test
    fun agxHighlightRolloffPreservesHueAndLeavesShadowsUntouched() {
        val w = 32
        val h = 32
        val shadow = packRgb(40, 45, 50)
        val sunset = packRgb(255, 165, 60)
        val sky = packRgb(95, 195, 255)

        val px = IntArray(w * h) { i ->
            when (i % 3) {
                0 -> shadow
                1 -> sunset
                else -> sky
            }
        }

        OpticalHdrEngine.applyAgxHighlightRolloffInPlace(px, w, h, strength = 0.65f)

        // Shadows MUST be 100% untouched
        assertEquals("Shadows below rolloff knee must remain untouched", shadow, px[0])

        // Sunset orange must preserve R > G > B hue order without twisting yellow
        val sOut = px[1]
        val sr = (sOut shr 16) and 0xFF
        val sg = (sOut shr 8) and 0xFF
        val sb = sOut and 0xFF
        assertTrue("Sunset hue order R > G > B must hold ($sr, $sg, $sb)", sr > sg && sg > sb)

        // Sky blue must preserve B > G > R hue order without twisting cyan
        val bOut = px[2]
        val br = (bOut shr 16) and 0xFF
        val bg = (bOut shr 8) and 0xFF
        val bb = bOut and 0xFF
        assertTrue("Sky hue order B > G > R must hold ($br, $bg, $bb)", bb > bg && bg > br)
    }

    @Test
    fun linearOpticalDiscBokehBloomsSpecularOrbAndPreventsForegroundBleed() {
        val w = 64
        val h = 64
        val bgDark = packRgb(14, 16, 22)
        val src = IntArray(w * h) { bgDark }

        // Place a small 3x3 bright specular streetlight at (32, 32)
        for (y in 31..33) {
            for (x in 31..33) {
                src[y * w + x] = packRgb(255, 240, 200)
            }
        }
        // Place a bright foreground jacket on the left edge (x < 16) with fgMask = 1.0
        val fgMask = FloatArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until 16) {
                src[y * w + x] = packRgb(245, 245, 245)
                fgMask[y * w + x] = 1.0f
            }
        }

        val bokeh = PortraitBokehEngine.renderLinearOpticalDiscBokeh(
            srcPx = src,
            fgMask = fgMask,
            w = w,
            h = h,
            discRadius = 6
        )

        // Specular orb at offset +3px from center must bloom visibly brighter than dark background!
        val orbLuma = luma(bokeh[32 * w + 35])
        assertTrue("Linear-light optical bokeh must bloom specular lights into bright discs (orbLuma=$orbLuma)", orbLuma > 55.0)

        // Background pixel 2px right of foreground jacket (x = 18) must NOT get washed out by foreground bleed!
        val nearFgBgLuma = luma(bokeh[10 * w + 18])
        assertTrue("Foreground bleed guard must keep nearby background dark (got $nearFgBgLuma)", nearFgBgLuma < 85.0)
    }

    @Test
    fun guidedFilterRefinesCoarsePortraitMaskOntoLuminanceEdge() {
        val w = 64
        val h = 64
        // Sharp vertical luminance edge at x = 32 (bright subject left, dark background right)
        val guidePx = IntArray(w * h) { idx ->
            val x = idx % w
            if (x < 32) packRgb(210, 200, 195) else packRgb(25, 28, 32)
        }
        // Deliberately coarse/sloppy mask that spills 3 pixels past x = 32
        val sloppyMask = FloatArray(w * h) { idx ->
            val x = idx % w
            when {
                x < 30 -> 1f
                x < 36 -> 0.5f
                else -> 0f
            }
        }

        val refined = PortraitBokehEngine.refineMaskGuidedFilter(guidePx, sloppyMask, w, h, radius = 5, eps = 0.005f)
        val insideSubject = refined[32 * w + 31]
        val outsideBackground = refined[32 * w + 33]

        // Sloppy input mask had 0.00 separation across x=31..33 (both 0.50); Guided Filter snaps sharply onto luminance edge!
        assertTrue(
            "Guided filter must snap mask tightly onto sharp luminance boundary (in=$insideSubject, out=$outsideBackground)",
            insideSubject - outsideBackground > 0.38f
        )
    }

    @Test
    fun gyroWeightedLuckyBurstRejectsShakenSecondaryFrame() {
        val w = 96
        val h = 96
        // Crisp vertical edge reference
        val ref = IntArray(w * h) { idx ->
            if ((idx % w) < 48) packRgb(30, 30, 30) else packRgb(220, 220, 220)
        }
        // Severely blurred/washed secondary frame (simulating hand-shake blur)
        val shaken = IntArray(w * h) { packRgb(125, 125, 125) }

        val merged = ComputationalDenoiser.mergeBurstPixels(
            w = w,
            h = h,
            refPixels = ref,
            secondaryCount = 1,
            iso = 400,
            secondaryShakeScores = floatArrayOf(4.5f),
            loadSecondaryInto = { _, dst ->
                System.arraycopy(shaken, 0, dst, 0, w * h)
                true
            }
        )

        val edgeContrast = abs(luma(merged[48 * w + 50]) - luma(merged[48 * w + 46]))
        assertTrue(
            "Shaken frame must not wash out crisp reference edge (edgeContrast=$edgeContrast)",
            edgeContrast > 160.0
        )
    }

    @Test
    fun measuredDualExposureGainMapDetectsRealUnclippedHighlightsAndProtectsShadows() {
        val w = 128
        val h = 128
        // Underexposed (-1.75 EV) frame: bright sun disc in top-left (235, 230, 220), dark shadow bottom-right (12, 14, 16)
        val under = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            if (x < 64 && y < 64) packRgb(235, 230, 220) else packRgb(12, 14, 16)
        }
        // Fused SDR output: bright top-left (245, 240, 232), lifted shadow bottom-right (70, 72, 76)
        val sdr = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            if (x < 64 && y < 64) packRgb(245, 240, 232) else packRgb(70, 72, 76)
        }

        val (gain, gw, gh) = OpticalHdrEngine.computeMeasuredHighlightGainMap(under, sdr, w, h)
        val sunGain = gain[(gh / 4) * gw + (gw / 4)]
        val shadowGain = gain[(gh * 3 / 4) * gw + (gw * 3 / 4)]

        assertTrue("Real unclipped -1.75 EV sun must yield strong HDR gain (> 0.65, got $sunGain)", sunGain > 0.65f)
        assertTrue("Shadows must receive zero HDR highlight boost (got $shadowGain)", shadowGain < 0.02f)
    }

    @Test
    fun liveTranslationTargetLanguageCatalogIsValid() {
        val langs = com.truelens.camera.modes.LiveTranslationEngine.TARGET_LANGUAGES
        assertTrue("Must offer at least 12 built-in target languages", langs.size >= 12)
        assertTrue("English must be present", langs.any { it.code == "en" })
        assertTrue("Croatian must be present", langs.any { it.code == "hr" })
        assertEquals("DE", com.truelens.camera.modes.LiveTranslationEngine.languageShortLabel("de"))
    }

    @Test
    fun aspectRatioCropBoundsMatchExactPortraitLandscapeAndXpanGeometry() {
        // Portrait 3000x4000 (3:4) cropped to 16:9 portrait (9/16 = 0.5625)
        val p169 = com.truelens.camera.grading.OpticalMath.computeAspectCropBounds(3000, 4000, 9f / 16f)!!
        assertEquals(2250, p169.width)
        assertEquals(4000, p169.height)
        assertEquals(375, p169.left)
        assertEquals(0, p169.top)

        // Landscape 4000x3000 (4:3) adapts 16:9 mask to landscape 16:9 (4000x2250)
        val l169 = com.truelens.camera.grading.OpticalMath.computeAspectCropBounds(4000, 3000, 9f / 16f)!!
        assertEquals(4000, l169.width)
        assertEquals(2250, l169.height)

        // XPAN (65:24) stays wide panoramic even on portrait 3000x4000
        val xpan = com.truelens.camera.grading.OpticalMath.computeAspectCropBounds(3000, 4000, 65f / 24f)!!
        assertEquals(3000, xpan.width)
        assertTrue("XPAN height should be ~1108 (got ${xpan.height})", xpan.height in 1105..1111)

        // FULL returns null (no crop)
        assertEquals(null, com.truelens.camera.grading.OpticalMath.computeAspectCropBounds(3000, 4000, null))
    }

    @Test
    fun postHdrModeCleansNoiseWithoutDoubleFlatteningHighlights() {
        val w = 96
        val h = 96
        val pixels = IntArray(w * h) { idx ->
            val x = idx % w
            if (x < w / 2) packRgb(245, 240, 230) else packRgb(40, 42, 44)
        }
        ComputationalDenoiser.denoisePixelsInPlace(
            pixels = pixels,
            w = w,
            h = h,
            iso = 400,
            mergedFrameCount = 3,
            postHdrMode = true
        )
        val brightSample = pixels[(h / 2) * w + (w / 4)]
        val r = (brightSample shr 16) and 0xFF
        assertTrue("Post-HDR polish must preserve bright highlights cleanly (got R=$r)", r >= 240)
    }

    @Test
    fun deviceOrientationSnappingAndCaptureOrientationWorkForPortraitAndLandscape() {
        // Hysteresis prevents jitter near 45° boundary (50° stays at 0°; 75° snaps to 90°)
        assertEquals(0, com.truelens.camera.camera.TrueLensCameraEngine.snapDeviceOrientationDegrees(50, 0))
        assertEquals(90, com.truelens.camera.camera.TrueLensCameraEngine.snapDeviceOrientationDegrees(75, 0))
        assertEquals(270, com.truelens.camera.camera.TrueLensCameraEngine.snapDeviceOrientationDegrees(285, 0))

        // Standard rear lens (sensorOrientation = 90): portrait -> 90, standard landscape (270) -> 0, right landscape (90) -> 180
        assertEquals(90, com.truelens.camera.camera.TrueLensCameraEngine.computeCaptureOrientation(90, 0, isFront = false))
        assertEquals(0, com.truelens.camera.camera.TrueLensCameraEngine.computeCaptureOrientation(90, 270, isFront = false))
        assertEquals(180, com.truelens.camera.camera.TrueLensCameraEngine.computeCaptureOrientation(90, 90, isFront = false))
        assertEquals(270, com.truelens.camera.camera.TrueLensCameraEngine.computeCaptureOrientation(90, 180, isFront = false))

        // Standard front lens (sensorOrientation = 270): portrait -> 270, landscape (270) -> 0, landscape (90) -> 180
        assertEquals(270, com.truelens.camera.camera.TrueLensCameraEngine.computeCaptureOrientation(270, 0, isFront = true))
        assertEquals(0, com.truelens.camera.camera.TrueLensCameraEngine.computeCaptureOrientation(270, 270, isFront = true))
        assertEquals(180, com.truelens.camera.camera.TrueLensCameraEngine.computeCaptureOrientation(270, 90, isFront = true))
    }

    @Test
    fun zoomAwareTapToFocusProjectsInsideZoomedSensorCrop() {
        // 4000x3000 active array at 2.0x zoom -> visible sensor crop is [1000..3000] x [750..2250]
        // Tapping top-left (0.0, 0.0) at 2.0x zoom must land at (1000, 750), NOT (0, 0)!
        val topLeft2x = com.truelens.camera.camera.TrueLensCameraEngine.computeZoomedMeteringBounds(
            activeW = 4000,
            activeH = 3000,
            zoomRatio = 2.0f,
            sensorNormX = 0.0f,
            sensorNormY = 0.0f
        )
        assertEquals(1000, topLeft2x.left)
        assertEquals(750, topLeft2x.top)

        // Tapping center (0.5, 0.5) at 4.0x zoom stays centered at (2000, 1500) with tighter 4x-scaled metering box
        val center4x = com.truelens.camera.camera.TrueLensCameraEngine.computeZoomedMeteringBounds(
            activeW = 4000,
            activeH = 3000,
            zoomRatio = 4.0f,
            sensorNormX = 0.5f,
            sensorNormY = 0.5f
        )
        val cx = center4x.left + center4x.width / 2
        val cy = center4x.top + center4x.height / 2
        assertTrue("Center X should be ~2000 (got $cx)", kotlin.math.abs(cx - 2000) <= 2)
        assertTrue("Center Y should be ~1500 (got $cy)", kotlin.math.abs(cy - 1500) <= 2)
        assertTrue("4x zoomed metering width should be ~160 (got ${center4x.width})", center4x.width in 150..170)
    }

    @Test
    fun darkroomSquareCropProducesExactCenteredSquare() {
        val sq = com.truelens.camera.grading.OpticalMath.computeAspectCropBounds(
            3000,
            4000,
            com.truelens.camera.camera.DarkroomCropRatio.SQUARE_1_1.widthOverHeight
        )!!
        assertEquals(3000, sq.width)
        assertEquals(3000, sq.height)
        assertEquals(0, sq.left)
        assertEquals(500, sq.top)
    }

    @Test
    fun binnedJpegSelectorPicks12MpBinnedOver50MpUnbinned() {
        val sizes = listOf(
            8160 to 6120, // 50MP unbinned (would hurt SNR & risk OOM!)
            4080 to 3060, // 12.5MP 4-in-1 pixel-binned 4:3
            3840 to 2160, // 8.3MP 16:9
            1920 to 1080
        )
        val (w, h) = com.truelens.camera.camera.TrueLensCameraEngine.chooseOptimalBinnedDims(sizes)
        assertEquals(4080, w)
        assertEquals(3060, h)
    }

    @Test
    fun gpuVideoCenterCropFills1080x1920WithoutLetterboxBars() {
        // Standard 4:3 camera buffer (1440x1080, sensorOrientation=90 -> upright 1080x1440, ratio 0.75)
        // rendered into 1080x1920 portrait video (ratio 0.5625) -> scaleX = 0.75 / 0.5625 = 1.333, scaleY = 1.0
        val scale = com.truelens.camera.gl.AspectRatioMath.computeCenterCropScale(
            bufferWidth = 1440,
            bufferHeight = 1080,
            sensorOrientationDeg = 90,
            targetWidth = 1080,
            targetHeight = 1920
        )
        assertTrue("scaleX must expand cleanly to ~1.333 (got ${scale.scaleX})", kotlin.math.abs(scale.scaleX - 1.3333f) < 0.01f)
        assertEquals(1.0f, scale.scaleY, 0.001f)
    }

    @Test
    fun effectiveIsoIncludesPostRawSensitivityBoost() {
        assertEquals(800, com.truelens.camera.camera.TrueLensCameraEngine.computeEffectiveIso(200, 400))
        assertEquals(400, com.truelens.camera.camera.TrueLensCameraEngine.computeEffectiveIso(400, 100))
        assertEquals(320, com.truelens.camera.camera.TrueLensCameraEngine.computeEffectiveIso(320, null))
        assertEquals(250, com.truelens.camera.camera.TrueLensCameraEngine.computeEffectiveIso(250, 50))
    }

    @Test
    fun defaultEnhanceModeIsCleanWithZeroAiBypass() {
        val defaults = com.truelens.camera.camera.ManualSettings()
        assertEquals(com.truelens.camera.camera.EnhanceMode.CLEAN, defaults.enhanceMode)
        assertTrue(defaults.zeroAiBypass)
    }

    @Test
    fun subtleSkinContourIsNotDarkenedByDenoiserPsf() {
        val w = 96
        val h = 96
        val pixels = IntArray(w * h)
        val rng = java.util.Random(42L)
        for (y in 0 until h) {
            for (x in 0 until w) {
                // Smooth warm skin tone (~170, 132, 118) with a subtle +12 luma diagonal scar contour
                val distToLine = kotlin.math.abs((x - y).toFloat())
                val scarBump = if (distToLine <= 1.5f) 12 else 0
                val nR = (rng.nextGaussian() * 14.0).toInt()
                val nG = (rng.nextGaussian() * 12.0).toInt()
                val nB = (rng.nextGaussian() * 16.0).toInt()
                val r = (170 + scarBump + nR).coerceIn(0, 255)
                val g = (132 + scarBump + nG).coerceIn(0, 255)
                val b = (118 + scarBump + nB).coerceIn(0, 255)
                pixels[y * w + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        fun measureFlatStd(arr: IntArray): Double {
            var sum = 0.0
            var sq = 0.0
            var n = 0
            for (y in 12 until 44) {
                for (x in 52 until 84) {
                    val c = arr[y * w + x]
                    val yv = 0.2126 * ((c shr 16) and 0xFF) + 0.7152 * ((c shr 8) and 0xFF) + 0.0722 * (c and 0xFF)
                    sum += yv; sq += yv * yv; n++
                }
            }
            val mean = sum / n
            return kotlin.math.sqrt((sq / n - mean * mean).coerceAtLeast(0.0))
        }
        val beforeStd = measureFlatStd(pixels)
        com.truelens.camera.grading.ComputationalDenoiser.denoisePixelsInPlace(
            pixels = pixels,
            w = w,
            h = h,
            iso = 1600,
            mergedFrameCount = 1
        )
        val afterStd = measureFlatStd(pixels)
        assertTrue(
            "High-ISO grain std must drop strongly (before=$beforeStd, after=$afterStd)",
            afterStd < beforeStd * 0.45
        )
        // Verify NO artificial dark hair-like crease is carved next to the subtle scar ridge!
        var flankSum = 0.0
        var flankCount = 0
        var minScarAreaLuma = 255.0
        for (y in 20 until 76) {
            for (dx in intArrayOf(-2, 2)) {
                val x = (y + dx).coerceIn(4, w - 5)
                val c = pixels[y * w + x]
                val yv = 0.2126 * ((c shr 16) and 0xFF) + 0.7152 * ((c shr 8) and 0xFF) + 0.0722 * (c and 0xFF)
                flankSum += yv
                flankCount++
                if (yv < minScarAreaLuma) minScarAreaLuma = yv
            }
        }
        val flankMean = flankSum / flankCount
        assertTrue(
            "Subtle scar flank must never develop a dark sharpening halo (flankMean=$flankMean, minLuma=$minScarAreaLuma)",
            flankMean >= 136.0 && minScarAreaLuma > 115.0
        )
    }
}
