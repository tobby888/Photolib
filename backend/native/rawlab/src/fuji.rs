//! Fujifilm RAF. The file directory, embedded EXIF and sensor subdirectory
//! each have their own byte order and offset base.
use crate::{
    decode::{bounds, unpack, Sensor},
    tiff::Tiff,
    Res,
};

fn tiff(data: &[u8]) -> Tiff<'_> {
    Tiff {
        data,
        le: data.starts_with(b"II"),
    }
}
fn be(data: &[u8]) -> Tiff<'_> {
    Tiff { data, le: false }
}

const BAD: &str = "bad RAF directory";

pub fn decode(
    input: &mut crate::mapped::Input<'_>,
    data: &[u8],
    dim: usize,
    limit: usize,
) -> Res<Sensor> {
    if !data.starts_with(b"FUJIFILMCCD-RAW ") {
        return Err(BAD);
    }
    let hdr = be(data);
    let section = |pos| {
        let start = hdr.u32(pos)?;
        let n = hdr.u32(pos + 4)?;
        data.get(start..start + n)
    };
    let raw = tiff(section(100).ok_or(BAD)?);
    let model = data[28..60].split(|b| *b == 0).next().unwrap();
    let s5500 = model.trim_ascii_end() == b"FinePix S5500";
    let s2 = model == b"FinePixS2Pro";
    let dbp = model == b"DBP for GX680";
    let (w, h, bits, packing, pixels, black, wb) = if dbp {
        (5504, 3856, 12, 0, raw.data, 0., [0.; 3])
    } else if s5500 {
        // S5500 stores little-endian sensor words without a TIFF header.
        (2304, 1740, 16, 0, raw.data, 0., [0.; 3])
    } else if s2 {
        (2944, 2192, 12, 0, raw.data, 0., [0.; 3])
    } else {
        if raw.u16(2) != Some(42) {
            return Err("unsupported RAF storage");
        }
        let face = raw.dir(raw.u32(4).ok_or(BAD)?).ok_or(BAD)?;
        let dir = raw.dir(face.num(0xf000, 0)).ok_or(BAD)?;
        let start = dir.num(0xf007, 0);
        let pixels = raw
            .data
            .get(start..start + dir.num(0xf008, 0))
            .filter(|_| start > 0)
            .ok_or("short RAF")?;
        let wb = [1, 0, 2].map(|i| dir.tag(0xf00e).and_then(|t| t.real(i)).unwrap_or(0.));
        (
            dir.num(0xf001, 0),
            dir.num(0xf002, 0),
            dir.num(0xf003, 0),
            dir.num(0xf006, 0),
            pixels,
            dir.num(0xf00a, 0) as f32,
            wb,
        )
    };
    bounds(w, h, dim, limit)?;
    let bytes = pixels.len();
    let orientation = section(84).and_then(|jpeg| {
        let exif = tiff(jpeg.get(12..)?);
        Some(exif.dir(exif.u32(4)?)?.num(274, 1))
    });
    let mut s = Sensor {
        white_level: 65535.,
        name: std::str::from_utf8(model)
            .map_err(|_| BAD)?
            .trim()
            .to_owned(),
        codec: "RAF",
        w,
        h,
        area: [0, 0, w, h],
        flip: orientation.unwrap_or(1),
        colors: [0, 1, 1, 2],
        xtrans: None,
        channels: 1,
        pixels: Vec::new(),
        black,
        wb,
        matrix: [1., 0., 0., 0., 1., 0., 0., 0., 1.],
    };
    let meta = be(section(92).ok_or(BAD)?);
    let mut p = 4;
    let mut sensor_size = false;
    for _ in 0..meta.u32(0).filter(|&n| n <= 255).ok_or(BAD)? {
        let id = meta.u16(p).ok_or(BAD)?;
        let len = meta.u16(p + 2).ok_or(BAD)?;
        p += 4;
        let tag = meta.data.get(p..p + len).ok_or(BAD)?;
        p += len;
        match id {
            0x100 if dbp || s2 || s5500 => {
                sensor_size = be(tag).u16(0) == Some(h) && be(tag).u16(2) == Some(w)
            }
            0x2ff0 if s5500 && len >= 8 => {
                s.wb = [2, 0, 6].map(|i| be(tag).u16(i).unwrap() as f32);
            }
            0x2ff0 if (dbp || s2) && len >= 8 => {
                let (r, b) = if s2 {
                    (10. / 17. / 0.652941, 2. / 3. / (0.75 + 1. / 300.))
                } else {
                    (0.7632653, 0.85915494)
                };
                let value = |i| be(tag).u16(i).unwrap() as f32;
                s.wb = [(value(2) * r).trunc(), value(0), (value(6) * b).trunc()];
            }
            0x4000 if s2 && len >= 8 => {
                s.black = (0..4).map(|i| be(tag).u16(2 * i).unwrap()).min().unwrap() as f32
            }
            0x4000 if dbp && len >= 8 => s.black = be(tag).u16(2).unwrap() as f32,
            0x110 | 0x111 if len == 4 => {
                let j = if id == 0x110 { 0 } else { 2 };
                s.area[j] = be(tag).u16(2).unwrap();
                s.area[j + 1] = be(tag).u16(0).unwrap();
            }
            0x131 => {
                if len != 36 || tag.iter().any(|&c| c > 2) {
                    return Err("invalid X-Trans layout");
                }
                s.xtrans = Some(std::array::from_fn(|j| tag[35 - j] as usize));
            }
            _ => {}
        }
    }
    if s5500 && (!sensor_size || bytes != w * h * 2 || s.xtrans.is_some()) {
        return Err("bad S5500 sensor layout");
    }
    if s.xtrans.is_some() && matches!(bits, 12 | 14) {
        s.white_level = ((1u32 << bits) - 1) as f32;
    }
    s.calibrate();
    if dbp || s2 {
        // The profile's rotated output rectangle is not a raw sensor crop.
        if !sensor_size || pixels.len() != w * h * 2 {
            return Err("bad Super CCD sensor size");
        }
        let margin = if s2 { 24 } else { 8 };
        let edge = (w - 64) / 2 + (h - 2 * margin);
        bounds(edge, edge - 1, dim, limit)?;
        s.codec = if s2 { "RAF S2" } else { "RAF DBP" };
        s.white_level = 4095.;
        s.matrix = [
            1.35096, -0.20394, -0.14702, -0.01688, 1.20107, -0.18419, 0.02115, -0.32481, 1.30365,
        ];
        s.area = [32, margin, w - 64, h - 2 * margin];
        s.flip = 6;
        s.pixels = vec![0; w * h];
        // S2 stores contiguous big-endian rows, DBP uses eight vertical strips.
        let span = if s2 { w } else { w / 8 };
        for (i, src) in pixels.chunks_exact(span * 2).enumerate() {
            let start = (i % h) * w + (i / h) * span;
            unpack(
                input.read(src)?,
                &mut s.pixels[start..start + span],
                16,
                false,
            )?;
        }
        return Ok(s);
    }
    let [x, y, cw, ch] = s.area;
    if cw < 2 || ch < 2 || x + cw > w || y + ch > h {
        return Err("bad RAF crop");
    }
    match bits {
        14 if bytes * 4 == w * h * 7 && w % 16 == 0 => {
            // Packed RAF stores the MSB-first bitstream in little-endian words.
            s.codec = "RAF packed14";
            s.pixels = vec![0; w * h];
            for (encoded, row) in pixels
                .chunks_exact(w * 7 / 4)
                .zip(s.pixels.chunks_exact_mut(w))
            {
                for (src, dst) in input
                    .read(encoded)?
                    .chunks_exact(28)
                    .zip(row.chunks_exact_mut(16))
                {
                    let mut words = [0; 28];
                    for (i, b) in src.iter().enumerate() {
                        words[i ^ 3] = *b;
                    }
                    for (b, p) in words.chunks_exact(7).zip(dst.chunks_exact_mut(4)) {
                        let mut buf = [0; 8];
                        buf[1..].copy_from_slice(b);
                        let v = u64::from_be_bytes(buf);
                        for (i, d) in p.iter_mut().enumerate() {
                            *d = ((v >> (42 - 14 * i)) & 0x3fff) as u16;
                        }
                    }
                }
            }
        }
        bits @ (12 | 14 | 16) if pixels.starts_with(b"IS") && bytes < w * h * 2 => {
            s.codec = "RAF compressed";
            compressed(input, pixels, &mut s, bits)?;
        }
        12 | 14 | 16 if bytes == w * h * 2 => {
            s.pixels = vec![0; w * h];
            for (src, row) in pixels.chunks_exact(w * 2).zip(s.pixels.chunks_exact_mut(w)) {
                unpack(input.read(src)?, row, 16, s5500 || raw.le)?;
            }
        }
        12 if bytes * 2 == w * h * 3 && w % 2 == 0 && packing == 0 => {
            s.pixels = vec![0; w * h];
            for (encoded, row) in pixels
                .chunks_exact(w * 3 / 2)
                .zip(s.pixels.chunks_exact_mut(w))
            {
                for (p, d) in input
                    .read(encoded)?
                    .chunks_exact(3)
                    .zip(row.chunks_exact_mut(2))
                {
                    d[0] = u16::from_le_bytes([p[0], p[1] & 15]);
                    d[1] = (p[2] as u16) << 4 | (p[1] >> 4) as u16;
                }
            }
        }
        _ => return Err("unsupported RAF encoding"),
    }
    Ok(s)
}

