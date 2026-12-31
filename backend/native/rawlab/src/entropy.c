// Use the unchanged decoder from the pinned turbo source for scan setup,
// progressive tables, suspension, restart markers and exceptional blocks.
// Only full-resolution sequential scans enter the extra MCU routine below.
#define jinit_huff_decoder pl_standard_init
#include "jdhuff.c"
#undef jinit_huff_decoder
#include <stdint.h>

enum { PREFIX=13 };
typedef struct {
    huff_entropy_decoder standard;
    const uint32_t *ac[D_MAX_BLOCKS_IN_MCU];
} quick_decoder;

static inline int magnitude(unsigned bits,int n){
    return bits < (1u<<n)/2 ? (int)bits+1-(1<<n) : (int)bits;
}

static inline int symbol(const d_derived_tbl *table,uint64_t bits,int *width){
    int entry=table->lookup[bits>>56];
    int n=entry>>8;
    if(n<=8){*width=n;return entry&255;}
    for(;n<=16;n++){
        int code=bits>>(64-n);
        if(code<=table->maxcode[n]){
            *width=n;
            return table->pub->huffval[code+table->valoffset[n]];
        }
    }
    return -1;
}

static inline int top_up(const uint8_t **cursor,uint64_t *bits,int *left){
    if(*left>=32)return 1;
    const uint8_t *p=*cursor;
    uint32_t word;
    memcpy(&word,p,4);
    // Only byte stuffing and markers need byte-at-a-time reads.
    if(((~word-0x01010101u)&word&0x80808080u)==0){
#if __BYTE_ORDER__ == __ORDER_LITTLE_ENDIAN__
        word=__builtin_bswap32(word);
#endif
        p+=4;
    }else{
        word=0;
        for(int j=0;j<4;j++){
            unsigned byte=*p++;
            if(byte==255&&*p++!=0)return 0;
            word=(word<<8)|byte;
        }
    }
    *cursor=p;
    *bits|=(uint64_t)word<<(32-*left);
    *left+=32;
    return 1;
}

// Below 16 bits, six unstuffed bytes always fit in the reservoir.
// Leave the two low bytes unconsumed. For FF, let top_up handle stuffing.
static inline int extend_bits(const uint8_t **cursor,uint64_t *bits,int *left){
    const uint8_t *p=*cursor;
    uint64_t word;
    memcpy(&word,p,8);
#if __BYTE_ORDER__ == __ORDER_LITTLE_ENDIAN__
    word=__builtin_bswap64(word);
#endif
    word>>=16;
    if(((~word-0x010101010101ull)&word&0x808080808080ull)!=0)
        return top_up(cursor,bits,left);
    *cursor=p+6;
    *bits|=word<<(16-*left);
    *left+=48;
    return 1;
}

static boolean quick_mcu(j_decompress_ptr d,JBLOCKROW *blocks){
    quick_decoder *q=(quick_decoder*)d->entropy;
    huff_entropy_ptr h=&q->standard;
    // Even a malformed block can consume at most 64*(16+15) bits,
    // plus lookahead and stuffing. Commit the cursor only on success.
    if(!blocks||d->src->bytes_in_buffer<512u*d->blocks_in_MCU||
       d->unread_marker||h->pub.insufficient_data||
       (d->restart_interval&&!h->restarts_to_go))return decode_mcu(d,blocks);
    int left=h->bitstate.bits_left;
    if((unsigned)left>=64)return decode_mcu(d,blocks);
    uint64_t bits=(uint64_t)h->bitstate.get_buffer<<(63-left)<<1;
    const uint8_t *cursor=d->src->next_input_byte;
    savable_state dc=h->saved;
    for(int i=0;i<d->blocks_in_MCU;i++){
        int width;
        if(!blocks[i]||(left<16&&!extend_bits(&cursor,&bits,&left)))goto retry;
        int count=symbol(h->dc_cur_tbls[i],bits,&width);
        if((unsigned)count>15)goto retry;
        if(left<width+count&&!top_up(&cursor,&bits,&left))goto retry;
        // A 16-bit window keeps the shift defined even for zero-width DC.
        unsigned a=(unsigned)((bits<<width)>>48)>>(16-count);
        int delta=magnitude(a,count);
        int channel=d->MCU_membership[i];
        dc.last_dc_val[channel]=(int)((unsigned)dc.last_dc_val[channel]+delta);
        JCOEF *out=*blocks[i];
        out[0]=(JCOEF)dc.last_dc_val[channel];
        bits<<=width+count;
        left-=width+count;
        const uint32_t *ac=q->ac[i];
        int k=0;
        while(k<63){
            if(left<PREFIX&&!extend_bits(&cursor,&bits,&left))goto retry;
            uint32_t entry=ac[bits>>(64-PREFIX)];
            int value;
            // Each 16-bit half holds cumulative length (4), step (4) and
            // signed value (8). A zero step in the first half means EOB.
            if(entry>>16){
                int len=(entry>>16)&15;
                int step=(entry>>4)&15;
                k+=step;
                value=(int8_t)(entry>>8);
                if(!value||k>=63){
                    len=entry&15;
                    if(k>63)goto retry;
                    if(k==63)out[jpeg_natural_order[63]]=(JCOEF)value;
                    bits<<=len;left-=len;
                    break;
                }
                left-=len;
                bits<<=len;
                out[jpeg_natural_order[k]]=(JCOEF)value;
                k+=(entry>>20)&15;
                value=(int8_t)(entry>>24);
                if(!value)break;
                if(k>=64)goto retry;
            }else{
                // A known Huffman prefix can still require extra magnitude bits.
                int code=entry>>8;
                width=(entry>>4)&15;
                if(!entry){
                    if(!top_up(&cursor,&bits,&left))goto retry;
                    code=symbol(h->ac_cur_tbls[i],bits,&width);
                    if(code<0)goto retry;
                }
                count=code&15;
                if(left<width+count&&!top_up(&cursor,&bits,&left))goto retry;
                k+=1+(code>>4);
                bits<<=width;
                left-=width;
                if(!count){
                    if(code!=240)break;
                    continue;
                }
                if(k>=64)goto retry;
                value=magnitude(bits>>(64-count),count);
                bits<<=count;
                left-=count;
            }
            out[jpeg_natural_order[k]]=(JCOEF)value;
        }
    }
    h->saved=dc;
    h->bitstate.bits_left=left;
    h->bitstate.get_buffer=(bits>>1)>>(63-left);
    d->src->bytes_in_buffer-=cursor-d->src->next_input_byte;
    d->src->next_input_byte=cursor;
    if(d->restart_interval)h->restarts_to_go--;
    return TRUE;
retry:
    return decode_mcu(d,blocks);
}

