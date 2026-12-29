// ARMv8 AArch32 translation of chibi-runtime 0.6.0 fastmath.rs and ops.rs
// (Apache-2.0). Keep the upstream polynomials, ties-to-even rounding,
// division and four independent softmax sums. No reciprocal estimates.
#include <arm_neon.h>
#define F(v) vdupq_n_f32(v)
typedef float32x4_t Vec4;

static inline Vec4 exp4(Vec4 x) {
    x=vminq_f32(F(88.f),vmaxq_f32(F(-87.f),x));
    Vec4 n=vrndnq_f32(x*F(1.4426950408889634f));
    Vec4 r=(x-n*F(.69314575f))-n*F(1.4286068e-6f);
    Vec4 p=F(.0013917f);
    p=F(.00833345f)+r*p;
    p=F(.04166642f)+r*p;
    p=F(.16666667f)+r*p;
    p=F(.5f)+r*p;
    p=F(1.f)+r*p;
    p=F(1.f)+r*p;
    int32x4_t e=vaddq_s32(vcvtq_s32_f32(n),vdupq_n_s32(127));
    return p*vreinterpretq_f32_s32(vshlq_n_s32(e,23));
}
static inline Vec4 divide4(Vec4 a, Vec4 b) {
    return (Vec4){a[0]/b[0],a[1]/b[1],a[2]/b[2],a[3]/b[3]};
}
static inline Vec4 erf4(Vec4 x) {
    Vec4 a=vabsq_f32(x);
    Vec4 t=divide4(F(1.f),F(1.f)+F(.3275911f)*a);
    Vec4 p=F(1.0614054f);
    p=F(-1.4531521f)+t*p;
    p=F(1.4214137f)+t*p;
    p=F(-.28449674f)+t*p;
    p=F(.2548296f)+t*p;
    Vec4 y=F(1.f)-(t*p)*exp4((-a)*a);
    return vbslq_f32(vcltq_f32(x,F(0.f)),-y,y);
}
void kohaku_gelu(float *x,int count){
    for(int i=0;i<count;i+=4){
        Vec4 v=vld1q_f32(x+i);
        vst1q_f32(x+i,(F(.5f)*v)*(F(1.f)+erf4(v*F(.7071067811865475f))));
    }
}
void kohaku_silu(float *x,int count){
    for(int i=0;i<count;i+=4){
        Vec4 v=vld1q_f32(x+i);
        vst1q_f32(x+i,divide4(v,F(1.f)+exp4(-v)));
    }
}
float kohaku_expsum(float *x,int count,float scale,int store,float *max_out){
    int n=count&~3;
    Vec4 peak=F(-__builtin_inff());
    for(int i=0;i<n;i+=4)peak=vmaxq_f32(peak,vld1q_f32(x+i));
    float top=peak[0];
    for(int i=1;i<4;i++)if(peak[i]>top)top=peak[i];
    for(int i=n;i<count;i++)if(x[i]>top)top=x[i];
    *max_out=top;
    Vec4 sums=F(0.f);
    for(int i=0;i<n;i+=4){
        Vec4 e=exp4((vld1q_f32(x+i)-F(top))*F(scale));
        if(store)vst1q_f32(x+i,e);
        sums+=e;
    }
    return ((sums[0]+sums[1])+sums[2])+sums[3];
}
#undef F