/// Project the diagonal Super CCD sites directly into an RGB image.
/// Keeping only the compact sensor plane skips a 6560 x 6559 sparse mosaic.
pub fn prepare(s: &mut Sensor) -> Res<()> {
    let full = s.codec == "RAF S2";
    if !full && s.codec != "RAF DBP" {
        return Ok(());
    }
    let [x0, y0, w, h] = s.area;
    let geometry = if full {
        (2944, 2192, 32, 24, 2880, 2144)
    } else {
        (5504, 3856, 32, 8, 5440, 3840)
    };
    if (s.w, s.h, x0, y0, w, h) != geometry || s.channels != 1 {
        return Err("bad Super CCD geometry");
    }
    let center = if full { w / 2 } else { w / 4 };
    let step = std::f64::consts::FRAC_1_SQRT_2;
    let origin = center - usize::from(full);
    let cols = (origin as f64 / step) as usize;
    let rows = (if full { h as f64 } else { h as f64 / 2. } / step) as usize;
    let mut rgb = vec![0; rows * cols * 3];
    let stride = s.w;
    let p = &s.pixels;
    // Inverse mapping of a virtual 2x2 GB/RG cell to adjacent pairs
    // on two physical sensor rows, including the optical black margins.
    let cell = |r: usize, c: usize| {
        if full {
            // Invert the diagonal sensor coordinates locally. The optical
            // margins also cover the neighbours of the exterior sites.
            let sample = |dr: usize, dc: usize| {
                let x = x0 + center - 1 + c + dc - r - dr;
                let y = (2 * y0 + r + dr + c + dc - center - 1) / 2;
                p[y * stride + x] as f32
            };
            let v = sample(1, 1);
            let horiz = (sample(1, 0) + sample(1, 2)) * 0.5;
            let vert = (sample(0, 1) + sample(2, 1)) * 0.5;
            if r % 2 == c % 2 {
                return if r % 2 == 0 {
                    [vert, v, horiz]
                } else {
                    [horiz, v, vert]
                };
            }
            let diag = (sample(0, 0) + sample(2, 0) + sample(0, 2) + sample(2, 2)) * 0.25;
            let g = (horiz + vert) * 0.5;
            return if r % 2 == 0 {
                [diag, g, v]
            } else {
                [v, g, diag]
            };
        }
        let y = y0 + r + c - center;
        let x = x0 + center * 2 + 2 * c - 2 * r - 1;
        let i = y * stride + x;
        [
            p[i + stride - 1] as f32,
            (p[i] as f32 + p[i + stride] as f32) * 0.5,
            p[i + stride + 1] as f32,
        ]
    };
    let band = rows.div_ceil(4);
    std::thread::scope(|scope| {
        for (k, part) in rgb.chunks_mut(band * cols * 3).enumerate() {
            scope.spawn(move || {
                for (j, row) in part.chunks_exact_mut(cols * 3).enumerate() {
                    let y = (k * band + j) as f64;
                    for (x, pixel) in row.chunks_exact_mut(3).enumerate() {
                        let r = (origin as f64 + (y - x as f64) * step) as f32;
                        let c = ((y + x as f64) * step) as f32;
                        let (dr, dc) = (r.fract(), c.fract());
                        let (r, c) = (r as usize, c as usize);
                        let (a, b, d, e) = (
                            cell(r, c),
                            cell(r, c + 1),
                            cell(r + 1, c),
                            cell(r + 1, c + 1),
                        );
                        for i in 0..3 {
                            let top = a[i] + dc * (b[i] - a[i]);
                            let bottom = d[i] + dc * (e[i] - d[i]);
                            pixel[i] = (top + dr * (bottom - top) + 0.5) as u16;
                        }
                    }
                }
            });
        }
    });
    s.pixels = rgb;
    s.channels = 3;
    s.w = cols;
    s.h = rows;
    s.area = [0, 0, cols, rows];
    Ok(())
}

