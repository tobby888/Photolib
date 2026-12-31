//! Single-shot 3FR, lossless JPEG framing with paired residuals in LE words.
//! Bitstream reference: LibRaw (dcraw, LGPL 2.1 or CDDL 1.0), hasselblad_load_raw
//! https://github.com/LibRaw/LibRaw/blob/a8f6488f4403ea3bd8d7ec6b16e904b2e82b89b3/src/decoders/load_mfbacks.cpp
use crate::{
    decode::{bounds, Sensor},
    mapped::Input,
    tiff::Tiff,
    Res,
};
const BAD: &str = "invalid Hasselblad 3FR";

struct Codes {
    bits: usize,
    // High byte consumes prefix bits. Low byte gives the residual width.
    table: Vec<u16>,
}
impl Codes {
    fn parse(dht: &[u8]) -> Res<Self> {
        if dht.first() != Some(&0) {
            return Err(BAD);
        }
        let counts = dht.get(1..17).ok_or(BAD)?;
        let bits = counts.iter().rposition(|&c| c != 0).ok_or(BAD)? + 1;
        let mut table = vec![0u16; 1 << bits];
        let mut sym = dht[17..].iter();
        let mut start = 0;
        for (i, &count) in counts[..bits].iter().enumerate() {
            let n = i + 1;
            for _ in 0..count {
                let width = *sym.next().ok_or(BAD)?;
                if width > 16 {
                    return Err(BAD);
                }
                let end = start + (1 << (bits - n));
                table
                    .get_mut(start..end)
                    .ok_or(BAD)?
                    .fill((n as u16) << 8 | width as u16);
                start = end;
            }
        }
        if sym.next().is_some() {
            return Err(BAD);
        }
        Ok(Self { bits, table })
    }
}

// In 3FR StripByteCounts may describe the uncompressed plane. Read the
// entropy stream from the SOS marker and stop at the exact sample count.
fn header(src: &[u8], w: usize, h: usize) -> Res<(Codes, usize, usize)> {
    if !src.starts_with(&[255, 216]) {
        return Err(BAD);
    }
    let mut p = 2;
    let mut codes = None;
    let mut component = None;
    for _ in 0..32 {
        if src.get(p) != Some(&255) {
            return Err(BAD);
        }
        while p < 65536 && src.get(p) == Some(&255) {
            p += 1
        }
        if p >= 65536 {
            return Err(BAD);
        }
        let id = *src.get(p).ok_or(BAD)?;
        p += 1;
        let n = Tiff {
            data: src,
            le: false,
        }
        .u16(p)
        .ok_or(BAD)?;
        let b = src.get(p + 2..p + n).ok_or(BAD)?;
        p += n;
        match id {
            0xc3 => {
                let sof = Tiff { data: b, le: false };
                if b.len() != 9
                    || b[0] != 16
                    || b[5] != 1
                    || sof.u16(1) != Some(h)
                    || sof.u16(3) != Some(w)
                    || b[7] != 0x11
                {
                    return Err(BAD);
                }
                component = Some(b[6]);
            }
            0xc4 => codes = Some(Codes::parse(b)?),
            0xda => {
                if b.len() != 6
                    || b[0] != 1
                    || Some(b[1]) != component
                    || b[2] != 0
                    || !matches!(b[3], 8 | 11)
                    || b[4..] != [0, 0]
                {
                    return Err(BAD);
                }
                return Ok((codes.ok_or(BAD)?, p, b[3] as usize));
            }
            0xe0..=0xef | 0xfe => {}
            _ => return Err(BAD),
        }
    }
    Err(BAD)
}

#[derive(Default)]
struct Bits {
    word: u64,
    left: usize,
    pos: usize,
}
impl Bits {
    #[inline(always)]
    fn peek(&mut self, src: &[u8], n: usize) -> Res<usize> {
        if self.left < n {
            let chunk = src.get(self.pos..self.pos + 4).ok_or(BAD)?;
            self.word = (self.word << 32) | u32::from_le_bytes(chunk.try_into().unwrap()) as u64;
            self.left += 32;
            self.pos += 4;
        }
        Ok(((self.word >> (self.left - n)) as usize) & ((1 << n) - 1))
    }
    #[inline(always)]
    fn width(&mut self, src: &[u8], codes: &Codes) -> Res<usize> {
        let entry = codes.table[self.peek(src, codes.bits)?];
        if entry == 0 {
            return Err(BAD);
        }
        self.left -= (entry >> 8) as usize;
        Ok((entry & 255) as usize)
    }
    #[inline(always)]
    fn delta(&mut self, src: &[u8], n: usize) -> Res<i32> {
        if n == 0 {
            return Ok(0);
        }
        let v = self.peek(src, n)? as i32;
        self.left -= n;
        Ok(if v == 65535 {
            -32768
        } else if v < (1 << (n - 1)) {
            v + 1 - (1 << n)
        } else {
            v
        })
    }
}

