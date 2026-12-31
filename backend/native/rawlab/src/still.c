// File and packed-pixel adapters for the shared rate controller.
#include "codec.h"
#include "../../src/jpeg_stream.h"
#include "packed.h"
#include <setjmp.h>
#include <math.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include "jpeg_platform.h"
#ifdef _WIN32
#include <wchar.h>
#include <fcntl.h>
#endif
#ifdef __APPLE__
#include <Accelerate/Accelerate.h>
#else
#include <stb_image_resize2.h>
#endif

#ifdef PL_UNIFIED
extern void rr_acquire(unsigned units);
extern void rr_release(unsigned units);
#else
// Standalone pixel hashes do not link the Rust file API.
static void rr_acquire(unsigned units){(void)units;}
static void rr_release(unsigned units){(void)units;}
#endif

void pl_last_stats(PlStats *out){
    if(out)*out=pl_stats;
}

static int reject(PlFileResult *out,const char *reason){
    memset(out,0,sizeof *out);
    snprintf(out->error_message,sizeof out->error_message,"%s",reason);
    return 1;
}

#ifdef _WIN32
static wchar_t *wide_path(const char *path){
    int n=MultiByteToWideChar(CP_UTF8,MB_ERR_INVALID_CHARS,path,-1,NULL,0);
    if(!n)return NULL;
    wchar_t *name=malloc(n*sizeof *name);
    if(name&&!MultiByteToWideChar(CP_UTF8,MB_ERR_INVALID_CHARS,path,-1,name,n)){
        free(name);
        return NULL;
    }
    return name;
}

// The Windows CRT reports inode zero even for unrelated files. Compare
// the actual file IDs before replacing an existing destination.
static int invalid_target(FILE *source,const struct stat *st,const char *dst){
    (void)st;
    wchar_t *name=wide_path(dst);
    if(!name)return 1;
    HANDLE output=CreateFileW(name,FILE_READ_ATTRIBUTES,
        FILE_SHARE_READ|FILE_SHARE_WRITE|FILE_SHARE_DELETE,NULL,OPEN_EXISTING,0,NULL);
    DWORD error=GetLastError();
    free(name);
    if(output==INVALID_HANDLE_VALUE)
        return error!=ERROR_FILE_NOT_FOUND&&error!=ERROR_PATH_NOT_FOUND;
    BY_HANDLE_FILE_INFORMATION a,b;
    int invalid=!GetFileInformationByHandle((HANDLE)_get_osfhandle(fileno(source)),&a)||
        !GetFileInformationByHandle(output,&b)||
        (a.dwVolumeSerialNumber==b.dwVolumeSerialNumber&&
         a.nFileIndexHigh==b.nFileIndexHigh&&a.nFileIndexLow==b.nFileIndexLow);
    CloseHandle(output);
    return invalid;
}
#else
static int invalid_target(FILE *source,const struct stat *st,const char *dst){
    (void)source;
    struct stat other;
    return !stat(dst,&other)&&other.st_dev==st->st_dev&&other.st_ino==st->st_ino;
}
#endif

static int save(const char *dst,FILE *copy,const uint8_t *bytes,size_t size,const uint8_t *icc,size_t metadata){
#ifdef _WIN32
    wchar_t *target=wide_path(dst);
    if(!target)return 1;
    size_t n=wcslen(target)+8;
    wchar_t *path=malloc(n*sizeof *path);
    if(!path){free(target);return 1;}
    swprintf(path,n,L"%ls.XXXXXX",target);
    int fd=_wmktemp_s(path,n)?-1:
        _wopen(path,_O_BINARY|_O_WRONLY|_O_CREAT|_O_EXCL,_S_IREAD|_S_IWRITE);
    if(fd<0){free(path);free(target);return 1;}
#else
    size_t n=strlen(dst)+16;
    char *path=malloc(n);
    if(!path)return 1;
    snprintf(path,n,"%s.XXXXXX",dst);
    int fd=mkstemp(path);
    if(fd<0){free(path);return 1;}
#endif
    FILE *f=fdopen(fd,"wb");
    int bad=1;
    if(f){
        if(copy){
            uint8_t block[32768];
            rewind(copy);
            while(size){
                size_t count=size<sizeof block?size:sizeof block;
                if(fread(block,1,count,copy)!=count||fwrite(block,1,count,f)!=count)break;
                size-=count;
            }
            bad=size!=0;
        }else if(metadata){
            bad=fwrite(bytes,1,2,f)!=2||fwrite(icc,1,metadata,f)!=metadata||
                fwrite(bytes+2,1,size-2,f)!=size-2;
        }else bad=fwrite(bytes,1,size,f)!=size;
        if(fclose(f))bad=1;
    }else close(fd);
#ifdef _WIN32
    if(bad||!MoveFileExW(path,target,MOVEFILE_REPLACE_EXISTING)){_wunlink(path);bad=1;}
    free(target);
#else
    if(bad||rename(path,dst)){unlink(path);bad=1;}
#endif
    free(path);
    return bad;
}

int pl_fixed(const PlSource *s){return s->fixed;}

int search_jpeg(const void *raw,size_t limit,PlFileResult *out,uint8_t **data,int fd,int native){
    pl_stats=(PlStats){.route=5,.decodes=1,.width=out->width,.height=out->height};
    PlSource source={.raw=raw,.width=out->width,.height=out->height,.sink=fd+1,.fixed=native};
    int rc=choose_jpeg(&source,limit,out,data);
    free(source.sample);
    return rc;
}

static int from_source(PlSource *source,const char *dst,size_t limit,PlFileResult *out,const uint8_t *icc,size_t metadata){
    uint8_t *data=NULL;
    out->width=source->orientation>=5?source->height:source->width;
    out->height=source->orientation>=5?source->width:source->height;
    if(metadata>=limit)return reject(out,"ICC exceeds budget");
    source->compact=pl_stats.route!=1&&!source->rich&&limit<=2UL<<20;
    int bad=choose_jpeg(source,limit-metadata,out,&data);
    free(source->sample);
    free(source->scaled);
    if(bad||!data||out->length>limit-metadata)bad=reject(out,"JPEG target cannot be met");
    else if(save(dst,NULL,data,out->length,icc,metadata))bad=reject(out,"JPEG write failed");
    else out->length+=metadata;
    free(data);
    return bad;
}

