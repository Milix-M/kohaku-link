// Kohaku Link 1.7: cache-blocked AVX2 projections and batched context processing.
// Kohaku Link 1.6: paired AVX2 decoder products and fused Snake input.
// Kohaku Plus modifications 2026-12-14.
#include <cstring>
#include <cstdlib>
// Kohaku, 2026-12-14. AVX2 integer products, parallel layers and F16C conversion.
#include <immintrin.h>
#include "parallel.h"
// The kernels in plain C++, for any CPU: the reference the others are tested against.

#include <algorithm>
#include <cmath>
#include <stdexcept>

#include "gguf.h"
#include "kernels.h"
#include "numeric.h"

namespace irodori {

namespace {

// Eight running sums in a fixed order, which the compiler may vectorize without reassociating.
float dot(const float * a, const float * b, int64_t n) {
    float s[8] = {};
    int64_t i = 0;
    for (; i + 8 <= n; i += 8) {
        for (int j = 0; j < 8; j++) s[j] += a[i + j] * b[i + j];
    }
    for (; i < n; i++) s[0] += a[i] * b[i];
    return ((s[0] + s[1]) + (s[2] + s[3])) + ((s[4] + s[5]) + (s[6] + s[7]));
}

void source_row(const Source & w, int64_t tap, int64_t o, float * row) {
    const int64_t at = (tap * w.out + o) * w.in;
    if (w.type == DType::F32) {
        std::copy(static_cast<const float *>(w.data) + at, static_cast<const float *>(w.data) + at + w.in, row);
    } else if (w.type == DType::F16) {
        const uint16_t * h = static_cast<const uint16_t *>(w.data) + at;
        for (int64_t i = 0; i < w.in; i++) row[i] = f16_to_f32(h[i]);
    } else {
        const Q8Block * b = static_cast<const Q8Block *>(w.data) + at / kQ8Block;
        for(int64_t i=0;i<w.in;i+=32){
            const auto &z=b[i/32];
            auto scale=_mm256_set1_ps(f16_to_f32(z.d));
            for(int j=0;j<32;j+=8)_mm256_storeu_ps(row+i+j,_mm256_mul_ps(scale,_mm256_cvtepi32_ps(_mm256_cvtepi8_epi32(_mm_loadl_epi64((const __m128i*)(z.q+j))))));
        }
    }
}

template<class Q> float qfast(const float *v,int64_t n,Q *q) {
    float m=0;
    __m256 top=_mm256_setzero_ps();
    int64_t k=0;
    for(;k+8<=n;k+=8)top=_mm256_max_ps(top,_mm256_andnot_ps(_mm256_set1_ps(-0.f),_mm256_loadu_ps(v+k)));
    float part[8];_mm256_storeu_ps(part,top);
    for(float f:part)m=std::max(m,f);
    for(;k<n;k++)m=std::max(m,std::abs(v[k]));
    float scale=m>0?127.0f/m:0.0f;
    int64_t i=0;
    for(;i+8<=n;i+=8){
        auto x=_mm256_cvtps_epi32(_mm256_mul_ps(_mm256_loadu_ps(v+i),_mm256_set1_ps(scale)));
        auto a=_mm_packs_epi32(_mm256_castsi256_si128(x),_mm256_extracti128_si256(x,1));
        if constexpr(sizeof(Q)==2) _mm_storeu_si128((__m128i*)(q+i),a);
        else _mm_storel_epi64((__m128i*)(q+i),_mm_packs_epi16(a,a));
    }
    for(;i<n;i++)q[i]=(int8_t)std::nearbyint(v[i]*scale);
    return m/127.f;
}

int64_t blocks(int64_t in) { return (in + kBlock - 1) / kBlock; }

// The file's layout, [tap][out][in], read in place for F32 and F16 weights; F16 from Q8_0, BF16 and int8 copied so,
// int8's rows padded with zeros to whole blocks, a scale each.
// Many laptop CPUs provide 256-bit VNNI without AVX-512.
bool vnni256() {
    static const bool enabled = __builtin_cpu_supports("avxvnni") && !std::getenv("KOH_TEST_AVX2");
    return enabled;
}

// Sign-extend the *same* int8 values for AVX2 vpmaddwd. Limit the extra
// packing to smaller matrices. VNNI already handles byte pairs natively.
bool wideRows(int64_t in,int64_t out) {
    return !vnni256() && out%16==0 && in%32==0 && in<=768 && out<=384;
}
bool pairedRows(int64_t in,int64_t out,int64_t taps) {
    return !vnni256() && taps==1 && in%32==0 && out%16==0 && out>384 && in>=1024;
}
void pack(const Source & w, Format format, Packed & p) {
    p.format = format;
    p.in = w.in;
    p.out = w.out;
    p.k = w.k;
    const int64_t rows = w.k * w.out;
    if ((format == Format::F32 && w.type == DType::F32) || (format == Format::F16 && w.type == DType::F16)) {
        p.values = w.data;
        return;
    }
    if (format == Format::F32) throw std::logic_error("an F32 weight is packed from F32 alone");
    std::vector<float> row((size_t) w.in);
    if (format == Format::F16 || format == Format::BF16) {
        p.store.resize((size_t) (rows * w.in) * 2);
        uint16_t * dst = reinterpret_cast<uint16_t *>(p.store.data());
        parallel_for((rows+63)/64,[&](int64_t blk){
            std::vector<float> row(w.in);
            for (int64_t r=blk*64;r<std::min(rows,blk*64+64);++r){
            source_row(w, r / w.out, r % w.out, row.data());
            int64_t i=0;
            if(format==Format::F16)for(;i+8<=w.in;i+=8)_mm_storeu_si128((__m128i*)(dst+r*w.in+i),_mm256_cvtps_ph(_mm256_loadu_ps(row.data()+i),0));
            for (; i < w.in; i++) dst[r * w.in + i] = format == Format::F16 ? f16_bits(row[(size_t) i]) : bf16_bits(row[(size_t) i]);
            }
        });
    } else {
        const int64_t padded = blocks(w.in) * kBlock;
        const bool paired=pairedRows(w.in,w.out,w.k);
        const bool wide=wideRows(w.in,w.out);
        p.store.assign((size_t) (rows * padded) * (wide ? 2 : 1), 0);
        p.scales.resize((size_t) rows);
        if (vnni256() && w.out%16==0) p.sums.resize(rows);
        int8_t * dst = reinterpret_cast<int8_t *>(p.store.data());
        parallel_for((rows+63)/64,[&](int64_t blk){
            std::vector<float> row(w.in);
            std::vector<int8_t> q(padded);
            for (int64_t r=blk*64;r<std::min(rows,blk*64+64);++r){
            source_row(w, r / w.out, r % w.out, row.data());
            if(w.out%16){p.scales[r]=qfast(row.data(),w.in,dst+r*padded);continue;}
            p.scales[r]=qfast(row.data(),w.in,q.data());
            if (!p.sums.empty()) {
                int32_t total=0;
                for (auto v:q) total+=v;
                p.sums[r]=-128*total;
            }
            if(paired){
                auto out=dst+(r-r%16)*padded+r%16*2;
                for(int64_t k=0;k<padded;k+=2)std::memcpy(out+k*16,q.data()+k,2);
                continue;
            }
            if(wide){
                auto out=reinterpret_cast<int16_t*>(dst)+(r-r%16)*padded+r%16*2;
                for(int64_t k=0;k<padded;k+=2){out[k*16]=q[k];out[k*16+1]=q[k+1];}
                continue;
            }
            auto out=dst+(r-r%16)*padded+r%16*4;
            for(int64_t k=0;k<padded;k+=4)std::memcpy(out+k*16,q.data()+k,4);
            }
        });
    }
    p.values = p.store.data();
}

inline __m256 sin2_ps(__m256 x);
/** The input of a product as the weight's format takes it: float32 (rounded to BF16 for BF16), or int8 rows. */
struct Input {
    std::vector<float> rounded;
    struct Storage {std::vector<int16_t> wide;std::vector<int8_t> q;std::vector<float> scales;};
    static Storage &scratch(){static thread_local Storage mem;return mem;}
    std::vector<int8_t> &q=scratch().q;
    std::vector<float> &scales=scratch().scales;
    std::vector<int16_t> &wide=scratch().wide;
    const float * x;
    int64_t in, padded;