static void quick_start(j_decompress_ptr d){
    start_pass_huff_decoder(d);
    d->entropy->decode_mcu=decode_mcu;
    huff_entropy_ptr h=(huff_entropy_ptr)d->entropy;
    if(BIT_BUF_SIZE!=64||HUFF_LOOKAHEAD!=8||DCTSIZE2!=64||
       d->comps_in_scan!=d->num_components||d->data_precision!=8||
       d->scale_num!=d->scale_denom||
       (size_t)d->image_width*d->image_height<262144)return;
    for(int i=0;i<d->blocks_in_MCU;i++)
        if(!h->dc_needed[i]||!h->ac_needed[i])return;
    quick_decoder *q=(*d->mem->alloc_small)((j_common_ptr)d,JPOOL_IMAGE,sizeof(*q));
    q->standard=*h;
    for(int i=0;i<d->blocks_in_MCU;i++){
        int prev=0;
        while(h->ac_cur_tbls[prev]!=h->ac_cur_tbls[i])prev++;
        if(prev!=i){q->ac[i]=q->ac[prev];continue;}
        uint32_t *ac=(*d->mem->alloc_large)((j_common_ptr)d,JPOOL_IMAGE,sizeof(*ac)<<PREFIX);
        q->ac[i]=ac;
        for(unsigned j=0;j<(1u<<PREFIX);j++){
            uint64_t bits=(uint64_t)j<<(64-PREFIX);
            int width;
            int code=symbol(h->ac_cur_tbls[i],bits,&width);
            ac[j]=0;
            if(code<0||width>PREFIX)continue;
            if(code>=240||(code&15)>7||width+(code&15)>PREFIX){
                // A zero length marks a partial entry. Save only the
                // Huffman symbol and its width, including for ZRL.
                ac[j]=code<<8|width<<4;
                continue;
            }
            int size=code&15;
            int step=size?1+(code>>4):0;
            int value=size?magnitude((bits<<width)>>(64-size),size):0;
            ac[j]=(uint8_t)value<<8 | step<<4 | (width+size);
        }
        // The low half stays intact, so a second lookup may reference
        // any slot, including one already expanded. When only one code
        // fits, a zero step repeats its store without consuming more bits.
        for(unsigned j=0;j<(1u<<PREFIX);j++){
            uint16_t a=ac[j];
            int n=a&15;
            if(!n)continue;
            uint16_t b=ac[(j<<n)&((1<<PREFIX)-1)];
            if(!(b&15)||n+(b&15)>PREFIX||!(a>>8))b=a&0xff00u;
            ac[j]=((uint32_t)(b+n)<<16)|a;
        }
    }
    d->entropy=&q->standard.pub;
    d->entropy->decode_mcu=quick_mcu;
}

void jinit_huff_decoder(j_decompress_ptr d){
    pl_standard_init(d);
    d->entropy->start_pass=quick_start;
}