// RAF predictive compression. Format reference: Alexey Danilchenko and
// LibRaw LLC, LibRaw a8f6488f44, src/decoders/fuji_compressed.cpp.
// Process each 768-column stripe independently with three rolling lines
// per color and scatter the decoded samples directly into the CFA plane.
const STRIPE: usize = 768;
const BAD_STREAM: &str = "bad RAF predictive stream";

#[derive(Clone, Copy)]
struct Context {
    error: u32,
    count: u32,
}

struct Quantizer {
    q: i32,
    levels: i32,
    width: u32,
    states: [[Context; 41]; 6],
}

impl Quantizer {
    fn new(q: i32, range: i32) -> Self {
        let levels = (range - 1 + 2 * q) / (2 * q + 1) + 1;
        let width = 32 - (levels as u32 - 1).leading_zeros();
        let init = Context {
            error: ((levels as u32 + 32) / 64).max(2),
            count: 1,
        };
        Self {
            q,
            levels,
            width,
            states: [[init; 41]; 6],
        }
    }

    fn bucket(&self, v: i32) -> i32 {
        let a = v.abs();
        let q = self.q;
        let k = i32::from(a > q)
            + i32::from(a >= 3 * q + 18)
            + i32::from(a >= 5 * q + 67)
            + i32::from(a >= 7 * q + 276);
        k * v.signum()
    }
}

