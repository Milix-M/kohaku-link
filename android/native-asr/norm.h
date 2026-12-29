// ARMv7 NEON layer normalization. Build without reassociation or FMA contraction.
// Match chibi-core's layer_norm4: one row per lane, sequential sums from -0.
#ifndef KOHAKU_NORM_H
#define KOHAKU_NORM_H
#include <arm_neon.h>
#include <math.h>

static inline float32x4x4_t kohaku_columns(const float *a, const float *b,
                                          const float *c, const float *d) {
    const float32x4x2_t ab = vtrnq_f32(vld1q_f32(a), vld1q_f32(b));
    const float32x4x2_t cd = vtrnq_f32(vld1q_f32(c), vld1q_f32(d));
    return (float32x4x4_t){{
        vcombine_f32(vget_low_f32(ab.val[0]),  vget_low_f32(cd.val[0])),
        vcombine_f32(vget_low_f32(ab.val[1]),  vget_low_f32(cd.val[1])),
        vcombine_f32(vget_high_f32(ab.val[0]), vget_high_f32(cd.val[0])),
        vcombine_f32(vget_high_f32(ab.val[1]), vget_high_f32(cd.val[1]))
    }};
}

// Caller supplies width > 0 divisible by four. An incomplete group replicates
// its last input row in spare lanes. Each real row is normalized exactly once.
void kohaku_norm(float *restrict x, const float *restrict weight,
                 const float *restrict bias, int rows, int width) {
    const float n = (float)width;
    while (rows > 0) {
        const int count = rows < 4 ? rows : 4;
        const float *a = x;
        const float *b = count > 1 ? a + width : a;
        const float *c = count > 2 ? b + width : b;
        const float *d = count > 3 ? c + width : c;
        float32x4_t sums = vdupq_n_f32(-0.0f);
        for (int k = 0; k < width; k += 4) {
            const float32x4x4_t cols = kohaku_columns(a+k, b+k, c+k, d+k);
            for (int j = 0; j < 4; j++) sums = vaddq_f32(sums, cols.val[j]);
        }
        // ARMv7 has no exact vector division or square root. Use scalar VFP.
        float means[4], squares[4];
        vst1q_f32(means, sums);
        for (int j = 0; j < 4; j++) means[j] /= n;
        const float32x4_t mean = vld1q_f32(means);
        sums = vdupq_n_f32(-0.0f);
        for (int k = 0; k < width; k += 4) {
            const float32x4x4_t cols = kohaku_columns(a+k, b+k, c+k, d+k);
            for (int j = 0; j < 4; j++) {
                const float32x4_t diff = vsubq_f32(cols.val[j], mean);
                sums = vaddq_f32(sums, vmulq_f32(diff, diff));
            }
        }
        vst1q_f32(squares, sums);
        for (int j = 0; j < count; j++, x += width) {
            const float32x4_t m = vdupq_n_f32(means[j]);
            const float32x4_t s = vdupq_n_f32(1.0f / sqrtf(squares[j] / n + 1e-5f));
            for (int k = 0; k < width; k += 4) {
                const float32x4_t diff = vsubq_f32(vld1q_f32(x+k), m);
                const float32x4_t y = vmulq_f32(vmulq_f32(diff, s), vld1q_f32(weight+k));
                vst1q_f32(x+k, vaddq_f32(y, vld1q_f32(bias+k)));
            }
        }
        rows -= count;
    }
}
#endif
