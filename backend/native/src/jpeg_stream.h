#ifndef PHOTOLIB_JPEG_STREAM_H
#define PHOTOLIB_JPEG_STREAM_H

#include <stdint.h>

/* Only RETRY may fall back to the more memory-intensive full-frame path. */
enum {
    PL_JPEG_OK,
    PL_JPEG_RETRY,
    PL_JPEG_OUT_OF_MEMORY,
    PL_JPEG_READ_FAILED,
    PL_JPEG_WRITE_FAILED
};
int pl_jpeg_try_full_size(const char *input, const char *output, int width,
                          int height, int quality, uint64_t limit, uint64_t *length);

/* Finish the stripped, sequential JPEG written by libvips, without re-quantizing. */
int pl_jpeg_optimize_file(const char *path);

#endif
