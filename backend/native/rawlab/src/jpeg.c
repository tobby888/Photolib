// Each worker encodes a whole number of 4:2:0 MCU rows. JPEG restart
// markers reset all DC predictors, so entropy data can be joined in order
// without holding either a full RGB image or its DCT coefficients.
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <stdint.h>
#include <string.h>
#include <setjmp.h>
#include <jpeglib.h>
#include "jpeg_platform.h"
#include "codec.h"
#include "packed.h"
#include "compact.h"
#include <errno.h>

extern int rr_rows(const void*,int,int,int,int,uint8_t*);
enum { ROWS = 16, WORKERS = 8 };
struct strip {
    struct jpeg_error_mgr errors;
    struct jpeg_compress_struct encoder;
    jmp_buf jump;
    struct jpeg_destination_mgr dest;
    const PlSource *view;
    int w,h,y,n,quality,interval,ok;
    uint8_t *rgb,*bytes,*spill;
    int cached,dual,probe;
    size_t higher,cutoff;
    size_t cap,size;
};
static void fail(j_common_ptr c){longjmp(((struct strip*)c->err)->jump,1);}
static void start(j_compress_ptr c){
    struct strip *s=(struct strip*)c->err;
    s->size=0;
    c->dest->next_output_byte=s->bytes;
    c->dest->free_in_buffer=s->cap;
}
static boolean overflow(j_compress_ptr c){
    struct strip *s=(struct strip*)c->err;
    if(!s->spill)fail((j_common_ptr)c);
    s->size+=s->cap;
    // Only discarded bytes enter this ring. Keep the header intact.
    if(s->cap>16384)s->cap=16384;
    c->dest->next_output_byte=s->spill;
    c->dest->free_in_buffer=s->cap;
    return TRUE;
}
static void finish(j_compress_ptr c){
    struct strip *s=(struct strip*)c->err;
    s->size+=s->cap-c->dest->free_in_buffer;
}
// Centre-aligned fixed-point linear interpolation for resized planes.
static inline unsigned coord(int x,int src,int dst){
    int t=((2LL*x+1)*src*128/dst)-128;
    return t<0?0:t>256*(src-1)?256*(src-1):t;
}
static inline uint8_t blend(const uint8_t *a,const uint8_t *b,int dx,int tx,int ty){
    int u=a[0]*256+(a[dx]-a[0])*tx;
    int v=b[0]*256+(b[dx]-b[0])*tx;
    return (256*u+(v-u)*ty+32768)>>16;
}
#ifdef __aarch64__
// Eight adjacent output positions span at most 30 source pixels for a
// reduction up to 4:1. Keep the same full 16 fractional bits as blend().
static inline uint16x8_t interp(uint8x16x2_t row,uint8x8_t index,uint16x8_t weight){
    uint8x8_t a=vqtbl2_u8(row,index);
    uint8x8_t b=vqtbl2_u8(row,vadd_u8(index,vdup_n_u8(1)));
    return vmlaq_u16(vshll_n_u8(a,8),vsubl_u8(b,a),weight);
}
static inline uint8x8x3_t gather8(const uint8_t *a,const uint8_t *b,uint8x8_t index,
                                 uint8x8_t weight,int y){
    uint8x16x3_t top=vld3q_u8(a),bottom=vld3q_u8(b),top2=vld3q_u8(a+48),bottom2=vld3q_u8(b+48);
    uint8x8x3_t result;
    for(int c=0;c<3;c++){
        uint16x8_t x=interp((uint8x16x2_t){top.val[c],top2.val[c]},index,vmovl_u8(weight));
        uint16x8_t z=interp((uint8x16x2_t){bottom.val[c],bottom2.val[c]},index,vmovl_u8(weight));
        uint32x4_t lo=vmull_n_u16(vget_low_u16(x),256-y),hi=vmull_n_u16(vget_high_u16(x),256-y);
        lo=vmlal_n_u16(lo,vget_low_u16(z),y);
        hi=vmlal_n_u16(hi,vget_high_u16(z),y);
        result.val[c]=vmovn_u16(vrshrn_high_n_u32(vrshrn_n_u32(lo,16),hi,16));
    }
    return result;
}
// EXIF 5..8. Each transpose stage doubles the width of a lane.
// Channel deinterleaving keeps all eight rows aligned to whole RGB triples.
static inline void transpose8(uint8x8x3_t m[8]){
    for(int c=0;c<3;c++){
        uint8x8x2_t a[4];
        uint16x4x2_t b[4];
        for(int k=0;k<4;k++)a[k]=vtrn_u8(m[2*k].val[c],m[2*k+1].val[c]);
        for(int k=0;k<4;k++){
            int t=k&2;
            b[k]=vtrn_u16(vreinterpret_u16_u8(a[t].val[k&1]),vreinterpret_u16_u8(a[t+1].val[k&1]));
        }
        for(int k=0;k<4;k++){
            uint32x2x2_t d=vtrn_u32(vreinterpret_u32_u16(b[k&1].val[k>>1]),
                                    vreinterpret_u32_u16(b[2+(k&1)].val[k>>1]));
            m[k].val[c]=vreinterpret_u8_u32(d.val[0]);
            m[k+4].val[c]=vreinterpret_u8_u32(d.val[1]);
        }
    }
}