struct Stream<'a> {
    data: &'a [u8],
    bit: usize,
    bits: u32,
}

// Smallest n for which count * 2^n covers the accumulated error.
// The difference in bit lengths is either exact or one short.
fn residual_width(error: u32, count: u32) -> u32 {
    let shift = count.leading_zeros().saturating_sub(error.leading_zeros());
    (shift + u32::from(error > count << shift)).min(15)
}

impl Stream<'_> {
    #[inline]
    fn peek(&self) -> Res<u64> {
        let byte = self.bit / 8;
        let bytes = if let Some(d) = self.data.get(byte..byte + 8) {
            d.try_into().unwrap()
        } else {
            let d = self.data.get(byte..).ok_or(BAD_STREAM)?;
            let mut v = [0; 8];
            v[..d.len()].copy_from_slice(d);
            v
        };
        Ok(u64::from_be_bytes(bytes) << (self.bit % 8))
    }

    #[inline]
    fn residual(&mut self, state: &mut Context, width: u32, levels: i32) -> Res<i32> {
        let head = self.peek()?;
        let z = head.leading_zeros();
        if z > self.bits * 4 - 1 {
            return Err(BAD_STREAM);
        }
        let escape = z >= self.bits * 4 - width - 1;
        let n = if escape {
            width
        } else {
            residual_width(state.error, state.count)
        };
        self.bit += z as usize + 1;
        let body = if z + 1 + n <= 57 {
            head << (z + 1)
        } else {
            self.peek()?
        };
        let value = if n == 0 { 0 } else { (body >> (64 - n)) as u32 };
        self.bit += n as usize;
        let code = if escape { value + 1 } else { (z << n) + value };
        if code >= levels as u32 {
            return Err(BAD_STREAM);
        }
        let err = ((code >> 1) as i32) ^ -((code & 1) as i32);
        state.error += err.unsigned_abs();
        if state.count == 64 {
            state.error /= 2;
            state.count /= 2;
        }
        state.count += 1;
        Ok(err)
    }

    #[inline]
    fn sample(
        &mut self,
        tables: &mut [Quantizer; 4],
        pass: usize,
        lines: &mut [Vec<i32>; 3],
        x: usize,
        coded: bool,
    ) -> Res<()> {
        let i = x + 1;
        let [old, up, line] = lines;
        let (l, c, r) = (up[i - 1], up[i], up[i + 1]);
        let (pred, a, b) = if x & 1 == 0 {
            let t = old[i];
            let dl = (c - l).abs();
            let dr = (c - r).abs();
            let dt = (c - t).abs();
            let pair = if dl > dt.max(dr) {
                t + r
            } else if dr > dt.max(dl) {
                l + t
            } else {
                l + r
            };
            ((2 * c + pair) >> 2, c - t, l - c)
        } else {
            let sum = line[i - 1] + line[i + 1];
            let guess = if c > l.max(r) || c < l.min(r) {
                (sum + 2 * c) >> 2
            } else {
                sum >> 1
            };
            (guess, c - l, l - line[i - 1])
        };
        if !coded {
            line[i] = pred;
            return Ok(());
        }
        if tables[0].q == 0 {
            let table = &mut tables[0];
            let grad = 9 * table.bucket(a) + table.bucket(b);
            let state = &mut table.states[pass][grad.unsigned_abs() as usize];
            let err = self.residual(state, table.width, table.levels)?;
            line[i] = (pred + if grad < 0 { -err } else { err }) & (table.levels - 1);
            return Ok(());
        }
        let level = (a.abs() + b.abs() - 4).max(1);
        let idx = if level <= tables[0].q.min(3) {
            level as usize
        } else {
            0
        };
        let table = &mut tables[idx];
        let grad = table.bucket(a) * if idx == 0 { 9 } else { 3 } + table.bucket(b);
        let state = &mut table.states[pass][grad.unsigned_abs() as usize];
        let err = self.residual(state, table.width, table.levels)?;
        let step = 2 * table.q + 1;
        let mut u = pred + if grad < 0 { -err * step } else { err * step };
        let range = 1 << self.bits;
        if u < -table.q {
            u += step * table.levels
        } else if u >= range + table.q {
            u -= step * table.levels
        }
        line[i] = u.clamp(0, range - 1);
        Ok(())
    }
}