static int dimensions(unsigned w,unsigned h){
    return w && h && w<=30000 && h<=30000 && (size_t)w*h<=100UL*1024*1024;
}

#ifdef __APPLE__
typedef vImage_Buffer Plane;
// Bound the temporary image used by a two-pass Lanczos reduction.
// vImage handles each horizontal strip. The vertical filter reads only
// its own halo, in sensor order, with replicated samples at the edges.
enum { JOBS=3, STRIP=32, DECODE=STRIP+8, TAPS=64 };
struct reduce {
    vImage_Buffer in,out;
    uint8_t *work;
    int count,rows,failed[JOBS];
    ResamplingFilter filter;
    const uint8_t **blocks;
    uint8_t *decoded;
};
static void scale_band(void *context,size_t job){
    struct reduce *s=context;
    int ih=s->in.height,oh=s->out.height,w=s->out.width;
    double step=(double)ih/oh,r=3*step;
    int start=oh*job/s->count,end=oh*(job+1)/s->count;
    uint8_t *base=s->work+job*s->rows*w;
    int previous_lo=0,previous_hi=0;
    for(int y=start;y<end;){
        int high=y+STRIP/step;
        if(high>end)high=end;
        int lo=(int)floor((y+.5)*step-.5-r);
        int hi=(int)ceil((high-.5)*step-.5+r)+1;
        if(lo<0)lo=0;
        // Cache the entire last tile so that the next strip never
        // restores rows already decoded for this horizontal pass.
        if(s->blocks)hi=(hi+7)&~7;
        if(hi>ih)hi=ih;
        if(high<=y||hi-lo>s->rows){s->failed[job]=1;return;}
        // The horizontal filter is identical in the overlapping rows.
        int kept=previous_hi>lo?previous_hi-lo:0;
        if(kept)memmove(base,base+(lo-previous_lo)*w,(size_t)kept*w);
        // Decode only a small tile batch; the halo is already kept in base.
        for(int first=lo+kept;first<hi;){
            vImage_Buffer before=s->in;
            int stop=hi;
            if(s->blocks){
                int stride=before.rowBytes,begin=first&~7;
                uint8_t *buf=s->decoded+(size_t)job*DECODE*stride;
                if(stop>begin+DECODE)stop=begin+DECODE;
                for(int k=begin;k<stop;k+=8)
                    unpack_row(s->blocks,stride,k,buf+(k-begin)*stride);
                before.data=buf+(first-begin)*stride;
            }else before.data=(uint8_t*)before.data+first*before.rowBytes;
            before.height=stop-first;
            vImage_Buffer after={base+(first-lo)*w,before.height,w,w};
            if(vImageHorizontalShear_Planar8(&before,&after,0,0,0,0,s->filter,0,
                    kvImageDoNotTile|kvImageEdgeExtend)){s->failed[job]=1;return;}
            first=stop;
        }
        previous_lo=lo;
        previous_hi=hi;
        for(;y<high;y++){
            double center=(y+.5)*step-.5,sum=0;
            int first=(int)ceil(center-r),last=(int)floor(center+r);
            float weights[TAPS];
            const uint8_t *rows[TAPS];
            int n=last-first+1;
            if(n>TAPS){s->failed[job]=1;return;}
            for(int j=0;j<n;j++){
                int src=first+j;
                double t=M_PI*(src-center)/step;
                double q=fabs(t)<1e-6?1.:3*sin(t)*sin(t/3)/(t*t);
                weights[j]=q;
                sum+=q;
                rows[j]=base+((src<lo?lo:src>=hi?hi-1:src)-lo)*w;
            }
            int coeff[TAPS];
            for(int j=0;j<n;j++)coeff[j]=lrint(weights[j]*(16384./sum));
            uint8_t *dst=(uint8_t*)s->out.data+y*s->out.rowBytes;
            int x=0;
            // Keep 32 vertical sums in registers. The normalized Lanczos
            // coefficients fit signed Q14; round and clip only at the end.
            // Cover the tail by repeating up to 31 independent sums.
            // scale_plane handles widths under 32 separately.
            for(;;x+=32){
                if(x+32>w)x=w-32;
                int32x4_t acc[8]={0};
                for(int j=0;j<n;j++){
                    for(int k=0;k<4;k++){
                        int16x8_t p=vreinterpretq_s16_u16(vmovl_u8(vld1_u8(rows[j]+x+8*k)));
                        acc[k*2]=vmlal_n_s16(acc[k*2],vget_low_s16(p),coeff[j]);
                        acc[k*2+1]=vmlal_high_n_s16(acc[k*2+1],p,coeff[j]);
                    }
                }
                for(int k=0;k<4;k++){
                    uint16x4_t lo=vqrshrun_n_s32(acc[k*2],14);
                    uint16x4_t hi=vqrshrun_n_s32(acc[k*2+1],14);
                    vst1_u8(dst+x+8*k,vqmovn_u16(vcombine_u16(lo,hi)));
                }
                if(x+32==w)break;
            }
        }
    }
}
// vImage performs the vertical pass first. Each worker restores one column
// of tiles at a time, preserving its exact filters for large reductions.
static void scale_column(void *context,size_t job){
    struct reduce *s=context;
    int stride=s->in.rowBytes;
    uint8_t *buf=s->decoded+job*TILE_W*s->rows;
    int cols=tiles(stride);
    for(int i=job;i<cols;i+=s->count){
        int x=i*TILE_W,width=stride-x<TILE_W?stride-x:TILE_W;
        for(int y=0;y<s->in.height;y+=8)
            unpack8(s->blocks[y/8*cols+i],TILE_W,width,buf+y*TILE_W);
        vImage_Buffer src={buf,s->in.height,s->in.width-x<TILE_W?s->in.width-x:TILE_W,TILE_W};
        vImage_Buffer dest={s->work+x,s->out.height,src.width,stride};
        if(vImageScale_Planar8(&src,&dest,NULL,kvImageDoNotTile)){s->failed[job]=1;return;}
    }
}
static int scale_tiles(vImage_Buffer in,vImage_Buffer out,const uint8_t **blocks){
    enum { COLUMNS=2 };
    int stride=in.rowBytes,rows=(in.height+7)&~7;
    size_t size=out.height*stride, extra=COLUMNS*TILE_W*rows;
    // The output is unused until the horizontal pass joins both workers.
    if(out.height*out.rowBytes>=extra)extra=0;
    size+=extra;
    uint8_t *buf=malloc(size);
    if(!buf)return 1;
    pl_stats.scratch+=size;
    struct reduce s={.in=in,.out=out,.work=buf,.decoded=extra?buf+out.height*stride:out.data,
        .rows=rows,.count=COLUMNS,.blocks=blocks};
    dispatch_apply_f(s.count,dispatch_get_global_queue(QOS_CLASS_USER_INITIATED,0),&s,scale_column);
    int bad=0;
    for(int j=0;j<s.count;j++)bad|=s.failed[j];
    vImage_Buffer pass={buf,out.height,in.width,stride};
    if(!bad)bad=vImageScale_Planar8(&pass,&out,NULL,kvImageNoFlags);
    free(buf);
    return bad;
}
static int scale_plane(vImage_Buffer in,vImage_Buffer out,const uint8_t **blocks){
    if(out.width<32||in.height*out.width<4UL<<20||in.height>10*out.height||in.height<=out.height)
        return blocks?scale_tiles(in,out,blocks):vImageScale_Planar8(&in,&out,NULL,kvImageNoFlags);
    // The window spans (output_rows - 1 + 6) input steps.
    // Allow three more rows for outward rounding and the inclusive end.
    int rows=STRIP+(5*in.height+out.height-1)/out.height+3;
    if(blocks)rows+=7;
    size_t size=JOBS*rows*out.width;
    size_t extra=blocks?JOBS*DECODE*in.rowBytes:0;
    struct reduce s={.in=in,.out=out,.work=malloc(size+extra),.count=JOBS,.rows=rows,.blocks=blocks};
    if(s.work)s.decoded=s.work+size;
    size+=extra;
    if(!s.work)return 1;
    pl_stats.scratch+=size;
    // Zero translation and shear apply only the horizontal scale.
    // Reuse the immutable kernel across strips and skip the identity vertical pass.
    s.filter=vImageNewResamplingFilter((float)out.width/in.width,kvImageNoFlags);
    if(!s.filter){free(s.work);return 1;}
    dispatch_apply_f(JOBS,dispatch_get_global_queue(QOS_CLASS_USER_INITIATED,0),&s,scale_band);
    vImageDestroyResamplingFilter(s.filter);
    free(s.work);
    for(int j=0;j<JOBS;j++)if(s.failed[j])return 1;
    return 0;
}


