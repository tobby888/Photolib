const std = @import("std");

const c = @cImport({
    @cInclude("stdlib.h");
    @cInclude("string.h");
    @cInclude("turbojpeg.h");
    @cInclude("jpeg_stream.h");
    @cInclude("raw_bridge.h");
    @cInclude("stb_bridge.h");
    @cInclude("vips_bridge.h");
});

const FORMAT_JPEG: i32 = 1;
const FORMAT_PNG: i32 = 2;
const FORMAT_WEBP: i32 = 3;
const FORMAT_GIF: i32 = 4;
const FORMAT_RAW: i32 = 5;
const OP_COMPRESS: i32 = 1;
const OP_THUMBNAIL: i32 = 2;
const LEGACY_MAX_DIMENSION: i32 = 30_000;
const LEGACY_MAX_PIXELS: u64 = 100_000_000;
const LEGACY_MAX_DECODED_BYTES: u64 = 128 * 1024 * 1024;
const MAX_DIMENSION: i32 = 100_000;
const MAX_PIXELS: u64 = 1_000_000_000;
const MAX_INPUT_BYTES: usize = 100 * 1024 * 1024;
const MAX_OUTPUT_BYTES: u64 = 256 * 1024 * 1024;
const MIN_DIMENSION: i32 = 320;
const JPEG_MIN_QUALITY: i32 = 82;
const JPEG_MAX_QUALITY: i32 = 97;

const NativeError = error{
    InvalidInput,
    UnsupportedFormat,
    InvalidDimensions,
    DecodeFailed,
    RawDecodeFailed,
    RawTooLarge,
    EncodeFailed,
    ResizeFailed,
    OutOfMemory,
    OutputTooLarge,
    ReadFailed,
    WriteFailed,
};

pub const PlDimensions = extern struct {
    width: i32,
    height: i32,
    channels: i32,
    error_message: [256]u8,
};

pub const PlFileResult = extern struct {
    length: u64,
    width: i32,
    height: i32,
    error_message: [256]u8,
};

pub const PlNormalizeResult = extern struct {
    width: i32,
    height: i32,
    error_message: [256]u8,
};

/// photolib_normalize_file: the canvas exceeds max_dimension / max_pixels.
/// width and height still carry the size, so the caller can say what it was.
const NORMALIZE_TOO_LARGE: i32 = 2;

const Dimensions = struct {
    width: i32,
    height: i32,
    channels: i32,
};

const Pixels = struct {
    data: [*]u8,
    width: i32,
    height: i32,
    channels: i32,

    fn length(self: Pixels) NativeError!usize {
        const pixel_count = try checkedPixelCount(self.width, self.height);
        return std.math.mul(usize, pixel_count, @intCast(self.channels)) catch NativeError.InvalidDimensions;
    }

    fn deinit(self: Pixels) void {
        c.free(self.data);
    }
};

const Encoded = struct {
    data: [*]u8,
    length: usize,
    turbojpeg: bool = false,

    fn deinit(self: Encoded) void {
        if (self.turbojpeg) c.tj3Free(self.data) else c.free(self.data);
    }
};

const FileSource = struct {
    data: [*]u8,
    length: usize,

    fn deinit(self: FileSource) void {
        c.free(self.data);
    }
};

export fn photolib_dimensions_file(input_path: ?[*:0]const u8, format: i32, output: ?*PlDimensions) callconv(.c) i32 {
    const out = output orelse return 1;
    out.* = std.mem.zeroes(PlDimensions);
    const path = input_path orelse return fail(&out.error_message, NativeError.InvalidInput);
    if (!supportedFormat(format)) return fail(&out.error_message, NativeError.UnsupportedFormat);
    if (c.pl_file_matches_format_utf8(path, format) == 0)
        return fail(&out.error_message, NativeError.DecodeFailed);
    var orientation: i32 = 1;
    const status = vipsDimensions(path, format, out, &orientation);
    if (status == 0 and orientation >= 5 and orientation <= 8) {
        const width = out.width;
        out.width = out.height;
        out.height = width;
    }
    return status;
}

