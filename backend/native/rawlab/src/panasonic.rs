//! RW2 RawFormat 4–8. Format reference: LibRaw a8f6488f44,
//! panasonic_load_raw and panasonicC6/C7/C8_load_raw. Decode packets or
//! variable-length tiled streams directly into the sensor plane.
use crate::{
    decode::{bounds, Sensor},
    tiff::Tiff,
    Res,
};

fn packet(mut word: u128, out: &mut [u16]) {
    let mut read = |n| {
        let x = (word >> (128 - n)) as u16;
        word <<= n;
        x
    };
    let mut last = [0u16; 2];
    let mut scale = 0;
    for (x, dst) in out.iter_mut().enumerate() {
        if x % 3 == 2 {
            scale = [0, 1, 2, 4][read(2) as usize]
        }
        let prev = &mut last[x & 1];
        let code = read(8);
        if *prev == 0 {
            if code > 0 || x >= 12 {
                *prev = code * 16 + read(4);
            }
        } else if code > 0 {
            let high = if scale == 4 {
                0
            } else {
                (*prev >> scale).saturating_sub(128)
            };
            *prev = ((high + code) << scale) | (*prev & ((1 << scale) - 1));
        }
        *dst = *prev;
    }
}

// C6 always starts with two full-precision samples. Subsequent triples
// share a step size; zero-valued seeds defer prediction until a nonzero.
fn c6(mut word: u128, out: &mut [u16], bits: usize) {
    let mut read = |n: usize| {
        let code = (word >> (128 - n)) as u32;
        word <<= n;
        code
    };
    let mut shift = 0;
    let mut prev = [0u32; 2];
    let mut active = [false; 2];
    for (i, p) in out.iter_mut().enumerate() {
        if i % 3 == 2 {
            shift = [0, 1, 2, 4][read(2) as usize]
        }
        let code = read(if i < 2 { bits } else { bits - 4 });
        let lane = i & 1;
        if active[lane] {
            let base = if shift == 4 {
                0
            } else {
                prev[lane].saturating_sub(1 << (bits - 5 + shift))
            };
            prev[lane] = base + (code << shift);
        } else {
            prev[lane] = code;
            active[lane] = code != 0;
        }
        *p = prev[lane].saturating_sub(15) as u16;
    }
}

// C5 and C7 carry the samples in the low 120 or 126 bits.
fn packed(word: u128, out: &mut [u16], bits: usize) {
    let mask = (1u16 << bits) - 1;
    for (i, pixel) in out.iter_mut().enumerate() {
        *pixel = (word >> (bits * i)) as u16 & mask;
    }
}

