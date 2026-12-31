//! Sony DSLR-A100. The SubIFD pointer references a bitstream, not a TIFF directory.
//! Format reference: LibRaw (dcraw, LGPL 2.1 or CDDL 1.0), sony_arw_load_raw
//! https://github.com/LibRaw/LibRaw/blob/a8f6488f4403ea3bd8d7ec6b16e904b2e82b89b3/src/decoders/decoders_dcraw.cpp
use crate::{
    decode::{bounds, Sensor},
    mapped::Input,
    tiff::{Dir, Tiff},
    Res,
};
const BAD: &str = "invalid Sony ARW1";

fn header(data: &[u8]) -> Option<Dir<'_>> {
    if !data.starts_with(b"II*\0") {
        return None;
    }
    let t = Tiff { data, le: true };
    let root = t.dir(t.u32(4)?)?;
    (root.text(272) == "DSLR-A100"
        && root.text(271) == "SONY"
        && root.num(256, 0) == 3872
        && root.tag(0xc612).is_none())
    .then_some(root)
}
pub fn matches(data: &[u8]) -> bool {
    header(data).is_some()
}

// Prefixes 10,11 and 010,011 are special. A longer run of leading
// zeroes encodes the magnitude width directly. Twelve bits suffice
// for the difference of any two unsigned 12-bit samples.
#[inline(always)]
fn residual(word: u32) -> Res<(i32, usize)> {
    let (prefix, width) = match word.leading_zeros() {
        0 => (2, 2 - ((word >> 30) & 1)),
        1 => (3, if word & (1 << 29) == 0 { 3 } else { 0 }),
        n @ 2..=10 => (n + 1, n + 2),
        _ => return Err(BAD),
    };
    if width == 0 {
        return Ok((0, 3));
    }
    let v = ((word << prefix) >> (32 - width)) as i32;
    let v = if v < (1 << (width - 1)) {
        v + 1 - (1 << width)
    } else {
        v
    };
    Ok((v, (prefix + width) as usize))
}

pub fn decode(input: &mut Input<'_>, data: &[u8], dim: usize, limit: usize) -> Res<Sensor> {
    let root = header(data).ok_or(BAD)?;
    let p = root.num(330, 0);
    let meta = u32::from_le_bytes(
        root.tag(0xc634)
            .ok_or(BAD)?
            .bytes
            .try_into()
            .map_err(|_| BAD)?,
    ) as usize;
    let m = Tiff {
        data: data.get(meta..p).ok_or(BAD)?,
        le: true,
    };
    if !m.data.starts_with(b"\0MRI") {
        return Err(BAD);
    }
    let mut tags = m.data.get(8..8 + m.u32(4).ok_or(BAD)?).ok_or(BAD)?;
    let (mut w, mut h) = (0, 0);
    let mut wb = [0.; 3];
    while !tags.is_empty() {
        let t = Tiff {
            data: tags,
            le: true,
        };
        let len = t.u32(4).ok_or(BAD)?;
        let sub = Tiff {
            data: tags.get(8..8 + len).ok_or(BAD)?,
            le: true,
        };
        match &tags[..4] {
            b"\0PRD" => {
                w = sub.u16(10).ok_or(BAD)? + 1;
                h = sub.u16(8).ok_or(BAD)?;
            }
            b"\0WBG" => wb = [4, 6, 10].map(|i| sub.u16(i).unwrap_or(0) as f32),
            _ => {}
        }
        tags = &tags[8 + len..];
    }
    bounds(w, h, dim, limit)?;
    if (w, h) != (3881, 2608) {
        return Err(BAD);
    }
    let raw = &data[p..];
    if raw.len() < 3 * w * h / 8 {
        return Err(BAD);
    }
    let mut pixels = vec![0u16; w * h];
    let (mut pos, mut sum) = (0usize, 0i32);
    // The predictor continues through both row parities and across columns.
    // The last optical row participates in prediction but is masked on output.
    for x in (0..w).rev() {
        let bytes = input.row(raw, pos / 8, h * 3 + 4)?;
        let mut bit = pos & 7;
        for parity in 0..2 {
            for y in (parity..h).step_by(2) {
                let j = bit / 8;
                let word = u32::from_be_bytes(bytes.get(j..j + 4).ok_or(BAD)?.try_into().unwrap());
                let (v, n) = residual(word << (bit & 7))?;
                bit += n;
                sum += v;
                if !(0..4096).contains(&sum) {
                    return Err(BAD);
                }
                if y + 1 < h {
                    pixels[y * w + x] = sum as u16
                }
            }
        }
        pos = pos / 8 * 8 + bit;
    }
    let mut s = Sensor {
        name: root.text(272).to_owned(),
        codec: "ARW1",
        w,
        h,
        area: [0, 0, w, h - 1],
        flip: root.num(274, 1),
        colors: [1, 0, 2, 1],
        channels: 1,
        xtrans: None,
        pixels,
        black: 0.,
        white_level: 4095.,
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
    fn signed_differences_cover_short_and_long_prefixes() {
        assert_eq!(residual(0b011 << 29), Ok((0, 3)));
        assert_eq!(residual(0b110 << 29), Ok((-1, 3)));
        assert_eq!(residual(0b111 << 29), Ok((1, 3)));
        assert_eq!(residual(0b1000 << 28), Ok((-3, 4)));
        assert_eq!(residual(0b010100 << 26), Ok((4, 6)));
        assert_eq!(residual(0b0010000 << 25), Ok((-15, 7)));
        assert_eq!(residual(0x1fff << 9), Ok((4095, 23)));
        assert!(residual(0).is_err());
    }
}
