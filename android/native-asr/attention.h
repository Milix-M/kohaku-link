// The attention matrices and the first convolution are already row major.
// Pack eight output channels once, then reuse the same ordered NEON kernel.
void kohaku_accumulate(const float *x,const float *w,float *y,
                       int rows,int inputs,int outputs) {
    float tile[SPAN*8] __attribute__((aligned(64)));
    for(int k=0;k<inputs;k+=SPAN){
        int n=inputs-k<SPAN?inputs-k:SPAN;
        int m=n&~3;
        for(int col=0;col<outputs;col+=8){
            int width=outputs-col<8?outputs-col:8;
            if(width==8){
                for(int i=0;i<m;i++){
                    const float *p=w+(k+i)*outputs+col;
                    vst1q_f32(tile+i*8,vld1q_f32(p));
                    vst1q_f32(tile+i*8+4,vld1q_f32(p+4));
                }
                if(m)neon8(x+k,tile,y+col,rows,m,outputs,inputs);
                for(int i=m;i<n;i++){
                    const float *p=w+(k+i)*outputs+col;
                    for(int r=0;r<rows;r++){
                        float *q=y+r*outputs+col;
                        float v=x[r*inputs+k+i];
                        vst1q_f32(q,vmlaq_n_f32(vld1q_f32(q),vld1q_f32(p),v));
                        vst1q_f32(q+4,vmlaq_n_f32(vld1q_f32(q+4),vld1q_f32(p+4),v));
                    }
                }
            }else{
                for(int r=0;r<rows;r++){
                    float *q=y+r*outputs+col;
                    for(int i=0;i<n;i++){
                        const float *p=w+(k+i)*outputs+col;
                        float v=x[r*inputs+k+i];
                        for(int j=0;j<width;j++)q[j]+=p[j]*v;
                    }
                }
            }
        }
    }
}