pub fn decode(input: &mut Input<'_>, data: &[u8], dim: usize, limit: usize) -> Res<Sensor> {
    let (root, d) = Tiff::parse(data)?;
    let (w, h) = (d.num(256, 0), d.num(257, 0));
    bounds(w, h, dim, limit)?;
    if w % 2 != 0
        || d.num(277, 1) != 1
        || d.num(259, 1) != 7
        || d.num(258, 0) != 16
        || d.tag(273).ok_or(BAD)?.count() != 1
        || d.num(278, h) < h
    {
        return Err(BAD);
    }
    let start = d.num(273, 0);
    let reported = d.num(279, 0);
    let raw = if reported == 2 * w * h {
        data.get(start..)
    } else {
        data.get(start..start + reported)
    }
    .ok_or(BAD)?;
    let (codes, offset, predictor) = header(raw, w, h)?;
    let scan = &raw[offset..];
    if scan.len() * 8 < w * h {
        return Err(BAD);
    }
    let mut pixels = vec![0u16; w * h];
    let mut bits = Bits::default();
    let mut pos = 0;
    // Predictor 11 uses signed, unwrapped values from two rows earlier.
    let mut history = if predictor == 11 {
        vec![0i32; 2 * w]
    } else {
        Vec::new()
    };
    for y in 0..h {
        let row = input.row(scan, pos, w * 4 + 8)?;
        bits.pos = 0;
        let mut last = [32768i32; 2];
        let mut previous = [0i32; 2];
        for x in (0..w).step_by(2) {
            // Both Huffman symbols precede both amplitudes.
            let widths = [bits.width(row, &codes)?, bits.width(row, &codes)?];
            for c in 0..2 {
                let j = y * w + x + c;
                let mut value = last[c]
                    .checked_add(bits.delta(row, widths[c])?)
                    .ok_or(BAD)?;
                if predictor == 11 {
                    let above = &mut history[(y & 1) * w + x + c];
                    if x != 0 {
                        let correction = *above / 2 - previous[c] / 2;
                        value = value.checked_add(correction).ok_or(BAD)?;
                    }
                    previous[c] = *above;
                    *above = value;
                }
                // 3FR encodes wrapped 16-bit levels, including optical black.
                pixels[j] = value as u16;
                last[c] = value;
            }
        }
        pos += bits.pos;
    }
    let wb = root.tag(0xc628).map_or([0.; 3], |t| {
        [0, 1, 2].map(|i| {
            let neutral = t.real(i).unwrap_or(0.);
            if neutral > 0. {
                1. / neutral
            } else {
                0.
            }
        })
    });
    let mut s = Sensor {
        name: root.text(272).to_owned(),
        codec: "3FR",
        w,
        h,
        area: [0, 0, w, h],
        flip: root.num(274, 1),
        colors: [0, 1, 1, 2],
        channels: 1,
        xtrans: None,
        pixels,
        black: 0.,
        white_level: 65535.,
        wb,
        matrix: [1.65, -0.45, -0.2, -0.15, 1.45, -0.30, 0.02, -0.44, 1.42],
    };
    s.calibrate();
    Ok(s)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn both_categories_precede_the_pair() {
        let mut dht = [0u8; 19];
        dht[1] = 2;
        dht[17..].copy_from_slice(&[1, 2]);
        let table = Codes::parse(&dht).unwrap();
        let row = (0b01011u32 << 27).to_le_bytes();
        let mut bits = Bits::default();
        assert!(bits.width(&row[..3], &table).is_err());
        let widths = [
            bits.width(&row, &table).unwrap(),
            bits.width(&row, &table).unwrap(),
        ];
        assert_eq!(widths, [1, 2]);
        assert_eq!(bits.delta(&row, widths[0]), Ok(-1));
        assert_eq!(bits.delta(&row, widths[1]), Ok(3));
        assert_eq!(bits.left, 27);
        assert_eq!(Bits::default().delta(&[255; 4], 16), Ok(-32768));
    }

    #[test]
    fn malformed_huffman_tables_fail_before_allocation_of_a_frame() {
        let mut dht = [0u8; 20];
        assert!(Codes::parse(&dht).is_err());
        dht[1] = 3;
        assert!(Codes::parse(&dht).is_err());
        dht[1] = 2;
        dht[17] = 17;
        assert!(Codes::parse(&dht[..19]).is_err());
        assert!(header(&[255, 216, 255, 196, 0, 1], 4, 2).is_err());
    }
}
