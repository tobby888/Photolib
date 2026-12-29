#include "raw_bridge.h"

#include <cmath>
#include <cstdlib>
#include <memory>
#include <string_view>
#include "libraw/libraw.h"

namespace {
// Full-resolution demosaicing keeps at least 8 working bytes per pixel in
// addition to the sensor data and RGB output. Use LibRaw's CFA reduction
// before allocating that working frame for high-resolution cameras.
constexpr uint64_t default_full_pixels = 32'000'000;
constexpr uint64_t a7m5_full_pixels = 34'000'000;

// LibRaw budgets 24 bytes per tile pixel before demosaicing. Even half_size
// needs ~836 MiB of unpack budget for the A7 V's single full-frame ARW6 tile.
constexpr unsigned a7m5_arw6_budget_mb = 1024;

int status_for(int rc) {
    if (rc == LIBRAW_TOO_BIG) return PL_RAW_TOO_LARGE;
    if (rc == LIBRAW_UNSUFFICIENT_MEMORY) return PL_RAW_OUT_OF_MEMORY;
    return PL_RAW_INVALID;
}
}

extern "C" int pl_raw_decode(const unsigned char *source, size_t length, int max_dimension,
                             uint64_t max_pixels, unsigned char **rgb, int *width, int *height) try {
    if (!source || length < 16 || !rgb || !width || !height) return PL_RAW_INVALID;
    auto raw = std::make_unique<LibRaw>(LIBRAW_OPTIONS_NO_DATAERR_CALLBACK);
    auto &image = raw->imgdata;
    image.params.use_camera_wb = 1;
    image.params.output_color = 1; // sRGB
    image.params.output_bps = 8;

    int rc = raw->open_buffer(source, length);
    if (rc != LIBRAW_SUCCESS) return status_for(rc);
    auto allowed = [=](int w, int h) {
        return w > 0 && h > 0 && w <= max_dimension && h <= max_dimension &&
               uint64_t(w) * h <= max_pixels;
    };
    const auto &s = image.sizes;
    if (!allowed(s.raw_width, s.raw_height) || !allowed(s.width, s.height))
        return PL_RAW_TOO_LARGE;

    uint64_t max_full_pixels = default_full_pixels;
    if (image.idata.maker_index == LIBRAW_CAMERAMAKER_Sony && !image.idata.dng_version &&
        std::string_view(image.idata.normalized_model) == "ILCE-7M5") {
        const char *name = raw->unpack_function_name();
        const std::string_view decoder(name ? name : "");
        if (decoder == "sony_arw6_load_raw()" &&
            ((s.raw_width == 7040 && s.raw_height == 4688) ||
             (s.raw_width == 4640 && s.raw_height == 3088))) {
            // unpack() can enlarge the sensor buffer to accommodate margins.
            // The ARW6 decoder also allocates the declared strip before reading it.
            if (s.left_margin + s.width > s.raw_width || s.top_margin + s.height > s.raw_height)
                return PL_RAW_INVALID;
            const auto &data = raw->get_internal_data_pointer()->unpacker_data;
            if (data.data_offset < 0 || uint64_t(data.data_offset) > length ||
                data.data_size <= 0 || uint64_t(data.data_size) > length - uint64_t(data.data_offset) ||
                data.meta_length > length)
                return PL_RAW_INVALID;
            image.rawparams.max_raw_memory_mb = a7m5_arw6_budget_mb;
            max_full_pixels = a7m5_full_pixels;
        } else if (decoder == "sony_ljpeg_load_raw()" && s.raw_width == 7168 && s.raw_height == 5120) {
            // Lossless full-frame uses a padded sensor area and the normal unpack budget.
            max_full_pixels = a7m5_full_pixels;
        }
    }

    rc = raw->unpack();
    if (rc != LIBRAW_SUCCESS) return status_for(rc);
    if (raw->error_count()) return PL_RAW_INVALID;
    // unpack() can refine the size. A linear DNG or a multi-channel sensor
    // cannot use half_size, so do not count on a reduction there.
    if (!allowed(s.raw_width, s.raw_height) || !allowed(s.width, s.height))
        return PL_RAW_TOO_LARGE;
    if (uint64_t(s.width) * s.height > max_full_pixels) {
        if (!image.idata.filters || !image.rawdata.raw_image) return PL_RAW_TOO_LARGE;
        image.params.half_size = 1;
    }
    // With non-square sensor pixels LibRaw stretches the frame before we
    // can inspect its final size. Bound that allocation from the metadata.
    double aspect = s.pixel_aspect;
    if (!std::isfinite(aspect) || aspect <= 0) return PL_RAW_INVALID;
    double w = image.params.half_size ? (s.width + 1) / 2 : s.width;
    double h = image.params.half_size ? (s.height + 1) / 2 : s.height;
    if (aspect > 1) w = std::ceil(w * aspect);
    if (aspect < 1) h = std::ceil(h / aspect);
    if (w > max_dimension || h > max_dimension || w * h > max_full_pixels)
        return PL_RAW_TOO_LARGE;

    rc = raw->dcraw_process();
    if (rc != LIBRAW_SUCCESS) return status_for(rc);

    // copy_mem_image applies camera rotation and writes straight into the
    // buffer consumed by TurboJPEG. Avoid another full-sized RGB copy.
    int colors, bits;
    raw->get_mem_image_format(width, height, &colors, &bits);
    if (!allowed(*width, *height) || uint64_t(*width) * *height > max_full_pixels)
        return PL_RAW_TOO_LARGE;
    if (bits != 8 || (colors != 3 && colors != 1)) return PL_RAW_INVALID;
    size_t pixels = size_t(*width) * *height;
    std::unique_ptr<unsigned char, decltype(&std::free)> buf(
        static_cast<unsigned char *>(std::malloc(3 * pixels)), std::free);
    if (!buf) return PL_RAW_OUT_OF_MEMORY;
    rc = raw->copy_mem_image(buf.get(), *width * colors, 0);
    if (rc != LIBRAW_SUCCESS) return status_for(rc);
    if (colors == 1) {
        for (size_t i = pixels; i-- > 0;) {
            const auto gray = buf.get()[i];
            buf.get()[3 * i] = buf.get()[3 * i + 1] = buf.get()[3 * i + 2] = gray;
        }
    }
    *rgb = buf.release();
    return PL_RAW_OK;
} catch (const std::bad_alloc &) {
    return PL_RAW_OUT_OF_MEMORY;
} catch (...) {
    // Never let a decoder exception cross the C ABI into Zig / JNA.
    return PL_RAW_INVALID;
}