export fn photolib_process_file(input_path: ?[*:0]const u8, output_path: ?[*:0]const u8, format: i32, output_format: i32, operation: i32, target_bytes: u64, max_dimension: i32, quality: f64, output: ?*PlFileResult) callconv(.c) i32 {
    const out = output orelse return 1;
    out.* = std.mem.zeroes(PlFileResult);
    const source_path = input_path orelse return fail(&out.error_message, NativeError.InvalidInput);
    const destination_path = output_path orelse return fail(&out.error_message, NativeError.InvalidInput);
    // A camera negative is the one upload that always becomes a new
    // container. All subsequent operations (including previews) see JPEG.
    if (format == FORMAT_RAW) {
        if (operation != OP_COMPRESS or output_format != FORMAT_JPEG or target_bytes == 0)
            return fail(&out.error_message, NativeError.InvalidInput);
        c.pl_lock_large_image();
        defer c.pl_unlock_large_image();
        defer c.pl_trim_native_heap();
        const processed = developRaw(source_path, target_bytes) catch |err|
            return fail(&out.error_message, err);
        return saveProcessed(processed, destination_path, out);
    }
    if (!supportedFormat(format)) return fail(&out.error_message, NativeError.UnsupportedFormat);
    if (!supportedOutputFormat(output_format)) return fail(&out.error_message, NativeError.UnsupportedFormat);
    if (operation != OP_COMPRESS and operation != OP_THUMBNAIL)
        return fail(&out.error_message, NativeError.InvalidInput);
    // The finished object must keep the source container; only previews
    // re-encode into a different one.
    if (operation == OP_COMPRESS and output_format != format)
        return fail(&out.error_message, NativeError.InvalidInput);
    if (operation == OP_COMPRESS and target_bytes == 0)
        return fail(&out.error_message, NativeError.InvalidInput);
    if (operation == OP_THUMBNAIL and
        (max_dimension <= 0 or quality <= 0 or quality > 1))
        return fail(&out.error_message, NativeError.InvalidInput);
    if (c.pl_file_matches_format_utf8(source_path, format) == 0)
        return fail(&out.error_message, NativeError.DecodeFailed);

    var dimensions_result = std.mem.zeroes(PlDimensions);
    var orientation: i32 = 1;
    if (vipsDimensions(source_path, format, &dimensions_result, &orientation) != 0) {
        out.error_message = dimensions_result.error_message;
        return 1;
    }
    const dimensions = Dimensions{
        .width = dimensions_result.width,
        .height = dimensions_result.height,
        .channels = dimensions_result.channels,
    };
    if (requiresVips(dimensions, format, output_format, orientation)) {
        return vipsProcess(source_path, destination_path, format, output_format, operation, target_bytes, max_dimension, quality, out);
    }

    defer c.pl_trim_native_heap();
    if (operation == OP_COMPRESS and format == FORMAT_JPEG and dimensions.channels == 3) {
        const status = c.pl_jpeg_try_full_size(source_path, destination_path, dimensions.width,
            dimensions.height, JPEG_MAX_QUALITY, @min(target_bytes, MAX_OUTPUT_BYTES), &out.length);
        switch (status) {
            c.PL_JPEG_OK => {
                out.width = dimensions.width;
                out.height = dimensions.height;
                return 0;
            },
            c.PL_JPEG_RETRY => c.pl_trim_native_heap(),
            c.PL_JPEG_OUT_OF_MEMORY => return fail(&out.error_message, NativeError.OutOfMemory),
            c.PL_JPEG_READ_FAILED => return fail(&out.error_message, NativeError.ReadFailed),
            else => return fail(&out.error_message, NativeError.WriteFailed),
        }
    }

    const processed = process(source_path, format, operation, target_bytes, max_dimension, quality, dimensions) catch |err|
        return fail(&out.error_message, err);
    return saveProcessed(processed, destination_path, out);
}

fn saveProcessed(processed: Processed, destination_path: [*:0]const u8, out: *PlFileResult) i32 {
    defer processed.encoded.deinit();
    if (c.pl_file_write_utf8(destination_path, processed.encoded.data, processed.encoded.length) == 0)
        return fail(&out.error_message, NativeError.WriteFailed);
    out.length = processed.encoded.length;
    out.width = processed.width;
    out.height = processed.height;
    return 0;
}

/// Re-encodes a small still image that is stored as-is (avatar, site icon,
/// placeholder, GIF first frame) through libvips: only the loader for
/// `input_format` runs, the canvas is checked before decoding, and the output
/// is 8-bit sRGB JPEG / PNG without metadata. Returns 0 on success, 1 on
/// failure and NORMALIZE_TOO_LARGE when the canvas is over the limits.
export fn photolib_normalize_file(input_path: ?[*:0]const u8, output_path: ?[*:0]const u8, input_format: i32, output_format: i32, max_dimension: i32, max_pixels: u64, quality: i32, keep_alpha: i32, output: ?*PlNormalizeResult) callconv(.c) i32 {
    const out = output orelse return 1;
    out.* = std.mem.zeroes(PlNormalizeResult);
    const source_path = input_path orelse return fail(&out.error_message, NativeError.InvalidInput);
    const destination_path = output_path orelse return fail(&out.error_message, NativeError.InvalidInput);
    if (!supportedFormat(input_format) and input_format != FORMAT_GIF)
        return fail(&out.error_message, NativeError.UnsupportedFormat);
    if (!supportedFormat(output_format)) return fail(&out.error_message, NativeError.UnsupportedFormat);
    if (max_dimension <= 0 or max_dimension > MAX_DIMENSION or max_pixels == 0 or
        max_pixels > MAX_PIXELS or quality < 1 or quality > 100)
        return fail(&out.error_message, NativeError.InvalidInput);
    var too_large: i32 = 0;
    if (c.pl_vips_normalize_file(
        source_path,
        destination_path,
        input_format,
        output_format,
        max_dimension,
        max_pixels,
        quality,
        if (keep_alpha != 0) 1 else 0,
        &out.width,
        &out.height,
        &too_large,
        &out.error_message[0],
        out.error_message.len,
    ) == 0) return if (too_large != 0) NORMALIZE_TOO_LARGE else 1;
    return 0;
}

