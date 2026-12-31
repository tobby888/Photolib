// Tiled linear DNG. JPEG XL supplies partial, unordered scanlines.
// Lossless JPEG supplies whole rows to the same reduction stage.
use crate::{
    decode::{Output, Sensor},
    mapped::Input,
    tiff::Dir,
    Res,
};
use std::ffi::c_void;
extern "C" {
    fn pl_jxl_rows(
        src: *const u8,
        n: usize,
        w: u32,
        h: u32,
        write: unsafe extern "C" fn(*mut c_void, usize, usize, usize, *const c_void),
        dest: *mut c_void,
    ) -> i32;
}

pub(crate) const REDUCED: &str = "Linear DNG 2x2";

// Retain original RGB codes on full-size display paths with a complete
// linearization table. Four RGB12 sites share one word of high nibbles.
pub(crate) const RGB10: &str = "DNG RGB10";
pub(crate) const RGB12: &str = "DNG RGB12";

pub fn compact(d: Dir, s: &Sensor, output: Output) -> bool {
    let bits = d.num(258, 0);
    (output == Output::Native || (output == Output::Display && s.display_step() == 1))
        && s.w % 4 == 0
        && matches!(bits, 10 | 12)
        && d.tag(0xc618).is_some_and(|t| t.count() == 1 << bits)
        && (16..=2048).contains(&d.num(322, 0))
        && (16..=2048).contains(&d.num(323, 0))
}

fn store_codes<const B: usize>(band: &mut [u16], first: usize, pixels: &[u16]) {
    let max = (1u16 << B) - 1;
    for (i, rgb) in pixels.chunks_exact(3).enumerate() {
        let pos = first + i;
        let j = 2 * pos + if B == 12 { pos / 4 } else { 0 };
        let r = rgb[0].min(max) as u32;
        let g = rgb[1].min(max) as u32;
        let b = rgb[2].min(max) as u32;
        let code = r | (g << B) | (b << (2 * B));
        band[j] = code as u16;
        band[j + 1] = (code >> 16) as u16;
        if B == 12 {
            band[pos / 4 * 9 + 8] |= ((b >> 8) as u16) << (4 * (pos % 4));
        }
    }
}

fn codes<const B: usize>(pixels: &[u16], i: usize) -> [f32; 3] {
    let j = 2 * i + if B == 12 { i / 4 } else { 0 };
    let code = pixels[j] as u32 | (pixels[j + 1] as u32) << 16;
    let lut = &pixels[pixels.len() - (1 << B)..];
    let mask = lut.len() - 1;
    let mut blue = code as usize >> (2 * B);
    if B == 12 {
        blue |= ((pixels[i / 4 * 9 + 8] as usize >> (4 * (i % 4))) & 15) << 8;
    }
    [code as usize & mask, (code as usize >> B) & mask, blue].map(|v| lut[v] as f32)
}

// A 2x2 sum needs 18 bits per channel. Store two such RGB sums in seven words
// without rounding until the renderer applies white balance and tone mapping.
// The two 54-bit values start 56 bits apart. The shared word belongs to
// a single worker, and neither addition can carry into its neighbour.
fn location(i: usize) -> (usize, usize) {
    (i * 7 / 2, (i % 2) * 8)
}

fn word(words: &[u16]) -> u64 {
    (words[0] as u64) | (words[1] as u64) << 16 | (words[2] as u64) << 32 | (words[3] as u64) << 48
}

fn add(words: &mut [u16], value: u64) {
    let s = word(words) + value;
    words[..4].copy_from_slice(&[
        s as u16,
        (s >> 16) as u16,
        (s >> 32) as u16,
        (s >> 48) as u16,
    ]);
}

fn pack(p: &[u16]) -> u64 {
    p[0] as u64 | (p[1] as u64) << 18 | (p[2] as u64) << 36
}

impl Sensor {
    // The renderer visits only the even 2x2 origins and this sparse grid.
    pub fn jxl_average(&self, x: usize, y: usize) -> Option<[f32; 3]> {
        match self.codec {
            RGB10 => return Some(codes::<10>(&self.pixels, y * self.w + x)),
            RGB12 => return Some(codes::<12>(&self.pixels, y * self.w + x)),
            REDUCED => {}
            _ => return None,
        }
        let (w, h) = (self.w, self.h);
        let (start, shift) = if (x | y) % 2 == 0 {
            location(x / 2 * (h / 2) + y / 2)
        } else {
            let pitch = self.sample_pitch();
            debug_assert!(x % pitch == 0 && y % pitch == 0);
            (
                w * h / 8 * 7 + 4 * (y / pitch * w.div_ceil(pitch) + x / pitch),
                0,
            )
        };
        let v = word(&self.pixels[start..]) >> shift;
        Some([0, 18, 36].map(|n| ((v >> n) & 0x3ffff) as f32 * 0.25))
    }
}