pub fn decode(
    input: &mut crate::mapped::Input,
    data: &[u8],
    dim: usize,
    limit: usize,
) -> Res<Sensor> {
    let file = Tiff { data, le: true };
    let d = file
        .u32(4)
        .and_then(|pos| file.dir(pos))
        .ok_or("bad RW2 directory")?;
    let (w, h) = (d.num(2, 0), d.num(3, 0));
    bounds(w, h, dim, limit)?;
    let (mode, bits) = (d.num(45, 0), d.num(10, 0));
    let group = match (mode, bits) {
        (0, 12) if d.num(11, 0) == 34828 && d.num(279, 0) == w * h * 2 => 1,
        (4 | 6, 12) => 14,
        (6, 14) => 11,
        (5 | 7, 14) => 9,
        (5 | 7, 12) => 10,
        (8, 12 | 14 | 16) => 2,
        _ => return Err("unsupported RW2 encoding"),
    };
    if w % group != 0 {
        return Err("bad RW2 width");
    }
    let colors = match d.num(9, 0) {
        1 => [0, 1, 1, 2],
        2 => [1, 0, 2, 1],
        3 => [1, 2, 0, 1],
        4 => [2, 1, 1, 0],
        _ => return Err("RW2 CFA"),
    };
    let mut s = Sensor {
        white_level: if mode == 5 {
            ((1 << bits) - 1) as f32
        } else {
            65535.
        },
        name: d.text(272).to_owned(),
        codec: match mode {
            0 => "Panasonic RAW 12-in-16",
            4 => "RW2 v4",
            5 => "RW2 v5",
            6 => "RW2 v6",
            7 => "RW2 v7",
            _ => "RW2 v8",
        },
        w,
        h,
        area: [0, 0, w, h],
        flip: d.num(274, 1),
        colors,
        xtrans: None,
        channels: 1,
        pixels: Vec::new(),
        black: d.num(28, 0) as f32 + if mode == 4 { 15. } else { 0. },
        wb: [36, 37, 38].map(|k| d.num(k, 0) as f32),
        matrix: [1., 0., 0., 0., 1., 0., 0., 0., 1.],
    };
    s.calibrate();
    if mode == 0 {
        let offset = d.num(273, 0);
        let raw = data
            .get(offset..offset + w * h * 2)
            .filter(|_| offset > 0)
            .ok_or("short Panasonic RAW")?;
        s.pixels = vec![0; w * h];
        for (chunk, dst) in raw.chunks(131072).zip(s.pixels.chunks_mut(65536)) {
            for (pair, x) in input.read(chunk)?.chunks_exact(2).zip(dst) {
                *x = u16::from_le_bytes([pair[0], pair[1]]) >> 4;
            }
        }
        return Ok(s);
    }
    if mode == 8 {
        c8(input, d, &mut s, bits)?;
        return Ok(s);
    }
    let offset = d.num(280, 0);
    let size = w * h / group * 16;
    let length = if mode == 4 || mode == 5 {
        size.next_multiple_of(16384)
    } else {
        size
    };
    let src = data
        .get(offset..offset + length)
        .filter(|_| offset > 0)
        .ok_or("short RW2")?;
    s.pixels = vec![0; w * h];
    if mode == 6 || mode == 7 {
        for (part, out) in src.chunks(65536).zip(s.pixels.chunks_mut(group * 4096)) {
            for (block, dst) in input
                .read(part)?
                .chunks_exact(16)
                .zip(out.chunks_exact_mut(group))
            {
                let word = u128::from_le_bytes(block.try_into().unwrap());
                if mode == 6 {
                    c6(word, dst, bits);
                } else {
                    packed(word, dst, bits);
                }
            }
        }
        return Ok(s);
    }
    // A page starts eight bytes before the midpoint. Exactly one packet
    // wraps around, so no contiguous page-sized staging buffer is needed.
    for (page, dest) in src
        .chunks_exact(16384)
        .zip(s.pixels.chunks_mut(group * 1024))
    {
        let page = input.read(page)?;
        for (i, dst) in dest.chunks_exact_mut(group).enumerate() {
            let p = (8184 + i * 16) & 16383;
            let bytes = if p == 16376 {
                let mut b = [0; 16];
                b[..8].copy_from_slice(&page[p..]);
                b[8..].copy_from_slice(&page[..8]);
                b
            } else {
                page[p..p + 16].try_into().unwrap()
            };
            let word = u128::from_le_bytes(bytes);
            if mode == 5 {
                packed(word, dst, bits);
            } else {
                packet(word, dst);
            }
        }
    }
    // Optical black columns can legitimately exceed the 12-bit image range.
    let right = d.num(7, w).min(w);
    if mode == 4
        && s.pixels
            .chunks_exact(w)
            .any(|r| r[..right].iter().any(|v| *v > 4098))
    {
        return Err("invalid RW2 delta");
    }
    Ok(s)
}

// C8 metadata and coding reference: Alex Tutubalin / LibRaw LLC, 2022–2026,
// pana8.cpp and metadata/tiff.cpp at a8f6488f44 (LGPL 2.1 or CDDL 1.0).
// Accept linear, unquantized C8. A codeword gives the bit count of a
// signed residual. Inactive entries above the sensor precision can share
// prefixes with the last active code, so only build the active table.
const BAD8: &str = "invalid RW2 v8";
fn values<'a>(d: crate::tiff::Dir<'a>, id: usize, count: usize) -> Res<Tiff<'a>> {
    let data = d.tag(id).ok_or(BAD8)?.bytes;
    let list = Tiff { data, le: true };
    if list.u16(0) != Some(count) {
        return Err(BAD8);
    }
    Ok(Tiff {
        data: &data[2..],
        le: true,
    })
}

struct Codebook {
    entries: Vec<(u8, u8)>,
    width: usize,
    seed: [i32; 4],
    max: i32,
}

