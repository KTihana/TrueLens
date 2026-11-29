package com.truelens.camera.gl

import android.content.Context
import android.graphics.Bitmap
import android.opengl.GLSurfaceView
import android.view.Surface
import com.truelens.camera.camera.TrueLensCameraEngine
import com.truelens.camera.grading.LightroomGrade
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLDisplay

class CameraGlSurfaceView(
    context: Context,
    onSurfaceReady: (Surface) -> Unit,
    onHistogramSampled: ((FloatArray) -> Unit)? = null,
    onPalmSampled: ((Bitmap) -> Unit)? = null,
    onScannerSampled: ((Bitmap) -> Unit)? = null,
    onLivePhotoSampled: ((Bitmap) -> Unit)? = null
) : GLSurfaceView(context), TrueLensCameraEngine.GlVideoSurfaceSink {

    val renderer: LiveGradingRenderer

    init {
        setEGLContextClientVersion(2)
        // Prefer EGL_RECORDABLE_ANDROID so MediaRecorder shares the exact live GL context for 60fps graded video!
        setEGLConfigChooser(RecordableEglConfigChooser())
        renderer = LiveGradingRenderer(
            onSurfaceReady = onSurfaceReady,
            requestRenderCallback = { requestRender() },
            onHistogramSampled = onHistogramSampled,
            onPalmSampled = onPalmSampled,
            onScannerSampled = onScannerSampled,
            onLivePhotoSampled = onLivePhotoSampled
        )
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    override fun attachVideoSurface(surface: Surface, width: Int, height: Int): Boolean {
        val latch = CountDownLatch(1)
        var attached = false
        queueEvent {
            try {
                attached = renderer.attachVideoSurfaceOnGlThread(surface, width, height)
            } finally {
                latch.countDown()
            }
        }
        return try {
            latch.await(500L, TimeUnit.MILLISECONDS) && attached
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    override fun detachVideoSurface() {
        val latch = CountDownLatch(1)
        queueEvent {
            try {
                renderer.detachVideoSurfaceOnGlThread()
            } finally {
                latch.countDown()
            }
        }
        try {
            latch.await(500L, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    override fun setVideoPaused(paused: Boolean) {
        renderer.videoPaused = paused
    }

    fun updateBokeh(strength: Float, focusX: Float, focusY: Float) {
        renderer.bokehStrength = strength
        renderer.bokehTargetX = focusX
        renderer.bokehTargetY = focusY
        requestRender()
    }

    fun configureCameraGeometry(width: Int, height: Int, sensorOrientation: Int) {
        renderer.configureCameraGeometry(width, height, sensorOrientation)
    }

    fun updateGrade(
        grade: LightroomGrade,
        focusPeaking: Boolean,
        zebras: Boolean,
        macroLoupe: Boolean,
        splitScreenPos: Float,
        bypass: Boolean
    ) {
        renderer.grade = grade
        renderer.focusPeakingEnabled = focusPeaking
        renderer.zebrasEnabled = zebras
        renderer.macroLoupeEnabled = macroLoupe
        renderer.splitScreenPos = splitScreenPos
        renderer.bypassGrading = bypass
        requestRender()
    }

    fun updateStabilizer(offsetX: Float, offsetY: Float, rollRad: Float, scale: Float) {
        renderer.stabOffsetX = offsetX
        renderer.stabOffsetY = offsetY
        renderer.stabRollRad = rollRad
        renderer.stabScale = scale
        requestRender()
    }

    fun releaseRenderer() {
        renderer.release()
    }

    /**
     * Chooses an RGBA8888 GLES2 EGLConfig with EGL_RECORDABLE_ANDROID (0x3142) enabled so
     * MediaRecorder's input Surface can share this EGLContext for zero-copy GPU-graded video!
     */
    private class RecordableEglConfigChooser : EGLConfigChooser {
        override fun chooseConfig(egl: EGL10, display: EGLDisplay): EGLConfig {
            val recordableAttrs = intArrayOf(
                EGL10.EGL_RED_SIZE, 8,
                EGL10.EGL_GREEN_SIZE, 8,
                EGL10.EGL_BLUE_SIZE, 8,
                EGL10.EGL_ALPHA_SIZE, 8,
                EGL10.EGL_RENDERABLE_TYPE, 4, // EGL_OPENGL_ES2_BIT
                0x3142, 1, // EGL_RECORDABLE_ANDROID
                EGL10.EGL_NONE
            )
            val fallbackAttrs = intArrayOf(
                EGL10.EGL_RED_SIZE, 8,
                EGL10.EGL_GREEN_SIZE, 8,
                EGL10.EGL_BLUE_SIZE, 8,
                EGL10.EGL_ALPHA_SIZE, 8,
                EGL10.EGL_RENDERABLE_TYPE, 4,
                EGL10.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfig = IntArray(1)
            if (egl.eglChooseConfig(display, recordableAttrs, configs, 1, numConfig) &&
                numConfig[0] > 0 && configs[0] != null
            ) {
                return configs[0]!!
            }
            if (egl.eglChooseConfig(display, fallbackAttrs, configs, 1, numConfig) &&
                numConfig[0] > 0 && configs[0] != null
            ) {
                return configs[0]!!
            }
            throw IllegalStateException("No matching OpenGL ES 2.0 EGLConfig found")
        }
    }
}
