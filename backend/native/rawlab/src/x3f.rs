//! Sigma DP1 Foveon TRUE. Layout references: Kalpanika/x3f e8b48cac
//! (x3f_io.c, x3f_process.c) and LibRaw a8f6488f44 (src/x3f).
//! Only SECi 3:30 and the type-4, also TRUE-compressed camera records.
use crate::{
    decode::{bounds, Sensor},
    mapped::{read_exact_at, Input},
    Res,
};
use std::fs::File;

const X3F: &str = "X3F TRUE";
const BAD: &str = "invalid X3F";
const MAX_DIR: usize = 12 + 128 * 12 + 4;
const MAX_META: usize = 2 << 20;

fn word(p: &[u8], i: usize) -> Res<usize> {
    Ok(u32::from_le_bytes(p.get(i..i + 4).ok_or(BAD)?.try_into().unwrap()) as usize)
}

// The directory offset is absolute, even when only the file tail was read.
fn directory(tail: &[u8], size: usize) -> Res<&[u8]> {
    let end = tail.len().checked_sub(4).ok_or(BAD)?;
    let at = word(tail, end)?.checked_sub(size - tail.len()).ok_or(BAD)?;
    let dir = tail.get(at..end).ok_or(BAD)?;
    if !dir.starts_with(b"SECd") || dir.len() + 4 > MAX_DIR || dir.len() != 12 + 12 * word(dir, 8)?
    {
        return Err(BAD);
    }
    Ok(&dir[12..])
}

fn camf_range(tail: &[u8], size: usize) -> Res<std::ops::Range<usize>> {
    let entry = directory(tail, size)?
        .chunks_exact(12)
        .find(|e| &e[8..] == b"CAMF")
        .ok_or(BAD)?;
    let off = word(entry, 0)?;
    let len = word(entry, 4)?;
    if len > MAX_META || off + len > size {
        return Err(BAD);
    }
    Ok(off..off + len)
}

// The i-th pair encodes differences with i bits of payload. A short code
// occupies one contiguous group in a lookup indexed by the next ten bits.
// Most low-amplitude residuals (including the sign) fit in this one read.
struct Codes([(u8, u8, i16); 1024]);

impl Codes {
    fn new(bytes: &[u8]) -> Res<Self> {
        let mut entries = [(0, 0, 0); 1024];
        let mut n = 0;
        for pair in bytes.chunks_exact(2) {
            let len = pair[0];
            let base = 4 * pair[1] as usize;
            if len == 0 {
                break;
            }
            if len > 8 || n > 12 {
                return Err(BAD);
            }
            let span = 1024 >> len;
            if base % span != 0 {
                return Err(BAD);
            }
            for (bits, slot) in entries[base..base + span].iter_mut().enumerate() {
                if slot.0 != 0 {
                    return Err(BAD);
                }
                let span = len + n;
                *slot = if span <= 10 {
                    let v = (bits >> (10 - span)) as i16;
                    let step = 1 << n;
                    (span, 0, if v < step / 2 { v - (step - 1) } else { v })
                } else {
                    (span, n, 0)
                };
            }
            n += 1;
        }
        if n == 0 {
            return Err(BAD);
        }
        Ok(Self(entries))
    }

    #[inline(always)]
    fn diff(&self, bytes: &[u8], pos: &mut usize) -> Res<i32> {
        let i = *pos / 8;
        let b = if let Some(four) = bytes.get(i..i + 4) {
            u32::from_be_bytes(four.try_into().unwrap())
        } else {
            let rem = bytes.get(i..).ok_or(BAD)?;
            let mut pad = [0; 4];
            pad[..rem.len()].copy_from_slice(rem);
            u32::from_be_bytes(pad)
        } << (*pos & 7);
        let (code, n, done) = self.0[(b >> 22) as usize];
        *pos += code as usize;
        if code == 0 || *pos > bytes.len() * 8 {
            return Err(BAD);
        }
        if n == 0 {
            return Ok(done as i32);
        }
        let mid = 1 << n;
        let v = ((b >> (32 - code)) as i32) & (mid - 1);
        Ok(if v < mid / 2 { v - (mid - 1) } else { v })
    }
}

struct Plane<'a> {
    strip: &'a [u8],
    bit: usize,
    first: [[i32; 2]; 2],
}

impl<'a> Plane<'a> {
    fn new(strip: &'a [u8], seed: usize) -> Self {
        Self {
            strip,
            bit: 0,
            first: [[seed as i32; 2]; 2],
        }
    }

