#ifndef PHOTOLIB_JPEG_STREAM_H
#define PHOTOLIB_JPEG_STREAM_H

/* Repack a small baseline JPEG without changing quantized coefficients. */
int pl_jpeg_optimize_copy(const char *path, unsigned char **data, unsigned long *length);

/* Finish the stripped, sequential JPEG written by libvips, without re-quantizing. */
int pl_jpeg_optimize_file(const char *path);

#endif