fn supportedFormat(format: i32) bool {
    return format == FORMAT_JPEG or format == FORMAT_PNG;
}

/// Previews may leave the source container. WebP is preview-only: nothing
/// decodes it here, so it can never be an input format.
fn supportedOutputFormat(format: i32) bool {
    return supportedFormat(format) or format == FORMAT_WEBP;
}

fn requiresVips(dimensions: Dimensions, format: i32, output_format: i32, orientation: i32) bool {
    // Anything the legacy encoders cannot write has to go to libvips. That is
    // every preview now: turbojpeg and stb only emit JPEG and PNG, and previews
    // are WebP. The finished object (OP_COMPRESS) keeps the split below, so its
    // bytes stay exactly what they were.
    if (output_format != format) return true;

    const pixels = @as(u64, @intCast(dimensions.width)) *
        @as(u64, @intCast(dimensions.height));
    const decoded_channels: u64 = if (format == FORMAT_JPEG)
        3
    else if (dimensions.channels == 2 or dimensions.channels == 4)
        4
    else
        3;
    const decoded_bytes = pixels * decoded_channels;
    return dimensions.width >= LEGACY_MAX_DIMENSION or
        dimensions.height >= LEGACY_MAX_DIMENSION or
        pixels >= LEGACY_MAX_PIXELS or
        decoded_bytes > LEGACY_MAX_DECODED_BYTES or
        orientation != 1;
}

fn vipsDimensions(path: [*:0]const u8, format: i32, out: *PlDimensions, orientation: *i32) i32 {
    if (c.pl_vips_dimensions_file(
        path,
        format,
        MAX_DIMENSION,
        MAX_PIXELS,
        LEGACY_MAX_DIMENSION,
        LEGACY_MAX_PIXELS,
        LEGACY_MAX_DECODED_BYTES,
        &out.width,
        &out.height,
        &out.channels,
        orientation,
        &out.error_message[0],
        out.error_message.len,
    ) == 0) return 1;
    return 0;
}

fn vipsProcess(input_path: [*:0]const u8, output_path: [*:0]const u8, format: i32, output_format: i32, operation: i32, target_bytes: u64, max_dimension: i32, quality: f64, out: *PlFileResult) i32 {
    if (c.pl_vips_process_file(
        input_path,
        output_path,
        format,
        output_format,
        operation,
        target_bytes,
        max_dimension,
        quality,
        MAX_DIMENSION,
        MAX_PIXELS,
        LEGACY_MAX_DIMENSION,
        LEGACY_MAX_PIXELS,
        LEGACY_MAX_DECODED_BYTES,
        MAX_OUTPUT_BYTES,
        &out.length,
        &out.width,
        &out.height,
        &out.error_message[0],
        out.error_message.len,
    ) == 0) return 1;
    return 0;
}

const Processed = struct {
    encoded: Encoded,
    width: i32,
    height: i32,
};

fn readFile(path: [*:0]const u8) NativeError!FileSource {
    var length: usize = 0;
    const memory = c.pl_file_read_utf8(path, MAX_INPUT_BYTES, &length) orelse return NativeError.ReadFailed;
    const data: [*]u8 = @ptrCast(memory);
    if (length == 0 or length > MAX_INPUT_BYTES) {
        c.free(data);
        return NativeError.InvalidInput;
    }
    return .{ .data = data, .length = length };
}