impl Codebook {
    fn parse(d: crate::tiff::Dir, bits: usize) -> Res<Self> {
        let shifts = values(d, 0x39, 6)?;
        let curve = values(d, 0x3a, 6)?;
        for i in 0..6 {
            if shifts.u32(4 * i).ok_or(BAD8)? & 31 != 0 || curve.u32(4 * i) != Some(0) {
                return Err("unsupported RW2 v8 transfer");
            }
        }
        let code = values(d, 0x40, 17)?;
        let q = values(d, 0x41, 17)?;
        let mut width = 0;
        for i in 0..=bits {
            let n = code
                .u16(4 * i)
                .filter(|x| (1..=16).contains(x))
                .ok_or(BAD8)?;
            if q.u16(2 * i) != Some(0) {
                return Err("unsupported RW2 v8 quantization");
            }
            width = width.max(n);
        }
        let mut entries = vec![(0, 0); 1 << width];
        for i in 0..=bits {
            let n = code.u16(4 * i).ok_or(BAD8)?;
            let prefix = code.u16(4 * i + 2).ok_or(BAD8)?;
            let span = 1 << (width - n);
            let codes = entries
                .get_mut(prefix * span..(prefix + 1) * span)
                .ok_or(BAD8)?;
            if codes.iter().any(|&(len, _)| len != 0) {
                return Err(BAD8);
            }
            codes.fill((n as u8, i as u8));
        }
        let max = d.num(0x3b, 0);
        if !(1..=65535).contains(&max) {
            return Err(BAD8);
        }
        let seed = [0x3c, 0x3d, 0x3e, 0x3f].map(|id| d.num(id, 0) as i32);
        if seed.iter().any(|&x| x < 0 || x > max as i32) {
            return Err(BAD8);
        }
        Ok(Self {
            entries,
            width,
            seed,
            max: max as i32,
        })
    }
    #[inline]
    fn delta(&self, input: &[u8], bit: &mut usize) -> Res<i32> {
        let p = *bit / 8;
        let bytes = input.get(p..).ok_or(BAD8)?;
        let word = if bytes.len() >= 8 {
            u64::from_le_bytes(bytes[..8].try_into().unwrap())
        } else {
            let mut tail = [0; 8];
            tail[..bytes.len()].copy_from_slice(bytes);
            u64::from_le_bytes(tail)
        }
        .reverse_bits()
            << (*bit % 8);
        let (n, width) = self.entries[(word >> (64 - self.width)) as usize];
        if n == 0 {
            return Err(BAD8);
        }
        *bit += (n + width) as usize;
        if width == 0 {
            return Ok(0);
        }
        let code = ((word << n) >> (64 - width)) as i32;
        Ok(if code < 1 << (width - 1) {
            code + 1 - (1 << width)
        } else {
            code
        })
    }
}

struct Tile<'a, 'b> {
    data: &'a [u8],
    length: usize,
    width: usize,
    rows: Vec<&'b mut [u16]>,
}

impl Tile<'_, '_> {
    fn decode(&mut self, input: &mut crate::mapped::Input, book: &Codebook) -> Res<()> {
        let mut pos = 0usize;
        let mut first = book.seed;
        for pair in self.rows.chunks_exact_mut(2) {
            let offset = pos / 8;
            let mut bit = pos % 8;
            let stream = input.row(self.data, offset, self.width * 8 + 8)?;
            let mut cell = first;
            for x in (0..self.width).step_by(2) {
                // A cell is serialized by column. The same colour in the
                // previous cell predicts this one, except at the left edge.
                for k in [0, 2, 1, 3] {
                    cell[k] = (cell[k] + book.delta(stream, &mut bit)?).clamp(0, book.max);
                    pair[k / 2][x + (k & 1)] = cell[k] as u16;
                }
                if x == 0 {
                    first = cell;
                }
            }
            pos = offset * 8 + bit;
            if pos > self.length {
                return Err(BAD8);
            }
        }
        Ok(())
    }
}