#else
typedef struct {void *data;int height,width,rowBytes;} Plane;
struct packed_input {
    const uint8_t **blocks;
    int stride,first;
    uint8_t *rows;
};

// STB requests input rows on demand. Keep just one unpacked group of 8
// scanlines rather than allocating a second complete image.
static const void *packed_row(void *output,const void *src,int count,int x,int y,void *context){
    (void)output;(void)src;(void)count;
    struct packed_input *p=context;
    if((y&~7)!=p->first){
        p->first=y&~7;
        unpack_row(p->blocks,p->stride,p->first,p->rows);
    }
    return p->rows+(y&7)*p->stride+x;
}
static float lanczos3(float x,float scale,void *context){
    (void)scale;(void)context;
    if(fabsf(x)>=3)return 0;
    if(fabsf(x)<1e-6f)return 1;
    float t=x*3.141592654f;
    return 3*sinf(t)*sinf(t/3)/(t*t);
}
static float support3(float scale,void *context){
    (void)scale;(void)context;
    return 3;
}
static int scale_plane(Plane in,Plane out,const uint8_t **blocks){
    STBIR_RESIZE resize;
    stbir_resize_init(&resize,in.data,in.width,in.height,in.rowBytes,
        out.data,out.width,out.height,out.rowBytes,STBIR_1CHANNEL,STBIR_TYPE_UINT8);
    stbir_set_filter_callbacks(&resize,lanczos3,support3,lanczos3,support3);
    struct packed_input input={blocks,in.rowBytes,-1,NULL};
    if(blocks){
        input.rows=malloc(8*in.rowBytes);
        if(!input.rows)return 1;
        pl_stats.scratch+=8*in.rowBytes;
        stbir_set_user_data(&resize,&input);
        stbir_set_pixel_callbacks(&resize,packed_row,NULL);
    }
    int ok=stbir_resize_extended(&resize);
    free(input.rows);
    return !ok;
}
#endif

// The allocation includes the full MCU stride. Fill the right edge
// once per geometry so every trial can reference these rows directly.
static void pad_planes(uint8_t *p,int w,int h,int stride){
    if(w==stride)return;
    size_t plane=(size_t)stride*((h+15)&~15);
    for(int c=0;c<3;c++){
        int d=c?2:1, cols=(w+d-1)/d, pitch=stride/d;
        uint8_t *row=p+(c?plane+(c-1)*plane/4:0);
        for(int y=0;y<(h+d-1)/d;y++,row+=pitch)
            memset(row+cols,row[cols-1],pitch-cols);
    }
}