fn developRaw(path: [*:0]const u8, target_bytes: u64) NativeError!Processed {
    var rgb: [*c]u8 = null;
    var width: c_int = 0;
    var height: c_int = 0;
    {
        const source = try readFile(path);
        defer source.deinit();
        switch (c.pl_raw_decode(source.data, source.length, LEGACY_MAX_DIMENSION, LEGACY_MAX_PIXELS, &rgb, &width, &height)) {
            c.PL_RAW_OK => {},
            c.PL_RAW_TOO_LARGE => return NativeError.RawTooLarge,
            c.PL_RAW_OUT_OF_MEMORY => return NativeError.OutOfMemory,
            else => return NativeError.RawDecodeFailed,
        }
    }
    // Reuse the JPEG quality search directly on the developed RGB. There
    // is no intermediate JPEG to decode and re-compress.
    var pixels = Pixels{ .data = rgb, .width = width, .height = height, .channels = 3 };
    defer pixels.deinit();
    const encoded = try compressJpeg(&pixels, target_bytes);
    return .{ .encoded = encoded, .width = pixels.width, .height = pixels.height };
}

fn process(path: [*:0]const u8, format: i32, operation: i32, target_bytes: u64, max_dimension: i32, quality: f64, dimensions: Dimensions) NativeError!Processed {
    var source_length: usize = 0;
    // The encoded input can be up to 100 MiB. Release it before the first
    // resize or quality probe allocates another frame or compressed buffer.
    var pixels = if (format == FORMAT_PNG and operation == OP_COMPRESS)
        try decodePngFile(path, dimensions, &source_length)
    else decoded: {
        const source = try readFile(path);
        defer source.deinit();
        const bytes = source.data[0..source.length];
        if (operation == OP_THUMBNAIL) return thumbnail(bytes, format, max_dimension, quality);
        _ = try readDimensions(bytes.ptr, bytes.len, format);
        break :decoded try decode(bytes, format, null);
    };
    defer pixels.deinit();

    const encoded = if (format == FORMAT_JPEG)
        try compressJpeg(&pixels, target_bytes)
    else
        try compressPng(&pixels, target_bytes, source_length);
    return .{ .encoded = encoded, .width = pixels.width, .height = pixels.height };
}

fn thumbnail(source: []const u8, format: i32, max_dimension: i32, quality: f64) NativeError!Processed {
    if (max_dimension <= 0 or quality <= 0 or quality > 1) return NativeError.InvalidInput;
    const original = try readDimensions(source.ptr, source.len, format);
    const target = scaledDimensions(original.width, original.height, max_dimension);
    var pixels = try decode(source, format, target);
    defer pixels.deinit();

    if (pixels.width != target.width or pixels.height != target.height) {
        const resized = try resizePixels(pixels, target.width, target.height);
        pixels.deinit();
        pixels = resized;
    }

    // Previews never reach here through photolib_process_file: they are WebP,
    // which requiresVips() routes to libvips because neither turbojpeg nor stb
    // can write it. These branches remain for the in-memory helpers; the PNG one
    // is lossless and deliberately ignores `quality`.
    const encoded = if (format == FORMAT_JPEG)
        try encodeJpeg(pixels, @intFromFloat(@round(quality * 100.0)))
    else
        try encodePng(pixels);
    return .{ .encoded = encoded, .width = pixels.width, .height = pixels.height };
}

fn readDimensions(source: [*]const u8, source_length: usize, format: i32) NativeError!Dimensions {
    if (source_length == 0 or source_length > std.math.maxInt(c_int)) return NativeError.InvalidInput;
    var result: Dimensions = undefined;
    if (format == FORMAT_JPEG) {
        const handle = c.tj3Init(c.TJINIT_DECOMPRESS) orelse return NativeError.DecodeFailed;
        defer c.tj3Destroy(handle);
        if (c.tj3DecompressHeader(handle, source, source_length) != 0) return NativeError.DecodeFailed;
        result = .{
            .width = c.tj3Get(handle, c.TJPARAM_JPEGWIDTH),
            .height = c.tj3Get(handle, c.TJPARAM_JPEGHEIGHT),
            .channels = 3,
        };
    } else if (format == FORMAT_PNG) {
        if (source_length < 24 or source[0] != 0x89 or source[1] != 0x50 or
            source[2] != 0x4e or source[3] != 0x47 or source[12] != 'I' or
            source[13] != 'H' or source[14] != 'D' or source[15] != 'R')
            return NativeError.DecodeFailed;
        const header_width = readBigEndianU32(source + 16);
        const header_height = readBigEndianU32(source + 20);
        if (header_width > std.math.maxInt(i32) or header_height > std.math.maxInt(i32))
            return NativeError.InvalidDimensions;
        _ = try checkedPixelCount(@intCast(header_width), @intCast(header_height));
        var width: c_int = 0;
        var height: c_int = 0;
        var channels: c_int = 0;
        if (c.pl_png_info(source, @intCast(source_length), &width, &height, &channels) == 0)
            return NativeError.DecodeFailed;
        result = .{ .width = width, .height = height, .channels = channels };
    } else {
        return NativeError.UnsupportedFormat;
    }
    _ = try checkedPixelCount(result.width, result.height);
    return result;
}

