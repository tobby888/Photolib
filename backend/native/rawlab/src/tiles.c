#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <setjmp.h>
#include <jpeglib.h>
#include <jxl/decode.h>

// Preserve the tile's native planes and transfer function. Rust handles DNG
// geometry, color matrices, black levels, orientations and edge clipping.
int pl_jxl_rows(const uint8_t *bytes, size_t size, unsigned w, unsigned h,
                JxlImageOutCallback write, void *dest) {
    JxlDecoder *dec = JxlDecoderCreate(NULL);
    if (!dec) return 1;
    JxlBasicInfo info;
    const JxlPixelFormat fmt = {3,JXL_TYPE_UINT16,JXL_NATIVE_ENDIAN,0};
    int rc = 1, written = 0;
    if (JxlDecoderSetKeepOrientation(dec,JXL_TRUE) ||
        JxlDecoderSubscribeEvents(dec,JXL_DEC_BASIC_INFO | JXL_DEC_COLOR_ENCODING | JXL_DEC_FULL_IMAGE) ||
        JxlDecoderSetInput(dec,bytes,size)) goto done;
    JxlDecoderCloseInput(dec);
    for (;;) {
        switch (JxlDecoderProcessInput(dec)) {
        case JXL_DEC_BASIC_INFO:
            if (JxlDecoderGetBasicInfo(dec,&info) || info.xsize!=w || info.ysize!=h ||
                info.have_animation || info.num_color_channels!=3 || info.num_extra_channels ||
                info.orientation!=1 || info.bits_per_sample!=16 || info.exponent_bits_per_sample) goto done;
            break;
        case JXL_DEC_COLOR_ENCODING: {
            JxlColorEncoding color;
            if (JxlDecoderGetColorAsEncodedProfile(dec,JXL_COLOR_PROFILE_TARGET_ORIGINAL,&color) ||
                color.transfer_function!=JXL_TRANSFER_FUNCTION_LINEAR ||
                JxlDecoderSetOutputColorProfile(dec,&color,NULL,0)) goto done;
            break;
        }
        case JXL_DEC_NEED_IMAGE_OUT_BUFFER:
            if (written || JxlDecoderSetImageOutCallback(dec,&fmt,write,dest)) goto done;
            written=1;
            break;
        case JXL_DEC_FULL_IMAGE: rc = !written; goto done;
        default: goto done;
        }
    }
done:
    JxlDecoderDestroy(dec);
    return rc;
}

// The preview contributes only an illuminant estimate. Decoded preview
// bytes are bounded and never enter the sensor buffer or JPEG output.
struct thumb_error { struct jpeg_error_mgr err; jmp_buf jump; };
static void fail_thumb(j_common_ptr c) {longjmp(((struct thumb_error*)c->err)->jump,1);}
static int thumb(struct jpeg_decompress_struct *c, const uint8_t *p, size_t len,
                 uint8_t *out, size_t capacity, unsigned *width, unsigned *height) {
    struct thumb_error err;
    c->err = jpeg_std_error(&err.err);
    err.err.error_exit=fail_thumb;
    if (setjmp(err.jump)) return 1;
    jpeg_create_decompress(c);
    jpeg_mem_src(c,p,len);
    if (jpeg_read_header(c,TRUE)!=JPEG_HEADER_OK || c->progressive_mode ||
        c->image_width>4096 || c->image_height>4096 || c->num_components!=3) return 1;
    c->scale_num=1;
    c->scale_denom=8;
    c->out_color_space=JCS_RGB;
    if (!jpeg_start_decompress(c) || (size_t)c->output_width*c->output_height*3>capacity) return 1;
    *width=c->output_width;
    *height=c->output_height;
    while (c->output_scanline < c->output_height) {
        JSAMPROW row=out+(size_t)c->output_scanline*(*width)*3;
        if (jpeg_read_scanlines(c,&row,1)!=1) return 1;
    }
    return !jpeg_finish_decompress(c) || err.err.num_warnings;
}
int pl_thumb(const uint8_t *p,size_t n,uint8_t *out,size_t cap,unsigned *w,unsigned *h){
    struct jpeg_decompress_struct c={0};
    int rc=thumb(&c,p,n,out,cap,w,h);
    if(c.mem)jpeg_destroy_decompress(&c);
    return rc;
}