fn compressed(
    input: &crate::mapped::Input<'_>,
    src: &[u8],
    s: &mut Sensor,
    bits: usize,
) -> Res<()> {
    if src.len() < 16 {
        return Err(BAD_STREAM);
    }
    let meta = be(src);
    let n = s.w.div_ceil(STRIPE);
    let rows = s.h / 6;
    let xt = s.xtrans.is_some();
    if src[2] > 1
        || src[3] != if xt { 16 } else { 0 }
        || src[4] as usize != bits
        || meta.u16(5) != Some(s.h)
        || meta.u16(7) != Some(n * STRIPE)
        || meta.u16(9) != Some(s.w)
        || meta.u16(11) != Some(STRIPE)
        || src[13] as usize != n
        || meta.u16(14) != Some(rows)
        || s.h % 6 != 0
        || s.w % 24 != 0
    {
        return Err(BAD_STREAM);
    }
    let table = 16 + n.div_ceil(4) * 16;
    let stride = if src[2] == 1 {
        0
    } else {
        rows.div_ceil(16) * 16
    };
    let mut offset = table + n * stride;
    let mut strips = Vec::with_capacity(n);
    for block in 0..n {
        let len = meta.u32(16 + block * 4).ok_or(BAD_STREAM)?;
        let data = src.get(offset..offset + len).ok_or(BAD_STREAM)?;
        offset += len;
        let q = table + stride * block;
        strips.push((data, &src[q..q + stride]));
    }
    // Keep one slice per row and worker, not per stripe. The rightmost
    // group includes the partial stripe, if present.
    let workers = std::thread::available_parallelism().map_or(1, |k| k.get().min(n).min(4));
    let mut groups = Vec::with_capacity(workers);
    let mut rest = &strips[..];
    for remaining in (1..=workers).rev() {
        let (group, next) = rest.split_at(rest.len() / remaining);
        groups.push((group, Vec::with_capacity(s.h)));
        rest = next;
    }
    s.pixels = vec![0; s.w * s.h];
    for row in s.pixels.chunks_exact_mut(s.w) {
        let mut remaining = row;
        for (group, dest) in &mut groups {
            let width = (group.len() * STRIPE).min(remaining.len());
            let (cols, tail) = remaining.split_at_mut(width);
            dest.push(cols);
            remaining = tail;
        }
    }
    let (xt, bayer) = (&s.xtrans, s.colors);
    std::thread::scope(|scope| -> Res<()> {
        let mut joins = Vec::new();
        for (group, mut dest) in groups {
            let mut reader = input.fork();
            joins.push(
                std::thread::Builder::new()
                    .spawn_scoped(scope, move || -> Res<()> {
                        for (i, (data, q)) in group.iter().enumerate() {
                            stripe(
                                &mut reader,
                                data,
                                q,
                                (&mut dest, i * STRIPE),
                                xt,
                                bayer,
                                bits,
                            )?;
                        }
                        Ok(())
                    })
                    .map_err(|_| "RAF thread")?,
            );
        }
        for job in joins {
            job.join().map_err(|_| BAD_STREAM)??;
        }
        Ok(())
    })
}

