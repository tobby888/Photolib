//! Samsung SRW compression 32770, 32772 and 32773.
//! Format references (including the SRW2 prefix lengths):
//! https://github.com/LibRaw/LibRaw/blob/a8f6488f4403ea3bd8d7ec6b16e904b2e82b89b3/src/decoders/decoders_dcraw.cpp
//! https://github.com/LibRaw/LibRaw/blob/a8f6488f4403ea3bd8d7ec6b16e904b2e82b89b3/src/decoders/decoders_libraw.cpp
//! Independent Rust implementation. Reference distributed under LGPL 2.1 or CDDL 1.0.
use crate::{
    decode::{bounds, Sensor},
    tiff::Tiff,
    Res,
};
const BAD: &str = "invalid Samsung SRW";

fn le(bytes: &[u8]) -> usize {
    u32::from_le_bytes(bytes[..4].try_into().unwrap()) as usize
}

// SRW1 and SRW3 read the high bits of little-endian 32-bit words.
#[derive(Default)]
struct Row<'a> {
    bytes: &'a [u8],
    bits: u64,
    n: usize,
}
impl Row<'_> {
    fn read(&mut self, n: usize) -> Res<usize> {
        if self.n < n {
            let word = le(self.bytes.get(..4).ok_or(BAD)?);
            self.bits = (self.bits << 32) | word as u64;
            self.bytes = &self.bytes[4..];
            self.n += 32;
        }
        self.n -= n;
        Ok((self.bits >> self.n) as usize & ((1 << n) - 1))
    }
    fn signed(&mut self, n: usize) -> Res<i32> {
        if n == 0 {
            return Ok(0);
        }
        let v = self.read(n)? as i32;
        Ok((v << (32 - n)) >> (32 - n))
    }
    fn length(&mut self, op: usize, prev: usize, limit: usize) -> Res<usize> {
        let v = match op {
            0 => prev,
            1 => prev + 1,
            2 => prev.checked_sub(1).ok_or(BAD)?,
            _ => self.read(4)?,
        };
        if v > limit {
            return Err(BAD);
        }
        Ok(v)
    }
}

fn srw1(
    input: &mut crate::mapped::Input,
    src: &[u8],
    index: &[u8],
    w: usize,
    out: &mut [u16],
) -> Res<()> {
    for (y, pos) in index.chunks_exact(4).enumerate() {
        let start = le(pos);
        let end = index.get(4 * y + 4..4 * y + 8).map(le).unwrap_or(src.len());
        let mut r = Row {
            bytes: input.read(src.get(start..end).ok_or(BAD)?)?,
            ..Row::default()
        };
        let mut lengths = [if y < 2 { 7 } else { 4 }; 4];
        for x in (0..w).step_by(16) {
            let vertical = r.read(1)? != 0;
            let flags = r.read(8)?;
            for (i, depth) in lengths.iter_mut().enumerate() {
                *depth = r.length((flags >> (6 - 2 * i)) & 3, *depth, 16)?;
            }
            // Each block codes eight even, then eight odd pixels. Padding
            // at the right edge carries no samples into the following row.
            for i in 0..16 {
                let col = x + (i % 8) * 2 + i / 8;
                let delta = r.signed(lengths[i / 4])?;
                if col >= w {
                    continue;
                }
                let pred = if vertical {
                    let prev = y.checked_sub(1 + (col & 1)).ok_or(BAD)?;
                    out[prev * w + col]
                } else if x == 0 {
                    128
                } else {
                    out[y * w + x - 2 + (col & 1)]
                };
                out[y * w + col] = pred.wrapping_add_signed(delta as i16);
            }
        }
    }
    for rows in out.chunks_exact_mut(w * 2) {
        for x in (0..w).step_by(2) {
            rows.swap(x + 1, x + w);
        }
    }
    Ok(())
}

// SRW2 encodes independent same-colour differences. A 10-bit lookup
// retrieves the code length and the following signed magnitude width.
fn srw2(
    input: &mut crate::mapped::Input,
    src: &[u8],
    w: usize,
    out: &mut [u16],
    bits: usize,
) -> Res<()> {
    let mut codes = [(0usize, 0usize); 1024];
    let mut first = 0;
    for (l, n) in [
        (3, 4),
        (3, 7),
        (2, 6),
        (2, 5),
        (4, 3),
        (6, 0),
        (7, 9),
        (8, 10),
        (9, 11),
        (10, 12),
        (10, 13),
        (5, 1),
        (4, 8),
        (4, 2),
    ] {
        let next = first + (1024 >> l);
        codes[first..next].fill((l, n));
        first = next;
    }
    let mut pos = 0usize;
    let mut start = [[0i32; 2]; 2];
    for (y, row) in out.chunks_exact_mut(w).enumerate() {
        let offset = pos / 8;
        pos &= 7;
        let line = input.row(src, offset, w * 4 + 8)?;
        let mut prev = start[y & 1];
        for (x, p) in row.iter_mut().enumerate() {
            let s = line.get(pos >> 3..).ok_or(BAD)?;
            let word = if let [a, b, c, d, ..] = s {
                u32::from_be_bytes([*a, *b, *c, *d])
            } else {
                let mut b = [0; 4];
                b[..s.len()].copy_from_slice(s);
                u32::from_be_bytes(b)
            } << (pos & 7);
            let (l, n) = codes[(word >> 22) as usize];
            let mask = (1i32 << n) - 1;
            let val = (word >> (32 - l - n)) as i32 & mask;
            pos += l + n;
            let delta = if val <= mask / 2 { val - mask } else { val };
            let value = prev[x & 1] + delta;
            if !(0..(1 << bits)).contains(&value) {
                return Err(BAD);
            }
            *p = value as u16;
            prev[x & 1] = value;
            if x < 2 {
                start[y & 1][x] = value;
            }
        }
        pos += offset * 8;
    }
    if pos > src.len() * 8 {
        return Err(BAD);
    }
    Ok(())
}

