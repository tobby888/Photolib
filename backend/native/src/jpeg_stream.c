#include "jpeg_stream.h"
#include "stb_bridge.h"
#include "vips_bridge.h"

#include <setjmp.h>
#include <jpeglib.h>
#include <jerror.h>

/*
 * Both paths use the same pinned libjpeg-turbo as the Zig encoder. Keep
 * setjmp in the callee: after an error, cleanup in the caller still sees
 * every file handle and codec state, even with an optimizing compiler.
 */
typedef struct {
    struct jpeg_error_mgr error;
    jmp_buf on_error;
    struct jpeg_decompress_struct decoder;
    struct jpeg_compress_struct encoder;
    FILE *input;
    FILE *output;
    int status;
} JpegJob;

static void jpeg_failure(j_common_ptr codec) {
    JpegJob *job = (JpegJob *)codec->err;
    /* Keep codec-specific warnings on the original TurboJPEG path. */
    switch (codec->err->msg_code) {
        case JERR_OUT_OF_MEMORY:
        case JERR_NO_BACKING_STORE: job->status = PL_JPEG_OUT_OF_MEMORY; break;
        case JERR_FILE_READ: job->status = PL_JPEG_READ_FAILED; break;
        case JERR_FILE_WRITE: job->status = PL_JPEG_WRITE_FAILED; break;
    }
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
        job->status = PL_JPEG_READ_FAILED;
        longjmp(job->on_error, 1);
    }
    jpeg_stdio_src(&job->decoder, job->input);
    if (jpeg_read_header(&job->decoder, TRUE) != JPEG_HEADER_OK)
        longjmp(job->on_error, 1);
}

static void open_output(JpegJob *job, const char *path) {
    job->output = pl_open_utf8(path, "wb");
    if (job->output == NULL) {
        job->status = PL_JPEG_WRITE_FAILED;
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
    if (job->input && !close_stream(job->input)) job->status = PL_JPEG_READ_FAILED;
    if (job->output && !close_stream(job->output)) job->status = PL_JPEG_WRITE_FAILED;
    return job->status == PL_JPEG_OK;
}

/* Ordinary upright camera JPEGs can often retain every pixel at Q97. Decode
 * directly into the encoder one row at a time, with TurboJPEG's RGB/4:2:0
 * defaults. If it won't fit, leave quality search and resizing to Zig. */
static uint64_t try_rows(JpegJob *job, const char *input, const char *output,
                         int width, int height, int quality, uint64_t limit) {
    if (setjmp(job->on_error)) return 0;
    init_job(job, input);
    struct jpeg_decompress_struct *dec = &job->decoder;
    struct jpeg_compress_struct *enc = &job->encoder;
    if (dec->image_width != (JDIMENSION)width || dec->image_height != (JDIMENSION)height ||
        dec->data_precision != 8 || dec->num_components != 3)
        return 0;
    dec->out_color_space = JCS_RGB;
    jpeg_start_decompress(dec);
    open_output(job, output);
    enc->image_width = dec->output_width;
    enc->image_height = dec->output_height;
    enc->input_components = 3;
    enc->in_color_space = JCS_RGB;
    jpeg_set_defaults(enc);
    jpeg_set_quality(enc, quality, TRUE);
    jpeg_start_compress(enc, TRUE);
    JSAMPARRAY row = (*dec->mem->alloc_sarray)((j_common_ptr)dec, JPOOL_IMAGE,
                                                dec->output_width * 3, 1);
    while (dec->output_scanline < dec->output_height) {
        if (jpeg_read_scanlines(dec, row, 1) != 1 ||
            jpeg_write_scanlines(enc, row, 1) != 1) return 0;
        if (dec->output_scanline % 128 == 0) {
            long position = ftell(job->output);
            if (position < 0) job->status = PL_JPEG_WRITE_FAILED;
            if (position < 0 || (uint64_t)position > limit) return 0;
        }
    }
    jpeg_finish_decompress(dec);
    jpeg_finish_compress(enc);
    long length = ftell(job->output);
    if (length <= 0) job->status = PL_JPEG_WRITE_FAILED;
    return length > 0 && (uint64_t)length <= limit ? (uint64_t)length : 0;
}

int pl_jpeg_try_full_size(const char *input, const char *output, int width,
                          int height, int quality, uint64_t limit, uint64_t *length) {
    JpegJob job = {0};
    uint64_t size = try_rows(&job, input, output, width, height, quality, limit);
    int created = job.output != NULL;
    if (!close_job(&job) || !size) {
        if (created) pl_remove_utf8(output);
        return job.status == PL_JPEG_OK ? PL_JPEG_RETRY : job.status;
    }
    *length = size;
    return PL_JPEG_OK;
}

/* The libvips decoder (including progressive scans/rotation) is already gone.
 * Reuse the same private output file. All coefficients have been consumed
 * before truncation. Only the Huffman tables change, never the pixels. */
static int optimize(JpegJob *job, const char *path) {
    if (setjmp(job->on_error)) return 0;
    init_job(job, path);
    struct jpeg_decompress_struct *dec = &job->decoder;
    struct jpeg_compress_struct *enc = &job->encoder;
    jvirt_barray_ptr *coefficients = jpeg_read_coefficients(dec);
    if (!coefficients) return 0;
    int closed = close_stream(job->input);
    job->input = NULL;
    if (!closed) return 0;
    open_output(job, path);
    jpeg_copy_critical_parameters(dec, enc);
    enc->write_JFIF_header = FALSE;
    enc->write_Adobe_marker = FALSE;
    enc->optimize_coding = TRUE;
    jpeg_write_coefficients(enc, coefficients);
    jpeg_finish_compress(enc);
    return 1;
}

int pl_jpeg_optimize_file(const char *path) {
    JpegJob job = {0};
    int ok = optimize(&job, path);
    return close_job(&job) && ok;
}
