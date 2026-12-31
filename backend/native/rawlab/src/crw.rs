//! Canon CRW / CIFF compressed sensor data. CIFF structure reference:
//! https://exiftool.org/canon_raw.html
//! The three fixed Canon entropy codebooks below use the symbol assignments
//! published by Dave Coffin (dcraw, crw_init_tables), as also documented in
//! https://github.com/LibRaw/LibRaw/blob/a8f6488f4403ea3bd8d7ec6b16e904b2e82b89b3/src/decoders/decoders_dcraw.cpp
//! (LibRaw reference distributed under LGPL 2.1 or CDDL 1.0).
//! Each packed constant describes one code length and its run/size token.
//! The CIFF walker, entropy reader and reconstruction are independent Rust.
use crate::{
    decode::{bounds, Sensor},
    Res,
};

const BAD: &str = "invalid Canon CIFF";
fn le16(d: &[u8]) -> usize {
    u16::from_le_bytes([d[0], d[1]]) as usize
}
fn le32(d: &[u8]) -> usize {
    u32::from_le_bytes(d[..4].try_into().unwrap()) as usize
}

// CIFF directories are addressed relative to the beginning of the
// containing heap, with a 32-bit directory pointer at the end.
fn metadata(data: &[u8]) -> Res<Vec<(usize, &[u8])>> {
    if data.get(6..14) != Some(b"HEAPCCDR") || !data.starts_with(b"II") {
        return Err(BAD);
    }
    let mut heaps = vec![data.get(le32(&data[2..])..).ok_or(BAD)?];
    let mut tags = Vec::new();
    let mut visited = 0;
    while let Some(heap) = heaps.pop() {
        visited += 1;
        if visited > 64 || heap.len() < 6 {
            return Err(BAD);
        }
        let p = le32(&heap[heap.len() - 4..]);
        let dir = heap
            .get(p..heap.len() - 4)
            .filter(|s| s.len() >= 2)
            .ok_or(BAD)?;
        let n = le16(dir);
        if n > 256 || 2 + n * 10 > dir.len() {
            return Err(BAD);
        }
        for e in dir[2..].chunks_exact(10).take(n) {
            let id = le16(e);
            if id & 0xc000 != 0 {
                continue;
            }
            let size = le32(&e[2..]);
            let pos = le32(&e[6..]);
            let val = heap.get(pos..pos + size).ok_or(BAD)?;
            if matches!(id & 0x3800, 0x2800 | 0x3000) {
                heaps.push(val);
            } else if matches!(
                id,
                0x1031 | 0x1835 | 0x2005 | 0x080a | 0x1810 | 0x102c | 0x10a9 | 0x102a
            ) {
                tags.push((id, val));
            }
        }
    }
    Ok(tags)
}

fn prefix_table(book: &[u16]) -> Vec<u16> {
    let mut lut = vec![0; 65536];
    let mut start = 0;
    for &word in book {
        let end = start + (65536 >> (word >> 8));
        lut[start..end].fill(word);
        start = end;
    }
    lut
}

struct Entropy<'a> {
    bytes: &'a [u8],
    bits: u64,
    n: u32,
}

impl Entropy<'_> {
    fn next(&mut self, lut: &[u16]) -> Res<(u8, i32)> {
        if self.n < 28 {
            while self.n <= 56 && !self.bytes.is_empty() {
                let v = self.bytes[0];
                self.bytes = &self.bytes[1..];
                if v == 255 {
                    if self.bytes.first() == Some(&0xd9) {
                        self.bytes = &[];
                        break;
                    }
                    if self.bytes.first() != Some(&0) {
                        return Err(BAD);
                    }
                    self.bytes = &self.bytes[1..];
                }
                self.bits = (self.bits << 8) | v as u64;
                self.n += 8;
            }
        }
        if self.n == 0 {
            return Err(BAD);
        }
        let prefix = (self.bits << (64 - self.n)) >> 48;
        let item = lut[prefix as usize] as u32;
        let code = (item & 255) as u8;
        let length = if code == 0xff { 0 } else { item & 15 };
        if item == 0 || self.n < (item >> 8) + length {
            return Err(BAD);
        }
        self.n -= (item >> 8) + length;
        let mask = (1i32 << length) - 1;
        let value = (self.bits >> self.n) as i32 & mask;
        Ok((
            code,
            if value <= mask / 2 {
                value - mask
            } else {
                value
            },
        ))
    }
}

