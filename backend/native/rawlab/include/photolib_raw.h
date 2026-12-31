#ifndef PHOTOLIB_RAW_H
#define PHOTOLIB_RAW_H
#include <stdint.h>
#include <stddef.h>
#ifdef __cplusplus
extern "C" {
#endif
typedef struct {
    uint64_t length;
    int32_t width;
    int32_t height;
    char error_message[256];
} PlFileResult;

/* JPEG files at or below target are copied unchanged. RGB8 is tightly
   packed top-to-bottom. Use a separate output path. */
int pl_rgb8_jpeg(const unsigned char *rgb, size_t length, int width, int height,
                 const char *output_path, uint64_t target_bytes, PlFileResult *output);
typedef struct {
    uint32_t route, quality, decodes, encodes, probes, aborted, width, height;
    uint64_t scratch, copied;
} PlStats;
void pl_last_stats(PlStats *out);
#ifdef __cplusplus
}
#endif
#endif
