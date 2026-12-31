#define JPEG_INTERNALS
#include "jinclude.h"
#include "jpeglib.h"
#include "jchuff.h"
#include "../simd/arm/jchuff.h"
#include "nonzeros.h"

// Use the pinned bit writer and stuffing rules, but allow unaligned
// JPEG destinations without a misaligned uint64_t store.
static inline JOCTET *emit(JOCTET *buffer,uint64_t word){
    if((~word-0x0101010101010101ull)&word&0x8080808080808080ull){
        #pragma unroll
        for(int j=56;j>=0;j-=8)EMIT_BYTE(word>>j)
    }else{
        word=__builtin_bswap64(word);
        memcpy(buffer,&word,8);
        buffer+=8;
    }
    return buffer;
}
#undef FLUSH
#define FLUSH() buffer=emit(buffer,put_buffer);

JOCTET *jsimd_huff_encode_one_block_neon(void *state,JOCTET *buffer,
                            JCOEFPTR block,int last_dc_val,c_derived_tbl *dc,
                            c_derived_tbl *ac){
    working_state *s=state;
    int free_bits=s->cur.free_bits;
    uint64_t put_buffer=s->cur.put_buffer;
    // The scan mask skips zero runs without constructing a permuted block.
    // Only a zero DC delta needs the extra low bit to keep clz defined.
    uint64_t nz=nonzeros(block)&~1ull;
    int x=block[0]-last_dc_val;
    unsigned nbits=31-__builtin_clz(2u*abs(x)+1);
    unsigned diff=(x-(x<0))&((1u<<nbits)-1);
    PUT_CODE(dc->ehufco[nbits],dc->ehufsi[nbits],diff)
    int prev=0;
    // Baseline AC amplitudes fit in ten bits. Store sign-adjusted bits
    // below the four-bit length. -clz(magnitude) mod 16 equals that length.
    uint16_t packed[64];
    #pragma unroll
    for(int i=0;i<64;i+=8){
        int16x8_t p=vld1q_s16(block+i);
        int16x8_t a=vabsq_s16(p);
        int16x8_t z=vclzq_s16(a);
        uint16x8_t invert=vshlq_u16(vcltzq_s16(p),vnegq_s16(z));
        uint16x8_t val=veorq_u16(vreinterpretq_u16_s16(a),invert);
        vst1q_u16(packed+i,vsliq_n_u16(val,vreinterpretq_u16_s16(vnegq_s16(z)),12));
    }
    while(nz){
        int k=__builtin_ctzll(nz);
        nz&=nz-1;
        unsigned val=packed[pl_zigzag[k]];
        int run=k-prev-1;
        prev=k;
        while(run>=16){
            PUT_BITS(ac->ehufco[240],ac->ehufsi[240])
            run-=16;
        }
        nbits=val>>12;
        diff=val&4095;
        int code=run*16+nbits;
        PUT_CODE(ac->ehufco[code],ac->ehufsi[code],diff)
    }
    if(prev!=63)PUT_BITS(ac->ehufco[0],ac->ehufsi[0])
    s->cur.free_bits=free_bits;
    s->cur.put_buffer=put_buffer;
    return buffer;
}