    fn begin<'b>(&'b self, input: &'b mut Input, y: usize, width: usize) -> Res<Row<'b>> {
        let bytes = input.row(self.strip, self.bit / 8, 3 * width + 4)?;
        Ok(Row {
            bytes,
            pos: self.bit % 8,
            predictor: self.first[y & 1],
        })
    }

    fn finish(&mut self, y: usize, n: usize, first: [u16; 2]) {
        self.bit = self.bit / 8 * 8 + n;
        self.first[y & 1] = first.map(i32::from);
    }
}

struct Row<'a> {
    bytes: &'a [u8],
    pos: usize,
    predictor: [i32; 2],
}

impl Row<'_> {
    #[inline(always)]
    fn next(&mut self, codes: &Codes, i: usize) -> Res<u16> {
        let p = &mut self.predictor[i & 1];
        *p += codes.diff(self.bytes, &mut self.pos)?;
        if !(0..=4095).contains(p) {
            return Err(BAD);
        }
        Ok(*p as u16)
    }
}

fn is_dp1(props: &[u8]) -> Res<bool> {
    let count = word(props, 8)?;
    let strings = props.get(24 + 8 * count..).ok_or(BAD)?;
    let equals = |off: usize, text: &[u8]| -> bool {
        strings
            .get(2 * off..2 * (off + text.len() + 1))
            .is_some_and(|v| {
                v.chunks_exact(2)
                    .map(|p| u16::from_le_bytes([p[0], p[1]]))
                    .eq(text.iter().copied().map(u16::from).chain([0]))
            })
    };
    for i in 0..count {
        if equals(word(props, 24 + 8 * i)?, b"CAMMODEL") {
            return Ok(equals(word(props, 28 + 8 * i)?, b"SIGMA DP1"));
        }
    }
    Ok(false)
}

pub fn decode(input: &mut Input, data: &[u8], dim: usize, limit: usize) -> Res<Sensor> {
    if !data.starts_with(b"FOVb") || word(data, 4)? >> 16 != 2 {
        return Err(BAD);
    }
    let dir = directory(data, data.len())?;
    let mut section = None;
    let mut dp1 = false;
    for e in dir.chunks_exact(12) {
        let off = word(e, 0)?;
        let chunk = data.get(off..off + word(e, 4)?).ok_or(BAD)?;
        match &e[8..] {
            b"IMA2"
                if chunk.starts_with(b"SECi") && word(chunk, 8)? == 3 && word(chunk, 12)? == 30 =>
            {
                section = Some(chunk)
            }
            b"PROP" if chunk.starts_with(b"SECp") && chunk.len() <= 65536 => {
                dp1 = is_dp1(chunk)?;
            }
            _ => {}
        }
    }
    let img = section.ok_or("unsupported X3F compression")?;
    let (w, h) = (word(img, 16)?, word(img, 20)?);
    bounds(w, h, dim, limit)?;
    if !dp1 || (w, h) != (2688, 1792) || word(data, 28)? != 2640 || word(data, 32)? != 1760 {
        return Err("unsupported X3F model or mode");
    }
    let flip = match word(data, 36)? {
        0 => 1,
        90 => 6,
        180 => 3,
        270 => 8,
        _ => return Err(BAD),
    };
    let header = img.get(..76).ok_or(BAD)?;
    if header[62] != 0 {
        return Err(BAD);
    }
    let codes = Codes::new(&header[36..64])?;
    let mut off = 76;
    let mut plane = |c: usize| -> Res<Plane<'_>> {
        let len = word(header, 64 + 4 * c)?;
        let seed = word(header, 28 + 2 * c)? & 65535;
        if len * 8 < w * h {
            return Err(BAD);
        }
        let strip = img.get(off..off + len).ok_or(BAD)?;
        off += len.next_multiple_of(16);
        Ok(Plane::new(strip, seed))
    };
    let mut planes = [plane(0)?, plane(1)?, plane(2)?];
    let (mut g, mut b) = (input.fork(), input.fork());
    let mut pixels = vec![0; w * h * 3];
    for (y, row) in pixels.chunks_exact_mut(w * 3).enumerate() {
        // Interleave independent predictors so a dependent bit offset in
        // one layer need not stall the other two. No full-plane copies.
        let mut red = planes[0].begin(input, y, w)?;
        let mut green = planes[1].begin(&mut g, y, w)?;
        let mut blue = planes[2].begin(&mut b, y, w)?;
        for (col, px) in row.chunks_exact_mut(3).enumerate() {
            px[0] = red.next(&codes, col)?;
            px[1] = green.next(&codes, col)?;
            px[2] = blue.next(&codes, col)?;
        }
        let end = [red.pos, green.pos, blue.pos];
        for c in 0..3 {
            planes[c].finish(y, end[c], [row[c], row[3 + c]]);
        }
    }
    // Keep all three raw layers unchanged. The C render paths apply
    // camera metadata separately, after verification can read the planes.
    Ok(Sensor {
        name: "SIGMA DP1".into(),
        codec: X3F,
        w,
        h,
        area: [24, 16, 2640, 1760],
        flip,
        colors: [0, 1, 1, 2],
        channels: 3,
        xtrans: None,
        pixels,
        black: 0.,
        white_level: 4095.,
        wb: [1.; 3],
        matrix: [1., 0., 0., 0., 1., 0., 0., 0., 1.],
    })
}

