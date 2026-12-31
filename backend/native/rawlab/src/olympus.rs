//! OM System/Olympus ORF, unpacked, padded and predictive 12-bit modes.
//! Coding reference: LibRaw a8f6488f44, olympus14.cpp by Alex Tutubalin.
use crate::{
    decode::{bounds, Sensor},
    tiff::Tiff,
    Res,
};

const BAD: &str = "bad ORF";

#[derive(Default, Copy, Clone)]
struct Predictor {
    previous: u32,
    run: u32,
    carry: i32,
}

impl Predictor {
    #[inline]
    fn difference(&mut self, src: &[u8], pos: &mut usize) -> Res<i32> {
        let offset = *pos >> 3;
        let bytes = if let Some(s) = src.get(offset..offset + 8) {
            s.try_into().unwrap()
        } else {
            let rest = src.get(offset..).ok_or(BAD)?;
            let mut b = [0; 8];
            b[..rest.len()].copy_from_slice(rest);
            b
        };
        let word = u64::from_be_bytes(bytes) << (*pos & 7);
        let neg = (word as i64 >> 63) as i32;
        let fine = (word >> 61) as i32 & 3;
        let body = word << 3;
        let zeros = body.leading_zeros();
        let n = 32 - self.previous.leading_zeros();
        let k = if self.run >= 3 {
            2 + n.saturating_sub(2)
        } else {
            4 + n.saturating_sub(6)
        }
        .min(15);
        let (hi, skip) = if zeros >= 12 {
            ((((body << 12) >> 49) as u32) >> k, 12 + 15 - k + 1)
        } else {
            (zeros, zeros + 1)
        };
        let coarse = (hi << k) | ((body << skip) >> (64 - k)) as u32;
        *pos += (3 + skip + k) as usize;
        let signed = (coarse as i32 ^ neg) + self.carry;
        self.previous = coarse;
        self.carry = (self.carry + 3 * signed) >> 5;
        self.run = if coarse <= 16 { self.run + 1 } else { 0 };
        Ok(signed * 4 + fine)
    }
}

// Differential neighbourhood is separated by two pixels (same CFA color).
#[inline]
fn estimate(left: i32, up: i32, diag: i32) -> i32 {
    if diag <= left.min(up) {
        return left.max(up);
    }
    if diag >= left.max(up) {
        return left.min(up);
    }
    if (diag - left).abs().max((diag - up).abs()) <= 32 {
        (left + up) / 2
    } else {
        left + up - diag
    }
}

