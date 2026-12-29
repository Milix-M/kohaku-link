// ARMv7 NEON, Cortex-A53. Compile with -O3 -mfpu=neon -ffp-contract=off.
// No K reduction across lanes. Each lane accumulates a single output in K order.
#include <arm_neon.h>
#define R1(F,A) F(0,A)
#define R2(F,A) R1(F,A) F(1,A)
#define R3(F,A) R2(F,A) F(2,A)
#define R4(F,A) R3(F,A) F(3,A)

#define LOAD_Y(i,_) \
    float32x4_t lo##i = vld1q_f32(y + i * outputs); \
    float32x4_t hi##i = vld1q_f32(y + i * outputs + 4);
#define SAVE_Y(i,_) \
    vst1q_f32(y + i * outputs, lo##i); \
    vst1q_f32(y + i * outputs + 4, hi##i);
#define LOAD_X(i,_) \
    const float32x4_t x##i = vld1q_f32(a + i * xstride);
#define STEP_LOW(i,lane) \
    lo##i = vmlaq_lane_f32(lo##i, wl, vget_low_f32(x##i), lane); \
    hi##i = vmlaq_lane_f32(hi##i, wh, vget_low_f32(x##i), lane);
#define STEP_HIGH(i,lane) \
    lo##i = vmlaq_lane_f32(lo##i, wl, vget_high_f32(x##i), lane); \
    hi##i = vmlaq_lane_f32(hi##i, wh, vget_high_f32(x##i), lane);
// Keep clang from hoisting eight weight vectors across a 16-register tile.
#define FENCE1
#define FENCE2
#define FENCE3
#define FENCE4 __asm__ volatile("" : "+w"(lo0), "+w"(hi0), "+w"(lo1), "+w"(hi1), "+w"(lo2), "+w"(hi2), "+w"(lo3), "+w"(hi3));
#define APPLY(R,fence, offset, step, lane) { \
    const float32x4_t wl = vld1q_f32(b + offset); \
    const float32x4_t wh = vld1q_f32(b + offset + 4); \
    R(step,lane) fence \
}
#define TILE(R,fence) do { \
    R(LOAD_Y,_) \
    const float *a = x, *b = w; \
    for (int k=0; k<inputs; k+=4, a+=4, b+=32) { \
        R(LOAD_X,_) \
        APPLY(R,     , 0, STEP_LOW, 0) \
        APPLY(R,fence, 8, STEP_LOW, 1) \
        APPLY(R,     ,16, STEP_HIGH,0) \
        APPLY(R,fence,24, STEP_HIGH,1) \
    } \
    R(SAVE_Y,_) \
} while(0)

void neon8(const float *restrict x, const float *restrict w, float *restrict y,
           int rows, int inputs, int outputs, int xstride) {
    while (rows >= 4) {
        TILE(R4,FENCE4);
        rows -= 4;
        if (!rows) return;
        x += 4 * xstride;
        y += 4 * outputs;
    }
    if (rows == 3) TILE(R3,FENCE3);
    else if (rows == 2) TILE(R2,FENCE2);
    else if (rows == 1) TILE(R1,FENCE1);
}