fn srw3(
    input: &mut crate::mapped::Input,
    src: &[u8],
    w: usize,
    out: &mut [u16],
    bits: usize,
) -> Res<()> {
    let h = src.get(..16).ok_or(BAD)?;
    let flags = h[9] & 15;
    let initial = u16::from_le_bytes([h[12], h[13]]) & 0x3fff;
    let max = (1i32 << bits) - 1;
    if w % 16 != 0 || (h[1] & 15) as usize + 1 != bits {
        return Err(BAD);
    }
    let mut pos = 16;
    for y in 0..out.len() / w {
        let coded = input.row(src, pos, w * 4 + 8)?;
        let mut r = Row {
            bytes: coded,
            ..Row::default()
        };
        let mut lengths = [[if y < 2 { 7 } else { 4 }; 2]; 3];
        let (mut motion, mut scale) = (7, 0i32);
        for x in (0..w).step_by(16) {
            if flags & 4 == 0 && x % 64 == 0 {
                match r.read(2)? {
                    1 => scale -= 2,
                    2 => scale += 2,
                    3 => scale = r.read(12)? as i32,
                    _ => {}
                }
            }
            if flags & 2 != 0 {
                motion = 7 - 4 * r.read(1)?;
            } else if r.read(1)? == 0 {
                motion = r.read(3)?;
            }
            let mut depth = [0; 4];
            if flags & 1 != 0 || r.read(1)? == 0 {
                let codes = r.read(8)?;
                for (i, d) in depth.iter_mut().enumerate() {
                    let channel = if y % 2 == 0 { [2, 0][i / 2] } else { i / 2 };
                    let prev = &mut lengths[channel][i % 2];
                    *d = r.length((codes >> (6 - 2 * i)) & 3, *prev, bits + 1)?;
                    *prev = *d;
                }
            }
            for i in 0..16 {
                let odd = i / 8 ^ (y & 1);
                let col = x + 2 * (i % 8) + odd;
                let predictor = if motion == 7 {
                    if x == 0 {
                        initial
                    } else {
                        out[y * w + x - 2 + odd]
                    }
                } else {
                    if y < 2 {
                        return Err(BAD);
                    }
                    let green = odd == y & 1;
                    let previous = if green {
                        (y - 1) * w + (col ^ 1)
                    } else {
                        (y - 2) * w + col
                    };
                    let offset = [-4, -2, -2, 0, 0, 2, 4][motion];
                    let index = previous.checked_add_signed(offset).ok_or(BAD)?;
                    let a = out[index];
                    if matches!(motion, 2 | 4) {
                        ((a as u32 + out[index + 2] as u32 + 1) >> 1) as u16
                    } else {
                        a
                    }
                };
                let v = r.signed(depth[i / 4])? * (2 * scale + 1) + scale;
                out[y * w + col] = (predictor as i32 + v).clamp(0, max) as u16;
            }
        }
        pos = (pos + coded.len() - r.bytes.len()).next_multiple_of(16);
    }
    Ok(())
}

pub fn decode(
    input: &mut crate::mapped::Input,
    data: &[u8],
    dim: usize,
    limit: usize,
) -> Res<Sensor> {
    let (root, d) = Tiff::parse(data)?;
    let (w, h, bits) = (d.num(256, 0), d.num(257, 0), d.num(258, 0));
    bounds(w, h, dim, limit)?;
    if w < 16 || w % 2 != 0 || !(10..=16).contains(&bits) {
        return Err(BAD);
    }
    let off = d.num(273, 0);
    let strip = data.get(off..off + d.num(279, 0)).ok_or(BAD)?;
    let mut pixels = vec![0; w * h];
    let codec = match d.num(259, 0) {
        32770 => {
            let start = d.num(0xa010, 0);
            srw1(
                input,
                strip,
                data.get(start..start + 4 * h).ok_or(BAD)?,
                w,
                &mut pixels,
            )?;
            "SRW1"
        }
        32772 => {
            srw2(input, strip, w, &mut pixels, bits)?;
            "SRW2"
        }
        32773 => {
            srw3(input, strip, w, &mut pixels, bits)?;
            "SRW3"
        }
        _ => return Err(BAD),
    };
    let cfa = d.tag(33422).ok_or(BAD)?;
    let mut colors = [0; 4];
    for (i, c) in colors.iter_mut().enumerate() {
        *c = cfa.val(i).filter(|&v| v <= 2).ok_or(BAD)?;
    }
    let mut s = Sensor {
        white_level: 65535.,
        name: root.text(272).to_owned(),
        codec,
        w,
        h,
        area: [0, 0, w, h],
        flip: root.num(274, 1),
        colors,
        channels: 1,
        xtrans: None,
        pixels,
        black: 0.,
        wb: crate::white_balance::read(data, root.text(272)).unwrap_or([0.; 3]),
        matrix: [1.65, -0.45, -0.2, -0.15, 1.45, -0.30, 0.02, -0.44, 1.42],
    };
    s.calibrate();
    Ok(s)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn signed_residuals_and_width_bounds() {
        let mut row = Row {
            bytes: &[0, 0, 0, 0xb4],
            ..Row::default()
        };
        assert_eq!(row.signed(4), Ok(-5));
        assert_eq!(row.signed(4), Ok(4));
        assert!(row.length(2, 0, 14).is_err());
        assert!(row.length(1, 14, 14).is_err());
        assert!(row.read(25).is_err());
    }
}