fn c8(
    input: &mut crate::mapped::Input,
    d: crate::tiff::Dir,
    s: &mut Sensor,
    bits: usize,
) -> Res<()> {
    let book = Codebook::parse(d, bits)?;
    let (cols, rows) = (d.num(0x42, 0), d.num(0x43, 0));
    if !(1..=5).contains(&cols) || !(1..=5).contains(&rows) || cols * rows > 12 {
        return Err(BAD8);
    }
    let n = cols * rows;
    let offsets = values(d, 0x44, n)?;
    let left = values(d, 0x45, n)?;
    let sizes = values(d, 0x46, n)?;
    let widths = values(d, 0x47, n)?;
    let heights = values(d, 0x48, n)?;
    let mut y = 0;
    for r in 0..rows {
        let h = heights.u16(2 * r * cols).ok_or(BAD8)?;
        if h == 0 || h % 2 != 0 || y + h > s.h {
            return Err(BAD8);
        }
        let mut tiles = Vec::with_capacity(cols);
        let mut x = 0;
        for i in r * cols..(r + 1) * cols {
            let width = widths.u16(2 * i).ok_or(BAD8)?;
            if width == 0
                || width % 2 != 0
                || x + width > s.w
                || left.u32(4 * i) != Some(x)
                || heights.u16(2 * i) != Some(h)
            {
                return Err(BAD8);
            }
            let start = offsets.u32(4 * i).ok_or(BAD8)?;
            let length = sizes.u32(4 * i).filter(|&n| n >= width * h).ok_or(BAD8)?;
            let data =
                d.t.data
                    .get(start..start + length.div_ceil(8))
                    .ok_or(BAD8)?;
            tiles.push(Tile {
                data,
                length,
                width,
                rows: Vec::with_capacity(h),
            });
            x += width;
        }
        if x != s.w {
            return Err(BAD8);
        }
        if y == 0 {
            s.pixels = vec![0; s.w * s.h];
        }
        for mut row in s.pixels[y * s.w..(y + h) * s.w].chunks_exact_mut(s.w) {
            for tile in &mut tiles {
                let (part, tail) = row.split_at_mut(tile.width);
                tile.rows.push(part);
                row = tail;
            }
        }
        let book = &book;
        std::thread::scope(|scope| -> Res<()> {
            let mut jobs = Vec::new();
            for mut tile in tiles {
                let mut reader = input.fork();
                jobs.push(
                    std::thread::Builder::new()
                        .spawn_scoped(scope, move || tile.decode(&mut reader, book))
                        .map_err(|_| BAD8)?,
                );
            }
            for job in jobs {
                job.join().map_err(|_| BAD8)??;
            }
            Ok(())
        })?;
        y += h;
    }
    if y != s.h {
        return Err(BAD8);
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn c5_page_wrap_padding_and_short_tail() {
        for (bits, group) in [(12u32, 10u32), (14, 9)] {
            // One packet per row. Packet 512 straddles the rotated page;
            // packet 1024 starts the partially occupied second page.
            let mut file = vec![0u8; 128 + 2 * 16384];
            file[4] = 8;
            file[8] = 6;
            let tags = [
                (2u16, group),
                (3, 1025),
                (9, 1),
                (10, bits),
                (45, 5),
                (280, 128),
            ];
            for (entry, (tag, value)) in file[10..].chunks_exact_mut(12).zip(tags) {
                entry[..2].copy_from_slice(&tag.to_le_bytes());
                entry[2] = 4;
                entry[4] = 1;
                entry[8..].copy_from_slice(&value.to_le_bytes());
            }
            file[128 + 16376..128 + 16384].fill(255);
            file[128..136].fill(255);
            file[128 + 16384 + 8184] = 17;
            let decode_file = |bytes: &[u8]| decode(&mut Default::default(), bytes, 2048, 20000);
            let s = decode_file(&file).unwrap();
            let mut expected = vec![0u16; group as usize * 1025];
            expected[group as usize * 512..group as usize * 513].fill((1 << bits) - 1);
            expected[group as usize * 1024] = 17;
            assert_eq!(s.pixels, expected);
            assert!(matches!(
                decode_file(&file[..file.len() - 1]),
                Err("short RW2")
            ));
        }
    }

    #[test]
    fn c8_column_order_and_final_bit() {
        // Codes 0, 10, 11 mean 0, -1 and +1. This cell sends +1,-1,0,0.
        let book = Codebook {
            entries: vec![(1, 0), (1, 1)],
            width: 1,
            seed: [5, 6, 7, 8],
            max: 4095,
        };
        for length in [5, 6] {
            let mut row0 = [0; 2];
            let mut row1 = [0; 2];
            let mut tile = Tile {
                data: &[7],
                length,
                width: 2,
                rows: vec![&mut row0, &mut row1],
            };
            let result = tile.decode(&mut Default::default(), &book);
            assert_eq!(result.is_ok(), length == 6);
            if length == 6 {
                assert_eq!(row0, [6, 6]);
                assert_eq!(row1, [6, 8]);
            }
        }
    }
}
