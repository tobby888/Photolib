// Use the pinned manager's transform and startup checks. Only 8-bit
// ISLOW with baseline quantization tables uses the signed reciprocal.
#define jinit_forward_dct pl_standard_fdct
#include "jcdctmgr.c"
#undef jinit_forward_dct
#include <arm_neon.h>

// D = 8 * quantizer, S is the largest power of two strictly below D.
// Set M = floor(32768*S/D) + 1. For |x| < 16384 the error of x*M/(32768*S)
// is strictly below 1/D, with ties pushed away from zero. The first
// truncation is exact for the final rounding since S is even.
static void signed_quantize(JCOEFPTR out,DCTELEM *table,DCTELEM *data){
    #pragma unroll
    for(int j=0;j<64;j+=8){
        int16x8_t x=vld1q_s16(data+j);
        int16x8_t v=vqdmulhq_s16(x,vld1q_s16(table+j));
        vst1q_s16(out+j,vrshlq_s16(v,vld1q_s16(table+64+j)));
    }
}
static void reciprocal(unsigned q,DCTELEM *table){
    unsigned d=8*q;
    int shift=31-__builtin_clz(d-1);
    table[0]=(32768u<<shift)/d+1;
    table[64]=-shift;
}
static void prepare(j_compress_ptr c){
    start_pass_fdctmgr(c);
    my_fdct_ptr f=(my_fdct_ptr)c->fdct;
    if(f->quantize!=jsimd_quantize)return;
    for(int i=0;i<NUM_QUANT_TBLS;i++)if(f->divisors[i]&&c->quant_tbl_ptrs[i]){
        for(int k=0;k<64;k++){
            unsigned q=c->quant_tbl_ptrs[i]->quantval[k];
            if(!q||q>255)return;
        }
    }
    for(int i=0;i<NUM_QUANT_TBLS;i++)if(f->divisors[i]&&c->quant_tbl_ptrs[i]){
        for(int k=0;k<64;k++)reciprocal(c->quant_tbl_ptrs[i]->quantval[k],f->divisors[i]+k);
    }
    f->quantize=signed_quantize;
}
void jinit_forward_dct(j_compress_ptr c){
    pl_standard_fdct(c);
    if(c->dct_method==JDCT_ISLOW)c->fdct->start_pass=prepare;
}
