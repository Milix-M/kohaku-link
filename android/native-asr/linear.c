// Matrix multiplication for chibi-asr Q4_1 and F32 weights on ARMv7 NEON.
// Each output column belongs to one thread. No approximate math, quantization
// of activations, reordering of the dot product or change to the search.
#include <arm_neon.h>
#include <pthread.h>
#include <stdint.h>
#include <string.h>
#include <stdatomic.h>
#include "neon8.h"

enum { SPAN = 256, MAX_WORKERS = 3 };
#include "attention.h"
#include "activations.h"
#include "norm.h"

static inline void unpack(uint8x8_t v, float32x4_t d0, float32x4_t d1,
                          float32x4_t m0, float32x4_t m1, float *dst) {
    uint16x8_t q=vmovl_u8(v);
    float32x4_t lo=vcvtq_f32_u32(vmovl_u16(vget_low_u16(q)));
    float32x4_t hi=vcvtq_f32_u32(vmovl_u16(vget_high_u16(q)));
    vst1q_f32(dst, vmlaq_f32(m0,lo,d0));
    vst1q_f32(dst+4, vmlaq_f32(m1,hi,d1));
}

// Transpose the two groups of four before expanding each nibble to FP32.
static inline void expand_q4(const uint8_t *p, int stride, float *tile) {
    uint16_t dm[16];
    uint8x16x4_t a,b;
    for(int j=0;j<4;j++){
        memcpy(dm+2*j,p+j*stride,4);
        memcpy(dm+8+2*j,p+(j+4)*stride,4);
        a.val[j]=vld1q_u8(p+j*stride+4);
        b.val[j]=vld1q_u8(p+(j+4)*stride+4);
    }
    uint16x8x2_t h=vld2q_u16(dm);
    float32x4_t d0=vcvt_f32_f16(vreinterpret_f16_u16(vget_low_u16(h.val[0])));
    float32x4_t d1=vcvt_f32_f16(vreinterpret_f16_u16(vget_high_u16(h.val[0])));
    float32x4_t m0=vcvt_f32_f16(vreinterpret_f16_u16(vget_low_u16(h.val[1])));
    float32x4_t m1=vcvt_f32_f16(vreinterpret_f16_u16(vget_high_u16(h.val[1])));
    uint8_t lo[64],hi[64];
    vst4q_u8(lo,a);
    vst4q_u8(hi,b);
    for(int k=0;k<16;k++){
        uint32_t t[2];
        memcpy(t,lo+k*4,4);
        memcpy(t+1,hi+k*4,4);
        uint8x8_t v=vreinterpret_u8_u32(vld1_u32(t));
        unpack(vand_u8(v,vdup_n_u8(15)),d0,d1,m0,m1,tile+8*k);
        unpack(vshr_n_u8(v,4),d0,d1,m0,m1,tile+8*(16+k));
    }
}

typedef struct {
    const float *x;
    const uint8_t *w;
    float *y;
    int rows,inputs,outputs,q4;
    atomic_int next;
} Product;

static void compute(Product *p) {
    float tile[SPAN*8] __attribute__((aligned(64)));
    int stride=p->q4 ? p->inputs/32*20 : p->inputs*4;
    for (;;) {
        int o=atomic_fetch_add_explicit(&p->next,16,memory_order_relaxed);
        if(o>=p->outputs) return;
        for(int col=o;col<o+16 && col+8<=p->outputs;col+=8){
            const uint8_t *w=p->w+col*stride;
            for(int k=0;k<p->inputs;k+=SPAN){
                int n=p->inputs-k<SPAN?p->inputs-k:SPAN;
                if(p->q4){
                    for(int i=0;i<n;i+=32)expand_q4(w+(k+i)/32*20,stride,tile+8*i);
                }else{
                    const float *f=(const float *)w+k;
                    for(int j=0;j<8;j++)
                        for(int i=0;i<n;i++)tile[8*i+j]=f[j*p->inputs+i];
                }
                neon8(p->x+k,tile,p->y+col,p->rows,n,p->outputs,p->inputs);
            }
        }
    }
}

typedef struct {
    pthread_mutex_t lock;
    pthread_cond_t ready,done;
    pthread_t threads[MAX_WORKERS];
    Product *job;
    unsigned generation;
    int running,size;
} Pool;

static void *helper(void *arg) {
    Pool *p=arg;
    unsigned last=0;
    pthread_mutex_lock(&p->lock);
    for(;;){
        while(last==p->generation)pthread_cond_wait(&p->ready,&p->lock);
        last=p->generation;
        Product *job=p->job;
        if(!job)break;
        pthread_mutex_unlock(&p->lock);
        compute(job);
        pthread_mutex_lock(&p->lock);
        if(!--p->running)pthread_cond_signal(&p->done);
    }
    pthread_mutex_unlock(&p->lock);
    return NULL;
}

// One pool per inference thread, released when the utterance is complete.
static _Thread_local Pool pool;
static void launch(Pool *p) {
    pthread_mutex_init(&p->lock,NULL);
    pthread_cond_init(&p->ready,NULL);
    pthread_cond_init(&p->done,NULL);
    for(;p->size<MAX_WORKERS;p->size++)
        if(pthread_create(&p->threads[p->size],NULL,helper,p))break;
}
void kohaku_finish(void) {
    Pool *p=&pool;
    if(!p->generation)return;
    pthread_mutex_lock(&p->lock);
    p->generation++;
    p->job=NULL;
    pthread_cond_broadcast(&p->ready);
    pthread_mutex_unlock(&p->lock);
    for(int i=0;i<p->size;i++)pthread_join(p->threads[i],NULL);
    pthread_mutex_destroy(&p->lock);
    pthread_cond_destroy(&p->ready);
    pthread_cond_destroy(&p->done);
    memset(p,0,sizeof(*p));
}
void kohaku_linear(const float *x,const uint8_t *w,float *y,int rows,int inputs,int outputs,int q4) {
    Product job={x,w,y,rows,inputs,outputs,q4,0};
    if(outputs<64 || (int64_t)rows*inputs*outputs<100000){
        compute(&job);
        return;
    }
    Pool *p=&pool;
    if(!p->generation)launch(p);
    pthread_mutex_lock(&p->lock);
    p->running=p->size;
    p->job=&job;
    p->generation++;
    pthread_cond_broadcast(&p->ready);
    pthread_mutex_unlock(&p->lock);
    compute(&job);
    pthread_mutex_lock(&p->lock);
    while(p->running)pthread_cond_wait(&p->done,&p->lock);
    p->job=NULL;
    pthread_mutex_unlock(&p->lock);
}