// Every size reduction starts from the original samples.
int pl_rawlab_resize(PlSource *s,int w,int h){
    s->failed_q=0;
    if(!s->yuv)return 0;
    free(s->scaled);
    s->scaled=NULL;
    int stride=(w+15)&~15;
    size_t plane=(size_t)stride*((h+15)&~15);
    size_t src=(size_t)s->stride*((s->height+15)&~15);
    s->scaled=malloc(plane*3/2);
    if(!s->scaled)return 1;
    pl_stats.scratch+=plane*3/2;
    s->sw=w;s->sh=h;
    for(int c=0;c<3;c++){
        int d=c?2:1;
        Plane before={(void*)(s->yuv+(c?src+(c-1)*src/4:0)),
            (s->height+d-1)/d,(s->width+d-1)/d,s->stride/d};
        Plane after={s->scaled+(c?plane+(c-1)*plane/4:0),
            (h+d-1)/d,(w+d-1)/d,stride/d};
        if(scale_plane(before,after,s->blocks[c]))return 1;
    }
    pad_planes(s->scaled,w,h,stride);
    return 0;
}
int pl_rgb8_jpeg(const uint8_t *rgb,size_t size,int w,int h,const char *dst,uint64_t limit,PlFileResult *out){
    pl_stats=(PlStats){.route=1};
    if(!out)return 1;
    memset(out,0,sizeof *out);
    if(!rgb||!dst||!limit||!dimensions(w,h)||size!=3UL*w*h)
        return reject(out,"Invalid RGB8 input");
    pl_stats.width=w; pl_stats.height=h;
    PlSource source={.rgb=rgb,.width=w,.height=h,.orientation=1};
    unsigned units=size>128UL<<20?2:1;
    rr_acquire(units);
    int rc=from_source(&source,dst,limit<256UL<<20?limit:256UL<<20,out,NULL,0);
    rr_release(units);
    return rc;
}

static unsigned u16(const uint8_t *p,int le){
    return le?p[0]+256u*p[1]:p[1]+256u*p[0];
}
static int orientation(jpeg_saved_marker_ptr m){
    for(;m;m=m->next){
        if(m->marker!=JPEG_APP0+1||m->data_length<16||memcmp(m->data,"Exif\0\0",6))continue;
        const uint8_t *p=m->data+6;
        size_t n=m->data_length-6;
        int le=p[0]=='I';
        if(p[1]!=p[0]||(!le&&p[0]!='M')||u16(p+2,le)!=42)continue;
        size_t start=u16(p+(le?4:6),le)+65536UL*u16(p+(le?6:4),le);
        if(start>n-2)continue;
        unsigned count=u16(p+start,le);
        for(size_t off=start+2;count&&off+12<=n;off+=12,count--){
            if(u16(p+off,le)!=274||u16(p+off+2,le)!=3)continue;
            unsigned o=u16(p+off+8,le);
            if(o>=1&&o<=8)return o;
        }
    }
    return 1;
}

// Progressive JPEG keeps every DCT block through its input scans.
// libjpeg-turbo 3.1.4.1 requests read-only rows in order on the single
// final output pass, including any preceding rows required by smoothing.
// Release complete chunks behind this window before filling image pixels.
enum { COEF_ROWS=32 };
struct coef_plane {
    JBLOCKARRAY row;
    JDIMENSION width,height,released;
};
static void release_before(struct coef_plane *p,JDIMENSION first){
    while(p->released<first){
        JDIMENSION n=p->height-p->released;
        if(n>COEF_ROWS)n=COEF_ROWS;
        pl_unmap(p->row[p->released],(size_t)n*p->width*sizeof(JBLOCK));
        p->released+=n;
    }
}

