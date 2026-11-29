package com.truelens.camera.grading

/**
 * JNI Bridge to TrueLens's C++17 + ARM64 NEON SIMD Native Optical Engine (`libtruelens_native.so`).
 *
 * Accelerates Optical HDR v2 pyramids, Guided Filter box means, AgX highlight roll-off,
 * Clean Look À-Trous wavelets, Richardson-Lucy PSF deconvolution, and full Lightroom + 3D LUT grading
 * by 5x–10x on Android ARM64 hardware, while transparently falling back to pure Kotlin on JVM tests.
 */
object NativeOpticalEngine {

    val isAvailable: Boolean = try {
        System.loadLibrary("truelens_native")
        true
    } catch (_: Throwable) {
        false
    }

    external fun nativeBoxMeanFloat(src: FloatArray, dst: FloatArray, w: Int, h: Int, radius: Int)
    external fun nativeAgxHighlightRolloff(pixels: IntArray, w: Int, h: Int, strength: Float)
    external fun nativeATrousEdgeSmooth(
        src: FloatArray,
        tmp: FloatArray,
        dst: FloatArray,
        w: Int,
        h: Int,
        stride: Int,
        rangeMid: Float,
        rangeShadow: Float
    )
    external fun nativeRichardsonLucyPsf2Iter(yClean: FloatArray, outEst: FloatArray, w: Int, h: Int)
    external fun nativeDownsampleGaussian2x(src: FloatArray, dst: FloatArray, w: Int, h: Int, nw: Int, nh: Int)
    external fun nativeUpsampleBilinear(src: FloatArray, dst: FloatArray, sw: Int, sh: Int, dw: Int, dh: Int)
    external fun nativeApplyGrade(
        pixels: IntArray,
        w: Int,
        h: Int,
        params: FloatArray,
        lutData: FloatArray?,
        lutSize: Int
    )
}