#endif
// At original dimensions all eight transforms are permutations. Only
// rotated or mirrored rows need scratch space, and no resampling is needed.
static void oriented(struct strip *s,JSAMPROW lines[ROWS]){
    const PlSource *v=s->view;
    int o=v->orientation,w=s->w,sw=v->width,h=v->height;
    if(o<5){
        for(int j=0;j<s->n;j++){
            int y=(o==3||o==4)?h-1-s->y-j:s->y+j;
            const uint8_t *p=v->rgb+3UL*y*sw;
            if(o==1||o==4){lines[j]=(JSAMPROW)p;continue;}
            uint8_t *q=lines[j]=s->rgb+3UL*j*w;
            int i=0;
#ifdef __aarch64__
            for(;i+8<=w;i+=8){
                uint8x8x3_t z=vld3_u8(p+3*(w-i-8));
                for(int c=0;c<3;c++)z.val[c]=vrev64_u8(z.val[c]);
                vst3_u8(q+3*i,z);
            }
#endif
            for(;i<w;i++)memcpy(q+3*i,p+3*(w-i-1),3);
        }
        return;
    }
    int flipx=o==7||o==8,flipy=o==6||o==7;
    for(int j=0;j<s->n;j++)lines[j]=s->rgb+3UL*j*w;
    for(int j=0;j<s->n;j+=8){
        int i=0;
#ifdef __aarch64__
        if(j+8<=s->n){
            int x=flipx?sw-8-s->y-j:s->y+j;
            for(;i+8<=w;i+=8){
                uint8x8x3_t m[8];
                for(int k=0;k<8;k++){
                    int y=flipy?h-1-i-k:i+k;
                    m[k]=vld3_u8(v->rgb+3UL*(y*sw+x));
                }
                transpose8(m);
                for(int k=0;k<8;k++)vst3_u8(lines[j+(flipx?7-k:k)]+3*i,m[k]);
            }
        }
#endif
        for(;i<w;i++){
            int y=flipy?h-1-i:i;
            const uint8_t *p=v->rgb+3UL*y*sw;
            for(int k=j;k<s->n&&k<j+8;k++){
                int x=flipx?sw-1-s->y-k:s->y+k;
                memcpy(lines[k]+3*i,p+3*x,3);
            }
        }
    }
}
static int pixels(struct strip *s, JSAMPROW lines[ROWS]){
    const PlSource *v=s->view;
    if(v->raw || (!v->rgb && !v->yuv)){
        if(!s->cached && rr_rows(v->raw,s->w,s->h,s->y,s->n,s->rgb))return 1;
    }else{
        int o=v->orientation, sw=v->width, sh=v->height;
        int ow=o>=5?sh:sw, oh=o>=5?sw:sh;
        if(s->w==ow&&s->h==oh){oriented(s,lines);return 0;}
        // Walk the source in its original scanline order. Rotation swaps
        // the output strides. Compute branch-free taps once per column.
        int rotate=o>=5;
        int x0=rotate?s->y:0, width=rotate?s->n:s->w;
        int y0=rotate?0:s->y, height=rotate?s->w:s->n;
        int dx=rotate?3*s->w:3,dy=rotate?3:3*s->w;
        for(int start=0;start<width;start+=256){
            struct { int pos; uint8_t step,frac; } col[256];
            int n=width-start<256?width-start:256;
            for(int i=0;i<n;i++){
                int x=coord(x0+start+i,sw,rotate?s->h:s->w);
                if(o==2||o==3||o==7||o==8)x=256*(sw-1)-x;
                col[i].pos=3*(x>>8);
                col[i].step=(x&255)?3:0;
                col[i].frac=x&255;
            }
#ifdef __aarch64__
            struct { int from; uint8x8_t index,weight; } spans[32];
            int end=sw>=32&&sw<=4*(rotate?s->h:s->w)?n&~7:0;
            for(int i=0;i<end;i+=8){
                // Clamp the 32-pixel read, including reversed source rows.
                int base=col[i].pos<col[i+7].pos?col[i].pos:col[i+7].pos;
                if(base>3*(sw-32))base=3*(sw-32);
                uint8_t index[8],weight[8];
                for(int k=0;k<8;k++){
                    index[k]=(col[i+k].pos-base)/3;
                    weight[k]=col[i+k].frac;
                }
                spans[i/8].from=base;
                spans[i/8].index=vld1_u8(index);
                spans[i/8].weight=vld1_u8(weight);
            }
#else
            const int end=0;
#endif
            for(int j=0;j<height;j++){
                int y=coord(y0+j,sh,rotate?s->w:s->h);
                if(o==3||o==4||o==6||o==7)y=256*(sh-1)-y;
                const uint8_t *a=v->rgb+3UL*(y>>8)*sw;
                const uint8_t *b=a+((y&255)?3*sw:0);
                uint8_t *out=s->rgb+j*dy+start*dx;
#ifdef __aarch64__
                for(int i=0;i<end;i+=8){
                    int x=spans[i/8].from;
                    uint8x8x3_t v=gather8(a+x,b+x,spans[i/8].index,spans[i/8].weight,y&255);
                    if(!rotate)vst3_u8(out+i*3,v);
                    else{
                        vst3_lane_u8(out+(i+0)*dx,v,0);
                        vst3_lane_u8(out+(i+1)*dx,v,1);
                        vst3_lane_u8(out+(i+2)*dx,v,2);
                        vst3_lane_u8(out+(i+3)*dx,v,3);
                        vst3_lane_u8(out+(i+4)*dx,v,4);
                        vst3_lane_u8(out+(i+5)*dx,v,5);
                        vst3_lane_u8(out+(i+6)*dx,v,6);
                        vst3_lane_u8(out+(i+7)*dx,v,7);
                    }
                }
#endif
                for(int i=end;i<n;i++){
                    int x=col[i].pos;
                    for(int k=0;k<3;k++)
                        out[i*dx+k]=blend(a+x+k,b+x+k,col[i].step,col[i].frac,y&255);
                }
            }
        }
    }
    for(int i=0;i<s->n;i++)lines[i]=s->rgb+(size_t)i*s->w*3;
    return 0;
}
static void planar(struct strip *s,JSAMPARRAY rows[3]){
    const PlSource *v=s->view;
    size_t plane=(size_t)v->stride*((v->height+15)&~15);
    for(int c=0;c<3;c++){
        int d=c?2:1, pitch=v->stride/d;
        const uint8_t *src=v->yuv+(c?plane+(c-1)*plane/4:0);
        int oh=(s->h+d-1)/d;
        if(v->blocks[0]){
            uint8_t *buf=s->rgb+(c?(16+4*(c-1))*v->stride:0);
            pl_restore(v,c,s->y/d,buf);
            if(!c)pl_restore(v,c,s->y+8,buf+8*pitch);
            src=buf;
        }
        for(int j=0;j<16/d;j++){
            int y=s->y/d+j;
            if(y>=oh)y=oh-1;
            if(v->blocks[0])y-=s->y/d;
            // pad_planes has already replicated the final sample.
            rows[c][j]=(JSAMPROW)(src+y*pitch);
        }
    }
}
static void encode(void *context,size_t index){
    struct strip *s=(struct strip*)context+index;
    s->ok=0;
    JSAMPROW lines[32];
    JSAMPARRAY rows[]={lines,lines+16,lines+24};
    if(!s->view->yuv&&pixels(s,lines))return;
    if(setjmp(s->jump))return;
    struct jpeg_compress_struct *c=&s->encoder;
    if(!c->mem){
        c->err=jpeg_std_error(&s->errors);
        c->err->error_exit=fail;
        jpeg_create_compress(c);
        s->dest=(struct jpeg_destination_mgr){.init_destination=start,.empty_output_buffer=overflow,.term_destination=finish};
        c->dest=&s->dest;
        c->image_width=s->w;
        c->image_height=s->n;
        c->input_components=3;
        c->in_color_space=s->view->yuv?JCS_YCbCr:JCS_RGB;
        jpeg_set_defaults(c);
        c->raw_data_in=s->view->yuv!=NULL;
        jpeg_set_quality(c,s->quality,TRUE);
        if(s->view->native420&&(!s->view->rich||s->view->scaled)&&s->quality>=82&&s->quality<97){
            JQUANT_TBL luma=*c->quant_tbl_ptrs[0];
            jpeg_set_quality(c,s->quality-4,TRUE);
            *c->quant_tbl_ptrs[0]=luma;
        }
        if(s->view->compact&&s->quality<97){
            // Trade mid-band luminance bits for less abrupt loss at
            // high spatial frequencies in small, resized photographs.
            if(s->view->scaled){
                UINT16 *q=c->quant_tbl_ptrs[0]->quantval;
                for(int i=1;i<64;i++){
                    int f=i%8+i/8;
                    int scale=f>=7?77:f>=3?111:100;
                    // Preserve axial coefficients after strong reduction.
                    if(s->view->compact==2&&(i<8||i%8==0))scale=80;
                    q[i]=(q[i]*scale+50)/100;
                }
            }
            for(int k=0;k<2;k++){
                *c->dc_huff_tbl_ptrs[k]=compact[2*k];
                *c->ac_huff_tbl_ptrs[k]=compact[2*k+1];
            }
        }
        c->restart_interval=s->interval;
    }
    c->image_height=s->n;
    if(s->dual){
        // Count the next quality on the same rendered rows.
        // The candidate overwrites the temporary entropy bytes immediately.
        jpeg_set_quality(c,s->quality+1,TRUE);
        jpeg_start_compress(c,TRUE);
        if(jpeg_write_scanlines(c,lines,s->n)!=(unsigned)s->n)return;
        jpeg_finish_compress(c);
        s->higher=s->size;
        jpeg_set_quality(c,s->quality,TRUE);
    }
    jpeg_start_compress(c,TRUE);

    if(s->view->yuv){
        for(int j=0;j<s->n;j+=ROWS){
            if(s->probe)s->y=((s->probe-1+j+8)*(s->h/ROWS-1)/128)*ROWS;
            planar(s,rows);
            if(jpeg_write_raw_data(c,rows,ROWS)!=ROWS)return;
            // This probe only answers a size comparison. Even one worker's
            // emitted prefix is a lower bound on the final sample length.
            if(s->cutoff&&s->size+s->cap-s->dest.free_in_buffer>s->cutoff){
                finish(c);
                s->ok=1;
                return;
            }
            s->y+=ROWS;
        }
    }else if(jpeg_write_scanlines(c,lines,s->n)!=(unsigned)s->n)return;
    jpeg_finish_compress(c);
    s->ok=1;
}
// Inspect only our own baseline JPEG header. Restore the image height
// in SOF0. The DRI interval was set identically for every strip.
static size_t header(struct strip *s,int h){
    uint8_t *p=s->bytes;
    int sof=0,dri=0;
    for(size_t i=2;i+4<=s->size;){
        if(p[i]!=255)return 0;
        int marker=p[i+1];
        size_t len=p[i+2]*256+p[i+3];
        if(len<2||i+2+len>s->size)return 0;
        if(marker==0xc0 && len==17){
            p[i+5]=h>>8;
            p[i+6]=h&255;
            sof=1;
        }
        if(marker==0xdd && len==4 && p[i+4]*256+p[i+5]==s->interval)dri=1;
        i+=2+len;
        if(marker==0xda)return sof&&dri?i:0;
    }
    return 0;
}
static int trial(PlSource *view,int w,int h,int quality,size_t cap,uint8_t **ptr,size_t *length,
                 uint8_t *stream,int first,int frame_h){
    PlSource reduced;
    if(view->scaled){
        reduced=*view;
        if(view->compact&&4*w<view->width)reduced.compact=2;
        reduced.yuv=view->scaled;
        reduced.blocks[0]=NULL;
        reduced.width=view->sw;
        reduced.height=view->sh;
        reduced.stride=(view->sw+15)&~15;
        view=&reduced;
    }
    if(ptr) pl_stats.encodes++; else pl_stats.probes++;
    int step=ROWS, height=ptr?h:128;
    if(ptr&&view->sample&&(view->sample_w!=w||view->sample_h!=h)){
        free(view->sample);
        view->sample=NULL;
    }
    int reuse=view->sample&&view->sample_w==w&&view->sample_h==h;
    if(!ptr&&view->raw&&!reuse){
        free(view->sample);
        view->sample=malloc(128UL*w*3);
        pl_stats.scratch+=128UL*w*3;
        view->sample_w=w;
        view->sample_h=h;
    }
    // A failed full trial already proves that its quality is over budget.
    // Reuse the interpolated rows for adjacent RGB trials. Compact Q96
    // cannot share tables with Q97, which restores standard Huffman codes.
    int rotated=view->orientation>=5;
    int scaled_rgb=view->rgb&&(w!=(rotated?view->height:view->width)||
                               h!=(rotated?view->width:view->height));
    // Without the controller's sample pass the first guesses can be
    // far over budget. Avoid a speculative second encode on those rows.
    int pair=scaled_rgb&&h>=1024&&w>320&&(!view->compact||quality<96);
    int dual=ptr&&(view->raw||pair)&&quality>=82&&quality<97&&quality+1!=view->failed_q;
    size_t higher=0;
    int counted=0;
    view->over=0;
    int count=(height+step-1)/step;
    int workers=count<WORKERS?count:WORKERS;
    if(ptr&&!stream&&view->yuv&&workers>4)workers=4;
    // Keep the original eight stratified sample positions and restart
    // predictors on every row, sharing one compressor across samples.
    int probe=!ptr&&!view->raw;
    // RST0 through RST7 repeat every eight MCU rows. Start each group
    // on that boundary so the seven internal markers need no rewriting.
    int multi=ptr&&!stream&&view->yuv&&count>=32;
    // A floor trial needs the full length even after overflow. Widen
    // the queue only when there are at least three full waves of groups.
    if(multi&&quality<=82&&count>=192)workers=WORKERS;
    int batch=multi?8:(probe&&view->yuv?4:1);
    if(probe&&batch>1)workers=WORKERS/batch;
    struct strip strips[WORKERS]={0};
    size_t pixels=(size_t)(w+15)*step;
    // At most 26 bits per baseline AC symbol, even before byte stuffing.
    size_t bound=probe?32768:10*pixels*batch+2048;
    // A single group larger than the entire budget cannot be published.
    // Retain its header and count the rest in 16 KiB, even for Q82.
    int bounded=multi&&bound>32768&&cap<bound-32768;
    if(bounded)bound=cap+32768;
    size_t scratch=view->sample||(view->yuv&&view->width==w&&view->height==h)||
        (view->rgb&&(view->orientation==1||view->orientation==4)&&view->width==w&&view->height==h)?0:3*pixels;
    if(view->blocks[0])scratch=24UL*view->stride;
    // The first successful RAW candidate stays in the private output
    // file. Subsequent attempts cannot overwrite that retained result.
#ifndef _WIN32
    int disk=ptr&&view->sink&&!view->kept;
    if(disk&&lseek(view->sink-1,0,SEEK_SET)<0)return 5;
#else
    const int disk=0;
#endif
    // A short-lived process can otherwise retain several trial sizes in
    // the allocator. Unmap the private JPEG work area after each search step.
    size_t workspace=workers*(scratch+bound);
    int mapped=!view->raw&&!stream;
    uint8_t *temp=mapped?pl_map(workspace):malloc(workspace);
    uint8_t *dst=stream?stream:(ptr&&!disk?malloc(cap):NULL);
    size_t total=0,skip=0;
    int rc=1;
    pl_stats.scratch+=workspace+(ptr&&!stream&&!disk?cap:0);
    if(!temp||(ptr&&!disk&&!dst))goto done;
    for(int k=0;k<workers;k++){
        uint8_t *rgb=temp+k*(scratch+bound);
        strips[k]=(struct strip){.view=view,.w=w,.h=h,.quality=quality,
             .cutoff=probe&&cap>2048?cap:0,
             .interval=((w+15)/16)*(step/16),.rgb=rgb,.bytes=rgb+scratch,.cap=probe?bound/2:bound};
    }
    for(int i=0;i<count;){
#ifndef _WIN32
        struct iovec ranges[WORKERS];
        size_t previous=total;
#endif
        // Once the minimum-quality planar trial overflows, only its exact
        // length feeds the resize. Keep one restart interval per MCU row,
        // but reuse compressor setup and a small sink across several rows.
        int measure=ptr&&quality<=82&&view->yuv&&!stream&&total>cap;
        int group=measure?8:batch;
        int n=(count-i+group-1)/group;
        if(n>workers)n=workers;
        for(int k=0;k<n;k++){
            int y=(i+k*group)*step;
            strips[k].y=ptr?y:((y+8)*(h/16-1)/height)*16;
            strips[k].n=height-y<step*group?height-y:step*group;
            strips[k].spill=measure?strips[k].bytes:
                (probe||bounded?strips[k].bytes+16384:NULL);
            strips[k].probe=probe?y+1:0;
            if(measure&&strips[k].cap>16384)strips[k].cap=16384;
            strips[k].dual=dual&&higher<=cap;
            // Each of the eight cached bands can become one RGB work buffer.
            if(view->sample){
                strips[k].rgb=view->sample+48UL*w*k;
                strips[k].cached=!ptr&&reuse;
            }
        }
        pl_apply(n,n*group*pixels,strips,encode);
        for(int k=0;k<n;k++){
            struct strip *s=strips+k;
            if(!s->ok||s->size<skip+2)goto done;
            if(measure){total+=s->size-skip;continue;}
            if(!skip){
                skip=header(s,stream?frame_h:height);
                if(!skip||s->size<skip+2)goto done;
            }
            size_t off=first+i+k?skip:0;
            if(s->dual){higher+=s->higher-off;counted++;}
            if(ptr&&total+s->size-off<=cap&&(i+(k+1)*group<count||first+h<frame_h))
                s->bytes[s->size-1]=0xd0+((first/ROWS+i+(k+1)*group-1)&7);
#ifndef _WIN32
            if(disk)ranges[k]=(struct iovec){s->bytes+off,s->size-off};
#endif
            if(dst && total+s->size-off<=cap)memcpy(dst+total,s->bytes+off,s->size-off);
            total+=s->size-off;
            // Ignore later speculative groups once the search has the
            // first exact eight-row overflow. Q82 needs the full length.
            if(multi&&quality>82&&total>cap){n=k+1;break;}
        }
#ifndef _WIN32
        if(disk&&total<=cap){
            ssize_t written;
            do written=writev(view->sink-1,ranges,n);while(written<0&&errno==EINTR);
            if(written<0||(size_t)written!=total-previous){rc=5;goto done;}
        }
#endif
#ifdef PL_UNIFIED
        // A failed trial above the quality floor is never published. Q82
        // needs its exact size only when a lower resolution is allowed.
        // Report overflow at the same eight-row boundary as the original
        // rate search. Its next quality choice uses the overrun length.
        if(ptr&&(quality>82||view->fixed)&&total>cap&&i+n*group<count&&(i+n*group)%WORKERS==0){
            pl_stats.aborted++;
            pl_stats.encodes--;
            break;
        }
#endif
        i+=n*group;
    }
    if(dual){
        view->over=higher>cap;
        if(counted==count)pl_stats.encodes++;else pl_stats.aborted++;
    }
    if(ptr&&(view->raw||view->rgb)&&total>cap)view->failed_q=quality;
    *length=total;
    if(disk&&total<=cap){view->kept=1;pl_stats.quality=quality;}
    if(dst&&total<=cap){*ptr=dst; dst=NULL;pl_stats.quality=quality;pl_stats.copied+=total;}
    rc=0;
done:
    for(int k=0;k<workers;k++)if(strips[k].encoder.mem)jpeg_destroy_compress(&strips[k].encoder);
    if(ptr&&view->sample){free(view->sample);view->sample=NULL;}
    if(mapped&&temp)pl_unmap(temp,workspace);else free(temp);
    if(!stream)free(dst);
    return rc;
}

int pl_trial(PlSource *view,int w,int h,int quality,size_t cap,uint8_t **ptr,size_t *length){
    return trial(view,w,h,quality,cap,ptr,length,NULL,0,h);
}

// Append directly to the shared output, excluding redundant headers
// from the byte budget for every band except the first.
int pl_append(PlSource *band,int y,int height,uint8_t *output,size_t cap,size_t *written){
    uint8_t *part=NULL;
    size_t length=0;
    if(trial(band,band->width,band->height,97,cap-*written,&part,&length,
             output+*written,y,height)||!part)return 1;
    *written+=length;
    return 0;
}

int pl_align420(const PlSource *v){return v->yuv&&v->compact;}
int pl_over(const PlSource *v){return v->over;}
_Thread_local PlStats pl_stats;
#ifndef PL_UNIFIED
int jpeg_trial(const void *view,int w,int h,int quality,size_t cap,uint8_t **ptr,size_t *length){
    PlSource v={.raw=view};
    return pl_trial(&v,w,h,quality,cap,ptr,length);
}
#endif