fn decode(source: []const u8, format: i32, requested: ?Dimensions) NativeError!Pixels {
    return if (format == FORMAT_JPEG)
        decodeJpeg(source, requested)
    else if (format == FORMAT_PNG)
        decodePng(source)
    else
        NativeError.UnsupportedFormat;
}

fn decodeJpeg(source: []const u8, requested: ?Dimensions) NativeError!Pixels {
    const handle = c.tj3Init(c.TJINIT_DECOMPRESS) orelse return NativeError.DecodeFailed;
    defer c.tj3Destroy(handle);
    if (c.tj3DecompressHeader(handle, source.ptr, source.len) != 0) return NativeError.DecodeFailed;
    const original_width = c.tj3Get(handle, c.TJPARAM_JPEGWIDTH);
    const original_height = c.tj3Get(handle, c.TJPARAM_JPEGHEIGHT);
    _ = try checkedPixelCount(original_width, original_height);
    const colorspace = c.tj3Get(handle, c.TJPARAM_COLORSPACE);
    const is_cmyk = colorspace == c.TJCS_CMYK or colorspace == c.TJCS_YCCK;

    var width = original_width;
    var height = original_height;
    if (requested) |target| {
        var factor_count: c_int = 0;
        const factors = c.tj3GetScalingFactors(&factor_count) orelse return NativeError.DecodeFailed;
        var selected: ?c.tjscalingfactor = null;
        var selected_pixels: u64 = std.math.maxInt(u64);
        var index: usize = 0;
        while (index < @as(usize, @intCast(factor_count))) : (index += 1) {
            const factor = factors[index];
            if (factor.num > factor.denom) continue;
            const candidate_width = scaledByFactor(original_width, factor);
            const candidate_height = scaledByFactor(original_height, factor);
            if (candidate_width < target.width or candidate_height < target.height) continue;
            const candidate_pixels = @as(u64, @intCast(candidate_width)) * @as(u64, @intCast(candidate_height));
            if (candidate_pixels < selected_pixels) {
                selected = factor;
                selected_pixels = candidate_pixels;
                width = candidate_width;
                height = candidate_height;
            }
        }
        if (selected) |factor| {
            if (c.tj3SetScalingFactor(handle, factor) != 0) return NativeError.DecodeFailed;
        }
    }

    const pixel_count = try checkedPixelCount(width, height);
    if (is_cmyk) return decodeCmykJpeg(handle, source, pixel_count, width, height);

    const length = std.math.mul(usize, pixel_count, 3) catch return NativeError.InvalidDimensions;
    const memory = c.malloc(length) orelse return NativeError.OutOfMemory;
    const pixels: [*]u8 = @ptrCast(memory);
    errdefer c.free(memory);
    if (c.tj3Decompress8(handle, source.ptr, source.len, pixels, 0, c.TJPF_RGB) != 0)
        return NativeError.DecodeFailed;
    return .{ .data = pixels, .width = width, .height = height, .channels = 3 };
}

// The legacy path (small, upright images that never reach libvips) uses
// turbojpeg directly. turbojpeg can only decompress a CMYK/YCCK-colorspace
// JPEG into CMYK packed pixels (requesting TJPF_RGB fails outright), so
// Adobe/CMYK exports from this photography department's intake need a
// manual CMYK->RGB pass. The multiply-by-K formula matches libjpeg-turbo's
// own reference cmyk_to_rgb() (src/cmyk.h), which assumes the near-universal
// Adobe convention of storing inverted CMYK samples.
fn decodeCmykJpeg(handle: c.tjhandle, source: []const u8, pixel_count: usize,
                  width: i32, height: i32) NativeError!Pixels {
    const cmyk_length = std.math.mul(usize, pixel_count, 4) catch return NativeError.InvalidDimensions;
    const cmyk_memory = c.malloc(cmyk_length) orelse return NativeError.OutOfMemory;
    const cmyk_pixels: [*]u8 = @ptrCast(cmyk_memory);
    errdefer c.free(cmyk_memory);
    if (c.tj3Decompress8(handle, source.ptr, source.len, cmyk_pixels, 0, c.TJPF_CMYK) != 0)
        return NativeError.DecodeFailed;

    // RGB uses one fewer byte per pixel. Moving forwards never overwrites
    // the next CMYK sample and avoids a second full-size pixel allocation.
    const rgb_pixels = cmyk_pixels;
    var index: usize = 0;
    while (index < pixel_count) : (index += 1) {
        const black = cmyk_pixels[index * 4 + 3];
        rgb_pixels[index * 3 + 0] = cmykChannelToRgb(cmyk_pixels[index * 4 + 0], black);
        rgb_pixels[index * 3 + 1] = cmykChannelToRgb(cmyk_pixels[index * 4 + 1], black);
        rgb_pixels[index * 3 + 2] = cmykChannelToRgb(cmyk_pixels[index * 4 + 2], black);
    }
    const compact = c.realloc(cmyk_memory, pixel_count * 3) orelse cmyk_memory;
    return .{ .data = @ptrCast(compact), .width = width, .height = height, .channels = 3 };
}