fn expand(meta: &[u8]) -> Res<Vec<u8>> {
    if !meta.starts_with(b"SECc") || word(meta, 8)? != 4 {
        return Err(BAD);
    }
    let size = word(meta, 12)?;
    let width = word(meta, 20)?;
    let count = word(meta, 24)?;
    if !(2..=2048).contains(&width)
        || width % 2 != 0
        || size > MAX_META
        || size > count * width * 3 / 2
    {
        return Err(BAD);
    }
    let stream = meta.get(60..60 + word(meta, 56)?).ok_or(BAD)?;
    let codes = Codes::new(&meta[28..56])?;
    let seed = word(meta, 16)?;
    if seed > 4095 {
        return Err(BAD);
    }
    let mut plane = Plane::new(stream, seed);
    let mut row = vec![0; width];
    let mut result = Vec::with_capacity(size.next_multiple_of(3));
    let mut input = Input::default();
    for y in 0..size.div_ceil(width * 3 / 2) {
        let cols = ((size - result.len()).div_ceil(3) * 2).min(width);
        let mut r = plane.begin(&mut input, y, cols)?;
        for (i, value) in row[..cols].iter_mut().enumerate() {
            *value = r.next(&codes, i)?;
        }
        let pos = r.pos;
        plane.finish(y, pos, [row[0], row[1]]);
        for p in row[..cols].chunks_exact(2) {
            result.extend_from_slice(&[
                (p[0] >> 4) as u8,
                ((p[0] << 4) | (p[1] >> 8)) as u8,
                p[1] as u8,
            ]);
        }
    }
    result.truncate(size);
    Ok(result)
}

fn matrix<'a>(mut p: &'a [u8], name: &str, kind: usize, dims: &[usize]) -> Res<&'a [u8]> {
    while p.len() >= 20 {
        let n = word(p, 8)?;
        let item = p.get(..n).filter(|e| e.len() >= 20).ok_or(BAD)?;
        p = &p[n..];
        if !item.starts_with(b"CMbM") {
            continue;
        }
        let key = word(item, 12)?;
        if item.get(key..key + name.len()) != Some(name.as_bytes())
            || item.get(key + name.len()) != Some(&0)
        {
            continue;
        }
        let v = word(item, 16)?;
        if word(item, v)? != kind || word(item, v + 4)? != dims.len() {
            return Err(BAD);
        }
        let data = word(item, v + 8)?;
        let mut bytes = if kind == 0 { 2usize } else { 4 };
        for (i, &size) in dims.iter().enumerate() {
            let got = word(item, v + 12 + 12 * i)?;
            if size != 0 && size != got {
                return Err(BAD);
            }
            bytes = bytes.checked_mul(got).ok_or(BAD)?;
        }
        return item
            .get(data..data.checked_add(bytes).ok_or(BAD)?)
            .ok_or(BAD);
    }
    Err("missing X3F calibration")
}

fn floats<const N: usize>(p: &[u8], name: &str, dims: &[usize]) -> Res<[f32; N]> {
    let v = matrix(p, name, 3, dims)?;
    if v.len() != N * 4 {
        return Err(BAD);
    }
    let a = std::array::from_fn(|i| f32::from_le_bytes(v[4 * i..4 * i + 4].try_into().unwrap()));
    if !a.iter().all(|f| f.abs() <= 16.) {
        return Err(BAD);
    }
    Ok(a)
}