pub fn decode(
    input: &mut crate::mapped::Input,
    data: &[u8],
    dim: usize,
    limit: usize,
) -> Res<Sensor> {
    let (root, d) = Tiff::parse(data)?;
    let (w, h) = (d.num(256, 0), d.num(257, 0));
    bounds(w, h, dim, limit)?;
    let offsets = d.tag(273).ok_or(BAD)?;
    let sizes = d.tag(279).ok_or(BAD)?;
    if offsets.count() != sizes.count() || d.num(258, 0) != 16 || d.num(259, 0) != 1 {
        return Err(BAD);
    }
    let strip = |i| {
        let off = offsets.val(i)?;
        data.get(off..off + sizes.val(i)?)
    };
    let note = root
        .t
        .dir(root.num(34665, 0))
        .and_then(|e| e.tag(37500))
        .ok_or(BAD)?
        .bytes;
    let params = if note.starts_with(b"OLYMP\0") {
        let pos = note.as_ptr() as usize - data.as_ptr() as usize;
        let sub = root
            .t
            .dir(pos + 8)
            .and_then(|m| m.tag(0x2040))
            .ok_or(BAD)?
            .bytes;
        root.t.dir(sub.as_ptr() as usize - data.as_ptr() as usize)
    } else {
        let n = Tiff {
            data: note,
            le: true,
        };
        let base = if note.starts_with(b"OM SYSTEM\0") {
            16
        } else if note.starts_with(b"OLYMPUS\0") {
            12
        } else {
            return Err(BAD);
        };
        n.dir(base).and_then(|m| n.dir(m.num(0x2040, 0)))
    }
    .ok_or(BAD)?;
    let mut s = Sensor {
        white_level: 65535.,
        name: root.text(272).to_owned(),
        codec: "ORF",
        w,
        h,
        area: [0, 0, w, h],
        flip: root.num(274, 1),
        channels: 1,
        colors: [0, 1, 1, 2],
        xtrans: None,
        pixels: Vec::new(),
        black: params.num(0x600, 0) as f32,
        wb: [0, 2, 1].map(|c| params.tag(0x100).and_then(|t| t.real(c)).unwrap_or(0.)),
        matrix: [1., 0., 0., 0., 1., 0., 0., 0., 1.],
    };
    if s.wb[1] == 0. {
        s.wb[1] = 256.;
    }
    s.calibrate();
    let rows = d.num(278, h).min(h);
    if rows == 0 || h.div_ceil(rows) != offsets.count() {
        return Err(BAD);
    }
    // Early ORF stores 10 little-endian 12-bit samples and one
    // padding byte per 16-byte packet. It still declares 16 bits/sample.
    if w % 10 == 0 && sizes.val(0) == Some(w * rows / 10 * 16) && params.num(0x611, 12) == 12 {
        s.codec = "ORF packed12";
        s.pixels = vec![0; w * h];
        for (i, dest) in s.pixels.chunks_mut(w * rows).enumerate() {
            let src = strip(i)
                .filter(|bytes| bytes.len() == dest.len() / 10 * 16)
                .ok_or(BAD)?;
            for (bytes, out) in src.chunks(65536).zip(dest.chunks_mut(40960)) {
                for (packet, group) in input
                    .read(bytes)?
                    .chunks_exact(16)
                    .zip(out.chunks_exact_mut(10))
                {
                    for (pair, p) in packet.chunks_exact(3).zip(group.chunks_exact_mut(2)) {
                        p[0] = u16::from_le_bytes([pair[0], pair[1] & 15]);
                        p[1] = u16::from_le_bytes([pair[1], pair[2]]) >> 4;
                    }
                }
            }
        }
        return Ok(s);
    }
    if sizes.val(0) == Some(w * rows * 2) {
        if params.num(0x611, 12) != 12 {
            return Err(BAD);
        }
        s.codec = "ORF unpacked";
        s.pixels = vec![0; w * h];
        for (i, chunk) in s.pixels.chunks_mut(w * rows).enumerate() {
            let strip = strip(i).ok_or(BAD)?;
            if strip.len() != 2 * chunk.len() {
                return Err(BAD);
            }
            for (part, dst) in strip.chunks(65536).zip(chunk.chunks_mut(32768)) {
                for (v, b) in dst.iter_mut().zip(input.read(part)?.chunks_exact(2)) {
                    *v = u16::from_le_bytes([b[0], b[1]]) >> 4;
                }
            }
        }
        return Ok(s);
    }
    let src = strip(0).ok_or(BAD)?;
    let profile = [0, 5, 0, 2, 5, 4, 3, 2, 3, 4, 7, 15, 12, 5];
    if (0x640..=0x649)
        .chain(0x650..=0x653)
        .zip(profile)
        .any(|(tag, x)| params.num(tag, x) != x)
        || params.num(0x611, 12) != 12
        || offsets.count() != 1
    {
        return Err("unsupported ORF coding");
    }
    let codes = src
        .strip_prefix(&[0, 0, 0, 0, 1, 0, 0])
        .ok_or("ORF header")?;
    let mut bit = 0;
    s.pixels = vec![0; w * h];
    for y in 0..h {
        let offset = bit / 8;
        bit &= 7;
        let line = input.row(codes, offset, w * 4 + 8)?;
        let mut ctx = [Predictor::default(); 2];
        let mut left = [0; 2];
        for x in 0..w {
            let i = y * w + x;
            let up = if y < 2 { 0 } else { s.pixels[i - 2 * w] as i32 };
            let diag = if y < 2 || x < 2 {
                0
            } else {
                s.pixels[i - 2 * w - 2] as i32
            };
            let value = estimate(left[x & 1], up, diag) + ctx[x & 1].difference(line, &mut bit)?;
            if !(0..4096).contains(&value) {
                return Err("ORF range");
            }
            s.pixels[i] = value as u16;
            left[x & 1] = value;
        }
        bit += offset * 8;
        if bit > codes.len() * 8 {
            return Err("short ORF");
        }
    }
    Ok(s)
}