fn cmykChannelToRgb(channel: u8, black: u8) u8 {
    const scaled = @as(f64, @floatFromInt(channel)) * @as(f64, @floatFromInt(black)) / 255.0 + 0.5;
    return @intFromFloat(@min(255.0, @max(0.0, scaled)));
}

fn decodePngFile(path: [*:0]const u8, dimensions: Dimensions, source_length: *usize) NativeError!Pixels {
    _ = try checkedPixelCount(dimensions.width, dimensions.height);
    const file = c.pl_open_utf8(path, "rb") orelse return NativeError.ReadFailed;
    var channels: c_int = 0;
    const memory = c.pl_png_decode_file(file, dimensions.width, dimensions.height, MAX_INPUT_BYTES, source_length, &channels);
    if (c.fclose(file) != 0) {
        c.pl_stb_free(memory);
        return NativeError.ReadFailed;
    }
    if (source_length.* == 0) return NativeError.ReadFailed;
    if (source_length.* > MAX_INPUT_BYTES) return NativeError.InvalidInput;
    return .{
        .data = memory orelse return NativeError.DecodeFailed,
        .width = dimensions.width,
        .height = dimensions.height,
        .channels = channels,
    };
}

fn decodePng(source: []const u8) NativeError!Pixels {
    if (source.len > std.math.maxInt(c_int)) return NativeError.InvalidInput;
    var width: c_int = 0;
    var height: c_int = 0;
    var source_channels: c_int = 0;
    if (c.pl_png_info(source.ptr, @intCast(source.len), &width, &height, &source_channels) == 0)
        return NativeError.DecodeFailed;
    _ = try checkedPixelCount(width, height);
    const channels: c_int = if (source_channels == 2 or source_channels == 4) 4 else 3;
    const memory = c.pl_png_decode(source.ptr, @intCast(source.len), &width, &height, &source_channels, channels) orelse return NativeError.DecodeFailed;
    return .{ .data = memory, .width = width, .height = height, .channels = channels };
}

fn compressJpeg(pixels: *Pixels, target_bytes: u64) NativeError!Encoded {
    while (true) {
        const minimum = try encodeJpeg(pixels.*, JPEG_MIN_QUALITY);
        if (minimum.length <= target_bytes) {
            var best = minimum;
            errdefer best.deinit();
            var low = JPEG_MIN_QUALITY;
            var high = JPEG_MAX_QUALITY;
            var iteration: usize = 0;
            while (iteration < 7 and low < high) : (iteration += 1) {
                const quality = @divTrunc(low + high + 1, 2);
                var candidate = try encodeJpeg(pixels.*, quality);
                if (candidate.length <= target_bytes) {
                    best.deinit();
                    best = candidate;
                    low = quality;
                } else {
                    candidate.deinit();
                    high = quality - 1;
                }
            }
            return best;
        }

        const scale = boundedScale(target_bytes, minimum.length);
        minimum.deinit();
        if (scaledBelowMinimum(pixels.*, scale)) {
            if (pixels.width > MIN_DIMENSION and pixels.height > MIN_DIMENSION) {
                const minimum_size = dimensionsAtMinimum(pixels.*);
                const resized = try resizePixels(pixels.*, minimum_size.width, minimum_size.height);
                pixels.deinit();
                pixels.* = resized;
            }
            return try jpegAtLastResort(pixels.*, target_bytes);
        }
        const width = @max(1, @as(i32, @intFromFloat(@round(@as(f64, @floatFromInt(pixels.width)) * scale))));
        const height = @max(1, @as(i32, @intFromFloat(@round(@as(f64, @floatFromInt(pixels.height)) * scale))));
        const resized = try resizePixels(pixels.*, width, height);
        pixels.deinit();
        pixels.* = resized;
    }
}

