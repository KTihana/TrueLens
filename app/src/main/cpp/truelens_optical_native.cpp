#include <jni.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <thread>
#include <vector>

#if defined(__aarch64__) || defined(__ARM_NEON)
#include <arm_neon.h>
#define TRUELENS_HAS_NEON 1
#else
#define TRUELENS_HAS_NEON 0
#endif

namespace {

inline int clampi(int v, int lo, int hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

inline float clampf(float v, float lo, float hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

template <typename Fn>
void parallel_for_range(int total, Fn&& fn) {
    if (total < 128) {
        fn(0, total);
        return;
    }
    const unsigned hw = std::thread::hardware_concurrency();
    const int threads = clampi(static_cast<int>(hw == 0 ? 4 : hw), 2, 6);
    const int chunks = std::min(threads, total);
    std::vector<std::thread> workers;
    workers.reserve(static_cast<size_t>(chunks - 1));
    for (int c = 1; c < chunks; ++c) {
        const int s = (c * total) / chunks;
        const int e = ((c + 1) * total) / chunks;
        workers.emplace_back([&, s, e]() { fn(s, e); });
    }
    fn(0, total / chunks);
    for (auto& t : workers) {
        t.join();
    }
}

struct AgxLuts {
    float srgbToLin[256];
    uint8_t linToSrgb[4096];

    AgxLuts() {
        for (int i = 0; i < 256; ++i) {
            srgbToLin[i] = std::pow(i / 255.0f, 2.2f);
        }
        for (int i = 0; i < 4096; ++i) {
            float v = std::pow(i / 4095.0f, 1.0f / 2.2f);
            linToSrgb[i] = static_cast<uint8_t>(clampi(static_cast<int>(v * 255.0f + 0.5f), 0, 255));
        }
    }
};

const AgxLuts& getAgxLuts() {
    static const AgxLuts luts;
    return luts;
}

void convolvePsf3x3Native(const float* src, float* mid, float* dst, int w, int h) {
    parallel_for_range(h, [&](int sy, int ey) {
#if TRUELENS_HAS_NEON
        const float32x4_t w02 = vdupq_n_f32(0.20f);
        const float32x4_t w06 = vdupq_n_f32(0.60f);
#endif
        for (int y = sy; y < ey; ++y) {
            const float* rowSrc = src + y * w;
            float* rowMid = mid + y * w;
            if (w <= 2) {
                for (int x = 0; x < w; ++x) {
                    rowMid[x] = rowSrc[clampi(x - 1, 0, w - 1)] * 0.20f +
                                rowSrc[x] * 0.60f +
                                rowSrc[clampi(x + 1, 0, w - 1)] * 0.20f;
                }
                continue;
            }
            rowMid[0] = rowSrc[0] * 0.80f + rowSrc[1] * 0.20f;
            int x = 1;
#if TRUELENS_HAS_NEON
            for (; x + 4 < w - 1; x += 4) {
                float32x4_t vL = vld1q_f32(rowSrc + x - 1);
                float32x4_t vC = vld1q_f32(rowSrc + x);
                float32x4_t vR = vld1q_f32(rowSrc + x + 1);
                float32x4_t acc = vmulq_f32(vC, w06);
                acc = vfmaq_f32(acc, vaddq_f32(vL, vR), w02);
                vst1q_f32(rowMid + x, acc);
            }
#endif
            for (; x < w - 1; ++x) {
                rowMid[x] = (rowSrc[x - 1] + rowSrc[x + 1]) * 0.20f + rowSrc[x] * 0.60f;
            }
            rowMid[w - 1] = rowSrc[w - 2] * 0.20f + rowSrc[w - 1] * 0.80f;
        }
    });

    parallel_for_range(h, [&](int sy, int ey) {
#if TRUELENS_HAS_NEON
        const float32x4_t w02 = vdupq_n_f32(0.20f);
        const float32x4_t w06 = vdupq_n_f32(0.60f);
#endif
        for (int y = sy; y < ey; ++y) {
            const float* rU = mid + clampi(y - 1, 0, h - 1) * w;
            const float* rC = mid + y * w;
            const float* rD = mid + clampi(y + 1, 0, h - 1) * w;
            float* rOut = dst + y * w;
            int x = 0;
#if TRUELENS_HAS_NEON
            for (; x + 4 <= w; x += 4) {
                float32x4_t vU = vld1q_f32(rU + x);
                float32x4_t vC = vld1q_f32(rC + x);
                float32x4_t vD = vld1q_f32(rD + x);
                float32x4_t acc = vmulq_f32(vC, w06);
                acc = vfmaq_f32(acc, vaddq_f32(vU, vD), w02);
                vst1q_f32(rOut + x, acc);
            }
#endif
            for (; x < w; ++x) {
                rOut[x] = (rU[x] + rD[x]) * 0.20f + rC[x] * 0.60f;
            }
        }
    });
}

inline void sampleLut3d(const float* lut, int size, float r, float g, float b, float& outR, float& outG, float& outB) {
    const int maxIdx = size - 1;
    const float rf = clampf(r, 0.0f, 1.0f) * static_cast<float>(maxIdx);
    const float gf = clampf(g, 0.0f, 1.0f) * static_cast<float>(maxIdx);
    const float bf = clampf(b, 0.0f, 1.0f) * static_cast<float>(maxIdx);

    const int r0 = clampi(static_cast<int>(std::floor(rf)), 0, maxIdx);
    const int g0 = clampi(static_cast<int>(std::floor(gf)), 0, maxIdx);
    const int b0 = clampi(static_cast<int>(std::floor(bf)), 0, maxIdx);
    const int r1 = std::min(r0 + 1, maxIdx);
    const int g1 = std::min(g0 + 1, maxIdx);
    const int b1 = std::min(b0 + 1, maxIdx);

    const float dr = rf - static_cast<float>(r0);
    const float dg = gf - static_cast<float>(g0);
    const float db = bf - static_cast<float>(b0);

    const int i000 = ((b0 * size + g0) * size + r0) * 3;
    const int i100 = ((b0 * size + g0) * size + r1) * 3;
    const int i010 = ((b0 * size + g1) * size + r0) * 3;
    const int i110 = ((b0 * size + g1) * size + r1) * 3;
    const int i001 = ((b1 * size + g0) * size + r0) * 3;
    const int i101 = ((b1 * size + g0) * size + r1) * 3;
    const int i011 = ((b1 * size + g1) * size + r0) * 3;
    const int i111 = ((b1 * size + g1) * size + r1) * 3;

    float res[3];
    for (int c = 0; c < 3; ++c) {
        const float c00 = lut[i000 + c] + (lut[i100 + c] - lut[i000 + c]) * dr;
        const float c10 = lut[i010 + c] + (lut[i110 + c] - lut[i010 + c]) * dr;
        const float c01 = lut[i001 + c] + (lut[i101 + c] - lut[i001 + c]) * dr;
        const float c11 = lut[i011 + c] + (lut[i111 + c] - lut[i011 + c]) * dr;
        const float c0 = c00 + (c10 - c00) * dg;
        const float c1 = c01 + (c11 - c01) * dg;
        res[c] = clampf(c0 + (c1 - c0) * db, 0.0f, 1.0f);
    }
    outR = res[0];
    outG = res[1];
    outB = res[2];
}

} // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_com_truelens_camera_grading_NativeOpticalEngine_nativeBoxMeanFloat(
    JNIEnv* env, jobject, jfloatArray jSrc, jfloatArray jDst, jint w, jint h, jint r
) {
    if (w <= 0 || h <= 0) return;
    const int radius = std::max(1, static_cast<int>(r));
    const float invDiv = 1.0f / static_cast<float>(2 * radius + 1);
    const size_t count = static_cast<size_t>(w) * static_cast<size_t>(h);

    jfloat* src = env->GetFloatArrayElements(jSrc, nullptr);
    jfloat* dst = env->GetFloatArrayElements(jDst, nullptr);
    if (!src || !dst) {
        if (src) env->ReleaseFloatArrayElements(jSrc, src, JNI_ABORT);
        if (dst) env->ReleaseFloatArrayElements(jDst, dst, JNI_ABORT);
        return;
    }

    std::vector<float> tmp(count);

    // Horizontal O(N) sliding window (parallel rows)
    parallel_for_range(h, [&](int sy, int ey) {
        for (int y = sy; y < ey; ++y) {
            const float* row = src + static_cast<size_t>(y) * w;
            float* out = tmp.data() + static_cast<size_t>(y) * w;
            float sum = 0.0f;
            for (int k = -radius; k <= radius; ++k) {
                sum += row[clampi(k, 0, w - 1)];
            }
            for (int x = 0; x < w; ++x) {
                out[x] = sum * invDiv;
                sum += row[clampi(x + radius + 1, 0, w - 1)] - row[clampi(x - radius, 0, w - 1)];
            }
        }
    });

    // Vertical O(N) sliding window (parallel column blocks for cache locality!)
    parallel_for_range(w, [&](int sx, int ex) {
        for (int x = sx; x < ex; ++x) {
            float sum = 0.0f;
            for (int k = -radius; k <= radius; ++k) {
                sum += tmp[static_cast<size_t>(clampi(k, 0, h - 1)) * w + x];
            }
            for (int y = 0; y < h; ++y) {
                dst[static_cast<size_t>(y) * w + x] = sum * invDiv;
                sum += tmp[static_cast<size_t>(clampi(y + radius + 1, 0, h - 1)) * w + x] -
                       tmp[static_cast<size_t>(clampi(y - radius, 0, h - 1)) * w + x];
            }
        }
    });

    env->ReleaseFloatArrayElements(jSrc, src, JNI_ABORT);
    env->ReleaseFloatArrayElements(jDst, dst, 0);
}

JNIEXPORT void JNICALL
Java_com_truelens_camera_grading_NativeOpticalEngine_nativeAgxHighlightRolloff(
    JNIEnv* env, jobject, jintArray jPixels, jint w, jint h, jfloat strength
) {
    const float s = clampf(strength, 0.0f, 1.0f);
    if (s <= 0.01f || w <= 0 || h <= 0) return;

    jint* pixels = env->GetIntArrayElements(jPixels, nullptr);
    if (!pixels) return;

    const auto& luts = getAgxLuts();
    const float kScale = 1.0f + 0.28f * s;
    const float kShoulder = 0.28f * s;
    const float kDesat = 0.38f * s;

    parallel_for_range(h, [&](int sy, int ey) {
        for (int y = sy; y < ey; ++y) {
            jint* row = pixels + static_cast<size_t>(y) * w;
            for (int x = 0; x < w; ++x) {
                const uint32_t c = static_cast<uint32_t>(row[x]);
                const float rLin = luts.srgbToLin[(c >> 16) & 0xFF];
                const float gLin = luts.srgbToLin[(c >> 8) & 0xFF];
                const float bLin = luts.srgbToLin[c & 0xFF];

                const float luma = 0.2126f * rLin + 0.7152f * gLin + 0.0722f * bLin;
                if (luma <= 0.42f) continue;

                const float excess = (luma - 0.42f) / 0.58f;
                const float shoulderLuma = 0.42f + 0.58f * (excess / (1.0f + kShoulder * excess)) * kScale;
                const float scale = clampf(shoulderLuma / std::max(luma, 1e-4f), 0.6f, 1.15f);

                float nr = rLin * scale;
                float ng = gLin * scale;
                float nb = bLin * scale;

                const float peak = std::max(nr, std::max(ng, nb));
                if (peak > 0.78f) {
                    const float desatT = clampf((peak - 0.78f) / 0.28f, 0.0f, 1.0f) * kDesat;
                    const float nl = std::min(1.0f, 0.2126f * nr + 0.7152f * ng + 0.0722f * nb);
                    const float invD = 1.0f - desatT;
                    nr = nr * invD + nl * desatT;
                    ng = ng * invD + nl * desatT;
                    nb = nb * invD + nl * desatT;
                }

                const uint32_t ri = luts.linToSrgb[static_cast<int>(clampf(nr, 0.0f, 1.0f) * 4095.0f + 0.5f)];
                const uint32_t gi = luts.linToSrgb[static_cast<int>(clampf(ng, 0.0f, 1.0f) * 4095.0f + 0.5f)];
                const uint32_t bi = luts.linToSrgb[static_cast<int>(clampf(nb, 0.0f, 1.0f) * 4095.0f + 0.5f)];
                row[x] = static_cast<jint>(0xFF000000u | (ri << 16) | (gi << 8) | bi);
            }
        }
    });

    env->ReleaseIntArrayElements(jPixels, pixels, 0);
}

JNIEXPORT void JNICALL
Java_com_truelens_camera_grading_NativeOpticalEngine_nativeATrousEdgeSmooth(
    JNIEnv* env, jobject, jfloatArray jSrc, jfloatArray jTmp, jfloatArray jDst,
    jint w, jint h, jint stride, jfloat rangeMid, jfloat rangeShadow
) {
    if (w <= 0 || h <= 0) return;

    jfloat* src = env->GetFloatArrayElements(jSrc, nullptr);
    jfloat* tmp = env->GetFloatArrayElements(jTmp, nullptr);
    jfloat* dst = env->GetFloatArrayElements(jDst, nullptr);
    if (!src || !tmp || !dst) {
        if (src) env->ReleaseFloatArrayElements(jSrc, src, JNI_ABORT);
        if (tmp) env->ReleaseFloatArrayElements(jTmp, tmp, JNI_ABORT);
        if (dst) env->ReleaseFloatArrayElements(jDst, dst, JNI_ABORT);
        return;
    }

    float lutMid[256];
    float lutShadow[256];
    const float inv2Mid = -1.0f / (2.0f * rangeMid * rangeMid);
    const float inv2Sh = -1.0f / (2.0f * rangeShadow * rangeShadow);
    for (int d = 0; d < 256; ++d) {
        const float df = static_cast<float>(d * d);
        lutMid[d] = std::exp(df * inv2Mid);
        lutShadow[d] = std::exp(df * inv2Sh);
    }

    const int o1 = stride;
    const int o2 = stride * 2;

    // Horizontal pass
    parallel_for_range(h, [&](int sy, int ey) {
        for (int y = sy; y < ey; ++y) {
            const float* row = src + static_cast<size_t>(y) * w;
            float* out = tmp + static_cast<size_t>(y) * w;
            for (int x = 0; x < w; ++x) {
                const float c = row[x];
                const float* lut = (c < 96.0f) ? lutShadow : lutMid;
                const float vm2 = row[std::max(0, x - o2)];
                const float vm1 = row[std::max(0, x - o1)];
                const float vp1 = row[std::min(w - 1, x + o1)];
                const float vp2 = row[std::min(w - 1, x + o2)];

                const float wm2 = 0.0625f * lut[clampi(static_cast<int>(std::fabs(vm2 - c)), 0, 255)];
                const float wm1 = 0.2500f * lut[clampi(static_cast<int>(std::fabs(vm1 - c)), 0, 255)];
                const float wc = 0.3750f;
                const float wp1 = 0.2500f * lut[clampi(static_cast<int>(std::fabs(vp1 - c)), 0, 255)];
                const float wp2 = 0.0625f * lut[clampi(static_cast<int>(std::fabs(vp2 - c)), 0, 255)];

                out[x] = (vm2 * wm2 + vm1 * wm1 + c * wc + vp1 * wp1 + vp2 * wp2) /
                         (wm2 + wm1 + wc + wp1 + wp2);
            }
        }
    });

    // Vertical pass
    parallel_for_range(h, [&](int sy, int ey) {
        for (int y = sy; y < ey; ++y) {
            const float* rm2 = tmp + static_cast<size_t>(std::max(0, y - o2)) * w;
            const float* rm1 = tmp + static_cast<size_t>(std::max(0, y - o1)) * w;
            const float* rc = tmp + static_cast<size_t>(y) * w;
            const float* rp1 = tmp + static_cast<size_t>(std::min(h - 1, y + o1)) * w;
            const float* rp2 = tmp + static_cast<size_t>(std::min(h - 1, y + o2)) * w;
            float* out = dst + static_cast<size_t>(y) * w;
            for (int x = 0; x < w; ++x) {
                const float c = rc[x];
                const float* lut = (c < 96.0f) ? lutShadow : lutMid;
                const float vm2 = rm2[x];
                const float vm1 = rm1[x];
                const float vp1 = rp1[x];
                const float vp2 = rp2[x];

                const float wm2 = 0.0625f * lut[clampi(static_cast<int>(std::fabs(vm2 - c)), 0, 255)];
                const float wm1 = 0.2500f * lut[clampi(static_cast<int>(std::fabs(vm1 - c)), 0, 255)];
                const float wc = 0.3750f;
                const float wp1 = 0.2500f * lut[clampi(static_cast<int>(std::fabs(vp1 - c)), 0, 255)];
                const float wp2 = 0.0625f * lut[clampi(static_cast<int>(std::fabs(vp2 - c)), 0, 255)];

                out[x] = (vm2 * wm2 + vm1 * wm1 + c * wc + vp1 * wp1 + vp2 * wp2) /
                         (wm2 + wm1 + wc + wp1 + wp2);
            }
        }
    });

    env->ReleaseFloatArrayElements(jSrc, src, JNI_ABORT);
    env->ReleaseFloatArrayElements(jTmp, tmp, JNI_ABORT);
    env->ReleaseFloatArrayElements(jDst, dst, 0);
}

JNIEXPORT void JNICALL
Java_com_truelens_camera_grading_NativeOpticalEngine_nativeRichardsonLucyPsf2Iter(
    JNIEnv* env, jobject, jfloatArray jYClean, jfloatArray jOutEst, jint w, jint h
) {
    if (w <= 0 || h <= 0) return;
    const size_t count = static_cast<size_t>(w) * static_cast<size_t>(h);
    jfloat* yClean = env->GetFloatArrayElements(jYClean, nullptr);
    jfloat* outEst = env->GetFloatArrayElements(jOutEst, nullptr);
    if (!yClean || !outEst) {
        if (yClean) env->ReleaseFloatArrayElements(jYClean, yClean, JNI_ABORT);
        if (outEst) env->ReleaseFloatArrayElements(jOutEst, outEst, JNI_ABORT);
        return;
    }

    std::memcpy(outEst, yClean, count * sizeof(float));
    std::vector<float> mid(count);
    std::vector<float> conv(count);
    std::vector<float> ratio(count);

    for (int iter = 0; iter < 2; ++iter) {
        convolvePsf3x3Native(outEst, mid.data(), conv.data(), w, h);
        parallel_for_range(h, [&](int sy, int ey) {
            for (int y = sy; y < ey; ++y) {
                const size_t off = static_cast<size_t>(y) * w;
                for (int x = 0; x < w; ++x) {
                    ratio[off + x] = (yClean[off + x] + 2.0f) / (conv[off + x] + 2.0f);
                }
            }
        });
        convolvePsf3x3Native(ratio.data(), mid.data(), conv.data(), w, h);
        parallel_for_range(h, [&](int sy, int ey) {
#if TRUELENS_HAS_NEON
            const float32x4_t vZero = vdupq_n_f32(0.0f);
            const float32x4_t v255 = vdupq_n_f32(255.0f);
#endif
            for (int y = sy; y < ey; ++y) {
                float* rEst = outEst + static_cast<size_t>(y) * w;
                const float* rConv = conv.data() + static_cast<size_t>(y) * w;
                int x = 0;
#if TRUELENS_HAS_NEON
                for (; x + 4 <= w; x += 4) {
                    float32x4_t prod = vmulq_f32(vld1q_f32(rEst + x), vld1q_f32(rConv + x));
                    prod = vminq_f32(vmaxq_f32(prod, vZero), v255);
                    vst1q_f32(rEst + x, prod);
                }
#endif
                for (; x < w; ++x) {
                    rEst[x] = clampf(rEst[x] * rConv[x], 0.0f, 255.0f);
                }
            }
        });
    }

    env->ReleaseFloatArrayElements(jYClean, yClean, JNI_ABORT);
    env->ReleaseFloatArrayElements(jOutEst, outEst, 0);
}

JNIEXPORT void JNICALL
Java_com_truelens_camera_grading_NativeOpticalEngine_nativeDownsampleGaussian2x(
    JNIEnv* env, jobject, jfloatArray jSrc, jfloatArray jDst, jint w, jint h, jint nw, jint nh
) {
    if (w <= 0 || h <= 0 || nw <= 0 || nh <= 0) return;
    jfloat* src = env->GetFloatArrayElements(jSrc, nullptr);
    jfloat* dst = env->GetFloatArrayElements(jDst, nullptr);
    if (!src || !dst) {
        if (src) env->ReleaseFloatArrayElements(jSrc, src, JNI_ABORT);
        if (dst) env->ReleaseFloatArrayElements(jDst, dst, JNI_ABORT);
        return;
    }

    parallel_for_range(nh, [&](int sy, int ey) {
        for (int ny = sy; ny < ey; ++ny) {
            const int y0 = std::min(ny * 2, h - 1);
            const float* rU = src + static_cast<size_t>(std::max(0, y0 - 1)) * w;
            const float* rC = src + static_cast<size_t>(y0) * w;
            const float* rD = src + static_cast<size_t>(std::min(h - 1, y0 + 1)) * w;
            float* out = dst + static_cast<size_t>(ny) * nw;
            for (int nx = 0; nx < nw; ++nx) {
                const int x0 = std::min(nx * 2, w - 1);
                const int xL = std::max(0, x0 - 1);
                const int xR = std::min(w - 1, x0 + 1);
                out[nx] = (
                    rU[xL] + 2.0f * rU[x0] + rU[xR] +
                    2.0f * rC[xL] + 4.0f * rC[x0] + 2.0f * rC[xR] +
                    rD[xL] + 2.0f * rD[x0] + rD[xR]
                ) * 0.0625f;
            }
        }
    });

    env->ReleaseFloatArrayElements(jSrc, src, JNI_ABORT);
    env->ReleaseFloatArrayElements(jDst, dst, 0);
}

JNIEXPORT void JNICALL
Java_com_truelens_camera_grading_NativeOpticalEngine_nativeUpsampleBilinear(
    JNIEnv* env, jobject, jfloatArray jSrc, jfloatArray jDst, jint sw, jint sh, jint dw, jint dh
) {
    if (sw <= 0 || sh <= 0 || dw <= 0 || dh <= 0) return;
    jfloat* src = env->GetFloatArrayElements(jSrc, nullptr);
    jfloat* dst = env->GetFloatArrayElements(jDst, nullptr);
    if (!src || !dst) {
        if (src) env->ReleaseFloatArrayElements(jSrc, src, JNI_ABORT);
        if (dst) env->ReleaseFloatArrayElements(jDst, dst, JNI_ABORT);
        return;
    }

    const float scaleX = (dw > 1) ? static_cast<float>(sw - 1) / static_cast<float>(dw - 1) : 0.0f;
    const float scaleY = (dh > 1) ? static_cast<float>(sh - 1) / static_cast<float>(dh - 1) : 0.0f;

    parallel_for_range(dh, [&](int sy, int ey) {
        for (int y = sy; y < ey; ++y) {
            const float fy = static_cast<float>(y) * scaleY;
            const int y0 = clampi(static_cast<int>(fy), 0, sh - 1);
            const int y1 = std::min(y0 + 1, sh - 1);
            const float wy = fy - static_cast<float>(y0);
            const float wy0 = 1.0f - wy;
            const float* r0 = src + static_cast<size_t>(y0) * sw;
            const float* r1 = src + static_cast<size_t>(y1) * sw;
            float* out = dst + static_cast<size_t>(y) * dw;
            for (int x = 0; x < dw; ++x) {
                const float fx = static_cast<float>(x) * scaleX;
                const int x0 = clampi(static_cast<int>(fx), 0, sw - 1);
                const int x1 = std::min(x0 + 1, sw - 1);
                const float wx = fx - static_cast<float>(x0);
                const float wx0 = 1.0f - wx;
                out[x] = (r0[x0] * wx0 + r0[x1] * wx) * wy0 +
                         (r1[x0] * wx0 + r1[x1] * wx) * wy;
            }
        }
    });

    env->ReleaseFloatArrayElements(jSrc, src, JNI_ABORT);
    env->ReleaseFloatArrayElements(jDst, dst, 0);
}

/**
 * High-speed native C++17 multi-threaded Lightroom + .cube 3D LUT pixel grader.
 * params[22]:
 *  0:exposure, 1:contrast, 2:highlights, 3:shadows, 4:whites, 5:blacks,
 *  6:temperature, 7:tint, 8:vibrance, 9:saturation, 10:clarity, 11:vignette, 12:grain,
 *  13:hslRedSat, 14:hslSkinLum, 15:hslGreenSat, 16:hslBlueSat, 17:hslBlueLum,
 *  18:curveShadows, 19:curveMidtones, 20:curveHighlights,
 *  21:halation, 22:lightLeakStyle, 23:lightLeakIntensity, 24:vhsRetro
 */
JNIEXPORT void JNICALL
Java_com_truelens_camera_grading_NativeOpticalEngine_nativeApplyGrade(
    JNIEnv* env, jobject, jintArray jPixels, jint w, jint h,
    jfloatArray jParams, jfloatArray jLutData, jint lutSize
) {
    if (w <= 0 || h <= 0) return;
    jint* pixels = env->GetIntArrayElements(jPixels, nullptr);
    jfloat* p = env->GetFloatArrayElements(jParams, nullptr);
    jfloat* lut = (jLutData != nullptr && lutSize >= 2) ? env->GetFloatArrayElements(jLutData, nullptr) : nullptr;
    if (!pixels || !p) {
        if (pixels) env->ReleaseIntArrayElements(jPixels, pixels, JNI_ABORT);
        if (p) env->ReleaseFloatArrayElements(jParams, p, JNI_ABORT);
        if (lut) env->ReleaseFloatArrayElements(jLutData, lut, JNI_ABORT);
        return;
    }

    const float exposureMult = std::pow(2.0f, p[0]);
    const float totalContrast = (1.0f + p[1] * 0.85f) + p[10] * 0.28f;
    const float highlights = p[2];
    const float shadows = p[3];
    const float whites = p[4];
    const float blacks = p[5];
    const float tempShift = p[6] * 0.22f;
    const float tintShift = p[7] * 0.18f;
    const float vibAmount = p[8] * 0.85f;
    const float satFactor = 1.0f + p[9];
    const float vignetteAmount = p[11];
    const float grainAmount = p[12] * 0.09f;
    const float hslRedSat = p[13];
    const float hslSkinLum = p[14];
    const float hslGreenSat = p[15];
    const float hslBlueSat = p[16];
    const float hslBlueLum = p[17];
    const float curveS = p[18];
    const float curveM = p[19];
    const float curveH = p[20];
    const float halation = p[21];
    const int leakStyle = static_cast<int>(p[22] + 0.5f);
    const float leakAmt = p[23];
    const float vhsRetro = p[24];

    const bool hasHsl = hslRedSat != 0.0f || hslSkinLum != 0.0f || hslGreenSat != 0.0f || hslBlueSat != 0.0f || hslBlueLum != 0.0f;
    const bool hasCurve = curveS != 0.0f || curveM != 0.0f || curveH != 0.0f;
    const float rGain = exposureMult * (1.0f + tempShift) * (1.0f + tintShift * 0.25f);
    const float gGain = exposureMult * (1.0f - tintShift * 0.5f);
    const float bGain = exposureMult * (1.0f - tempShift) * (1.0f + tintShift * 0.25f);
    const float invW = 1.0f / static_cast<float>(std::max(1, w - 1));
    const float invH = 1.0f / static_cast<float>(std::max(1, h - 1));

    parallel_for_range(h, [&](int sy, int ey) {
        for (int y = sy; y < ey; ++y) {
            uint32_t seed = 0x1234567u ^ static_cast<uint32_t>(static_cast<uint64_t>(y) * 2654435761ull);
            const float ny = static_cast<float>(y) * invH - 0.5f;
            const float uy = 1.0f - static_cast<float>(y) * invH;
            const float vhsMul = (vhsRetro > 0.01f)
                ? (1.0f - 0.11f * vhsRetro * (0.5f + 0.5f * std::sin(static_cast<float>(y) * invH * 540.0f)))
                : 1.0f;
            jint* row = pixels + static_cast<size_t>(y) * w;

            for (int x = 0; x < w; ++x) {
                const uint32_t px = static_cast<uint32_t>(row[x]);
                float r = static_cast<float>((px >> 16) & 0xFF) * (1.0f / 255.0f) * rGain;
                float g = static_cast<float>((px >> 8) & 0xFF) * (1.0f / 255.0f) * gGain;
                float b = static_cast<float>(px & 0xFF) * (1.0f / 255.0f) * bGain;

                const float luma01 = clampf(0.2126f * r + 0.7152f * g + 0.0722f * b, 0.0f, 1.0f);
                const float invL = 1.0f - luma01;
                if (shadows != 0.0f) {
                    const float sh = shadows * 0.55f * invL * invL;
                    r += sh; g += sh; b += sh;
                }
                if (highlights != 0.0f) {
                    const float hi = highlights * 0.55f * luma01 * luma01;
                    r += hi; g += hi; b += hi;
                }
                if (blacks != 0.0f) {
                    const float bl = blacks * 0.30f * invL * invL * invL;
                    r += bl; g += bl; b += bl;
                }
                if (whites != 0.0f) {
                    const float wh = whites * 0.30f * luma01 * luma01 * luma01;
                    r += wh; g += wh; b += wh;
                }

                r = (r - 0.5f) * totalContrast + 0.5f;
                g = (g - 0.5f) * totalContrast + 0.5f;
                b = (b - 0.5f) * totalContrast + 0.5f;

                const float curLuma = 0.2126f * r + 0.7152f * g + 0.0722f * b;
                const float sat = std::max(r, std::max(g, b)) - std::min(r, std::min(g, b));
                const float combinedSat = std::max(0.0f, satFactor * (1.0f + vibAmount * (1.0f - clampf(sat, 0.0f, 1.0f))));
                r = curLuma + (r - curLuma) * combinedSat;
                g = curLuma + (g - curLuma) * combinedSat;
                b = curLuma + (b - curLuma) * combinedSat;

                if (hasCurve) {
                    const float cl = clampf(0.2126f * r + 0.7152f * g + 0.0722f * b, 0.0f, 1.0f);
                    const float icl = 1.0f - cl;
                    const float delta = curveS * 0.45f * icl * icl +
                                        curveM * 0.45f * 4.0f * cl * icl +
                                        curveH * 0.45f * cl * cl;
                    r += delta; g += delta; b += delta;
                }

                if (hasHsl) {
                    const float rW = std::max(0.0f, r - std::max(g, b));
                    const float skinW = std::max(0.0f, std::min(r, g * 1.25f) - b);
                    const float gW = std::max(0.0f, g - std::max(r, b));
                    const float bW = std::max(0.0f, b - std::max(r, g));
                    const float l = 0.2126f * r + 0.7152f * g + 0.0722f * b;
                    const float satB = std::max(0.0f, 1.0f + rW * hslRedSat + gW * hslGreenSat + bW * hslBlueSat);
                    r = l + (r - l) * satB;
                    g = l + (g - l) * satB;
                    b = l + (b - l) * satB;
                    const float lumS = skinW * hslSkinLum * 0.45f + bW * hslBlueLum * 0.45f;
                    r += lumS; g += lumS; b += lumS;
                }

                if (lut != nullptr) {
                    sampleLut3d(lut, lutSize, r, g, b, r, g, b);
                }

                if (vignetteAmount > 0.001f) {
                    const float nx = static_cast<float>(x) * invW - 0.5f;
                    const float dist2 = nx * nx + ny * ny;
                    const float vig = clampf(1.0f - vignetteAmount * dist2 * 2.2f, 0.15f, 1.0f);
                    r *= vig; g *= vig; b *= vig;
                }

                if (grainAmount > 0.0005f) {
                    seed = seed * 1664525u + 1013904223u;
                    const float noise = (static_cast<float>((seed >> 16) & 0xFFu) * (1.0f / 127.5f) - 1.0f) * grainAmount;
                    r += noise; g += noise; b += noise;
                }

                if (halation > 0.01f) {
                    const float lumaH = 0.2126f * r + 0.7152f * g + 0.0722f * b;
                    if (lumaH > 0.68f) {
                        const float halo = clampf((lumaH - 0.68f) / 0.32f, 0.0f, 1.0f) * halation * 0.42f;
                        r += halo; g += halo * 0.30f; b += halo * 0.08f;
                    }
                }

                if (leakStyle > 0 && leakAmt > 0.01f) {
                    const float ux = static_cast<float>(x) * invW;
                    float lr = 0.0f, lg = 0.0f, lb = 0.0f;
                    if (leakStyle == 1) {
                        const float t = (ux - 0.04f) * 3.8f;
                        const float w1 = std::exp(-t * t) * (0.65f + 0.35f * std::sin(uy * 3.14159265f));
                        lr = 0.72f * w1; lg = 0.2592f * w1; lb = 0.0576f * w1;
                    } else if (leakStyle == 2) {
                        const float dx = (ux - 0.92f) * 1.3f, dy = (uy - 0.88f) * 1.1f;
                        const float w2 = std::exp(-(dx * dx + dy * dy) * 5.2f);
                        lr = 0.78f * w2; lg = 0.4212f * w2; lb = 0.0936f * w2;
                    } else if (leakStyle == 3) {
                        const float diag = std::fabs((ux * 0.85f + uy * 0.55f) - 0.36f);
                        const float w3 = std::exp(-diag * diag * 16.0f);
                        lr = 0.5684f * w3; lg = 0.1972f * w3; lb = 0.3016f * w3;
                    } else if (leakStyle == 4) {
                        const float tx = (ux - 0.94f) * 4.2f, ty = (uy - 0.48f) * 1.6f;
                        const float w4 = std::exp(-(tx * tx + ty * ty));
                        lr = 0.75f * w4; lg = 0.54f * w4; lb = 0.165f * w4;
                    } else {
                        const float txL = ux * 4.2f, txR = (1.0f - ux) * 4.2f;
                        const float wl = std::exp(-txL * txL), wr = std::exp(-txR * txR);
                        lr = 0.62f * wl + 0.52f * wr;
                        lg = 0.186f * wl + 0.3224f * wr;
                        lb = 0.0496f * wl + 0.0832f * wr;
                    }
                    const float cr = clampf(lr * leakAmt, 0.0f, 0.95f);
                    const float cg = clampf(lg * leakAmt, 0.0f, 0.95f);
                    const float cb = clampf(lb * leakAmt, 0.0f, 0.95f);
                    r = 1.0f - (1.0f - clampf(r, 0.0f, 1.0f)) * (1.0f - cr);
                    g = 1.0f - (1.0f - clampf(g, 0.0f, 1.0f)) * (1.0f - cg);
                    b = 1.0f - (1.0f - clampf(b, 0.0f, 1.0f)) * (1.0f - cb);
                }

                if (vhsRetro > 0.01f) {
                    r *= vhsMul; g *= vhsMul; b *= vhsMul;
                }

                const uint32_t ri = static_cast<uint32_t>(clampf(r, 0.0f, 1.0f) * 255.0f + 0.5f);
                const uint32_t gi = static_cast<uint32_t>(clampf(g, 0.0f, 1.0f) * 255.0f + 0.5f);
                const uint32_t bi = static_cast<uint32_t>(clampf(b, 0.0f, 1.0f) * 255.0f + 0.5f);
                row[x] = static_cast<jint>(0xFF000000u | (ri << 16) | (gi << 8) | bi);
            }
        }
    });

    env->ReleaseIntArrayElements(jPixels, pixels, 0);
    env->ReleaseFloatArrayElements(jParams, p, JNI_ABORT);
    if (lut) env->ReleaseFloatArrayElements(jLutData, lut, JNI_ABORT);
}

} // extern "C"