struct reader {
    struct jpeg_error_mgr error;
    jmp_buf jump;
    struct jpeg_decompress_struct dec;
    FILE *file;
    const char *path;
    uint8_t *storage,*icc,*encoded,*window;
#ifdef __APPLE__
    dispatch_group_t group;
#endif
    PlSource band,cache;
    size_t bytes,cap,scratch;
    int overflow,start,attempted;
    unsigned units;
    size_t pos,end;
    struct coef_plane coefficients[3];
    int planes;
};
static void bad_stream(j_common_ptr c){longjmp(((struct reader*)c->err)->jump,1);}
static jvirt_barray_ptr new_coefficients(j_common_ptr d,int pool,boolean zero,
                                        JDIMENSION width,JDIMENSION height,JDIMENSION max){
    (void)max;
    struct reader *s=d->client_data;
    if(s->planes>=3||!height||!width||pool!=JPOOL_IMAGE||!zero)bad_stream(d);
    struct coef_plane *p=&s->coefficients[s->planes++];
    p->row=calloc(height,sizeof(JBLOCKROW));
    if(!p->row)bad_stream(d);
    p->width=width;
    while(p->height<height){
        JDIMENSION n=height-p->height;
        if(n>COEF_ROWS)n=COEF_ROWS;
        size_t bytes=(size_t)n*width*sizeof(JBLOCK);
        JBLOCKROW rows=pl_map(bytes);
        if(!rows)bad_stream(d);
        for(JDIMENSION j=0;j<n;j++)p->row[p->height++]=rows+j*width;
    }
    return (jvirt_barray_ptr)p;
}
static JBLOCKARRAY coefficient_rows(j_common_ptr d,jvirt_barray_ptr handle,
                                    JDIMENSION first,JDIMENSION count,boolean write){
    struct coef_plane *p=(struct coef_plane*)handle;
    if(first<p->released||first>p->height||count>p->height-first)bad_stream(d);
    if(!write)release_before(p,first-first%COEF_ROWS);
    return p->row+first;
}
// Avoid short input tails in the baseline Huffman decoder. Retain the
// header reader's unread bytes, then refill in larger sequential windows.
enum { WINDOW=128*1024, PART_WINDOW=64*1024 };
static boolean refill(j_decompress_ptr d){
    struct reader *s=d->client_data;
    size_t cap=s->end?PART_WINDOW:WINDOW;
    if(!s->window)s->window=(*d->mem->alloc_large)((j_common_ptr)d,JPOOL_IMAGE,cap+2);
    size_t n;
#ifndef _WIN32
    if(s->end){
        // A worker owns [pos,end). Its last restart is a private EOI.
        if(s->pos>=s->end)bad_stream((j_common_ptr)d);
        n=s->end-s->pos;
        if(n>cap)n=cap;
        if(pread(fileno(s->file),s->window,n,s->pos)!=(ssize_t)n)bad_stream((j_common_ptr)d);
        s->pos+=n;
        if(s->pos==s->end){s->window[n++]=255;s->window[n++]=JPEG_EOI;}
    }else
#endif
    {
        n=fread(s->window,1,WINDOW,s->file);
        if(!n)bad_stream((j_common_ptr)d);
    }
    d->src->next_input_byte=s->window;
    d->src->bytes_in_buffer=n;
    return TRUE;
}
static void encode_band(void *context){
    struct reader *s=context;
    PlStats saved=pl_stats;
    pl_stats=(PlStats){0};
    s->overflow=pl_append(&s->band,s->start,s->dec.image_height,s->encoded,s->cap,&s->bytes);
    s->scratch+=pl_stats.scratch;
    pl_stats=saved;
}
static void drain(struct reader *s){
#ifdef __APPLE__
    if(s->group)dispatch_group_wait(s->group,DISPATCH_TIME_FOREVER);
#else
    (void)s;
#endif
}
// The decoder runs serially, with one band being encoded while the next
// is being read. Only try this route for plausible full-quality fits.
static int stream(struct reader *s,size_t cap){
    enum { BAND=256 };
    j_decompress_ptr d=&s->dec;
    int w=d->image_width,h=d->image_height;
    size_t bytes=3UL*w*BAND;
#ifdef __APPLE__
    enum { BUFFERS=2 };
    s->group=dispatch_group_create();
    if(!s->group)return 1;
#else
    enum { BUFFERS=1 };
#endif
    s->storage=malloc(BUFFERS*bytes);
    s->encoded=malloc(cap);
    s->cap=cap;
    if(!s->storage||!s->encoded)return 1;
    pl_stats.scratch+=BUFFERS*bytes+cap;
    d->out_color_space=JCS_RGB;
    if(!jpeg_start_decompress(d)||d->output_components!=3)return 1;
    for(int y=0;y<h;y+=BAND){
        uint8_t *pixels=s->storage+(y/BAND%BUFFERS)*bytes;
        int n=h-y<BAND?h-y:BAND;
        for(int j=0;j<n;j++){
            JSAMPROW line=pixels+3UL*w*j;
            if(jpeg_read_scanlines(d,&line,1)!=1)return 1;
        }
        drain(s);
        if(s->overflow)return 1;
        s->band=(PlSource){.rgb=pixels,.width=w,.height=n,.orientation=1};
        s->start=y;
#ifdef __APPLE__
        dispatch_group_async_f(s->group,dispatch_get_global_queue(QOS_CLASS_USER_INITIATED,0),s,encode_band);
#else
        encode_band(s);
#endif
    }
    drain(s);
    if(!jpeg_finish_decompress(d))return 1;
    pl_stats.decodes++;
    return s->overflow;
}
// Collect the same sparse classification samples before discarding
// the decoded rows. Jobs reduce these integer totals in restart order.
struct detail {uint64_t y,uv;};
static int read_planes(j_decompress_ptr d,uint8_t *storage,uint8_t *tmp,size_t plane,
                       int stride,int first,int w,int h,int hs,int vs,PlSource *cache,struct detail *detail){
    int pitch=stride/hs;
    uint8_t *write=NULL;
    if(cache){
        // Each restart worker has a disjoint worst-case range in the
        // allocation. Pages outside the compressed payload stay untouched.
        size_t offset=(size_t)first*stride*3/2;
        write=storage+offset+offset/128;
        plane=16*stride;
        storage=(*d->mem->alloc_large)((j_common_ptr)d,JPOOL_IMAGE,24*stride);
        memset(storage,0,24*stride);
    }
    while(d->output_scanline<d->output_height){
        JSAMPROW lines[32];
        JSAMPARRAY rows[]={lines,lines+16,lines+24};
        int at=d->output_scanline+first,y=cache?at%16:at;
        for(int j=0;j<8*vs;j++)rows[0][j]=storage+(y+j)*stride;
        for(int c=0;c<2;c++)for(int j=0;j<8;j++)
            rows[c+1][j]=vs==1?tmp+(8*c+j)*pitch:
                storage+plane+c*plane/4+(y/2+j)*pitch;
        if(jpeg_read_raw_data(d,rows,16)!=8U*vs)return 1;
        if(vs==1)for(int c=0;c<2;c++)for(int j=0;j<8&&at+j<h;j+=2){
            uint8_t *dstrow=storage+plane+c*plane/4+(y+j)/2*(stride/2);
            const uint8_t *a=rows[c+1][j],*b=at+j+1<h?a+pitch:a;
            if(hs==2){
                for(int x=0;x<(w+1)/2;x++)dstrow[x]=(a[x]+b[x]+1)>>1;
            }else{
                for(int x=0;x<w/2;x++)
                    dstrow[x]=(a[2*x]+a[2*x+1]+b[2*x]+b[2*x+1]+1+(x&1))>>2;
                if(w&1)dstrow[w/2]=(a[w-1]+b[w-1]+1)>>1;
            }
        }
        if(cache&&(vs==2||y==8||at+8>=h)){
            int top=at-y;
            int lines=h-top<16?h-top:16;
            pad_planes(storage,w,lines,stride);
            for(int j=(13-top%13)%13;j<lines;j+=13){
                const uint8_t *row=storage+j*stride;
                for(int x=1;x<w;x+=13)detail->y+=abs(row[x]-row[x-1]);
            }
            if(top%32==0&&lines>1)for(int c=0;c<2;c++){
                const uint8_t *row=storage+plane+c*plane/4;
                for(int x=1;x<w/2;x+=4)detail->uv+=abs(row[x]-row[x-1]);
            }
            write=pack_row(storage,stride,top,cache->blocks[0],write);
            write=pack_row(storage+8*stride,stride,top+8,cache->blocks[0],write);
            for(int c=0;c<2;c++)
                write=pack_row(storage+plane+c*plane/4,stride/2,top/2,cache->blocks[c+1],write);
        }
    }
    if(!jpeg_finish_decompress(d))return 1;
    return 0;
}