fn jpegAtLastResort(pixels: Pixels, target_bytes: u64) NativeError!Encoded {
    const minimum = try encodeJpeg(pixels, 40);
    if (minimum.length > target_bytes) return minimum;
    var best = minimum;
    errdefer best.deinit();
    var low: i32 = 40;
    var high: i32 = JPEG_MIN_QUALITY;
    var iteration: usize = 0;
    while (iteration < 7 and low < high) : (iteration += 1) {
        const quality = @divTrunc(low + high + 1, 2);
        var candidate = try encodeJpeg(pixels, quality);
        if (candidate.length <= target_bytes) {
            best.deinit();
            best = candidate;
            low = quality;
        } else {
            candidate.deinit();
            high = quality - 1;
        }
    }
    return best;
}

fn compressPng(pixels: *Pixels, target_bytes: u64, source_length: usize) NativeError!Encoded {
    // 源文件远大于目标时，先按"源字节数 / 目标字节数"一次缩到估计尺寸，不再先按原尺寸整幅
    // 编码一遍——boundedScale 每轮最多缩到 75%，30–40 MB 的 PNG 以前要整幅 deflate 四遍左右
    // （10·26 活动 PNG 压缩中位 10.8 秒）。与 vips_bridge.c 大图路径的 initial_scale 同一策略。
    // stb 的 PNG 编码比常见导出器的体积大，按源字节数估出的尺寸只会偏大、不会缩过头；
    // 没压到目标时照旧进入下面的逐轮缩小。
    if (initialPngScale(target_bytes, source_length)) |scale| {
        try resizeByScale(pixels, scale);
    }
    var output = try encodePng(pixels.*);
    if (output.length <= target_bytes) return output;
    while (pixels.width > MIN_DIMENSION and pixels.height > MIN_DIMENSION) {
        const scale = boundedScale(target_bytes, output.length);
        output.deinit();
        try resizeByScale(pixels, scale);
        output = try encodePng(pixels.*);
        if (output.length <= target_bytes) return output;
    }
    return output;
}

/// 源 PNG 字节数明显超过目标（目标不到源的 85%）时的首轮缩放比例，否则不预缩放。
fn initialPngScale(target_bytes: u64, source_length: usize) ?f64 {
    if (source_length == 0 or source_length <= target_bytes) return null;
    const ratio = @as(f64, @floatFromInt(target_bytes)) / @as(f64, @floatFromInt(source_length));
    if (ratio >= 0.85) return null;
    return @max(0.25, @min(0.95, @sqrt(ratio) * 0.98));
}

fn resizeByScale(pixels: *Pixels, scale: f64) NativeError!void {
    const dimensions = if (scaledBelowMinimum(pixels.*, scale))
        dimensionsAtMinimum(pixels.*)
    else
        Dimensions{
            .width = @max(1, @as(i32, @intFromFloat(@round(@as(f64, @floatFromInt(pixels.width)) * scale)))),
            .height = @max(1, @as(i32, @intFromFloat(@round(@as(f64, @floatFromInt(pixels.height)) * scale)))),
            .channels = pixels.channels,
        };
    if (dimensions.width == pixels.width and dimensions.height == pixels.height) return;
    const resized = try resizePixels(pixels.*, dimensions.width, dimensions.height);
    pixels.deinit();
    pixels.* = resized;
}

fn encodeJpeg(pixels: Pixels, quality: i32) NativeError!Encoded {
    const handle = c.tj3Init(c.TJINIT_COMPRESS) orelse return NativeError.EncodeFailed;
    defer c.tj3Destroy(handle);
    if (c.tj3Set(handle, c.TJPARAM_QUALITY, @max(1, @min(100, quality))) != 0 or
        c.tj3Set(handle, c.TJPARAM_SUBSAMP, c.TJSAMP_420) != 0)
        return NativeError.EncodeFailed;

    var jpeg_buffer: [*c]u8 = null;
    var jpeg_length: usize = 0;
    errdefer if (jpeg_buffer != null) c.tj3Free(jpeg_buffer);
    if (c.tj3Compress8(handle, pixels.data, pixels.width, 0, pixels.height, c.TJPF_RGB, &jpeg_buffer, &jpeg_length) != 0) return NativeError.EncodeFailed;
    if (c.pl_output_length_allowed(jpeg_length, MAX_OUTPUT_BYTES) == 0)
        return NativeError.OutputTooLarge;
    return .{ .data = jpeg_buffer, .length = jpeg_length, .turbojpeg = true };
}

fn encodePng(pixels: Pixels) NativeError!Encoded {
    var output_length: usize = 0;
    var output_too_large: c_int = 0;
    const output = c.pl_png_encode(
        pixels.data,
        pixels.width,
        pixels.height,
        pixels.channels,
        MAX_OUTPUT_BYTES,
        &output_length,
        &output_too_large,
    ) orelse return if (output_too_large != 0)
        NativeError.OutputTooLarge
    else
        NativeError.EncodeFailed;
    return .{ .data = output, .length = output_length };
}

