#include "jpeg_stream.h"
#include "stb_bridge.h"

#include <stdint.h>
#include <setjmp.h>
#include <jpeglib.h>

/*
 * Keep setjmp in the callee: after an error, cleanup in the caller still sees
 * every file handle and codec state, even with an optimizing compiler.
 */
typedef struct {
    struct jpeg_error_mgr error;
    jmp_buf on_error;
    struct jpeg_decompress_struct decoder;
    struct jpeg_compress_struct encoder;
    FILE *input;
    FILE *output;
} JpegJob;

static void jpeg_failure(j_common_ptr codec) {
    JpegJob *job = (JpegJob *)codec->err;
    longjmp(job->on_error, 1);
}

static void init_job(JpegJob *job, const char *input) {
    job->decoder.err = job->encoder.err = jpeg_std_error(&job->error);
    job->error.error_exit = jpeg_failure;
    job->error.output_message = jpeg_failure;
    jpeg_create_decompress(&job->decoder);
    jpeg_create_compress(&job->encoder);
    job->input = pl_open_utf8(input, "rb");
    if (job->input == NULL) {
        longjmp(job->on_error, 1);
    }
    jpeg_stdio_src(&job->decoder, job->input);
    if (jpeg_read_header(&job->decoder, TRUE) != JPEG_HEADER_OK)
        longjmp(job->on_error, 1);
}

static void open_output(JpegJob *job, const char *path) {
    job->output = pl_open_utf8(path, "wb");
    if (job->output == NULL) {
        longjmp(job->on_error, 1);
    }
    jpeg_stdio_dest(&job->encoder, job->output);
}

static int close_stream(FILE *file) {
    /* jpeg_stdio_src may report a read error as an EOF warning. */
    int failed = ferror(file);
    return fclose(file) == 0 && !failed;
}

static int close_job(JpegJob *job) {
    jpeg_destroy_compress(&job->encoder);
    jpeg_destroy_decompress(&job->decoder);
    int ok = !job->input || close_stream(job->input);
    if (job->output && !close_stream(job->output)) ok = 0;
    return ok;
}

/* The libvips decoder (including progressive scans/rotation) is already gone.
 * Reuse the same private output file. All coefficients have been consumed
 * before truncation. Only the Huffman tables change, never the pixels. */
static int optimize(JpegJob *job, const char *path, unsigned char **data, unsigned long *length) {
    if (setjmp(job->on_error)) return 0;
    init_job(job, path);
    struct jpeg_decompress_struct *dec = &job->decoder;
    struct jpeg_compress_struct *enc = &job->encoder;
    if (data && (dec->progressive_mode || (uint64_t)dec->image_width * dec->image_height > 4000000))
        return 0;
    jvirt_barray_ptr *coefficients = jpeg_read_coefficients(dec);
    if (!coefficients) return 0;
    int closed = close_stream(job->input);
    job->input = NULL;
    if (!closed) return 0;
    if (data) jpeg_mem_dest(enc, data, length);
    else open_output(job, path);
    jpeg_copy_critical_parameters(dec, enc);
    enc->write_JFIF_header = FALSE;
    enc->write_Adobe_marker = FALSE;
    enc->optimize_coding = TRUE;
    jpeg_write_coefficients(enc, coefficients);
    jpeg_finish_compress(enc);
    return 1;
}

int pl_jpeg_optimize_copy(const char *path, unsigned char **data, unsigned long *length) {
    JpegJob job = {0};
    int ok = optimize(&job, path, data, length);
    return close_job(&job) && ok;
}

int pl_jpeg_optimize_file(const char *path) {
    JpegJob job = {0};
    int ok = optimize(&job, path, NULL, NULL);
    return close_job(&job) && ok;
}