// The serial reader also handles restart markers on platforms without pread.
#ifndef _WIN32
enum { PARTS=8, MAX_HEADER=128*1024 };
struct region {
    struct reader input;
    uint8_t *storage,*header;
    PlSource *cache;
    struct detail detail;
    size_t header_size,plane;
    int stride,first,height,width,hs,vs,ok;
};

static void decode_region(void *opaque,size_t index){
    struct region *r=(struct region*)opaque+index;
    struct reader *s=&r->input;
    j_decompress_ptr d=&s->dec;
    if(setjmp(s->jump)){jpeg_destroy_decompress(d);return;}
    d->err=jpeg_std_error(&s->error);
    s->error.error_exit=s->error.output_message=bad_stream;
    jpeg_create_decompress(d);
    jpeg_mem_src(d,r->header,r->header_size);
    if(jpeg_read_header(d,TRUE)!=JPEG_HEADER_OK||d->src->bytes_in_buffer||
       d->image_width!=(unsigned)r->width||d->image_height!=(unsigned)r->height||
       d->data_precision!=8||d->num_components!=3||d->comps_in_scan!=3||
       d->comp_info[0].h_samp_factor!=r->hs||d->comp_info[0].v_samp_factor!=r->vs||
       d->comp_info[1].h_samp_factor!=1||d->comp_info[1].v_samp_factor!=1||
       d->comp_info[2].h_samp_factor!=1||d->comp_info[2].v_samp_factor!=1){
        jpeg_destroy_decompress(d);
        return;
    }
    d->client_data=s;
    d->src->fill_input_buffer=refill;
    d->raw_data_out=TRUE;
    if(jpeg_start_decompress(d)){
        uint8_t *tmp=r->vs==1?(*d->mem->alloc_large)((j_common_ptr)d,JPOOL_IMAGE,16*r->stride/r->hs):NULL;
        r->ok=!read_planes(d,r->storage,tmp,r->plane,r->stride,r->first,r->width,
                           r->first+r->height,r->hs,r->vs,r->cache,&r->detail);
    }
    jpeg_destroy_decompress(d);
}

// Split only a single baseline YCbCr scan at complete iMCU rows whose
// next restart number is zero. All other layouts use the serial reader.
static int parallel_scan(struct reader *s,size_t size,size_t plane,int stride,PlSource *cache,struct detail *detail){
    j_decompress_ptr d=&s->dec;
    int ri=d->restart_interval,hs=d->max_h_samp_factor,vs=d->max_v_samp_factor;
    int w=d->image_width,h=d->image_height;
    if(!ri||d->progressive_mode||d->comps_in_scan!=3||size<1024*1024)return 0;
    int cols=(w+8*hs-1)/(8*hs),rows=(h+8*vs-1)/(8*vs),step=1;
    while(step<rows&&(step*cols%(8*ri)||(cache&&step*vs%2)))step++;
    int chunks=(rows+step-1)/step;
    if(chunks<2)return 0;
    int n=chunks<PARTS?chunks:PARTS,fd=fileno(s->file);
    size_t offset=ftell(s->file)-d->src->bytes_in_buffer;
    if(offset>MAX_HEADER||offset>=size-2)return 0;
    uint8_t *headers=malloc(n*offset),*block=malloc(WINDOW);
    int ok=0;
    if(!headers||!block||pread(fd,headers,offset,0)!=(ssize_t)offset)goto done;
    size_t sof=0;
    for(size_t k=2;k+4<offset;){
        if(headers[k]!=255)goto done;
        size_t len=256*headers[k+2]+headers[k+3];
        if(len<2||k+2+len>offset)goto done;
        if(headers[k+1]==0xc0&&len==17)sof=k+5;
        if(headers[k+1]==0xda)break;
        k+=len+2;
    }
    if(!sof||headers[sof]*256+headers[sof+1]!=h)goto done;
    struct region jobs[PARTS]={0};
    for(int i=0;i<n;i++){
        struct region *r=jobs+i;
        r->first=(i*chunks/n)*step*8*vs;
        r->height=(i==n-1?h:((i+1)*chunks/n)*step*8*vs)-r->first;
        r->input.file=s->file;
        r->width=w;r->hs=hs;r->vs=vs;r->plane=plane;r->stride=stride;
        r->storage=s->storage;
        r->cache=cache;
        r->header_size=offset;
        r->header=headers+i*offset;
        if(i)memcpy(r->header,headers,offset);
        r->header[sof]=r->height>>8;
        r->header[sof+1]=r->height;
    }
    jobs[0].input.pos=offset;
    int part=1,markers=0,ff=0;
    for(size_t at=offset;at<size;){
        size_t len=size-at<WINDOW?size-at:WINDOW;
        if(pread(fd,block,len,at)!=(ssize_t)len)goto done;
        for(size_t i=0;i<len;i++){
            if(!ff){
                const uint8_t *marker=memchr(block+i,255,len-i);
                if(!marker)break;
                i=marker-block;
                ff=1;
                continue;
            }
            ff=0;
            if(!block[i])continue;
            if(block[i]==JPEG_EOI&&at+i==size-1){
                if(part!=n||markers!=(rows*cols-1)/ri)goto done;
                jobs[n-1].input.end=size-2;
                break;
            }
            if(block[i]!=JPEG_RST0+(markers&7))goto done;
            markers++;
            if(part<n&&(size_t)markers*ri==(size_t)jobs[part].first/(8*vs)*cols){
                jobs[part-1].input.end=at+i-1;
                jobs[part++].input.pos=at+i+1;
            }
        }
        at+=len;
    }
    if(!jobs[n-1].input.end)goto done;
    for(int i=0;i<n;i++)if(jobs[i].input.end<=jobs[i].input.pos)goto done;
    pl_apply(n,(size_t)w*h,jobs,decode_region);
    for(int i=0;i<n;i++)if(!jobs[i].ok)goto done;
    for(int i=0;i<n;i++){
        detail->y+=jobs[i].detail.y;
        detail->uv+=jobs[i].detail.uv;
    }
    ok=1;
done:
    free(block);free(headers);
    return ok;
}