fn resizePixels(source: Pixels, width: i32, height: i32) NativeError!Pixels {
    const pixel_count = try checkedPixelCount(width, height);
    const length = std.math.mul(usize, pixel_count, @intCast(source.channels)) catch
        return NativeError.InvalidDimensions;
    const memory = c.malloc(length) orelse return NativeError.OutOfMemory;
    const output: [*]u8 = @ptrCast(memory);
    errdefer c.free(memory);
    if (c.pl_resize(source.data, source.width, source.height, source.channels, output, width, height) == 0) return NativeError.ResizeFailed;
    return .{ .data = output, .width = width, .height = height, .channels = source.channels };
}

fn checkedPixelCount(width: i32, height: i32) NativeError!usize {
    if (width <= 0 or height <= 0 or width > LEGACY_MAX_DIMENSION or height > LEGACY_MAX_DIMENSION)
        return NativeError.InvalidDimensions;
    const pixels = @as(u64, @intCast(width)) * @as(u64, @intCast(height));
    if (pixels > LEGACY_MAX_PIXELS) return NativeError.InvalidDimensions;
    return std.math.cast(usize, pixels) orelse NativeError.InvalidDimensions;
}

fn scaledDimensions(width: i32, height: i32, max_dimension: i32) Dimensions {
    const largest = @max(width, height);
    if (largest <= max_dimension) return .{ .width = width, .height = height, .channels = 0 };
    const scale = @as(f64, @floatFromInt(max_dimension)) / @as(f64, @floatFromInt(largest));
    return .{
        .width = @max(1, @as(i32, @intFromFloat(@round(@as(f64, @floatFromInt(width)) * scale)))),
        .height = @max(1, @as(i32, @intFromFloat(@round(@as(f64, @floatFromInt(height)) * scale)))),
        .channels = 0,
    };
}

fn scaledByFactor(value: i32, factor: c.tjscalingfactor) i32 {
    return @intCast(@divTrunc(@as(i64, value) * factor.num + factor.denom - 1, factor.denom));
}

fn readBigEndianU32(bytes: [*]const u8) u32 {
    return (@as(u32, bytes[0]) << 24) |
        (@as(u32, bytes[1]) << 16) |
        (@as(u32, bytes[2]) << 8) |
        @as(u32, bytes[3]);
}

fn boundedScale(target_bytes: u64, current_bytes: usize) f64 {
    const ratio = @as(f64, @floatFromInt(target_bytes)) /
        @as(f64, @floatFromInt(current_bytes));
    return @max(0.75, @min(0.95, @sqrt(ratio) * 0.98));
}

fn scaledBelowMinimum(pixels: Pixels, scale: f64) bool {
    return @as(f64, @floatFromInt(pixels.width)) * scale < MIN_DIMENSION or
        @as(f64, @floatFromInt(pixels.height)) * scale < MIN_DIMENSION;
}

fn dimensionsAtMinimum(pixels: Pixels) Dimensions {
    const scale = @max(
        @as(f64, MIN_DIMENSION) / @as(f64, @floatFromInt(pixels.width)),
        @as(f64, MIN_DIMENSION) / @as(f64, @floatFromInt(pixels.height)),
    );
    if (scale >= 1.0) return .{ .width = pixels.width, .height = pixels.height, .channels = pixels.channels };
    return .{
        .width = @max(1, @as(i32, @intFromFloat(@round(@as(f64, @floatFromInt(pixels.width)) * scale)))),
        .height = @max(1, @as(i32, @intFromFloat(@round(@as(f64, @floatFromInt(pixels.height)) * scale)))),
        .channels = pixels.channels,
    };
}

fn fail(buffer: *[256]u8, err: NativeError) i32 {
    const message = switch (err) {
        NativeError.InvalidInput => "输入参数无效",
        NativeError.UnsupportedFormat => "不支持的图片格式",
        NativeError.InvalidDimensions => "图片像素尺寸超过安全上限",
        NativeError.DecodeFailed => "原生图片解码失败",
        NativeError.RawDecodeFailed => "RAW 图片解码失败",
        NativeError.RawTooLarge => "RAW 图片像素尺寸超过安全上限",
        NativeError.EncodeFailed => "原生图片编码失败",
        NativeError.ResizeFailed => "原生图片缩放失败",
        NativeError.OutOfMemory => "原生图片内存分配失败",
        NativeError.OutputTooLarge => "原生图片输出过大",
        NativeError.ReadFailed => "无法读取本地图片文件",
        NativeError.WriteFailed => "无法写入本地图片文件",
    };
    @memcpy(buffer[0..message.len], message);
    buffer[message.len] = 0;
    return 1;
}