    Input(const Packed & w, const float * x_in, int64_t t, const Snake *act=nullptr) : x(x_in), in(w.in), padded(blocks(w.in) * kBlock) {
        if (w.format == Format::BF16) {
            rounded.resize((size_t) (t * in));
            for (int64_t i = 0; i < t * in; i++) rounded[(size_t) i] = bf16_value(bf16_bits(x_in[i]));
            x = rounded.data();
        } else if (w.format == Format::Int8) {
            scales.resize((size_t)t);
            if(pairedRows(w.in,w.out,w.k)){
                if(wide.size() < (size_t)t*in)wide.resize(t*in);
                for(int64_t i=0;i<t;i++)scales[i]=qfast(x_in+i*in,in,wide.data()+i*in);
                return;
            }
            if(wideRows(w.in,w.out)){
                if(wide.size() < (size_t)t*in)wide.resize(t*in);
                // Consume each activation row while it still fits in L1.
                parallel_for((t+63)/64,[&](int64_t j){
                    alignas(32) float data[768];
                    for(int64_t r=j*64;r<std::min(t,j*64+64);r++){
                        const float *row=x_in+r*in;
                        if(act){
                            for(int64_t i=0;i<in;i+=8){
                                auto z=_mm256_loadu_ps(row+i);
                                auto v=sin2_ps(_mm256_mul_ps(z,_mm256_loadu_ps(act->alpha+i)));
                                _mm256_store_ps(data+i,_mm256_fmadd_ps(v,_mm256_loadu_ps(act->inv_alpha+i),z));
                            }
                            row=data;
                        }
                        scales[r]=qfast(row,in,wide.data()+r*in);
                    }
                });
                return;
            }
            if(q.size() < (size_t)t*padded)q.resize(t*padded);
            parallel_for((t+127)/128,[&](int64_t j){
                for (int64_t r = j*128; r < std::min(t,j*128+128); r++){ if(padded!=in)std::fill(q.data()+r*padded+in,q.data()+(r+1)*padded,0); scales[(size_t) r] = qfast(x_in + r * in, in, &q[(size_t) (r * padded)]); }
            });
        }
    }
};

/**
 * y[n * stride + o] += tap `tap`'s product with input row r, for each (r, n) of `pairs`; int8 adds the row's integer sum
 * times its two scales, as the AVX-512 kernels do.
 */
inline int sum8(__m256i v){
 auto m=_mm_add_epi32(_mm256_castsi256_si128(v), _mm256_extracti128_si256(v,1));
 m=_mm_add_epi32(m,_mm_srli_si128(m,8));
 return _mm_cvtsi128_si32(_mm_add_epi32(m,_mm_srli_si128(m,4)));
}
// Both operands are in [-127,127], so a pair of products fits a signed 16-bit lane.
inline __m256i ipart(__m256i w,__m256i x) {
 return _mm256_madd_epi16(_mm256_maddubs_epi16(_mm256_abs_epi8(x),_mm256_sign_epi8(w,x)),_mm256_set1_epi16(1));
}
template<int N>
void tile(const Packed &w,const Input &in,int64_t r,const std::pair<int64_t,int64_t>* pair,float *y,int64_t stride) {
 const int8_t* b=static_cast<const int8_t*>(w.values)+r*in.padded;
 __m256i acc[N]={};
 const int8_t* rows[N];
 for(int j=0;j<N;j++)rows[j]=in.q.data()+pair[j].first*in.padded;
 for(int64_t i=0;i<in.padded;i+=32){
  auto a=_mm256_loadu_si256((const __m256i*)(b+i));
  for(int j=0;j<N;j++)acc[j]=_mm256_add_epi32(acc[j],ipart(a,_mm256_loadu_si256((const __m256i*)(rows[j]+i))));
 }
 for(int j=0;j<N;j++){
  float &val=y[pair[j].second*stride];
  val=std::fma(float(sum8(acc[j])), w.scales[r]*in.scales[pair[j].first],val);
 }
}
// Kohaku 1.3: process contiguous time slices, retaining each slice on one core
// across filter taps. Keep the original tap order, per-row scales and FMAs.
template<int N>
inline void rows16(const Packed &w,const Input &in,int64_t r,int64_t src,float *y,int64_t stride){
 const int8_t* b=static_cast<const int8_t*>(w.values)+r*in.padded;
 __m256i lo[N]={},hi[N]={};
 const int8_t* p=in.q.data()+src*in.padded;
 for(int64_t i=0;i<in.padded;i+=4){
  auto a=_mm256_loadu_si256((const __m256i*)(b+i*16));
  auto d=_mm256_loadu_si256((const __m256i*)(b+i*16+32));
  #pragma GCC unroll 4
  for(int j=0;j<N;j++){
    int x; std::memcpy(&x,p+j*in.padded+i,4);
    auto z=_mm256_set1_epi32(x);
    lo[j]=_mm256_add_epi32(lo[j],ipart(a,z));
    hi[j]=_mm256_add_epi32(hi[j],ipart(d,z));
  }
 }
 auto s=_mm256_loadu_ps(w.scales.data()+r);
 auto t=_mm256_loadu_ps(w.scales.data()+r+8);
 for(int j=0;j<N;j++){
  float *v=y+j*stride;
  auto x=_mm256_set1_ps(in.scales[src+j]);
  _mm256_storeu_ps(v,_mm256_fmadd_ps(_mm256_cvtepi32_ps(lo[j]),_mm256_mul_ps(s,x),_mm256_loadu_ps(v)));
  _mm256_storeu_ps(v+8,_mm256_fmadd_ps(_mm256_cvtepi32_ps(hi[j]),_mm256_mul_ps(t,x),_mm256_loadu_ps(v+8)));
 }
}
__attribute__((target("avxvnni")))
void rowsVnni(const Packed &w,const Input &in,int64_t r,int64_t src,float *y,int64_t stride){
 const int8_t* b=static_cast<const int8_t*>(w.values)+r*in.padded;
 constexpr int N=4;
 __m256i lo[N],hi[N];
 for(int j=0;j<N;++j){
  lo[j]=_mm256_loadu_si256((const __m256i*)(w.sums.data()+r));
  hi[j]=_mm256_loadu_si256((const __m256i*)(w.sums.data()+r+8));
 }
 const int8_t* p=in.q.data()+src*in.padded;
 for(int64_t i=0;i<in.padded;i+=4){
  auto a=_mm256_loadu_si256((const __m256i*)(b+i*16));
  auto d=_mm256_loadu_si256((const __m256i*)(b+i*16+32));
  #pragma GCC unroll 4
  for(int j=0;j<N;j++){
    int x; std::memcpy(&x,p+j*in.padded+i,4);
    auto z=_mm256_set1_epi32(x^int(0x80808080u));
    lo[j]=_mm256_dpbusd_avx_epi32(lo[j],z,a);
    hi[j]=_mm256_dpbusd_avx_epi32(hi[j],z,d);
  }
 }
 auto s=_mm256_loadu_ps(w.scales.data()+r);
 auto t=_mm256_loadu_ps(w.scales.data()+r+8);
 for(int j=0;j<N;j++){
  float *v=y+j*stride;
  auto x=_mm256_set1_ps(in.scales[src+j]);
  _mm256_storeu_ps(v,_mm256_fmadd_ps(_mm256_cvtepi32_ps(lo[j]),_mm256_mul_ps(s,x),_mm256_loadu_ps(v)));
  _mm256_storeu_ps(v+8,_mm256_fmadd_ps(_mm256_cvtepi32_ps(hi[j]),_mm256_mul_ps(t,x),_mm256_loadu_ps(v+8)));
 }
}
// Keep the eight accumulators in registers. Each input broadcast is
// shared by two independent groups of eight output channels.
template<int N> inline void wide4x16(const Packed &w,const Input &in,int64_t r,int64_t src,float *y,int64_t stride) {
 const auto n=in.padded;
 const int16_t *weights=static_cast<const int16_t*>(w.values)+r*n;
 const int16_t *row=in.wide.data()+src*n;
 const auto zero=_mm256_setzero_si256();
 auto l0=zero,h0=zero,l1=zero,h1=zero,l2=zero,h2=zero,l3=zero,h3=zero;
 for(int64_t i=0;i<n;i+=2){
  const auto a=_mm256_loadu_si256((const __m256i*)(weights+i*16));
  const auto b=_mm256_loadu_si256((const __m256i*)(weights+i*16+16));
  auto accumulate=[&](int j,__m256i &lo,__m256i &hi){
   int x;std::memcpy(&x,row+j*n+i,4);
   const auto z=_mm256_set1_epi32(x);
   lo=_mm256_add_epi32(lo,_mm256_madd_epi16(a,z));
   hi=_mm256_add_epi32(hi,_mm256_madd_epi16(b,z));
  };
  accumulate(0,l0,h0);if constexpr(N==4){accumulate(1,l1,h1);
  accumulate(2,l2,h2);accumulate(3,l3,h3);}
 }
 const auto s=_mm256_loadu_ps(w.scales.data()+r);
 const auto t=_mm256_loadu_ps(w.scales.data()+r+8);
 auto store=[&](int j,__m256i lo,__m256i hi){
  float *v=y+j*stride;
  auto x=_mm256_set1_ps(in.scales[src+j]);
  _mm256_storeu_ps(v,_mm256_fmadd_ps(_mm256_cvtepi32_ps(lo),_mm256_mul_ps(s,x),_mm256_loadu_ps(v)));
  _mm256_storeu_ps(v+8,_mm256_fmadd_ps(_mm256_cvtepi32_ps(hi),_mm256_mul_ps(t,x),_mm256_loadu_ps(v+8)));
 };
 store(0,l0,h0);if constexpr(N==4){store(1,l1,h1);store(2,l2,h2);store(3,l3,h3);}
}

template<bool Transposed>
void slices(const Packed &w,const Input &in,int64_t t,const float *bias,int64_t step,float *y){
 const int64_t stride=Transposed?step:1, pad=Transposed?stride/2:(w.k-1)*step/2;
 const int64_t length=t*stride, chunk=64*stride;
 const bool wide=wideRows(w.in,w.out);
 const int64_t chunks=(length+chunk-1)/chunk;
 const int64_t groups=std::min(w.out/16,(threads()*6+chunks-1)/chunks);
 const int64_t group=16*((w.out/16+groups-1)/groups);
 parallel_for(chunks*groups,[&](int64_t job){
  const int64_t left=job/groups*chunk,right=std::min(length,left+chunk);
  const int64_t first=job%groups*group,last=std::min(w.out,first+group);
  if(first>=last)return;
  for(int64_t i=left;i<right;i++)std::copy(bias+first,bias+last,y+i*w.out+first);
  for(int64_t tap=0;tap<w.k;tap++){
   const int64_t offset=Transposed?tap-pad:pad-tap*step;
   const int64_t begin=std::max<int64_t>(0,(left-offset+stride-1)/stride);
   const int64_t end=std::min(t,(right-offset+stride-1)/stride);
   if(begin>=end)continue;
   for(int64_t o=first;o<last;o+=16){
    int64_t i=begin;
    const auto line=stride*w.out;
    float* dst=y+(begin*stride+offset)*w.out+o;
    if(wide){
     for(;i+4<=end;i+=4)wide4x16<4>(w,in,tap*w.out+o,i,dst+(i-begin)*line,line);
     for(;i<end;i++)wide4x16<1>(w,in,tap*w.out+o,i,dst+(i-begin)*line,line);
     continue;
    }
    if(!w.sums.empty()){
     for(;i+4<=end;i+=4)rowsVnni(w,in,tap*w.out+o,i,dst+(i-begin)*line,line);
    }
    for(;i+4<=end;i+=4)rows16<4>(w,in,tap*w.out+o,i,dst+(i-begin)*line,line);
    for(;i<end;++i)rows16<1>(w,in,tap*w.out+o,i,dst+(i-begin)*line,line);
   }
  }
 });
}
void product(const Packed & w, const Input & in, int64_t tap, const std::vector<std::pair<int64_t, int64_t>> & pairs, float * y, int64_t stride) {
 parallel_for((w.out+15)/16,[&](int64_t block){
  std::vector<float> temp;
  if(w.format!=Format::Int8 && w.format!=Format::F32)temp.resize(w.in);
  for(int64_t o=block*16;o<std::min(w.out,block*16+16);++o){
    const int64_t r=tap*w.out+o;
    if(w.format==Format::Int8){
      size_t i=0;
      for(;i+4<=pairs.size();i+=4)tile<4>(w,in,r,&pairs[i],y+o,stride);
      for(;i<pairs.size();++i)tile<1>(w,in,r,&pairs[i],y+o,stride);
    }else{
      const float *row=static_cast<const float*>(w.values);
      if(w.format==Format::F32)row+=r*w.in;
      else{
        auto h=static_cast<const uint16_t*>(w.values)+r*w.in;
        int64_t i=0;
        if(w.format==Format::F16)
          for(;i+8<=w.in;i+=8)_mm256_storeu_ps(temp.data()+i,_mm256_cvtph_ps(_mm_loadu_si128((const __m128i*)(h+i))));
        for(;i<w.in;i++)temp[i]=w.format==Format::F16?f16_to_f32(h[i]):bf16_value(h[i]);
        row=temp.data();
      }
      for(const auto &[src,n]:pairs)y[n*stride+o]+=dot(row,in.x+src*w.in,w.in);
    }
  }
 });
}
void fill_bias(float * y, int64_t rows, const float * bias, int64_t out) {
    for (int64_t n = 0; n < rows; n++) std::copy(bias, bias + out, y + n * out);
}

// 16 output channels, four frames. Keep signed weights packed to
// one byte per coefficient in the resident model.
template<int R>
inline void pairProduct(const int16_t* w, const int16_t* q, int64_t n, int64_t stride,
                        int32_t* sums){
    auto zero=_mm256_setzero_si256();
    auto a0=zero,b0=zero,a1=zero,b1=zero,a2=zero,b2=zero,a3=zero,b3=zero;
    for(int64_t i=0;i<n;i+=2){
        auto a=_mm256_load_si256((const __m256i*)(w+i*16));
        auto b=_mm256_load_si256((const __m256i*)(w+i*16+16));
        auto step=[&](int j,__m256i &lo,__m256i &hi){
            int x; std::memcpy(&x,q+j*stride+i,4);
            auto z=_mm256_set1_epi32(x);
            lo=_mm256_add_epi32(lo,_mm256_madd_epi16(a,z));
            hi=_mm256_add_epi32(hi,_mm256_madd_epi16(b,z));
        };
        step(0,a0,b0);
        if constexpr(R>1) step(1,a1,b1);
        if constexpr(R>2) step(2,a2,b2);
        if constexpr(R>3) step(3,a3,b3);
    }
    auto write=[&](int j,__m256i lo,__m256i hi){
        auto dst=(__m256i*)(sums+j*16);
        _mm256_storeu_si256(dst,_mm256_add_epi32(lo,_mm256_loadu_si256(dst)));
        _mm256_storeu_si256(dst+1,_mm256_add_epi32(hi,_mm256_loadu_si256(dst+1)));
    };
    write(0,a0,b0);
    if constexpr(R>1) write(1,a1,b1);
    if constexpr(R>2) write(2,a2,b2);
    if constexpr(R>3) write(3,a3,b3);
}

void pairedLinear(const Packed &w,const Input &in,int64_t t,const float *bias,float *y){
    constexpr int64_t tile=512;
    parallel_for(w.out/16,[&](int64_t block){
        const int64_t o=block*16;
        const auto w8=static_cast<const int8_t*>(w.values)+o*w.in;
        alignas(32) int16_t w16[tile*16];
        static thread_local std::vector<int32_t> sums;
        sums.assign(t*16,0);
        for(int64_t k=0;k<w.in;k+=tile){
            const int64_t n=std::min(tile,w.in-k);
            for(int64_t j=0;j<n*16;j+=16){
                auto bytes=_mm_loadu_si128((const __m128i*)(w8+k*16+j));
                _mm256_store_si256((__m256i*)(w16+j),_mm256_cvtepi8_epi16(bytes));
            }
            auto run=[&](auto rows,int64_t i){
                pairProduct<decltype(rows)::value>(w16,in.wide.data()+i*w.in+k,n,w.in,sums.data()+i*16);
            };
            int64_t i=0;
            for(;i+4<=t;i+=4)run(std::integral_constant<int,4>{},i);
            if(t-i==3)run(std::integral_constant<int,3>{},i);
            if(t-i==2)run(std::integral_constant<int,2>{},i);
            if(t-i==1)run(std::integral_constant<int,1>{},i);
        }
        for(int64_t i=0;i<t;i++){
            const auto x=_mm256_set1_ps(in.scales[i]);
            for(int k=0;k<16;k+=8){
                auto s=_mm256_mul_ps(_mm256_loadu_ps(w.scales.data()+o+k),x);
                auto sum=_mm256_cvtepi32_ps(_mm256_loadu_si256((const __m256i*)(sums.data()+i*16+k)));
                _mm256_storeu_ps(y+i*w.out+o+k,_mm256_fmadd_ps(sum,s,_mm256_loadu_ps(bias+o+k)));
            }
        }
    });
}

// Keep the original 8 partial sums and their reduction order. A weight
// vector serves four tokens before the next one is read.
inline float finishDot(__m256 x) {
    auto pairs=_mm256_hadd_ps(x,x);
    auto halves=_mm256_hadd_ps(pairs,pairs);
    return _mm_cvtss_f32(_mm256_castps256_ps128(halves))+
           _mm_cvtss_f32(_mm256_extractf128_ps(halves,1));
}
template<int R>
inline void textTile(const float *x,const uint16_t *weights,int64_t width,
                     const float *bias,float *dst,int64_t stride) {
    auto zero=_mm256_setzero_ps();
    auto a0=zero,b0=zero,a1=zero,b1=zero,a2=zero,b2=zero,a3=zero,b3=zero;
    for(int64_t i=0;i<width;i+=8){
        const auto a=_mm256_cvtph_ps(_mm_loadu_si128((const __m128i*)(weights+i)));
        const auto b=_mm256_cvtph_ps(_mm_loadu_si128((const __m128i*)(weights+width+i)));
        auto step=[&](int j,__m256 &lo,__m256 &hi) {
            auto v=_mm256_loadu_ps(x+j*width+i);
            lo=_mm256_add_ps(lo,_mm256_mul_ps(a,v));
            hi=_mm256_add_ps(hi,_mm256_mul_ps(b,v));
        };
        step(0,a0,b0);
        if constexpr(R>1)step(1,a1,b1);
        if constexpr(R>2)step(2,a2,b2);
        if constexpr(R>3)step(3,a3,b3);
    }
    auto write=[&](int j,__m256 lo,__m256 hi) {
        dst[j*stride]=bias[0]+finishDot(lo);
        dst[j*stride+1]=bias[1]+finishDot(hi);
    };
    write(0,a0,b0);
    if constexpr(R>1)write(1,a1,b1);
    if constexpr(R>2)write(2,a2,b2);
    if constexpr(R>3)write(3,a3,b3);
}

void textLinear(const Packed &w,const float *x,int64_t t,const float *bias,float *y) {
    parallel_for((w.out+15)/16,[&](int64_t group){
        for(int64_t o=16*group;o<std::min(w.out,16*group+16);o+=2){
            auto run=[&](auto rows,int64_t i){
                textTile<decltype(rows)::value>(x+i*w.in,static_cast<const uint16_t*>(w.values)+o*w.in,
                    w.in,bias+o,y+i*w.out+o,w.out);
            };
            int64_t i=0;
            for(;i+4<=t;i+=4)run(std::integral_constant<int,4>{},i);
            if(t-i==3)run(std::integral_constant<int,3>{},i);
            if(t-i==2)run(std::integral_constant<int,2>{},i);
            if(t-i==1)run(std::integral_constant<int,1>{},i);
        }
    });
}

void conv1d(const float * x, int64_t t, const Packed & w, const float * bias, int64_t dilation, float * y) {
    const Input in(w, x, t);
    if(w.format==Format::F16 && w.k==1 && w.in%8==0 && w.out%2==0 && t>0)return textLinear(w,x,t,bias,y);
    if(w.format==Format::Int8 && pairedRows(w.in,w.out,w.k))return pairedLinear(w,in,t,bias,y);
    if(w.format==Format::Int8 && w.out%16==0)return slices<false>(w,in,t,bias,dilation,y);
    const int64_t pad = (w.k - 1) * dilation / 2;
    if (w.format==Format::Int8 && w.out==1 && t>256) {
        parallel_for((t+255)/256,[&](int64_t block) {
            const int64_t from=block*256, to=std::min(t,from+256);
            std::fill(y+from,y+to,bias[0]);
            for (int64_t tap=0;tap<w.k;++tap) {
                const int64_t offset=tap*dilation-pad;
                const auto *weight=static_cast<const int8_t*>(w.values)+tap*in.padded;
                for (int64_t i=std::max(from,-offset);i<std::min(to,t-offset);++i) {
                    const auto *q=in.q.data()+(i+offset)*in.padded;
                    auto acc=_mm256_setzero_si256();
                    for(int64_t j=0;j<in.padded;j+=32)
                        acc=_mm256_add_epi32(acc,ipart(_mm256_loadu_si256((const __m256i*)(weight+j)),_mm256_loadu_si256((const __m256i*)(q+j))));
                    y[i]=std::fma(float(sum8(acc)),w.scales[tap]*in.scales[i+offset],y[i]);
                }
            }
        });
        return;
    }
    fill_bias(y, t, bias, w.out);
    for (int64_t tap = 0; tap < w.k; tap++) {
        static thread_local std::vector<std::pair<int64_t, int64_t>> pairs; pairs.clear();pairs.reserve(t);
        for (int64_t n = 0; n < t; n++) {
            const int64_t src = n + tap * dilation - pad;
            if (src >= 0 && src < t) pairs.push_back({src, n});
        }
        product(w, in, tap, pairs, y, w.out);
    }
}

void conv_transpose(const float * x, int64_t t, const Packed & w, const float * bias, int64_t stride, float * y) {
    const Input in(w, x, t);
    if(w.format==Format::Int8 && w.out%16==0)return slices<true>(w,in,t,bias,stride,y);
    const int64_t pad = stride / 2, n_out = t * stride;
    fill_bias(y, n_out, bias, w.out);
    // Output sample n gets tap n - f * s + pad of each input frame f that reaches it.
    for (int64_t tap = 0; tap < w.k; tap++) {
        static thread_local std::vector<std::pair<int64_t, int64_t>> pairs; pairs.clear();pairs.reserve(t);
        for (int64_t f = 0; f < t; f++) {
            const int64_t n = f * stride + tap - pad;
            if (n >= 0 && n < n_out) pairs.push_back({f, n});
        }
        product(w, in, tap, pairs, y, w.out);
    }
}

inline __m256 sin2_ps(__m256 x) {
    const __m256 qf = _mm256_round_ps(_mm256_mul_ps(x, _mm256_set1_ps(0.63661977236758134f)),
                                           _MM_FROUND_TO_NEAREST_INT | _MM_FROUND_NO_EXC);
    const __m256i q = _mm256_cvtps_epi32(qf);
    __m256 r = _mm256_fnmadd_ps(qf, _mm256_set1_ps(1.5703125f), x);
    r = _mm256_fnmadd_ps(qf, _mm256_set1_ps(4.837256969970703125e-4f), r);
    r = _mm256_fnmadd_ps(qf, _mm256_set1_ps(7.54978995489188216e-8f), r);
    const __m256 r2 = _mm256_mul_ps(r, r);
    __m256 s = _mm256_fmadd_ps(r2, _mm256_set1_ps(-1.9515295891e-4f), _mm256_set1_ps(8.3321608736e-3f));
    s = _mm256_fmadd_ps(s, r2, _mm256_set1_ps(-1.6666654611e-1f));
    s = _mm256_fmadd_ps(_mm256_mul_ps(s, r2), r, r);
    const __m256 s2 = _mm256_mul_ps(s, s);
    return _mm256_blendv_ps(s2,_mm256_sub_ps(_mm256_set1_ps(1.0f),s2),_mm256_castsi256_ps(_mm256_slli_epi32(q,31)));
}

__m256 exp_ps(__m256 x) {
    x = _mm256_min_ps(_mm256_max_ps(x, _mm256_set1_ps(-87.3f)), _mm256_set1_ps(88.7f));
    const __m256 n = _mm256_round_ps(_mm256_mul_ps(x, _mm256_set1_ps(1.44269504088896341f)),
                                          _MM_FROUND_TO_NEAREST_INT | _MM_FROUND_NO_EXC);
    __m256 r = _mm256_fnmadd_ps(n, _mm256_set1_ps(0.693359375f), x);
    r = _mm256_fnmadd_ps(n, _mm256_set1_ps(-2.12194440e-4f), r);
    __m256 p = _mm256_fmadd_ps(_mm256_set1_ps(1.9875691500e-4f), r, _mm256_set1_ps(1.3981999507e-3f));
    p = _mm256_fmadd_ps(p, r, _mm256_set1_ps(8.3334519073e-3f));
    p = _mm256_fmadd_ps(p, r, _mm256_set1_ps(4.1665795894e-2f));
    p = _mm256_fmadd_ps(p, r, _mm256_set1_ps(1.6666665459e-1f));
    p = _mm256_fmadd_ps(p, r, _mm256_set1_ps(5.0000001201e-1f));
    p = _mm256_fmadd_ps(p, _mm256_mul_ps(r, r), _mm256_add_ps(r, _mm256_set1_ps(1.0f)));
    return _mm256_mul_ps(p,_mm256_castsi256_ps(_mm256_slli_epi32(_mm256_add_epi32(_mm256_cvtps_epi32(n),_mm256_set1_epi32(127)),23)));
}

__m256 sigmoid_ps(__m256 x) {
    const __m256 one = _mm256_set1_ps(1.0f);
    return _mm256_div_ps(one, _mm256_add_ps(one, exp_ps(_mm256_sub_ps(_mm256_setzero_ps(), x))));
}

void snake(const float * x, float * y, int64_t t, int64_t c, const float * alpha, const float * inv_alpha) {
    parallel_for((t+255)/256,[&](int64_t part){
      for(int64_t n=part*256;n<std::min(t,(part+1)*256);n++){
        const float *xn=x+n*c;
        float *yn=y+n*c;
        int64_t i=0;
        for(;i+8<=c;i+=8){
         auto z=_mm256_loadu_ps(xn+i);
         auto v=sin2_ps(_mm256_mul_ps(z,_mm256_loadu_ps(alpha+i)));
         _mm256_storeu_ps(yn+i,_mm256_fmadd_ps(v,_mm256_loadu_ps(inv_alpha+i),z));
        }
        for(;i<c;i++){
         float a=std::sin(xn[i]*alpha[i]);
         yn[i]=xn[i]+a*a*inv_alpha[i];
        }
      }
    });
}

void snake_conv1d(const float * x, int64_t t, const Snake & s, float * work, const Packed & w, const float * bias,
                  int64_t dilation, float * y) {
    if(w.format==Format::Int8 && wideRows(w.in,w.out)){
        const Input in(w,x,t,&s);
        return slices<false>(w,in,t,bias,dilation,y);
    }
    snake(x, work, t, w.in, s.alpha, s.inv_alpha);
    conv1d(work, t, w, bias, dilation, y);
}

void snake_conv_transpose(const float * x, int64_t t, const Snake & s, float * work, const Packed & w, const float * bias,
                          int64_t stride, float * y) {
    if(w.format==Format::Int8 && wideRows(w.in,w.out)){
        const Input in(w,x,t,&s);
        return slices<true>(w,in,t,bias,stride,y);
    }
    snake(x, work, t, w.in, s.alpha, s.inv_alpha);
    conv_transpose(work, t, w, bias, stride, y);
}

void residual_units(float * x, int64_t t, const ResidualUnit * us, int n, float * work) {
    for (int j = 0; j < n; j++) {
        const ResidualUnit & u = us[j];
        static thread_local std::vector<float> h,a;
        const size_t dim1=t*u.conv1->out,dim2=t*u.conv2->out;
        // The fused input is fully packed before slices write their
        // output. For equal widths, reuse the codec's existing workspace.
        const bool reuse=u.conv1->format==Format::Int8 && u.conv2->format==Format::Int8 &&
            u.conv1->in==u.conv1->out && u.conv2->in==u.conv1->out && u.conv2->in==u.conv2->out &&
            wideRows(u.conv1->in,u.conv1->out);
        if(!reuse){
            if(h.size()<dim1)h.resize(dim1);
            if(a.size()<dim2)a.resize(dim2);
        }
        float *hidden=reuse?work:h.data();
        float *residual=reuse?work:a.data();
        snake_conv1d(x, t, u.snake1, work, *u.conv1, u.bias1, u.dilation, hidden);
        snake_conv1d(hidden, t, u.snake2, hidden, *u.conv2, u.bias2, 1, residual);
        parallel_for((dim2+8191)/8192,[&](int64_t b){
            for(size_t i=b*8192;i<std::min(dim2,size_t(b+1)*8192);++i)x[i]+=residual[i];
        });
    }
}

// Fixed 64-channel heads. Compute four scores together without changing
// the reduction order of dot() or the softmax normalizer.
inline void scores64(const float *q, const float *keys, int64_t width, float scale, float *scores){
    auto a=_mm256_setzero_ps(),b=a,c=a,d=a;
    for(int i=0;i<64;i+=8){
        auto v=_mm256_loadu_ps(q+i);
        a=_mm256_add_ps(a,_mm256_mul_ps(v,_mm256_loadu_ps(keys+i)));
        b=_mm256_add_ps(b,_mm256_mul_ps(v,_mm256_loadu_ps(keys+i+width)));
        c=_mm256_add_ps(c,_mm256_mul_ps(v,_mm256_loadu_ps(keys+i+2*width)));
        d=_mm256_add_ps(d,_mm256_mul_ps(v,_mm256_loadu_ps(keys+i+3*width)));
    }
    const auto sums=_mm256_hadd_ps(_mm256_hadd_ps(a,b),_mm256_hadd_ps(c,d));
    const auto result=_mm_add_ps(_mm256_castps256_ps128(sums),_mm256_extractf128_ps(sums,1));
    _mm_storeu_ps(scores,_mm_mul_ps(result,_mm_set1_ps(scale)));
}
inline void values64(const float *v, int64_t width, int64_t n, const float *w, float inv, float *y){
    __m256 sums[8]={};
    for(int64_t j=0;j<n;j++){
        auto weight=_mm256_set1_ps(w[j]*inv);
        for(int h=0;h<8;h++)
            sums[h]=_mm256_add_ps(sums[h],_mm256_mul_ps(weight,_mm256_loadu_ps(v+j*width+h*8)));
    }
    for(int h=0;h<8;h++)_mm256_storeu_ps(y+h*8,sums[h]);
}

void attention(const float * q, int64_t n_q, const float * k, const float * v, int64_t n_kv, int64_t heads,
               int64_t head_dim, float scale, float * y) {
    const int64_t width = heads * head_dim;
    parallel_for(heads, [&](int64_t h){
        std::vector<float> w((size_t) n_kv);
        for (int64_t r = 0; r < n_q; r++) {
            const float * qr = q + r * width + h * head_dim;
            float most = -INFINITY;
            int64_t j=0;
            if(head_dim==64){
                for(;j+4<=n_kv;j+=4){
                    scores64(qr,k+j*width+h*64,width,scale,w.data()+j);
                    for(int i=0;i<4;i++)most=std::max(most,w[j+i]);
                }
            }
            for (; j < n_kv; j++) {
                w[(size_t) j] = dot(qr, k + j * width + h * head_dim, head_dim) * scale;
                most = std::max(most, w[(size_t) j]);
            }
            double sum = 0;
            for (int64_t j = 0; j < n_kv; j++) sum += (w[(size_t) j] = std::exp(w[(size_t) j] - most));
            const float inv = (float) (1.0 / sum);
            float * yr = y + r * width + h * head_dim;
            if(head_dim==64){
                values64(v+h*64,width,n_kv,w.data(),inv,yr);
                continue;
            }
            for (int64_t e = 0; e < head_dim; e++) yr[e] = 0;
            for (int64_t j = 0; j < n_kv; j++) {
                const float * vj = v + j * width + h * head_dim;
                const float wj = w[(size_t) j] * inv;
                for (int64_t e = 0; e < head_dim; e++) yr[e] += wj * vj[e];
            }
        }
    });
}

void swiglu(float * a, const float * b, int64_t n) {
    int64_t i=0;
    for(;i+8<=n;i+=8){
      auto v=_mm256_loadu_ps(a+i);
      _mm256_storeu_ps(a+i,_mm256_mul_ps(_mm256_mul_ps(v,sigmoid_ps(v)),_mm256_loadu_ps(b+i)));
    }
    for (; i < n; i++) a[i] = a[i] / (1.0f + std::exp(-a[i])) * b[i];
}

void sigmoid_gate(float * y, const float * g, int64_t n) {
    int64_t i=0;
    for(;i+8<=n;i+=8)_mm256_storeu_ps(y+i,_mm256_mul_ps(_mm256_loadu_ps(y+i),sigmoid_ps(_mm256_loadu_ps(g+i))));
    for (; i < n; i++) y[i] *= 1.0f / (1.0f + std::exp(-g[i]));
}

}  // namespace

const Kernels & plain_kernels() {
    static const Kernels k{vnni256()?"avxvnni":"avx2", Precision::F32, pack, conv1d, conv_transpose, snake, snake_conv1d,
                           snake_conv_transpose, residual_units, attention, swiglu, sigmoid_gate};
    return k;
}

}  // namespace irodori