struct Tile<'a> {
    band: &'a mut [u16],
    grid: &'a mut [u64],
    x: usize,
    y: usize,
    origin: usize,
    w: usize,
    h: usize,
    pitch: usize,
}

impl Tile<'_> {
    fn write(&mut self, x: usize, y: usize, pixels: &[u16]) {
        let (x, y) = (self.x + x, self.y + y);
        if x >= self.w || y >= self.h {
            return;
        }
        let n = (pixels.len() / 3).min(self.w - x);
        let pixels = &pixels[..3 * n];
        if self.grid.is_empty() {
            let row = (y - self.origin) * self.w;
            self.band[(row + x) * 3..][..3 * n].copy_from_slice(pixels);
            return;
        }

        // The exposure and WB grid has an odd pitch. Its 2x2 samples can
        // straddle tile or worker boundaries, so keep exact partial sums.
        let p = self.pitch;
        if y % p <= 1 {
            let j = y / p;
            // Keep just this band’s columns, including its shared edge.
            let base = j;
            for k in x / p..(x + n).div_ceil(p) {
                let u = k * p;
                if u + 1 >= self.w || j * p + 1 >= self.h {
                    if y == j * p && x <= u {
                        self.grid[(k - self.origin / p) * self.h.div_ceil(p) + base] +=
                            pack(&pixels[(u - x) * 3..]) * 4;
                    }
                } else {
                    for col in x.max(u)..(x + n).min(u + 2) {
                        self.grid[(k - self.origin / p) * self.h.div_ceil(p) + base] +=
                            pack(&pixels[(col - x) * 3..]);
                    }
                }
            }
        }
        let mut index = ((x - self.origin) / 2) * (self.h / 2) + y / 2;
        let mut push = |value| {
            let (start, shift) = location(index);
            add(&mut self.band[start..], value << shift);
            index += self.h / 2;
        };
        let pixels = if x % 2 != 0 {
            push(pack(pixels));
            &pixels[3..]
        } else {
            pixels
        };
        for pair in pixels.chunks_exact(6) {
            push(pack(pair) + pack(&pair[3..]));
        }
        if pixels.len() % 6 != 0 {
            push(pack(&pixels[pixels.len() - 3..]));
        }
    }
}

// A nonlinear DNG table must be applied before combining samples.
// Raw unpack keeps the full resolution and uses the common lookup pass.
struct Rows<'a> {
    tile: Tile<'a>,
    lut: &'a [u16],
    line: Vec<u16>,
    depth: usize,
}
impl Rows<'_> {
    fn accept(&mut self, x: usize, y: usize, src: &[u16]) {
        if self.depth != 0 {
            let (x, y) = (self.tile.x + x, self.tile.y + y);
            if x >= self.tile.w || y >= self.tile.h {
                return;
            }
            let first = (y - self.tile.origin) * self.tile.w + x;
            let p = &src[..src.len().min(3 * (self.tile.w - x))];
            return if self.depth == 10 {
                store_codes::<10>(self.tile.band, first, p)
            } else {
                store_codes::<12>(self.tile.band, first, p)
            };
        }
        if self.lut.is_empty() {
            self.tile.write(x, y, src);
            return;
        }
        self.line.clear();
        for &sample in src {
            self.line
                .push(self.lut[(sample as usize).min(self.lut.len() - 1)]);
        }
        self.tile.write(x, y, &self.line);
    }
}

// Each worker creates a separate decoder with libjxl's single-threaded
// runner, so calls for a given tile are synchronous and never overlap.
unsafe extern "C" fn write(ctx: *mut c_void, x: usize, y: usize, n: usize, pixels: *const c_void) {
    if n != 0 {
        let rows = &mut *ctx.cast::<Rows>();
        rows.accept(x, y, std::slice::from_raw_parts(pixels.cast(), 3 * n));
    }
}

pub fn can_reduce(d: Dir, s: &Sensor, output: Output) -> bool {
    output == Output::Display
        && s.display_step() == 2
        && s.area == [0, 0, s.w, s.h]
        && s.h % 4 == 0
        && (s.w | d.num(322, 0)) % 2 == 0
}

