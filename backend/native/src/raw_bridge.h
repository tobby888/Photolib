#ifndef PHOTOLIB_RAW_BRIDGE_H
#define PHOTOLIB_RAW_BRIDGE_H

#include <stddef.h>
#include <stdint.h>

enum {
    PL_RAW_OK,
    PL_RAW_INVALID,
    PL_RAW_TOO_LARGE,
    PL_RAW_OUT_OF_MEMORY
};

#ifdef __cplusplus
extern "C"
#endif
/* On success the caller owns a packed, oriented 8-bit RGB image (free). */
int pl_raw_decode(const unsigned char *source, size_t length, int max_dimension,
                  uint64_t max_pixels, unsigned char **rgb, int *width, int *height);

#endif