pub fn decode(
    input: &mut crate::mapped::Input,
    data: &[u8],
    dim: usize,
    limit: usize,
) -> Res<Sensor> {
    let tags = metadata(data)?;
    let tag = |id| {
        tags.iter()
            .find(|t| t.0 == id)
            .map(|t| t.1)
            .unwrap_or_default()
    };
    let name = tag(0x080a)
        .split(|&a| a == 0)
        .nth(1)
        .and_then(|s| std::str::from_utf8(s).ok())
        .unwrap_or("Canon");
    let strip = tag(0x2005);
    let pro70 = name == "Canon PowerShot Pro70";
    let (w, h) = if pro70 {
        (1552, 1024)
    } else {
        let dims = tag(0x1031).get(..6).ok_or(BAD)?;
        (le16(&dims[2..]), le16(&dims[4..]))
    };
    bounds(w, h, dim, limit)?;
    let pixels = if pro70 {
        // 10-bit MSB first within little endian 16-bit words.
        if strip.len() != w * h * 10 / 8 {
            return Err(BAD);
        }
        let mut result = vec![0; w * h];
        for (part, dst) in strip.chunks(40960).zip(result.chunks_mut(32768)) {
            for (chunk, out) in input
                .read(part)?
                .chunks_exact(10)
                .zip(dst.chunks_exact_mut(8))
            {
                let value = chunk
                    .chunks_exact(2)
                    .fold(0u128, |a, b| (a << 16) | le16(b) as u128);
                for (i, v) in out.iter_mut().enumerate() {
                    *v = ((value >> (70 - i * 10)) & 1023) as u16;
                }
            }
        }
        result
    } else {
        let id = le32(tag(0x1835).get(..4).ok_or(BAD)?).min(2);
        compressed(input, strip, w, h, id)?
    };

    let wb = tag(0x10a9);
    let mode = tag(0x102a).get(14..16).map(le16).unwrap_or(0);
    let preset = match mode {
        1..=5 => mode,
        8 => 6,
        6 if wb.len() >= 82 => 7,
        9 if wb.len() >= 82 => 8,
        _ => 0,
    };
    let multipliers = if let Some(gg) = tag(0x102c)
        .get(120..128)
        .filter(|_| name == "Canon PowerShot G1")
    {
        [4, 6, 0].map(|i| le16(&gg[i..]) as f32)
    } else {
        [2, 4, 8].map(|index| {
            wb.get(index + preset * 8..index + preset * 8 + 2)
                .map(le16)
                .unwrap_or(0) as f32
        })
    };
    let flip = match tag(0x1810).get(12..16).map(le32) {
        Some(90) => 6,
        Some(180) => 3,
        Some(270) => 8,
        _ => 1,
    };
    let mut s = Sensor {
        white_level: 65535.,
        name: name.to_owned(),
        codec: "CRW",
        w,
        h,
        area: [0, 0, w, h],
        flip,
        colors: [0, 1, 1, 2],
        channels: 1,
        xtrans: None,
        pixels,
        black: 0.,
        wb: multipliers,
        matrix: [1.65, -0.45, -0.2, -0.15, 1.45, -0.30, 0.02, -0.44, 1.42],
    };
    s.calibrate();
    Ok(s)
}
#[rustfmt::skip]
const DC: [[u16;13];3] = [
    [
        0x0204,0x0303,0x0305,0x0306,0x0302,0x0407,0x0401,0x0508,0x0509,0x0500,0x060a,0x070b,0x07ff,
    ],
    [
        0x0203,0x0202,0x0304,0x0301,0x0405,0x0400,0x0406,0x0507,0x0609,0x0708,0x080a,0x090b,0x09ff,
    ],
    [
        0x0306,0x0305,0x0307,0x0304,0x0308,0x0303,0x0409,0x0402,0x0400,0x050a,0x0601,0x070b,0x07ff,
    ],
];
#[rustfmt::skip]
const AC: [[u16;162];3] = [
    [
        0x0203,0x0204,0x0302,0x0305,0x0401,0x0406,0x0507,0x0608,0x0612,0x0613,0x0611,0x0714,0x0709,
        0x0815,0x0922,0x0900,0x0a21,0x0a16,0x0a0a,0x0af0,0x0a23,0x0b17,0x0c24,0x1031,0x1032,0x1018,
        0x1019,0x1033,0x1025,0x1041,0x1034,0x1042,0x1035,0x1051,0x1036,0x1037,0x1038,0x1029,0x1079,
        0x1026,0x101a,0x1039,0x1056,0x1057,0x1028,0x1027,0x1052,0x1055,0x1058,0x1043,0x1076,0x1059,
        0x1077,0x1054,0x1061,0x10f9,0x1071,0x1078,0x1075,0x1096,0x1097,0x1049,0x10b7,0x1053,0x10d7,
        0x1074,0x10b6,0x1098,0x1047,0x1048,0x1095,0x1069,0x1099,0x1091,0x10fa,0x10b8,0x1068,0x10b5,
        0x10b9,0x10d6,0x10f7,0x10d8,0x1067,0x1046,0x1045,0x1094,0x1089,0x10f8,0x1081,0x10d5,0x10f6,
        0x10b4,0x1088,0x10b1,0x102a,0x1044,0x1072,0x10d9,0x1087,0x1066,0x10d4,0x10f5,0x103a,0x10a7,
        0x1073,0x10a9,0x10a8,0x1086,0x1062,0x10c7,0x1065,0x10c8,0x10c9,0x10a1,0x10f4,0x10d1,0x10e9,
        0x105a,0x1092,0x1085,0x10a6,0x10e7,0x1093,0x10e8,0x10c1,0x10c6,0x107a,0x1064,0x10e1,0x104a,
        0x106a,0x10e6,0x10b3,0x10f1,0x10d3,0x10a5,0x108a,0x10b2,0x109a,0x10ba,0x1084,0x10a4,0x1063,
        0x10e5,0x10c5,0x10f3,0x10d2,0x10c4,0x1082,0x10aa,0x10da,0x10e4,0x10f2,0x10ca,0x1083,0x10a3,
        0x10a2,0x10c3,0x10ea,0x10c2,0x10e2,0x10e3,
    ],
    [
        0x0202,0x0203,0x0301,0x0304,0x0405,0x0512,0x0511,0x0506,0x0513,0x0607,0x0708,0x0714,0x0722,
        0x0709,0x0821,0x0900,0x0923,0x0915,0x0a31,0x0a32,0x0a0a,0x0b16,0x10f0,0x1024,0x1033,0x1041,
        0x1042,0x1019,0x1017,0x1025,0x1018,0x1051,0x1034,0x1043,0x1052,0x1029,0x1035,0x1061,0x1039,
        0x1071,0x1062,0x1036,0x1053,0x1026,0x1038,0x101a,0x1037,0x1081,0x1027,0x1091,0x1079,0x1055,
        0x1045,0x1028,0x1072,0x1059,0x10a1,0x10b1,0x1044,0x1069,0x1054,0x1058,0x10d1,0x10fa,0x1057,
        0x10e1,0x10f1,0x10b9,0x1049,0x1047,0x1063,0x106a,0x10f9,0x1056,0x1046,0x10a8,0x102a,0x104a,
        0x1078,0x1099,0x103a,0x1075,0x1074,0x1086,0x1065,0x10c1,0x1076,0x10b6,0x1096,0x10d6,0x1089,
        0x1085,0x10c9,0x10f5,0x1095,0x10b4,0x10c7,0x10f7,0x108a,0x1097,0x10b8,0x1073,0x10b7,0x10d8,
        0x10d9,0x1087,0x10a7,0x107a,0x1048,0x1082,0x1084,0x10ea,0x10f4,0x10a6,0x10c5,0x105a,0x1094,
        0x10a4,0x10c6,0x1092,0x10c3,0x1068,0x10b5,0x10c8,0x10e4,0x10e5,0x10e6,0x10e9,0x10a2,0x10a3,
        0x10e3,0x10c2,0x1066,0x1067,0x1093,0x10aa,0x10d4,0x10d5,0x10e7,0x10f8,0x1088,0x109a,0x10d7,
        0x1077,0x10c4,0x1064,0x10e2,0x1098,0x10a5,0x10ca,0x10da,0x10e8,0x10f3,0x10f6,0x10a9,0x10b2,
        0x10b3,0x10f2,0x10d2,0x1083,0x10ba,0x10d3,
    ],
    [
        0x0304,0x0305,0x0303,0x0306,0x0302,0x0307,0x0401,0x0408,0x0509,0x0612,0x0613,0x0614,0x0711,
        0x0715,0x070a,0x0816,0x0817,0x09f0,0x0900,0x0922,0x0921,0x0918,0x0a23,0x0b19,0x0b24,0x0c32,
        0x0c31,0x0d25,0x0d33,0x0d38,0x0d37,0x0d34,0x0d35,0x0d36,0x0d39,0x0e79,0x0e57,0x0e58,0x0e59,
        0x0e28,0x0e56,0x0e78,0x0e27,0x0e41,0x0e29,0x1077,0x1026,0x1042,0x1076,0x1099,0x101a,0x1055,
        0x1098,0x1097,0x10f9,0x1048,0x1054,0x1096,0x1089,0x1047,0x10b7,0x1049,0x10fa,0x1075,0x1068,
        0x10b6,0x1067,0x1069,0x10b9,0x10b8,0x10d8,0x1052,0x10d7,0x1088,0x10b5,0x1074,0x1051,0x1046,
        0x10d9,0x10f8,0x103a,0x10d6,0x1087,0x1045,0x107a,0x1095,0x10d5,0x10f6,0x1086,0x10b4,0x10a9,
        0x1094,0x1053,0x102a,0x10a8,0x1043,0x10f5,0x10f7,0x10d4,0x1066,0x10a7,0x105a,0x1044,0x108a,
        0x10c9,0x10e8,0x10c8,0x10e7,0x109a,0x106a,0x1073,0x104a,0x1061,0x10c7,0x10f4,0x10c6,0x1065,
        0x10e9,0x1072,0x10e6,0x1071,0x1091,0x1093,0x10a6,0x10da,0x1092,0x1085,0x1062,0x10f3,0x10c5,
        0x10b2,0x10a4,0x1084,0x10ba,0x1064,0x10a5,0x10b3,0x10d2,0x1081,0x10e5,0x10d3,0x10aa,0x10c4,
        0x10ca,0x10f2,0x10b1,0x10e4,0x10d1,0x1083,0x1063,0x10ea,0x10c3,0x10e2,0x1082,0x10f1,0x10a3,
        0x10c2,0x10a1,0x10c1,0x10e3,0x10a2,0x10e1,
    ],
];