fn dark(s: &Sensor, p: &[u8]) -> Res<[f32; 3]> {
    let mut total = [0u64; 3];
    let mut count = 0;
    for key in ["DarkShieldTop", "DarkShieldBottom"] {
        let v = matrix(p, key, 1, &[4])?;
        let (x0, y0, x1, y1) = (word(v, 0)?, word(v, 4)?, word(v, 8)?, word(v, 12)?);
        if x1 >= s.w || y1 >= s.h || x0 > x1 || y0 > y1 {
            return Err(BAD);
        }
        for y in y0..=y1 {
            let row = &s.pixels[(y * s.w + x0) * 3..(y * s.w + x1 + 1) * 3];
            for pixel in row.chunks_exact(3) {
                for c in 0..3 {
                    total[c] += u64::from(pixel[c]);
                }
            }
        }
        count += (x1 - x0 + 1) * (y1 - y0 + 1);
    }
    Ok(total.map(|n| n as f32 / count as f32))
}

fn repair(s: &mut Sensor, p: &[u8]) -> Res<()> {
    let [x, y, w, h] = s.area;
    let stride = s.w * 3;
    for bad in matrix(p, "BadPixels", 2, &[0])?.chunks_exact(4) {
        let code = word(bad, 0)?;
        let (i, j) = ((code >> 8) & 4095, code >> 20);
        if i <= x || j <= y || i >= x + w - 1 || j >= y + h - 1 {
            continue;
        }
        let base = j * stride + i * 3;
        for k in base..base + 3 {
            let v = &s.pixels;
            s.pixels[k] = (v[k - 3] + v[k + 3] + v[k - stride] + v[k + stride] + 2) / 4;
        }
    }
    Ok(())
}

fn correct(s: &mut Sensor, header: &[u8], meta: &[u8]) -> Res<()> {
    let params = expand(meta)?;
    let p = &params[..];
    let mode = header
        .get(40..72)
        .ok_or(BAD)?
        .split(|c| *c == 0)
        .next()
        .unwrap();
    let mode = std::str::from_utf8(mode).map_err(|_| BAD)?;
    let active = matrix(p, "ActiveImageArea", 1, &[4])?;
    let (left, top, right, bottom) = (
        word(active, 0)?,
        word(active, 4)?,
        word(active, 8)?,
        word(active, 12)?,
    );
    if (left, top, right, bottom) != (24, 16, 2663, 1775) {
        return Err("unsupported DP1 active area");
    }
    let matrix_name = format!("DP1_{mode}CCMatrix");
    s.matrix = floats(p, &matrix_name, &[3, 3])?;
    s.wb = floats(p, &format!("DP1_{mode}WBGain"), &[3])?;
    let temp = floats::<3>(p, "TempGainFact", &[3])?;
    for (v, gain) in s.wb.iter_mut().zip(temp) {
        *v *= gain;
        if !(0.1..5.).contains(v) {
            return Err(BAD);
        }
    }
    let level = matrix(p, "RawSaturationLevel", 0, &[3])?;
    let mut scale = [0.; 3];
    let black = dark(s, p)?;
    for c in 0..3 {
        let white = u16::from_le_bytes([level[2 * c], level[2 * c + 1]]) as f32;
        if white <= black[c] + 1. || white > 4095. {
            return Err(BAD);
        }
        scale[c] = 65535. / (white - black[c]);
    }
    let map = match mode {
        "Auto" | "Custom" => "SpatialGain".into(),
        _ => format!("SpatialGain_{mode}"),
    };
    let grid = floats::<{ 33 * 49 * 3 }>(p, &map, &[33, 49, 3])?;
    if !grid.iter().all(|v| (0.05..4.).contains(v)) {
        return Err(BAD);
    }
    repair(s, p)?;

    // The in-file flat field has 33x49 RGB nodes. Resample it in camera
    // coordinates and normalize each layer to its own recorded saturation.
    let [x0, y0, w, h] = s.area;
    let mut line = [[0.; 3]; 49];
    for y in y0..y0 + h {
        let t = y as f32 * 32. / s.h as f32;
        let base = t as usize * 49 * 3;
        let a = t.fract();
        for (i, cell) in line.iter_mut().enumerate() {
            for c in 0..3 {
                let k = base + i * 3 + c;
                cell[c] = (grid[k] + a * (grid[k + 49 * 3] - grid[k])) * scale[c];
            }
        }
        let start = (y * s.w + x0) * 3;
        for (i, px) in s.pixels[start..start + 3 * w]
            .chunks_exact_mut(3)
            .enumerate()
        {
            let t = (x0 + i) as f32 * 48. / s.w as f32;
            let j = t as usize;
            let a = t.fract();
            for c in 0..3 {
                let k = line[j][c] + a * (line[j + 1][c] - line[j][c]);
                px[c] = ((px[c] as f32 - black[c]) * k + 0.5) as u16;
            }
        }
    }
    chroma(s);
    s.white_level = 65535.;
    Ok(())
}

