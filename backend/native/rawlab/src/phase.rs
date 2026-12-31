//! Phase One IIQ L and IIQ S (predictive compressed sensor strips).
//! Tag names: https://exiftool.org/TagNames/PhaseOne.html
//! Bitstream reference: https://github.com/LibRaw/LibRaw/blob/a8f6488f4403ea3bd8d7ec6b16e904b2e82b89b3/src/decoders/load_mfbacks.cpp
//! Reference based on Dave Coffin's dcraw, distributed by LibRaw under
//! LGPL 2.1 or CDDL 1.0. No runtime dependency on either implementation.
use crate::{
    decode::{bounds, Sensor},
    tiff::Tiff,
    Res,
};
const BAD: &str = "invalid Phase One IIQ";

fn header(data: &[u8]) -> Option<Tiff<'_>> {
    let start = data[..data.len().min(32)]
        .windows(8)
        .position(|p| p.starts_with(b"MMMMRaw") || p.starts_with(b"IIII") && p[5..] == *b"waR")?;
    Some(Tiff {
        data: &data[start..],
        le: data[start] == b'I',
    })
}
pub fn matches(data: &[u8]) -> bool {
    header(data).is_some()
}

// Each colour predictor carries its own residual width, updated once
// per 8-sample group. 14 is an escape to a 16-bit absolute sample.
fn line(bytes: &[u8], le: bool, lossy: bool, out: &mut [u16]) -> Res<()> {
    let strip = Tiff { data: bytes, le };
    let (mut off, mut reg, mut avail) = (0, 0u64, 0);
    let mut read = |n: usize| -> Res<usize> {
        if avail < n {
            reg = (reg << 32) | strip.u32(off).ok_or(BAD)? as u64;
            off += 4;
            avail += 32;
        }
        avail -= n;
        Ok((reg >> avail) as usize & ((1 << n) - 1))
    };
    let mut lengths = [0; 2];
    let mut last = [0i32; 2];
    for group in out.chunks_mut(8) {
        for width in &mut lengths {
            if group.len() < 8 {
                *width = 14;
                continue;
            }
            let mut run = 0;
            while run < 5 && read(1)? == 0 {
                run += 1;
            }
            if run > 0 {
                *width = [[8, 7], [6, 9], [11, 10], [5, 12], [14, 13]][run - 1][read(1)?];
            }
            if *width == 0 {
                return Err(BAD);
            }
        }
        for (i, value) in group.iter_mut().enumerate() {
            let n = lengths[i & 1];
            let v = if n == 14 {
                read(16)? as i32
            } else {
                last[i & 1] + read(n)? as i32 + 1 - (1 << (n - 1))
            };
            last[i & 1] = v;
            if !(0..=0xffff).contains(&v) {
                return Err(BAD);
            }
            // IIQ S compands the low codes. Prediction stays in code space.
            let linear = if lossy && v < 256 {
                ((v * v) as f32 / 3.969 + 0.5) as u16
            } else {
                v as u16
            };
            *value = linear << 2;
        }
    }
    Ok(())
}