fn compressed(
    input: &mut crate::mapped::Input,
    strip: &[u8],
    w: usize,
    h: usize,
    id: usize,
) -> Res<Vec<u16>> {
    if w % 2 != 0 || (w * h) % 64 != 0 {
        return Err(BAD);
    }
    let probe = strip.get(514..).ok_or(BAD)?;
    // The Huffman stream stuffs a zero after FF. An unstuffed low-bit
    // plane, when present, precedes the compressed 10-bit samples.
    let mut has_low = true;
    for p in probe.windows(2).take(15843).filter(|v| v[0] == 255) {
        has_low = p[1] != 0;
        if has_low {
            break;
        }
    }
    let lo = if has_low { w * h / 4 } else { 0 };
    let body = probe.get(lo..).ok_or(BAD)?;
    let mut low = input.fork();
    let (mut bits, mut n, mut pos) = (0, 0, 0usize);
    let (dc, ac) = (prefix_table(&DC[id]), prefix_table(&AC[id]));
    let mut pixels = vec![0u16; w * h];
    let (mut carry, mut col, mut prev) = (0, 0, [512; 2]);
    for (i, block) in pixels.chunks_exact_mut(64).enumerate() {
        let codes = input.row(body, pos, 1024)?;
        let mut entropy = Entropy {
            bytes: codes,
            bits,
            n,
        };
        let mut residual = [0; 64];
        let mut x = 0;
        while x < 64 {
            let (token, delta) = entropy.next(if x == 0 { &dc } else { &ac })?;
            if token == 0 && x > 0 {
                break;
            }
            if token != 0xff {
                x += (token >> 4) as usize;
                if x < 64 {
                    residual[x] = delta;
                }
            }
            x += 1;
        }
        pos += codes.len() - entropy.bytes.len();
        bits = entropy.bits;
        n = entropy.n;
        let extra = if has_low {
            low.read(strip.get(16 * i..16 * i + 16).ok_or(BAD)?)?
        } else {
            &[]
        };
        carry += residual[0];
        residual[0] = carry;
        for j in 0..64 {
            if col == w {
                prev = [512; 2];
                col = 0;
            }
            let sample = prev[j % 2] + residual[j];
            if !(0..1024).contains(&sample) {
                return Err(BAD);
            }
            prev[j % 2] = sample;
            col += 1;
            let mut v = sample as u16;
            if has_low {
                v = (v << 2) | ((extra[j / 4] >> (2 * (j % 4))) & 3) as u16;
                if w == 2672 && v < 512 {
                    v += 2;
                }
            }
            block[j] = v;
        }
    }
    Ok(pixels)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn entropy_stuffed_byte_and_termination() {
        let lut = vec![0x800; 65536];
        let mut code = Entropy {
            bytes: &[0xff, 0, 0xff, 0xd9, 255, 0],
            bits: 0,
            n: 0,
        };
        assert_eq!(code.next(&lut), Ok((0, 0)));
        assert!(code.next(&lut).is_err());
        code.bytes = &[0xff, 0x19];
        assert!(code.next(&lut).is_err());
    }
}