pub fn prepare(s: &mut Sensor, data: &[u8]) -> Res<()> {
    if s.codec != X3F {
        return Ok(());
    }
    let range = camf_range(data, data.len())?;
    correct(s, data, &data[range])
}

pub fn prepare_file(s: &mut Sensor, f: &File) -> Res<()> {
    if s.codec != X3F {
        return Ok(());
    }
    let size = f.metadata().map_err(|_| BAD)?.len() as usize;
    let mut tail = [0; MAX_DIR];
    let mut header = [0; 72];
    read_exact_at(f, &mut header, 0).map_err(|_| BAD)?;
    read_exact_at(f, &mut tail, size.checked_sub(MAX_DIR).ok_or(BAD)? as u64).map_err(|_| BAD)?;
    let range = camf_range(&tail, size)?;
    let mut meta = vec![0; range.len()];
    read_exact_at(f, &mut meta, range.start as u64).map_err(|_| BAD)?;
    correct(s, &header, &meta)
}
// The layer-to-sRGB matrix amplifies small inter-layer differences. Smooth
// the local colour ratios while retaining each pixel's unfiltered level.
// Keep only the preceding R rows needed to subtract from the running sums.
fn chroma(s: &mut Sensor) {
    const R: usize = 3;
    let [x0, y0, w, h] = s.area;
    let stride = s.w * 3;
    let mut cols = vec![0u32; w * 3];
    let mut previous = vec![0u16; (R + 1) * w * 3];
    let start = y0 * stride + x0 * 3;
    for y in 0..R {
        for (v, &p) in cols.iter_mut().zip(&s.pixels[start + y * stride..]) {
            *v += u32::from(p)
        }
    }
    for y in 0..h {
        let saved = (y % (R + 1)) * w * 3;
        let slot = &mut previous[saved..saved + w * 3];
        if y > R {
            for (v, &p) in cols.iter_mut().zip(slot.iter()) {
                *v -= u32::from(p)
            }
        }
        if y + R < h {
            for (v, &p) in cols.iter_mut().zip(&s.pixels[start + (y + R) * stride..]) {
                *v += u32::from(p)
            }
        }
        let line = &mut s.pixels[start + y * stride..start + y * stride + w * 3];
        slot.copy_from_slice(line);
        let mut sum = [0; 3];
        for px in cols.chunks_exact(3).take(R) {
            for c in 0..3 {
                sum[c] += px[c]
            }
        }
        for (x, px) in line.chunks_exact_mut(3).enumerate() {
            if x > R {
                for c in 0..3 {
                    sum[c] -= cols[(x - R - 1) * 3 + c]
                }
            }
            if x + R < w {
                for c in 0..3 {
                    sum[c] += cols[(x + R) * 3 + c]
                }
            }
            let level = (u32::from(px[0]) + 2 * u32::from(px[1]) + u32::from(px[2])) as f32;
            let gain = level / (sum[0] + 2 * sum[1] + sum[2]).max(1) as f32;
            for c in 0..3 {
                px[c] = (gain * sum[c] as f32 + 0.5) as u16
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn true_signed_residuals_and_short_streams() {
        let pairs: Vec<u8> = (0..=12u8).flat_map(|i| [8, i]).collect();
        let table = Codes::new(&pairs).unwrap();
        for n in 0..=12 {
            let max = (1 << n) - 1;
            for (bits, value) in [(0, -max), (max, max)] {
                let b = ((n as u32) << 24) | ((bits as u32) << (24 - n));
                let mut pos = 0;
                assert_eq!(table.diff(&b.to_be_bytes(), &mut pos), Ok(value));
                assert_eq!(pos, 8 + n);
            }
        }
        assert!(table.diff(&[12, 0], &mut 0).is_err());
        assert!(table.diff(&[13, 0, 0], &mut 0).is_err());
        assert!(Codes::new(&[3, 0, 4, 0]).is_err());
    }

    #[test]
    fn reject_truncated_x3f_and_directory_outside_file() {
        let mut data = [0; 96];
        data[..4].copy_from_slice(b"FOVb");
        data[6] = 2;
        data[92..].copy_from_slice(&u32::MAX.to_le_bytes());
        assert!(decode(&mut Default::default(), &data, 30000, 100_000_000).is_err());
        assert!(directory(&[0; 3], 3).is_err());
        assert!(expand(b"SECc").is_err());
        assert!(matrix(&[0; 20], "ActiveImageArea", 1, &[4]).is_err());
    }
}