pub fn decode(
    input: &mut crate::mapped::Input<'_>,
    data: &[u8],
    dim: usize,
    limit: usize,
) -> Res<Sensor> {
    let t = header(data).ok_or(BAD)?;
    let base = t.u32(8).ok_or(BAD)?;
    let n = t.u32(base).filter(|n| *n <= 8192).ok_or(BAD)?;
    let entries = t.data.get(base + 8..base + 8 + 16 * n).ok_or(BAD)?;
    let entry = |id| -> Option<(usize, usize)> {
        let item = entries
            .chunks_exact(16)
            .find(|b| Tiff { data: b, le: t.le }.u32(0) == Some(id))?;
        let a = Tiff {
            data: item,
            le: t.le,
        };
        Some((a.u32(12)?, a.u32(8)?))
    };
    let num = |id| entry(id).map(|(v, _)| v).unwrap_or(0);
    let field = |id| {
        let (offset, len) = entry(id)?;
        t.data.get(offset..offset + len)
    };
    let lossy = match num(0x10e) {
        3 => false,
        5 => true,
        _ => return Err("unsupported IIQ format"),
    };
    let (w, h) = (num(0x108), num(0x109));
    bounds(w, h, dim, limit)?;
    let mut area = [num(0x10a), num(0x10b), num(0x10c), num(0x10d)];
    if area[2] < 2 || area[3] < 2 || area[0] + area[2] > w || area[1] + area[3] > h {
        return Err("IIQ crop");
    }
    // IIQ defines RGGB relative to the active area. Our renderer indexes
    // the absolute sensor grid. Start on an even pixel without exposing
    // any masked columns or changing the bottom and right boundaries.
    let phase = (area[0] & 1) | ((area[1] & 1) << 1);
    for i in 0..2 {
        let skip = area[i] & 1;
        area[i] += skip;
        area[i + 2] -= skip;
        if area[i + 2] < 2 {
            return Err(BAD);
        }
    }
    let raw = field(0x10f).ok_or(BAD)?;
    let mut positions = Vec::with_capacity(h + 1);
    let index = Tiff {
        data: field(0x21c).ok_or(BAD)?,
        le: t.le,
    };
    for y in 0..h {
        positions.push((index.u32(4 * y).ok_or(BAD)?, y));
    }
    // Rows can be physically interleaved. Bound each row by the following
    // offset in storage order, then decode in independent output ranges.
    positions.sort_unstable();
    positions.push((raw.len(), h));
    let mut strips = vec![&[][..]; h];
    for pair in positions.windows(2) {
        let (begin, y) = pair[0];
        strips[y] = raw.get(begin..pair[1].0).ok_or(BAD)?;
    }
    // A group uses at most two 6-bit width updates plus 16 bits per pixel.
    // Ignore storage padding instead of allocating a window the size of a gap.
    let max_row = (w * 16 + (w / 8) * 12).div_ceil(32) * 4;
    let mut pixels = vec![0; w * h];
    let threads = std::thread::available_parallelism().map_or(1, |n| n.get().min(4));
    std::thread::scope(|scope| -> Res<()> {
        let mut workers = Vec::new();
        let rows = h.div_ceil(threads);
        for (src, dst) in strips.chunks(rows).zip(pixels.chunks_mut(rows * w)) {
            let mut reader = input.fork();
            workers.push(
                std::thread::Builder::new()
                    .spawn_scoped(scope, move || -> Res<()> {
                        for (bytes, row) in src.iter().zip(dst.chunks_mut(w)) {
                            line(reader.row(bytes, 0, max_row)?, t.le, lossy, row)?;
                        }
                        Ok(())
                    })
                    .map_err(|_| BAD)?,
            );
        }
        for job in workers {
            job.join().map_err(|_| BAD)??;
        }
        Ok(())
    })?;
    let name = field(0x301)
        .and_then(|s| s[..s.len().min(255)].split(|b| *b == 0).next())
        .and_then(|s| std::str::from_utf8(s).ok())
        .and_then(|s| s.split(" camera").next())
        .and_then(|s| s.split([',', '-']).next())
        .unwrap_or("Phase One")
        .trim()
        .to_string();
    let mut wb = [0.; 3];
    if let Some(bytes) = field(0x107) {
        let levels = Tiff {
            data: bytes,
            le: t.le,
        };
        for (i, x) in wb.iter_mut().enumerate() {
            let q = f32::from_bits(levels.u32(4 * i).ok_or(BAD)? as u32);
            if q.is_finite() && q > 0. {
                *x = q;
            }
        }
    }
    let mut s = Sensor {
        white_level: 65532.,
        name,
        codec: if lossy { "IIQ S" } else { "IIQ L" },
        w,
        h,
        area,
        flip: [1, 6, 8, 3][num(0x100) & 3],
        colors: [0, 1, 2, 3].map(|i| [0, 1, 1, 2][phase ^ i]),
        channels: 1,
        xtrans: None,
        pixels,
        black: num(0x21d) as f32,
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
    fn tails_are_absolute_and_must_fit() {
        for le in [false, true] {
            let input = if le { [0, 3, 0, 1] } else { [1, 0, 3, 0] };
            let mut pixels = [0; 2];
            line(&input, le, false, &mut pixels).unwrap();
            assert_eq!(pixels, [1024, 3072]);
            assert!(line(&input[..3], le, false, &mut pixels).is_err());
        }
    }
    #[test]
    fn short_mode_expands_low_values() {
        let mut pixels = [0; 2];
        line(&[0, 63, 0, 126], false, true, &mut pixels).unwrap();
        assert_eq!(pixels, [4000, 16000]);
    }
    #[test]
    fn predictor_width_must_be_initialized() {
        assert!(line(&[0xff; 24], true, false, &mut [0; 8]).is_err());
    }
}
