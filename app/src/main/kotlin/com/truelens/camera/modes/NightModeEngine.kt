package com.truelens.camera.modes

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.truelens.camera.camera.MediaStorePhotoSaver
import com.truelens.camera.grading.BitmapGrader
import com.truelens.camera.grading.ComputationalDenoiser
import com.truelens.camera.grading.CubeLut
import com.truelens.camera.grading.DateStampStyle
import com.truelens.camera.grading.LightroomGrade
import com.truelens.camera.grading.OpticalMath
import com.truelens.camera.grading.PhotoFrameRenderer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Pure Optical Multi-Frame Night Mode Stacking Engine (Zero-AI).
 *
 * Powered by [ComputationalDenoiser]'s sub-pixel coarse-to-fine + local-tile alignment,
 * patch-Wiener motion-rejecting temporal merge, and multi-scale wavelet denoiser — eliminating
 * handheld micro-shake blur while lifting deep night shadows cleanly with AgX highlight protection.
 */
object NightModeEngine {

    suspend fun stackAndSave(
        context: Context,
        frames: List<Bitmap>,
        grade: LightroomGrade,
        lut: CubeLut? = null,
        dateStampStyle: DateStampStyle = DateStampStyle.OFF
    ): Uri? = withContext(Dispatchers.Default) {
        if (frames.isEmpty()) return@withContext null

        val stacked = stackFramesOptical(frames) ?: return@withContext null
        val graded = if (!grade.isNeutral || lut != null) {
            BitmapGrader.applyGrade(stacked, grade, lut).also {
                if (it !== stacked) stacked.recycle()
            }
        } else stacked

        val stamped = if (dateStampStyle != DateStampStyle.OFF) {
            PhotoFrameRenderer.applyDateStamp(graded, dateStampStyle).also {
                if (it !== graded) graded.recycle()
            }
        } else graded

        val uri = withContext(Dispatchers.IO) {
            MediaStorePhotoSaver.saveBitmap(
                context = context,
                bitmap = stamped,
                prefix = "TrueLens_Night",
                quality = 96,
                enableUltraHdr = true,
                maxHdrBoost = 2.6f,
                exif = MediaStorePhotoSaver.ExifTelemetry(
                    softwareTag = "TrueLens Optical Night ${frames.size}x"
                )
            )
        }
        stamped.recycle()
        uri
    }

    internal fun stackFramesOptical(frames: List<Bitmap>): Bitmap? {
        if (frames.isEmpty()) return null

        // 1. Sub-pixel tile-aligned patch-Wiener burst merge + calibrated wavelet denoise!
        val merged = ComputationalDenoiser.processBurstOrSingle(frames, iso = 1200)
            ?: return null

        // 2. Gentle shadow lift (+0.22 EV in deep night shadows) + AgX highlight protection for streetlamps!
        val w = merged.width
        val h = merged.height
        val count = w * h
        val pixels = IntArray(count)
        merged.getPixels(pixels, 0, w, 0, 0, w, h)
        merged.recycle()

        OpticalMath.parallelForRows(h) { sy, ey ->
            for (y in sy until ey) {
                val row = y * w
                for (x in 0 until w) {
                    val idx = row + x
                    val p = pixels[idx]
                    var r = ((p shr 16) and 0xFF) / 255f
                    var g = ((p shr 8) and 0xFF) / 255f
                    var b = (p and 0xFF) / 255f

                    val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
                    val invL = 1f - luma
                    val shadowBoost = 1f + 0.24f * invL * invL
                    r = (r * shadowBoost).coerceIn(0f, 1f)
                    g = (g * shadowBoost).coerceIn(0f, 1f)
                    b = (b * shadowBoost).coerceIn(0f, 1f)

                    pixels[idx] = (0xFF shl 24) or
                        ((r * 255f + 0.5f).toInt().coerceIn(0, 255) shl 16) or
                        ((g * 255f + 0.5f).toInt().coerceIn(0, 255) shl 8) or
                        (b * 255f + 0.5f).toInt().coerceIn(0, 255)
                }
            }
        }
        OpticalMath.applyAgxHighlightRolloffInPlace(pixels, w, h, strength = 0.45f)

        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }
}
