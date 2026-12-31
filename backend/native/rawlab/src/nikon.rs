//! Nikon compressed CFA strips, TIFF compression 34713. Format reference for
//! MakerNote fields and the six NEF code alphabets: LibRaw a8f6488f44,
//! src/decoders/decoders_dcraw.cpp (nikon_read_curve, nikon_load_raw).
//! Only the destination sensor plane scales with the number of pixels.
use crate::{tiff::Tiff, Res};
const BAD: &str = "invalid NEF compression information";

pub(crate) fn maker(file: &[u8]) -> Option<crate::tiff::Dir<'_>> {
    let t = Tiff {
        data: file,
        le: file.starts_with(b"II"),
    };
    let root = t.dir(t.u32(4)?)?;
    let exif = t.dir(root.tag(0x8769)?.val(0)?)?;
    let note = exif.tag(0x927c)?.bytes;
    if !note.starts_with(b"Nikon\0\x02") {
        return None;
    }
    let data = note.get(10..)?;
    let n = Tiff {
        data,
        le: data.starts_with(b"II"),
    };
    if n.u16(2)? != 42 {
        return None;
    }
    n.dir(n.u32(4)?)
}

fn compression(file: &[u8]) -> Option<Tiff<'_>> {
    let dir = maker(file)?;
    let tag = dir.tag(0x96).or_else(|| dir.tag(0x8c))?;
    Some(Tiff {
        data: tag.bytes,
        le: dir.t.le,
    })
}

// Canonical NEF prefixes in code order. Each triplet encodes prefix length,
// low bits omitted by the quantizer, and differential category (in nibbles).
fn codebook(depth: usize, lossless: bool, bottom: bool) -> [u16; 2048] {
    let symbols: &[u16] = match (depth, lossless, bottom) {
        (12, true, _) => &[
            0x205, 0x304, 0x306, 0x303, 0x307, 0x402, 0x408, 0x501, 0x509, 0x500, 0x60a, 0x70b,
            0x70c,
        ],
        (14, true, _) => &[
            0x207, 0x306, 0x308, 0x305, 0x309, 0x404, 0x40a, 0x503, 0x50b, 0x60c, 0x602, 0x600,
            0x701, 0x80d, 0x80e,
        ],
        (12, _, false) => &[
            0x205, 0x304, 0x303, 0x306, 0x302, 0x307, 0x401, 0x500, 0x608, 0x709, 0x80b, 0x90a,
            0xa0c, 0xa00,
        ],
        (12, _, true) => &[
            0x239, 0x35a, 0x338, 0x327, 0x316, 0x305, 0x404, 0x503, 0x602, 0x701, 0x800, 0x90b,
            0xa0c, 0xa0c,
        ],
        (14, _, false) => &[
            0x205, 0x306, 0x304, 0x307, 0x308, 0x403, 0x409, 0x402, 0x501, 0x600, 0x70a, 0x80b,
            0x90c, 0xa0d, 0xa0e,
        ],
        _ => &[
            0x208, 0x35c, 0x34b, 0x33a, 0x329, 0x307, 0x406, 0x505, 0x604, 0x703, 0x802, 0x901,
            0xa00, 0xb0d, 0xb0e,
        ],
    };
    let mut lut = [0; 2048];
    let mut i = 0;
    for &symbol in symbols {
        let prefix = symbol >> 8;
        let n = 2048 >> prefix;
        let payload = (symbol & 15) - (symbol >> 4 & 15);
        lut[i..i + n].fill(((prefix + payload) << 8) | (symbol & 255));
        i += n;
    }
    debug_assert_eq!(i, lut.len());
    lut
}

#[inline(always)]
fn difference(strip: &[u8], pos: &mut usize, table: &[u16; 2048]) -> Res<i32> {
    // Each symbol with payload fits in 25 bits, including the longest 14-bit code.
    let at = *pos >> 3;
    let bytes = if let Some(s) = strip.get(at..at + 4) {
        s.try_into().unwrap()
    } else {
        let tail = strip.get(at..).ok_or("short NEF strip")?;
        let mut tmp = [0; 4];
        tmp[..tail.len()].copy_from_slice(tail);
        tmp
    };
    let bits = u32::from_be_bytes(bytes) << (*pos & 7);
    let op = table[(bits >> 21) as usize];
    let width = op & 15;
    let omitted = (op >> 4) & 15;
    let used = op >> 8;
    *pos += used as usize;
    let limit = 1 << width;
    let value = ((bits >> (32 - used)) << omitted) as i32 & (limit - 1);
    let centered = value + ((1 << omitted) >> 1);
    Ok(if centered * 2 < limit {
        centered - limit + i32::from(omitted == 0)
    } else {
        centered
    })
}