#endif

static int read_image(struct reader *s,size_t size,const char *dst,size_t limit,PlFileResult *out){
    if(setjmp(s->jump))return reject(out,"Invalid JPEG stream");
    j_decompress_ptr d=&s->dec;
    d->err=jpeg_std_error(&s->error);
    s->error.error_exit=s->error.output_message=bad_stream;
    jpeg_create_decompress(d);
    jpeg_stdio_src(d,s->file);
    jpeg_save_markers(d,JPEG_APP0+1,65535);
    if(size>limit)jpeg_save_markers(d,JPEG_APP0+2,65535);
    if(jpeg_read_header(d,TRUE)!=JPEG_HEADER_OK||!dimensions(d->image_width,d->image_height)||d->data_precision!=8)
        return reject(out,"Unsupported JPEG geometry");
    int o=orientation(d->marker_list);
    int w=d->image_width,h=d->image_height;
    pl_stats.width=w;pl_stats.height=h;
    if(size<=limit){
        long after=ftell(s->file);
        if(after<0||size<=(size_t)after-d->src->bytes_in_buffer+2||
           fseek(s->file,-2,SEEK_END)||fgetc(s->file)!=255||fgetc(s->file)!=JPEG_EOI)
            return reject(out,"Missing JPEG end marker");
        if(save(dst,s->file,NULL,size,NULL,0))return reject(out,"JPEG copy failed");
        pl_stats.copied=out->length=size;
        out->width=o>=5?h:w;out->height=o>=5?w:h;
        return 0;
    }
    // Acquire once across the stream fallback. On libjpeg longjmp the
    // outer reader still owns the permit until all buffers are freed.
    if(!s->units){
        size_t bytes=(size_t)w*h*((o==1&&d->jpeg_color_space==JCS_YCbCr?2:3)
                                  +(d->progressive_mode?3:0));
        s->units=bytes>384UL<<20?4:bytes>224UL<<20?3:bytes>96UL<<20?2:1;
        rr_acquire(s->units);
    }
    if(!d->restart_interval && !d->progressive_mode && size>WINDOW){
        d->client_data=s;
        s->window=NULL;
        d->src->fill_input_buffer=refill;
    }
    if(d->progressive_mode&&d->num_components<=3&&(size_t)w*h>=2UL<<20){
        d->client_data=s;
        d->mem->request_virt_barray=new_coefficients;
        d->mem->access_virt_barray=coefficient_rows;
    }
    // Keep RGB profiles, never attach a grayscale or CMYK profile to an RGB result.
    size_t metadata=0;
    if(d->num_components==3){
        for(jpeg_saved_marker_ptr m=d->marker_list;m;m=m->next){
            if(m->marker!=JPEG_APP0+2||m->data_length<14||memcmp(m->data,"ICC_PROFILE",12))continue;
            size_t next=metadata+4+m->data_length;
            // Let the existing colour-managed, auto-rotating libvips path
            // handle profiles that cannot fit the encoder or the file budget.
            if(next>4UL<<20||next>=limit)return 2;
            uint8_t *p=realloc(s->icc,next);
            if(!p)return reject(out,"ICC allocation failed");
            s->icc=p;
            p+=metadata;
            p[0]=255;p[1]=JPEG_APP0+2;p[2]=(m->data_length+2)>>8;p[3]=(m->data_length+2)&255;
            memcpy(p+4,m->data,m->data_length);
            metadata=next;
        }
    }
    // Near budget, a table-only rewrite can preserve every pixel. Bound
    // coefficient storage to small sequential photos (at most 24 MB).
    if(!s->attempted && o==1 && !d->progressive_mode && d->jpeg_color_space==JCS_YCbCr &&
       (size_t)w*h<=4000000 && size-limit<=limit/20){
        unsigned char *copy=NULL;
        unsigned long length=0;
        if(pl_jpeg_optimize_copy(s->path,&copy,&length) && length<=limit-metadata){
            int failed=save(dst,NULL,copy,length,s->icc,metadata);
            free(copy);
            if(failed)return reject(out,"JPEG write failed");
            out->width=w;out->height=h;out->length=length+metadata;
            return 0;
        }
        free(copy);
    }
    // Keep 4:2:0 native. Reduce 4:2:2 and 4:4:4 once, in the decoder's
    // iMCU buffer, averaging actual samples and extending odd edges.
    int hs=d->comp_info[0].h_samp_factor,vs=d->comp_info[0].v_samp_factor;
    if(!s->attempted&&o==1&&d->jpeg_color_space==JCS_YCbCr&&!d->progressive_mode&&
       vs==1&&h>=1024&&metadata<limit&&size<=limit*3/2&&limit-metadata>=((size_t)w*h*3/8)){
        s->attempted=1;
        int retry=stream(s,limit-metadata);
        drain(s);
        pl_stats.scratch+=s->scratch;
        if(!retry){
            pl_stats.encodes++;
            pl_stats.route=6;
            pl_stats.quality=97;
            pl_stats.copied=s->bytes+metadata;
            if(save(dst,NULL,s->encoded,s->bytes,s->icc,metadata))return reject(out,"JPEG write failed");
            out->length=s->bytes+metadata;
            out->width=w;out->height=h;
            return 0;
        }
        pl_stats.aborted++;
        free(s->storage); s->storage=NULL;
        free(s->icc); s->icc=NULL;
        free(s->encoded); s->encoded=NULL;
        jpeg_destroy_decompress(d);
        rewind(s->file);
        return read_image(s,size,dst,limit,out);
    }
    if(o==1&&d->jpeg_color_space==JCS_YCbCr&&d->num_components==3&&
       ((hs==2&&(vs==2||vs==1))||(hs==1&&vs==1))&&
       d->comp_info[1].h_samp_factor==1&&d->comp_info[1].v_samp_factor==1&&
       d->comp_info[2].h_samp_factor==1&&d->comp_info[2].v_samp_factor==1){
        pl_stats.route=3;
        d->raw_data_out=TRUE;
        if(!jpeg_start_decompress(d))return reject(out,"Unsupported sampling");
        pl_stats.decodes++;
        int stride=(w+15)&~15, pitch=stride/hs;
        size_t plane=(size_t)stride*((h+15)&~15);
        size_t required=plane*3/2+(vs==1?16*pitch:0);
        PlSource *cache=NULL;
        // Dense JPEGs usually have high tile ranges. Their packed form
        // rarely recovers the memory required for the scaling workspace.
        int use_cache=plane>=8UL<<20 && size<=plane*3/4;
        if(!d->progressive_mode && ((plane>=40UL<<20 && limit<=2UL<<20) || use_cache)){
            cache=&s->cache;
            int rows=(h+15)/16;
            int y=2*rows*tiles(stride),uv=rows*tiles(stride/2);
            cache->blocks[0]=malloc((y+2*uv)*sizeof(uint8_t*));
            if(!cache->blocks[0])return reject(out,"JPEG tile allocation failed");
            cache->blocks[1]=cache->blocks[0]+y;
            cache->blocks[2]=cache->blocks[1]+uv;
            required+=plane*3/2/128;
        }
        pl_stats.scratch+=required;
        s->storage=malloc(required);
        if(!s->storage)return reject(out,"JPEG allocation failed");
        uint8_t *tmp=s->storage+plane*3/2+(cache?plane*3/2/128:0);
        struct detail detail={0};
        if(
#ifndef _WIN32
           !parallel_scan(s,size,plane,stride,cache,&detail) &&
#endif
           read_planes(d,s->storage,tmp,plane,stride,0,w,h,hs,vs,cache,&detail))
            return reject(out,"Incomplete JPEG");
        jpeg_destroy_decompress(d);
        if(!cache)pad_planes(s->storage,w,h,stride);
        PlSource v={.yuv=s->storage,.width=w,.height=h,.stride=stride,.orientation=1,.native420=vs==2};
        if(cache)memcpy(v.blocks,cache->blocks,sizeof v.blocks);
        // Protect dense chromatic detail. Only redistribute bits to
        // luma when adjacent source chroma values are relatively close.
        if(cache){
            uint64_t y_count=((h+12)/13)*((w+11)/13);
            uint64_t uv_count=2*((h/2+15)/16)*((w/2+2)/4);
            if(limit<=2UL<<20)v.rich=detail.y>16*y_count||detail.uv>12*uv_count;
            else if(v.native420)v.rich=detail.uv>16*uv_count;
        }else if(v.native420||limit<=2UL<<20){
            uint64_t sum=0,count=0;
            for(int c=0;c<2;c++)for(int y=0;y<h/2;y+=16){
                uint8_t *row=s->storage+plane+c*plane/4+y*stride/2;
                for(int x=1;x<w/2;x+=4){sum+=abs(row[x]-row[x-1]);count++;}
            }
            v.rich=sum>(limit<=2UL<<20?12:16)*count;
            if(limit<=2UL<<20){
                // Very noisy luma has a broader AC distribution than the
                // compact tables. Keep its default quantization and codes.
                sum=0;count=0;
                for(int y=0;y<h;y+=13){
                    uint8_t *row=s->storage+y*stride;
                    for(int x=1;x<w;x+=13){sum+=abs(row[x]-row[x-1]);count++;}
                }
                if(sum>16*count)v.rich=1;
            }
        }
        return from_source(&v,dst,limit,out,s->icc,metadata);
    }
    pl_stats.route=2;
    d->out_color_space=JCS_RGB;
    if(!jpeg_start_decompress(d)||d->output_components!=3)return reject(out,"Unsupported JPEG colour");
    pl_stats.decodes++;
    pl_stats.scratch+=3UL*w*h;
    s->storage=malloc(3UL*w*h);
    if(!s->storage)return reject(out,"JPEG allocation failed");
    while(d->output_scanline<d->output_height){
        JSAMPROW line=s->storage+d->output_scanline*3UL*w;
        if(!jpeg_read_scanlines(d,&line,1))return reject(out,"Incomplete JPEG");
    }
    if(!jpeg_finish_decompress(d))return reject(out,"Incomplete JPEG");
    jpeg_destroy_decompress(d);
    PlSource v={.rgb=s->storage,.width=w,.height=h,.orientation=o};
    return from_source(&v,dst,limit,out,s->icc,metadata);
}