pub fn decode(d: Dir, s: &mut Sensor, input: &Input, output: Output) -> Res<()> {
    let (w, h) = (s.w, s.h);
    let bits = d.num(258, 16);
    let ljpeg = d.num(259, 0) == 7;
    let strip = d.tag(324).is_none();
    let (tw, th) = if strip {
        (w, h)
    } else {
        (d.num(322, 0), d.num(323, 0))
    };
    if !(16..=4096).contains(&tw)
        || !(16..=4096).contains(&th)
        || (!strip && tw * th > 4_194_304)
        || d.num(284, 1) != 1
    {
        return Err("linear tile geometry");
    }
    let (nx, ny) = (w.div_ceil(tw), h.div_ceil(th));
    let offs = d.tag(if strip { 273 } else { 324 }).ok_or("JXL offsets")?;
    let lens = d.tag(if strip { 279 } else { 325 }).ok_or("JXL lengths")?;
    if offs.count() != nx * ny || lens.count() != nx * ny || nx * ny > 4096 {
        return Err("linear tile geometry");
    }
    // Pure unpack always exports the full linear sensor. Only reduce when
    // the display step and active rectangle agree with this exact grid.
    let half = can_reduce(d, s, output);
    let packed = compact(d, s, output);
    let mut lut = Vec::new();
    if let Some(tag) = d.tag(0xc618).filter(|_| half || packed) {
        for i in 0..tag.count().min(65536) {
            lut.push(tag.val(i).ok_or("linearization")? as u16);
        }
    }
    let lut = lut.as_slice();
    let pitch = s.sample_pitch();
    // A display band contains whole column pairs. This keeps portrait
    // output contiguous after rotation. Full unpack remains row-major.
    let (across, down, tile_lines, lines, workers) = if half {
        (ny, nx, tw, w, 4)
    } else {
        (nx, ny, th, h, if ljpeg { 8 } else { 3 })
    };
    let words = |n| {
        if half {
            h * n / 8 * 7
        } else if packed {
            (w * n / 4) * if bits == 10 { 8 } else { 9 }
        } else {
            w * n * 3
        }
    };
    let samples = if half {
        w.div_ceil(pitch) * h.div_ceil(pitch)
    } else {
        0
    };
    s.codec = if half {
        REDUCED
    } else if packed {
        if bits == 10 {
            RGB10
        } else {
            RGB12
        }
    } else if ljpeg {
        "LJPEG"
    } else {
        "JPEG XL DNG"
    };
    let count = words(lines) + 4 * samples;
    s.pixels = Vec::with_capacity(count + if packed { lut.len() } else { 0 });
    s.pixels.resize(count, 0);
    if packed {
        s.pixels.extend_from_slice(lut);
    }
    let (image, grid) = s.pixels.split_at_mut(words(lines));
    let span = down.div_ceil(if tw * th > 1_048_576 && half {
        2
    } else if tw * th > 1_048_576 {
        1
    } else {
        workers
    });
    std::thread::scope(|scope| -> Res<()> {
        let mut tasks = Vec::new();
        for (j, band) in image.chunks_mut(words(tile_lines * span)).enumerate() {
            let mut reader = input.fork();
            tasks.push(scope.spawn(move || -> Res<(usize, Vec<u64>)> {
                let origin = j * span * tile_lines;
                let first = origin / pitch;
                let end = (origin + span * tile_lines).min(w).div_ceil(pitch);
                let mut partial = if half {
                    vec![0; (end - first) * h.div_ceil(pitch)]
                } else {
                    Vec::new()
                };
                let tile = Tile {
                    band,
                    grid: &mut partial,
                    x: 0,
                    y: 0,
                    origin,
                    w,
                    h,
                    pitch,
                };
                let mut rows = Rows {
                    tile,
                    lut,
                    line: Vec::new(),
                    depth: if packed { bits } else { 0 },
                };
                for row in j * span..((j + 1) * span).min(down) {
                    for col in 0..across {
                        let (x, y) = if half { (row, col) } else { (col, row) };
                        rows.tile.x = x * tw;
                        rows.tile.y = y * th;
                        let i = y * nx + x;
                        let start = offs.val(i).ok_or("JXL offset")?;
                        let n = lens.val(i).ok_or("JXL length")?;
                        let src = d.t.data.get(start..start + n).ok_or("JXL bounds")?;
                        if ljpeg {
                            let (cols, height, precision) = crate::ljpeg::size(src)?;
                            if cols != tw * 3 || height != th || precision != bits {
                                return Err("linear tile geometry");
                            }
                            crate::ljpeg::rows(&mut reader, src, false, tw * th * 3, |r, line| {
                                rows.accept(0, r, line);
                                Ok(())
                            })?;
                        } else {
                            let src = reader.tile(src)?;
                            if unsafe {
                                pl_jxl_rows(
                                    src.as_ptr(),
                                    n,
                                    tw as u32,
                                    th as u32,
                                    write,
                                    (&mut rows as *mut Rows).cast(),
                                )
                            } != 0
                            {
                                return Err("JXL codestream");
                            }
                        }
                    }
                }
                Ok((first, partial))
            }));
        }
        for task in tasks {
            let (first, partial) = task.join().map_err(|_| "JXL worker")??;
            merge(grid, &partial, first, w.div_ceil(pitch), h.div_ceil(pitch));
        }
        Ok(())
    })
}

