#ifndef PL_PACKED_H
#define PL_PACKED_H
// Store each 16x8 block as unsigned offsets from its minimum. Use
// one tag byte plus unmodified samples when packing would expand it.
// Tags 0 and 1 store a single value and a repeated scanline respectively.
// Tag 9 stores 1-bit offsets. Tags 2 through 8 give the number of bits per sample.
#include <string.h>
#ifdef __aarch64__
#include <arm_neon.h>
typedef uint8x16_t U;
#else
// Zig cc lowers these 16-byte operations to the host SIMD instruction
// set. Use memcpy for potentially unaligned packed payloads.
typedef uint8_t U __attribute__((ext_vector_type(16)));
static inline U vld1q_u8(const uint8_t *p){U v;memcpy(&v,p,sizeof v);return v;}
static inline void vst1q_u8(uint8_t *p,U v){memcpy(p,&v,sizeof v);}
static inline U vdupq_n_u8(uint8_t v){return (U)v;}
static inline U vminq_u8(U a,U b){return __builtin_elementwise_min(a,b);}
static inline U vmaxq_u8(U a,U b){return __builtin_elementwise_max(a,b);}
static inline uint8_t vminvq_u8(U a){return __builtin_reduce_min(a);}
static inline uint8_t vmaxvq_u8(U a){return __builtin_reduce_max(a);}
static inline U vandq_u8(U a,U b){return a&b;}
static inline U vorrq_u8(U a,U b){return a|b;}
static inline U vshlq_n_u8(U a,int n){return a<<n;}
static inline U vshrq_n_u8(U a,int n){return a>>n;}
static inline U vsliq_n_u8(U a,U b,int n){
    return (a&(U)(uint8_t)((1u<<n)-1))|(b<<n);
}
#endif
static inline U nib(U a,U b){return vsliq_n_u8(a,b,4);}
static inline U two(U a,U b,U c,U d){return nib(vsliq_n_u8(a,b,2),vsliq_n_u8(c,d,2));}
static uint8_t *pack8(const uint8_t *src,int stride,int width,uint8_t *out){
    int w=width&~15;
    uint8_t *kind=out;out+=w/16;
    for(int x=0;x<w;x+=16){
        U a=vld1q_u8(src+x), b=vld1q_u8(src+x+stride), c=vld1q_u8(src+x+2*stride), d=vld1q_u8(src+x+3*stride);
        U e=vld1q_u8(src+x+4*stride),f=vld1q_u8(src+x+5*stride),g=vld1q_u8(src+x+6*stride),h=vld1q_u8(src+x+7*stride);
        U minrow=vminq_u8(vminq_u8(vminq_u8(a,b),vminq_u8(c,d)),vminq_u8(vminq_u8(e,f),vminq_u8(g,h)));
        U maxrow=vmaxq_u8(vmaxq_u8(vmaxq_u8(a,b),vmaxq_u8(c,d)),vmaxq_u8(vmaxq_u8(e,f),vmaxq_u8(g,h)));
        int lo=vminvq_u8(minrow),p=vmaxvq_u8(maxrow)-lo;
        // Repeated scanlines can still have a high horizontal contrast.
        if(p&&!vmaxvq_u8(maxrow-minrow)){
            *kind++=1;vst1q_u8(out,a);out+=16;continue;
        }
        if(p>=128){
            *kind++=8;
            vst1q_u8(out,a);vst1q_u8(out+16,b);vst1q_u8(out+32,c);vst1q_u8(out+48,d);
            vst1q_u8(out+64,e);vst1q_u8(out+80,f);vst1q_u8(out+96,g);vst1q_u8(out+112,h);out+=128;
            continue;
        }
        *out++=lo;
        if(!p){*kind++=0;continue;}
        U z=vdupq_n_u8(lo);
        a-=z;b-=z;c-=z;d-=z;e-=z;f-=z;g-=z;h-=z;
        if(p==1){
            *kind++=9;
            U ab=vsliq_n_u8(a,b,1),cd=vsliq_n_u8(c,d,1);
            U ef=vsliq_n_u8(e,f,1),gh=vsliq_n_u8(g,h,1);
            vst1q_u8(out,nib(vsliq_n_u8(ab,cd,2),vsliq_n_u8(ef,gh,2)));out+=16;
        }else if(p<4){
            *kind++=2;
            vst1q_u8(out,two(a,b,c,d));vst1q_u8(out+16,two(e,f,g,h));out+=32;
        }else if(p<8){
            // Store a pair of 3-bit rows plus two bits from the g,h pair.
            U gh=vsliq_n_u8(g,h,3);
            *kind++=3;
            vst1q_u8(out,vsliq_n_u8(gh,vsliq_n_u8(a,b,3),2));
            vst1q_u8(out+16,vsliq_n_u8(vshrq_n_u8(gh,2),vsliq_n_u8(c,d,3),2));
            vst1q_u8(out+32,vsliq_n_u8(vshrq_n_u8(gh,4),vsliq_n_u8(e,f,3),2));out+=48;
        }else if(p<16){
            *kind++=4;
            vst1q_u8(out,nib(a,b));vst1q_u8(out+16,nib(c,d));vst1q_u8(out+32,nib(e,f));vst1q_u8(out+48,nib(g,h));out+=64;
        }else if(p<32){
            // Five low bits per row. The spare three bits per byte
            // hold f,g,h split 3+2, 3+2 and 3+1+1 respectively.
            *kind++=5;
            vst1q_u8(out,vsliq_n_u8(a,f,5));vst1q_u8(out+16,vsliq_n_u8(b,g,5));
            vst1q_u8(out+32,vsliq_n_u8(c,h,5));vst1q_u8(out+48,vsliq_n_u8(d,vsliq_n_u8(vshrq_n_u8(f,3),vshrq_n_u8(h,3),2),5));
            vst1q_u8(out+64,vsliq_n_u8(e,vsliq_n_u8(vshrq_n_u8(g,3),vshrq_n_u8(h,4),2),5));
            out+=80;
        }else if(p>=64){
            // Store one low bit from h alongside each 7-bit offset.
            *kind++=7;
            vst1q_u8(out,vsliq_n_u8(h,a,1));
            vst1q_u8(out+16,vsliq_n_u8(vshrq_n_u8(h,1),b,1));
            vst1q_u8(out+32,vsliq_n_u8(vshrq_n_u8(h,2),c,1));
            vst1q_u8(out+48,vsliq_n_u8(vshrq_n_u8(h,3),d,1));
            vst1q_u8(out+64,vsliq_n_u8(vshrq_n_u8(h,4),e,1));
            vst1q_u8(out+80,vsliq_n_u8(vshrq_n_u8(h,5),f,1));
            vst1q_u8(out+96,vsliq_n_u8(vshrq_n_u8(h,6),g,1));out+=112;
        }else{
            *kind++=6;
            vst1q_u8(out,vsliq_n_u8(a,g,6));vst1q_u8(out+16,vsliq_n_u8(b,vshrq_n_u8(g,2),6));vst1q_u8(out+32,vsliq_n_u8(c,vshrq_n_u8(g,4),6));
            vst1q_u8(out+48,vsliq_n_u8(d,h,6));vst1q_u8(out+64,vsliq_n_u8(e,vshrq_n_u8(h,2),6));vst1q_u8(out+80,vsliq_n_u8(f,vshrq_n_u8(h,4),6));out+=96;
        }
    }
    for(int y=0;w<width&&y<8;y++,out+=8)memcpy(out,src+y*stride+w,8);
    return out;
}
static inline U mask(U a,int n){return vandq_u8(a,vdupq_n_u8(n));}
static inline U split6(U a,U b,U c){
    return vorrq_u8(vshrq_n_u8(a,6),vorrq_u8(vshlq_n_u8(vshrq_n_u8(b,6),2),vshlq_n_u8(vshrq_n_u8(c,6),4)));
}
static void unpack8(const uint8_t *src,int stride,int width,uint8_t *out){
    int w=width&~15;
    const uint8_t *kind=src;src+=w/16;
    for(int x=0;x<w;x+=16){
        U a,b,c,d,e,f,g,h;
        int code=*kind++;
        if(code==8){
            a=vld1q_u8(src);b=vld1q_u8(src+16);c=vld1q_u8(src+32);d=vld1q_u8(src+48);e=vld1q_u8(src+64);f=vld1q_u8(src+80);g=vld1q_u8(src+96);h=vld1q_u8(src+112);src+=128;
        }else if(code==1){
            a=b=c=d=e=f=g=h=vld1q_u8(src);src+=16;
        }else if(!code){
            a=b=c=d=e=f=g=h=vdupq_n_u8(*src++);
        }else{
            U z=vdupq_n_u8(*src++);
            a=vld1q_u8(src);
            if(code==9){
                h=vshrq_n_u8(a,7);g=mask(vshrq_n_u8(a,6),1);f=mask(vshrq_n_u8(a,5),1);
                e=mask(vshrq_n_u8(a,4),1);d=mask(vshrq_n_u8(a,3),1);c=mask(vshrq_n_u8(a,2),1);
                b=mask(vshrq_n_u8(a,1),1);a=mask(a,1);src+=16;
            }else if(code==2){
                e=vld1q_u8(src+16);
                b=mask(vshrq_n_u8(a,2),3);c=mask(vshrq_n_u8(a,4),3);d=vshrq_n_u8(a,6);a=mask(a,3);
                f=mask(vshrq_n_u8(e,2),3);g=mask(vshrq_n_u8(e,4),3);h=vshrq_n_u8(e,6);e=mask(e,3);src+=32;
            }else if(code==3){
                c=vld1q_u8(src+16);e=vld1q_u8(src+32);
                U gh=vsliq_n_u8(vsliq_n_u8(a,c,2),e,4);
                g=mask(gh,7);h=mask(vshrq_n_u8(gh,3),7);
                b=vshrq_n_u8(a,5);d=vshrq_n_u8(c,5);f=vshrq_n_u8(e,5);
                a=mask(vshrq_n_u8(a,2),7);c=mask(vshrq_n_u8(c,2),7);e=mask(vshrq_n_u8(e,2),7);src+=48;
            }else if(code==4){
                c=vld1q_u8(src+16);e=vld1q_u8(src+32);g=vld1q_u8(src+48);
                b=vshrq_n_u8(a,4);d=vshrq_n_u8(c,4);f=vshrq_n_u8(e,4);h=vshrq_n_u8(g,4);
                a=mask(a,15);c=mask(c,15);e=mask(e,15);g=mask(g,15);src+=64;
            }else if(code==5){
                b=vld1q_u8(src+16);c=vld1q_u8(src+32);d=vld1q_u8(src+48);e=vld1q_u8(src+64);
                f=mask(vsliq_n_u8(vshrq_n_u8(a,5),vshrq_n_u8(d,5),3),31);
                g=mask(vsliq_n_u8(vshrq_n_u8(b,5),vshrq_n_u8(e,5),3),31);
                h=vsliq_n_u8(vshrq_n_u8(c,5),vsliq_n_u8(vshrq_n_u8(d,7),vshrq_n_u8(e,7),1),3);
                a=mask(a,31);b=mask(b,31);c=mask(c,31);d=mask(d,31);e=mask(e,31);src+=80;
            }else if(code==7){
                b=vld1q_u8(src+16);c=vld1q_u8(src+32);d=vld1q_u8(src+48);
                e=vld1q_u8(src+64);f=vld1q_u8(src+80);g=vld1q_u8(src+96);src+=112;
                U lo=vsliq_n_u8(vsliq_n_u8(a,b,1),vsliq_n_u8(c,d,1),2);
                U hi=vsliq_n_u8(vsliq_n_u8(e,f,1),g,2);
                h=mask(nib(lo,hi),127);
                a=vshrq_n_u8(a,1);b=vshrq_n_u8(b,1);c=vshrq_n_u8(c,1);d=vshrq_n_u8(d,1);
                e=vshrq_n_u8(e,1);f=vshrq_n_u8(f,1);g=vshrq_n_u8(g,1);
            }else{
                b=vld1q_u8(src+16);c=vld1q_u8(src+32);d=vld1q_u8(src+48);e=vld1q_u8(src+64);f=vld1q_u8(src+80);
                g=split6(a,b,c);h=split6(d,e,f);
                a=mask(a,63);b=mask(b,63);c=mask(c,63);d=mask(d,63);e=mask(e,63);f=mask(f,63);src+=96;
            }
            a+=z;b+=z;c+=z;d+=z;e+=z;f+=z;g+=z;h+=z;
        }
        vst1q_u8(out+x,a);vst1q_u8(out+x+stride,b);vst1q_u8(out+x+2*stride,c);vst1q_u8(out+x+3*stride,d);vst1q_u8(out+x+4*stride,e);vst1q_u8(out+x+5*stride,f);vst1q_u8(out+x+6*stride,g);vst1q_u8(out+x+7*stride,h);
    }
    for(int y=0;w<width&&y<8;y++,src+=8)memcpy(out+y*stride+w,src,8);
}

enum { TILE_W=256 };
static int tiles(int stride){return (stride+TILE_W-1)/TILE_W;}
static inline uint8_t *pack_row(const uint8_t *src,int stride,int y,const uint8_t **index,uint8_t *out){
    index+=y/8*tiles(stride);
    for(int x=0;x<stride;x+=TILE_W){
        *index++=out;
        out=pack8(src+x,stride,stride-x<TILE_W?stride-x:TILE_W,out);
    }
    return out;
}
static void unpack_row(const uint8_t **index,int stride,int y,uint8_t *out){
    index+=y/8*tiles(stride);
    for(int x=0;x<stride;x+=TILE_W)
        unpack8(*index++,stride,stride-x<TILE_W?stride-x:TILE_W,out+x);
}
static void pl_restore(const PlSource *v,int c,int y,uint8_t *out){
    unpack_row(v->blocks[c],v->stride/(c?2:1),y,out);
}
#endif
