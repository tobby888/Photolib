//! Pentax PEF, single-strip differential 12/14-bit coding. The Huffman
//! ranges are provided by each camera (MakerNote 0x220). Format reference:
//! LibRaw a8f6488f44, pentax_load_raw.
use crate::{
    decode::{bounds, Sensor},
    tiff::Tiff,
    Res,
};

const BAD: &str = "bad PEF";

fn codebook(info: Tiff) -> Res<[u16; 4096]> {
    let n = (info.u16(0).ok_or(BAD)? + 12) % 16;
    let widths = info.data.get(14 + n * 2..14 + n * 3).ok_or(BAD)?;
    let mut codes = [0; 4096];
    for (k, &bits) in widths.iter().enumerate() {
        if !(1..=12).contains(&bits) {
            return Err(BAD);
        }
        let first = info.u16(14 + 2 * k).ok_or(BAD)?;
        let last = first + (4096 >> bits);
        let range = codes.get_mut(first..last).ok_or(BAD)?;
        if range.iter().any(|&x| x != 0) {
            return Err(BAD);
        }
        range.fill(((bits as u16 + k as u16) << 8) | k as u16);
    }
    Ok(codes)
}

#[inline]
fn delta(src: &[u8], pos: &mut usize, codes: &[u16; 4096]) -> Res<i32> {
    let k = *pos >> 3;
    let bytes = if let Some(d) = src.get(k..k + 8) {
        d.try_into().unwrap()
    } else {
        let tail = src.get(k..).ok_or(BAD)?;
        let mut b = [0; 8];
        b[..tail.len()].copy_from_slice(tail);
        b
    };
    let head = u64::from_be_bytes(bytes) << (*pos & 7);
    let code = codes[(head >> 52) as usize];
    if code == 0 {
        return Err(BAD);
    }
    let n = code >> 8;
    let size = 1 << (code & 255);
    *pos += n as usize;
    let v = (head >> (64 - n)) as i32 & (size - 1);
    Ok(if v * 2 < size { v + 1 - size } else { v })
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
    if d.num(259, 0) != 65535 || !matches!(bits, 12 | 14) || d.tag(273).ok_or(BAD)?.count() != 1 {
        return Err(BAD);
    }
    let start = d.num(273, 0);
    let src = data.get(start..start + d.num(279, 0)).ok_or(BAD)?;
    let maker = root
        .t
        .dir(root.num(34665, 0))
        .and_then(|e| e.tag(37500))
        .ok_or(BAD)?
        .bytes;
    let m = if maker.starts_with(b"AOC\0") {
        let off = maker.as_ptr() as usize - data.as_ptr() as usize;
        root.t.dir(off + 6)
    } else if maker.starts_with(b"PENTAX \0") {
        Tiff {
            data: maker,
            le: maker.get(8..10) == Some(b"II"),
        }
        .dir(10)
    } else {
        None
    }
    .ok_or(BAD)?;
    let codes = codebook(Tiff {
        data: m.tag(0x220).ok_or(BAD)?.bytes,
        le: m.t.le,
    })?;
    let mut s = Sensor {
        white_level: 65535.,
        name: root.text(272).to_owned(),
        codec: "PEF",
        w,
        h,
        area: [0, 0, w, h],
        flip: root.num(274, 1),
        channels: 1,
        colors: [0, 1, 1, 2],
        xtrans: None,
        pixels: vec![0; w * h],
        black: m.num(0x200, 0) as f32,
        wb: [0, 1, 3].map(|c| m.tag(0x201).and_then(|t| t.real(c)).unwrap_or(0.)),
        matrix: [1., 0., 0., 0., 1., 0., 0., 0., 1.],
    };
    s.calibrate();
    let mut bit = 0;
    for y in 0..h {
        let offset = bit / 8;
        bit &= 7;
        let line = input.row(src, offset, w * 4 + 8)?;
        for x in 0..w {
            let i = y * w + x;
            let pred = if x >= 2 {
                s.pixels[i - 2]
            } else if y >= 2 {
                s.pixels[i - 2 * w]
            } else {
                0
            };
            let value = pred as i32 + delta(line, &mut bit, &codes)?;
            if !(0..1 << bits).contains(&value) {
                return Err("PEF predictor");
            }
            s.pixels[i] = value as u16;
        }
        bit += offset * 8;
        if bit > src.len() * 8 {
            return Err("short PEF");
        }
    }
    Ok(s)
}