fn merge(grid: &mut [u16], band: &[u64], first: usize, cols: usize, rows: usize) {
    for (x, col) in band.chunks_exact(rows).enumerate() {
        for (y, &value) in col.iter().enumerate() {
            add(&mut grid[4 * (y * cols + first + x)..], value);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn compact_codes_preserve_partial_and_unordered_scanlines() {
        fn check<const B: usize>() {
            let n = 1 << B;
            let mut buf = vec![0u16; if B == 10 { 16 } else { 18 }];
            let samples = [
                0, 1, 99, 511, 1023, 1024, 123, 456, 789, 4095, 4096, 65535, 1, 17, 2444, 0, 3777,
                23, 44, 764, 1333, 12, 8, 257,
            ];
            for (a, b) in [(3, 7), (0, 3), (7, 8)] {
                store_codes::<B>(&mut buf, a, &samples[3 * a..3 * b]);
            }
            buf.extend((0..n).map(|i| (i as u16).wrapping_mul(31)));
            for i in 0..8 {
                assert_eq!(
                    codes::<B>(&buf, i),
                    std::array::from_fn(
                        |k| samples[3 * i + k].min(n as u16 - 1).wrapping_mul(31) as f32
                    )
                );
            }
        }
        check::<10>();
        check::<12>();
    }

    #[test]
    fn partial_scanlines_match_exact_averages_and_exposure_grid() {
        let mut s =
            crate::decode::decode(crate::PORTRAIT_DNG, 96, 96 * 64).unwrap();
        let (w, h) = (16usize, 16usize);
        s.w = w;
        s.h = h;
        s.area = [0, 0, w, h];
        s.codec = REDUCED;
        let p = s.sample_pitch();
        let samples = w.div_ceil(p) * h.div_ceil(p);
        s.pixels = vec![0; w * h / 8 * 7 + samples * 4];
        let (image, grid) = s.pixels.split_at_mut(w * h / 8 * 7);
        let pixel =
            |x: usize, y: usize| [65535, (257 * x + 123 * y) as u16, 65535 - (x * y) as u16];
        for (i, band) in image.chunks_mut(h * 4 / 8 * 7).enumerate() {
            let origin = 4 * i;
            let mut partial = vec![0; ((origin + 4).div_ceil(p) - origin / p) * h.div_ceil(p)];
            let mut tile = Tile {
                band,
                grid: &mut partial,
                x: origin,
                y: 0,
                origin,
                w,
                h,
                pitch: p,
            };
            for y in (0..h).rev() {
                let line: Vec<_> = (origin..origin + 4).flat_map(|x| pixel(x, y)).collect();
                tile.write(3, y, &line[9..]);
                tile.write(0, y, &line[..9]);
            }
            merge(grid, &partial, origin / p, w.div_ceil(p), h.div_ceil(p));
        }
        for step in [2, p] {
            for y in (0..h).step_by(step) {
                for x in (0..w).step_by(step) {
                    let mut expected = [0.; 3];
                    if y + 1 == h || x + 1 == w {
                        expected = pixel(x, y).map(f32::from);
                    } else {
                        for (i, j) in [(x, y), (x + 1, y), (x, y + 1), (x + 1, y + 1)] {
                            for (sum, c) in expected.iter_mut().zip(pixel(i, j)) {
                                *sum += c as f32 * 0.25;
                            }
                        }
                    }
                    assert_eq!(s.jxl_average(x, y), Some(expected));
                }
            }
        }
    }
}