pub fn decode(
    input: &mut crate::mapped::Input,
    file: &[u8],
    strip: &[u8],
    w: usize,
    h: usize,
    bits: usize,
    active_rows: usize,
) -> Res<Vec<u16>> {
    if !(2..=30000).contains(&w)
        || !(1..=30000).contains(&h)
        || w * h > 100_000_000
        || !(1..=h).contains(&active_rows)
        || !matches!(bits, 12 | 14)
        || strip.len() * 4 < w * h
    {
        return Err("bad NEF geometry or strip length");
    }
    if strip.starts_with(&[0xff, 0x10, 0xff, 0x50]) {
        return he::decode(input, strip, w, h, bits);
    }
    // The NEF compression tag also covers fixed-width 12/14-bit groups,
    // including D6 strips whose rows are padded to a 16-byte boundary.
    let stride = (w * bits / 8).next_multiple_of(16);
    if w * bits % 8 == 0 && strip.len() == stride * h {
        let mut plane = vec![0; w * h];
        for (src, dst) in strip.chunks_exact(stride).zip(plane.chunks_exact_mut(w)) {
            let src = input.read(src)?;
            if bits == 12 {
                for (b, p) in src.chunks_exact(3).zip(dst.chunks_exact_mut(2)) {
                    p[0] = u16::from_le_bytes([b[0], b[1] & 15]);
                    p[1] = (b[2] as u16) << 4 | (b[1] >> 4) as u16;
                }
            } else {
                for (b, p) in src.chunks_exact(7).zip(dst.chunks_exact_mut(4)) {
                    let mut bytes = [0; 8];
                    bytes[..7].copy_from_slice(b);
                    let packed = u64::from_le_bytes(bytes);
                    for (i, v) in p.iter_mut().enumerate() {
                        *v = ((packed >> (i * 14)) & 0x3fff) as u16;
                    }
                }
            }
        }
        return Ok(plane);
    }
    let info = compression(file).ok_or(BAD)?;
    let version = info.data.get(..2).ok_or(BAD)?;
    let lossless = version[0] == b'F';
    let offset = if version[0] == b'I' || version[1] == b'X' {
        2112
    } else {
        2
    };
    let mut seed = [[0; 2]; 2];
    for (i, v) in seed.iter_mut().flatten().enumerate() {
        *v = info.u16(offset + i * 2).ok_or(BAD)? as i32;
    }
    let mut split = 0;
    let mut limit = 1usize << bits;
    let mut curve: Vec<u16> = (0..limit as u16).collect();
    if !lossless {
        let count = info.u16(offset + 8).ok_or(BAD)?;
        let entry = |i| info.u16(offset + 10 + i * 2).ok_or(BAD);
        if matches!(version, [b'D', 0x20 | 0x40]) {
            split = info.u16(562).ok_or(BAD)?;
            if version[1] == 0x40 {
                limit /= 4;
            }
            if count < 2 || limit % (count - 1) != 0 {
                return Err(BAD);
            }
            let width = limit / (count - 1);
            for (i, block) in curve[..limit].chunks_mut(width).enumerate() {
                let left = entry(i)?;
                let right = entry(i + 1)?;
                for (x, val) in block.iter_mut().enumerate() {
                    *val = ((left * (width - x) + right * x) / width) as u16;
                }
            }
        } else {
            if count > limit + 1 {
                return Err(BAD);
            }
            for (i, val) in curve.iter_mut().take(count).enumerate() {
                *val = entry(i)? as u16;
            }
        }
        while limit > 2 && curve[limit - 2] == curve[limit - 1] {
            limit -= 1;
        }
    }
    let mut codes = codebook(bits, lossless, false);
    let mut result = vec![0u16; w * h];
    let mut pos = 0;
    let mut bias = 0;
    // The predictive decoder covers the active height but the full stored
    // width. Leave non-image rows at the foot of the allocated plane blank.
    for (y, row) in result.chunks_exact_mut(w).take(active_rows).enumerate() {
        if y > 0 && y == split {
            codes = codebook(bits, false, true);
            bias = 16;
        }
        let mut pred = seed[y & 1];
        let offset = pos / 8;
        pos &= 7;
        let line = input.row(strip, offset, w * 4 + 8)?;
        for (x, value) in row.iter_mut().enumerate() {
            let sample = pred[x & 1] + difference(line, &mut pos, &codes)?;
            if !(-bias..limit as i32 + bias).contains(&sample) {
                return Err("bad NEF predictor");
            }
            pred[x & 1] = sample;
            if x < 2 {
                seed[y & 1][x] = sample;
            }
            *value = curve[sample.clamp(0, curve.len() as i32 - 1) as usize];
        }
        pos += offset * 8;
        if pos > strip.len() * 8 {
            return Err("short NEF strip");
        }
    }
    Ok(result)
}