int pl_jpeg_file(const char *path,const char *dst,uint64_t limit,PlFileResult *out){
    pl_stats=(PlStats){0};
    struct stat st;
    struct reader s={.path=path};
#ifdef _WIN32
    wchar_t *name=wide_path(path);
    if(name)s.file=_wfopen(name,L"rb");
    free(name);
#else
    s.file=fopen(path,"rb");
#endif
    if(!s.file)return reject(out,"JPEG read failed");
    int rc;
    if(fstat(fileno(s.file),&st)||!S_ISREG(st.st_mode)||st.st_size<4||st.st_size>100<<20||
       invalid_target(s.file,&st,dst))
        rc=reject(out,"Invalid JPEG paths or size");
    else rc=read_image(&s,st.st_size,dst,limit,out);
    drain(&s);
#ifdef __APPLE__
    if(s.group)dispatch_release(s.group);
#endif
    free(s.encoded);
    jpeg_destroy_decompress(&s.dec);
    for(int i=0;i<s.planes;i++){
        struct coef_plane *p=&s.coefficients[i];
        release_before(p,p->height);
        free(p->row);
    }
    free(s.cache.blocks[0]);
    free(s.storage);
    free(s.icc);
    fclose(s.file);
    if(s.units)rr_release(s.units);
    return rc;
}
