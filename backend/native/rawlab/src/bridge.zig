// Camera RAW subset of PhotoLib's native ABI. Zig manages validation,
// output size and JPEG quality. Rust owns the sensor buffer and rendering.
const std = @import("std");
pub const Result = extern struct {
    length: u64,
    width: i32,
    height: i32,
    error_message: [256]u8,
};
extern fn rr_file([*:0]const u8, [*:0]const u8, u64, i32, *Result) i32;
pub const profile_too_large = 2;
pub extern fn pl_jpeg_file([*:0]const u8, [*:0]const u8, u64, *Result) i32;
extern fn pl_align420(*const anyopaque) i32;
extern fn pl_over(*const anyopaque) i32;
extern fn pl_fixed(*const anyopaque) i32;
extern fn pl_rawlab_resize(*const anyopaque, i32, i32) i32;
extern fn pl_trial(*const anyopaque, i32, i32, i32, usize, ?*?[*]u8, *usize) i32;
extern fn free(?[*]u8) void;
fn fail(out: *Result, msg: []const u8) i32 {
    out.* = std.mem.zeroes(Result);
    @memcpy(out.error_message[0..msg.len], msg);
    return 1;
}
pub fn rawFile(input: [*:0]const u8, output: [*:0]const u8, target: u64, out: *Result) i32 {
    return switch (rr_file(input, output, @min(target, 256 << 20), 0, out)) {
        0 => 0,
        2 => fail(out, "RAW 图片像素尺寸超过安全上限"),
        3 => fail(out, "原生图片内存分配失败"),
        4 => fail(out, "无法读取本地图片文件"),
        5 => fail(out, "无法写入本地图片文件"),
        6 => fail(out, "原生图片编码失败"),
        7 => fail(out, "原生图片输出过大"),
        else => fail(out, "RAW 图片解码失败"),
    };
}
export fn choose_jpeg(view: *const anyopaque, limit: usize, out: *Result, data: *?[*]u8) callconv(.c) i32 {
    const fixed = pl_fixed(view) != 0;
    var w = out.width;
    var h = out.height;
    while (true) {
        const floor: i32 = if (!fixed and @min(w, h) <= 320) 40 else 82;
        var lower: i32 = floor;
        var upper: i32 = if (floor == 40 and (w != out.width or h != out.height)) 82 else 97;
        var q: i32 = upper;
        var len: usize = 0;
        // A cheap stratified sample chooses the first full-size trial.
        // Every decision to publish is based on the actual encoded byte count.
        // After a size reduction the previous Q82 trial was over budget,
        // even if the new image has fewer than two pixels per target byte.
        const reduced = w != out.width or h != out.height;
        if (floor == 82 and h >= 1024 and (reduced or @as(usize, @intCast(w * h)) > limit / 2)) {
            // A nonzero sample cap permits stopping once the comparison
            // is settled. Full trials still use the exact file budget.
            const rows: usize = @intCast(h);
            var l: i32 = 82;
            var r: i32 = 97;
            // With a very small budget the original planes often cannot
            // fit even at the quality floor. Try that bound first, but
            // always measure a complete encode before deciding to resize.
            if ((fixed or pl_align420(view) != 0) and @as(usize, @intCast(w * h)) > limit * 5) {
                if (pl_trial(view, w, h, l, limit * 192 / rows, null, &len) != 0) return 6;
                if (len * rows > limit * 192) {
                    q = l;
                    r = l;
                }
            }
            while (l < r) {
                if (pl_trial(view, w, h, q, limit * 128 / rows, null, &len) != 0) return 6;
                if (len * rows <= limit * 128) {
                    l = q;
                } else {
                    r = q - 1;
                }
                q = @divTrunc(l + r + 1, 2);
            }
        }
        while (lower <= upper) {
            var ptr: ?[*]u8 = null;
            const trial = pl_trial(view, w, h, q, limit, &ptr, &len);
            if (trial != 0) return if (trial == 5) 5 else 6;
            if (len <= limit) {
                free(data.*);
                data.* = ptr;
                out.length = len;
                out.width = w;
                out.height = h;
                if (pl_over(view) != 0) return 0;
                lower = q + 1;
            } else {
                free(ptr);
                upper = q - 1;
            }
            // A small overflow at maximum quality often fits one step down.
            // Try that bound once before continuing the usual search.
            q = if (q > 82 and len > limit and len - limit <= limit / 12)
                upper
            else if (out.length != 0)
                lower
            else
                @divTrunc(lower + upper + 1, 2);
        }
        if (out.length != 0) return 0;
        // Never publish an oversized candidate, including minimum-size RAW.
        if (fixed or floor == 40) return 7;
        const guess = @sqrt(@as(f64, @floatFromInt(limit)) / @as(f64, @floatFromInt(len)));
        const scale = @max(320.0 / @as(f64, @floatFromInt(@min(w, h))), @min(0.95, if (guess < 0.70) 1.06 * guess else 0.98 * guess));
        // An even grid keeps the two chroma planes at exactly half the
        // size of luma. Rounding each plane up independently shifts colour.
        if (pl_align420(view) != 0) {
            // Preserve the original aspect ratio through repeated reductions.
            const ratio = scale * @as(f64, @floatFromInt(@max(w, h))) /
                @as(f64, @floatFromInt(@max(out.width, out.height)));
            w = @intFromFloat(2 * @round(ratio * @as(f64, @floatFromInt(out.width)) / 2));
            h = @intFromFloat(2 * @round(ratio * @as(f64, @floatFromInt(out.height)) / 2));
        } else {
            w = @intFromFloat(@round(scale * @as(f64, @floatFromInt(w))));
            h = @intFromFloat(@round(scale * @as(f64, @floatFromInt(h))));
        }
        if (pl_rawlab_resize(view, w, h) != 0) return 3;
    }
}