fn stripe(
    input: &mut crate::mapped::Input<'_>,
    data: &[u8],
    quantizers: &[u8],
    (dest, start): (&mut [&mut [u16]], usize),
    pattern: &Option<[usize; 36]>,
    bayer: [usize; 4],
    bits: usize,
) -> Res<()> {
    let xt = pattern.is_some();
    let cols = if xt { 512 } else { 384 };
    let range = 1 << bits;
    let mut bit = 0;
    let mut contexts = [0, 0, 1, 2].map(|q| Quantizer::new(q, range));
    let mut line: [[Vec<i32>; 3]; 3] =
        std::array::from_fn(|_| std::array::from_fn(|_| vec![0; cols + 2]));
    for y in 0..dest.len() {
        // Rows share a bitstream. A refill begins at the byte containing
        // the next code, retaining the unaligned intra-byte position.
        let offset = bit / 8;
        let mut stream = Stream {
            data: input.row(data, offset, cols * 24 + 8)?,
            bit: bit % 8,
            bits: bits as u32,
        };
        if y % 6 == 0 && !quantizers.is_empty() {
            let q = quantizers[y / 6] as i32;
            if q != contexts[0].q {
                contexts[0] = Quantizer::new(q, range)
            }
        }
        // The odd stream trails the even stream by four pairs. In the
        // X-Trans layout some even sites only store predicted values.
        let masks = if xt {
            [[0, 3], [3, 0], [2, 0], [3, 1], [1, 3], [0, 2]][y % 6]
        } else {
            [3, 3]
        };
        let channels = [y & 1, (y & 1) + 1];
        for color in channels {
            let l = &mut line[color];
            l.rotate_left(1);
            l[2][0] = l[1][1];
            l[2][cols + 1] = l[1][cols];
        }
        for j in 0..cols / 2 + 4 {
            if j < cols / 2 {
                for k in 0..2 {
                    let coded = masks[k] & (1 << (j & 1)) != 0;
                    stream.sample(&mut contexts, y % 3, &mut line[channels[k]], j * 2, coded)?;
                }
            }
            if j >= 4 {
                for color in channels {
                    stream.sample(&mut contexts, y % 3 + 3, &mut line[color], j * 2 - 7, true)?;
                }
            }
        }
        if stream.bit > stream.data.len() * 8 {
            return Err(BAD_STREAM);
        }
        bit = 8 * offset + stream.bit;
        for row in (y & !1)..(y & !1) + 2 {
            for (x, pixel) in dest[row][start..].iter_mut().take(STRIPE).enumerate() {
                let (color, k) = if let Some(m) = pattern {
                    (m[(row % 6) * 6 + x % 6], (x * 2 + 1) / 3)
                } else {
                    (bayer[(row & 1) * 2 + (x & 1)], x / 2)
                };
                if (color == 1 && row == y) || color == (y & 1) * 2 {
                    *pixel = line[color][2][k + 1] as u16
                }
            }
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    #[test]
    fn residual_width_matches_division_at_boundaries() {
        for count in 1u32..=64 {
            for width in 0..=16 {
                let edge = count << width;
                for error in [0, edge - 1, edge, edge + 1, u32::MAX] {
                    let old = (32 - (error.saturating_sub(1) / count).leading_zeros()).min(15);
                    assert_eq!(super::residual_width(error, count), old);
                }
            }
        }
    }

    #[test]
    fn xtrans_model_colour_is_independent_of_raf_padding() {
        let mut s =
            crate::decode::decode(crate::PORTRAIT_DNG, 96, 96 * 64).unwrap();
        s.codec = "RAF";
        s.name = "X-Pro2".into();
        s.xtrans = Some([1; 36]);
        let geometry = (s.area, s.black, s.white_level, s.colors);
        s.matrix = [0.; 9];
        s.calibrate();
        assert_eq!(geometry, (s.area, s.black, s.white_level, s.colors));
        let matrix = s.matrix;
        assert_ne!(matrix, [0.; 9]);
        (s.w, s.h) = (6048, 4038);
        s.matrix = [0.; 9];
        s.calibrate();
        assert_eq!(matrix, s.matrix);
    }
}