// Nikon small RAW stores two Y samples followed by shared Cb/Cr in a
// six-byte packet. Conversion constants and inverse response parameters:
// LibRaw a8f6488f44 src/{decoders/decoders_libraw.cpp,utils/open.cpp}.
pub fn small(
    input: &mut crate::mapped::Input<'_>,
    file: &[u8],
    strip: &[u8],
    mut s: crate::decode::Sensor,
) -> Res<crate::decode::Sensor> {
    let (w, h) = (s.w, s.h);
    if w < 2
        || w % 2 != 0
        || w * h > 32_000_000
        || strip.len() != 3 * w * h
        || maker(file).and_then(|d| d.tag(0x93)?.val(0)) != Some(8)
    {
        return Err("unsupported Nikon small RAW");
    }
    static RESPONSE: std::sync::OnceLock<[u16; 3073]> = std::sync::OnceLock::new();
    let curve = RESPONSE.get_or_init(|| {
        std::array::from_fn(|i| {
            let x = i as f64 / 3072.;
            let a = 0.0579342238397656;
            let b = 3.28163551282665;
            let c = 8.43136004842678;
            let d = 10.3533181861023;
            ((1. - (x * (a - x * (b - x * (c - d * x)))).exp()) * 16383.) as u16
        })
    });
    let pair = |b: &[u8]| {
        [
            u16::from_le_bytes([b[0], b[1] & 15]),
            (b[2] as u16) << 4 | (b[1] >> 4) as u16,
        ]
    };
    let rgb = |y: u16, cc: [u16; 2]| {
        let l = (y as f32 / 2549.).min(1.);
        let [u, v] = if l > 0.803 {
            [0.; 2]
        } else {
            cc.map(|v| (v as f32 - 1280.) / 1536. - 0.5)
        };
        [l + 1.402 * v, l - 0.34414 * u - 0.71414 * v, l + 1.772 * u]
            .map(|x| curve[(x.clamp(0., 1.) * 3072.) as usize])
    };
    s.pixels = vec![0; 3 * w * h];
    for (src, dst) in strip
        .chunks_exact(3 * w)
        .zip(s.pixels.chunks_exact_mut(3 * w))
    {
        let line = input.read(src)?;
        let mut uv = pair(&line[3..]);
        for (i, out) in dst.chunks_exact_mut(6).enumerate() {
            let packet = &line[i * 6..];
            let [y0, y1] = pair(packet);
            let next = packet.get(9..12).map(pair).unwrap_or(uv);
            let mid = [(uv[0] + next[0]) / 2, (uv[1] + next[1]) / 2];
            out[..3].copy_from_slice(&rgb(y0, uv));
            out[3..].copy_from_slice(&rgb(y1, mid));
            uv = next;
        }
    }
    // White balance was baked into the subsampled colour data by the camera.
    s.channels = 3;
    s.codec = "Nikon small RAW";
    s.black = 0.;
    s.white_level = 16383.;
    s.wb = [1.; 3];
    s.matrix = [1., 0., 0., 0., 1., 0., 0., 0., 1.];
    Ok(s)
}
#[path = "nikon_he.rs"]
mod he;
