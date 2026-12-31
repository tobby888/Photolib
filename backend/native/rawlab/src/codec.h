#ifndef PL_CODEC_H
#define PL_CODEC_H
#include <stdint.h>
#include <stddef.h>
#include <stdio.h>
#include <jpeglib.h>
#include "../include/photolib_raw.h"

typedef struct {
    const void *raw;
    const uint8_t *rgb;
    int width, height, orientation;
    const uint8_t *yuv;
    int stride;
    const uint8_t **blocks[3];
    uint8_t *sample;
    int sample_w, sample_h;
    uint8_t *scaled;
    int sw,sh,native420,rich,over;
    int sink,kept,compact,failed_q,fixed;
} PlSource;
int pl_align420(const PlSource *);
int pl_over(const PlSource *);
int pl_rawlab_resize(PlSource *,int,int);
int pl_trial(PlSource *, int, int, int, size_t, uint8_t **, size_t *);
int choose_jpeg(PlSource *, size_t, PlFileResult *, uint8_t **);
extern _Thread_local PlStats pl_stats;
int pl_append(PlSource *band,int y,int height,uint8_t *output,size_t cap,size_t *written);

/* Caller supplies a fresh decoder after jpeg_read_header, EXIF 1 only.
 * 0 = output allocated with malloc, 1 = normal retry via pixel path,
 * 2 = invalid/fatal. On retry the caller resets and re-reads the header.
 * The caller owns the decoder and handles its errors; local encoder errors
 * and decoder failures after this point must release resources. */
int pl_requant(j_decompress_ptr d, size_t limit, uint8_t **out, size_t *length, PlStats *stats);
#endif
