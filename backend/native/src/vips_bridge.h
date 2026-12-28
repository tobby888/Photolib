#ifndef PHOTOLIB_VIPS_BRIDGE_H
#define PHOTOLIB_VIPS_BRIDGE_H

#include <stddef.h>
#include <stdint.h>

void pl_trim_native_heap(void);
/* Shared by libvips and LibRaw so their large working frames cannot overlap. */
void pl_lock_large_image(void);
void pl_unlock_large_image(void);
void pl_remove_utf8(const char *path);

int pl_vips_dimensions_file(const char *input_path,
                            int format,
                            int maximum_dimension,
                            uint64_t maximum_pixels,
                            int streaming_threshold_dimension,
                            uint64_t streaming_threshold_pixels,
                            uint64_t streaming_threshold_decoded_bytes,
                            int *width,
                            int *height,
                            int *channels,
                            int *orientation,
                            char *error_message,
                            size_t error_capacity);

int pl_vips_process_file(const char *input_path,
                         const char *output_path,
                         int format,
                         int output_format,
                         int operation,
                         uint64_t target_bytes,
                         int maximum_dimension,
                         double quality,
                         int safety_maximum_dimension,
                         uint64_t safety_maximum_pixels,
                         int streaming_threshold_dimension,
                         uint64_t streaming_threshold_pixels,
                         uint64_t streaming_threshold_decoded_bytes,
                         uint64_t maximum_output_bytes,
                         uint64_t *output_length,
                         int *output_width,
                         int *output_height,
                         char *error_message,
                         size_t error_capacity);

/*
 * Decodes a JPEG / PNG / GIF (first frame) with the loader for `input_format`
 * only and re-encodes it as 8-bit sRGB JPEG or PNG without metadata. Returns
 * 1 on success. On failure returns 0; `too_large` is set when the canvas
 * exceeds the limits (width / height still report it).
 */
int pl_vips_normalize_file(const char *input_path,
                           const char *output_path,
                           int input_format,
                           int output_format,
                           int maximum_dimension,
                           uint64_t maximum_pixels,
                           int quality,
                           int keep_alpha,
                           int *width,
                           int *height,
                           int *too_large,
                           char *error_message,
                           size_t error_capacity);

#endif
