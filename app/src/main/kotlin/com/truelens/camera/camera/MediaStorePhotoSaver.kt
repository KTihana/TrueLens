package com.truelens.camera.camera

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.truelens.camera.grading.OpticalMath
import com.truelens.camera.grading.UltraHdrEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unified MediaStore JPEG Photo Saver for ALL TrueLens camera modes.
 *
 * Replaces 11 duplicated MediaStore/compression boilerplate blocks so every mode (Photo, Optical HDR,
 * Clean Burst, Night, Portrait, Astro, Panorama, Focus Stack, Long Exposure, Double Exposure,
 * Action Pan, Document Scan, Live Key Photo, Darkroom Export) consistently gets:
 * - Collision-free millisecond + atomic sequence filenames
 * - Optional Aspect Ratio center crop matching the exact viewfinder mask
 * - Optional Android 14+ Ultra HDR (ISO 21496-1) Gainmap encoding
 * - Atomic IS_PENDING write to `Pictures/TrueLens`
 * - Complete EXIF metadata preservation (Make, Model, Software, DateTime, Orientation, and optics telemetry)
 */
object MediaStorePhotoSaver {

    private const val TAG = "TrueLensPhotoSaver"
    private val fileSeqCounter = AtomicInteger(0)

    data class ExifTelemetry(
        val iso: Int = 0,
        val exposureTimeNs: Long = 0L,
        val aperture: Float = 0f,
        val focalLengthMm: Float = 0f,
        val manualWhiteBalance: Boolean = false,
        val softwareTag: String = "TrueLens Optical"
    )

    /** Builds a guaranteed-unique filename even under rapid burst captures. */
    fun buildUniqueDisplayName(prefix: String, timestampMs: Long = System.currentTimeMillis()): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date(timestampMs))
        val seq = fileSeqCounter.getAndIncrement() % 100
        return "${prefix}_${stamp}_${String.format(Locale.US, "%02d", seq)}.jpg"
    }

    /** Crops [bitmap] centered to [mask] if non-FULL; returns [bitmap] untouched if no crop needed. */
    fun cropToAspectRatioIfNeeded(bitmap: Bitmap, mask: AspectRatioMask): Bitmap {
        val bounds = OpticalMath.computeAspectCropBounds(bitmap.width, bitmap.height, mask.widthOverHeight)
            ?: return bitmap
        return try {
            Bitmap.createBitmap(bitmap, bounds.left, bounds.top, bounds.width, bounds.height)
        } catch (e: Exception) {
            Log.w(TAG, "Aspect crop skipped: ${e.message}")
            bitmap
        }
    }

    /**
     * Encodes [bitmap] (with optional Ultra HDR Gainmap on API 34+) and saves it atomically to
     * `Pictures/TrueLens`, writing EXIF metadata onto the finalized MediaStore entry.
     * Does NOT recycle [bitmap] (caller owns lifecycle).
     */
    fun saveBitmap(
        context: Context,
        bitmap: Bitmap,
        prefix: String = "TrueLens",
        quality: Int = 96,
        enableUltraHdr: Boolean = false,
        maxHdrBoost: Float = 2.2f,
        measuredGainMap: FloatArray? = null,
        measuredGainWidth: Int = 0,
        measuredGainHeight: Int = 0,
        timestampMs: Long = System.currentTimeMillis(),
        exif: ExifTelemetry? = ExifTelemetry()
    ): Uri? {
        val bytes = UltraHdrEncoder.compressJpegWithOptionalGainmap(
            bitmap = bitmap,
            quality = quality,
            enableUltraHdr = enableUltraHdr,
            maxHdrBoost = maxHdrBoost,
            measuredGainMap = measuredGainMap,
            measuredGainWidth = measuredGainWidth,
            measuredGainHeight = measuredGainHeight
        )
        val displayName = buildUniqueDisplayName(prefix, timestampMs)
        return saveJpegBytes(
            context = context,
            bytes = bytes,
            displayName = displayName,
            timestampMs = timestampMs,
            exif = exif
        )
    }

    /**
     * Saves already-encoded JPEG [bytes] to `Pictures/TrueLens` with optional EXIF writing.
     */
    fun saveJpegBytes(
        context: Context,
        bytes: ByteArray,
        displayName: String,
        timestampMs: Long = System.currentTimeMillis(),
        exif: ExifTelemetry? = null
    ): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/TrueLens")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val cr = context.contentResolver
        val uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        try {
            cr.openOutputStream(uri)?.use { out ->
                out.write(bytes)
                out.flush()
            } ?: return null

            if (exif != null) {
                ExifMetadataWriter.writeToMediaStoreUri(
                    context = context,
                    uri = uri,
                    iso = exif.iso,
                    exposureTimeNs = exif.exposureTimeNs,
                    aperture = exif.aperture,
                    focalLengthMm = exif.focalLengthMm,
                    timestampMs = timestampMs,
                    manualWhiteBalance = exif.manualWhiteBalance,
                    softwareTag = exif.softwareTag
                )
            }

            val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            cr.update(uri, done, null, null)
            return uri
        } catch (e: Exception) {
            Log.e(TAG, "Failed writing JPEG $displayName: ${e.message}", e)
            try {
                cr.delete(uri, null, null)
            } catch (_: Exception) {
            }
            return null
        }
    }
}
