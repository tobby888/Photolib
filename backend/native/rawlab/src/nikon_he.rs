// Format reference: LibRaw a8f6488f44, src/decoders/nikonhe.cpp.
// Nikon HE 14-bit, 5H/1V, VCGH, separate signs and uniform quantization.
use crate::{mapped::Input, Res};
const BAD: &str = "invalid Nikon HE data";
struct Bits<'a>(&'a [u8], usize);
fn take<'a>(src: &mut &'a [u8], n: usize) -> Res<&'a [u8]> {
    let (a, b) = src.split_at_checked(n).ok_or(BAD)?;
    *src = b;
    Ok(a)
}
impl Bits<'_> {
    #[inline]
    fn get(&mut self, n: usize) -> Res<usize> {
        let mut value = 0;
        for _ in 0..n {
            let b = *self.0.get(self.1 >> 3).ok_or(BAD)?;
            value = (value << 1) | ((b >> (7 - (self.1 & 7))) & 1) as usize;
            self.1 += 1;
        }
        Ok(value)
    }
    fn done(&self) -> bool {
        self.1.div_ceil(8) == self.0.len()
    }
}

fn gamma(data: &[u8]) -> Res<Vec<u16>> {
    let mut bits = Bits(data, 0);
    // Long packets, gamma version 1 with 14-bit sensor and 16-bit intermediate.
    if bits.get(13)? != 0xa11 || bits.get(16)? != 0x0e10 {
        return Err(BAD);
    }
    let base = (bits.get(13)? & !3) as i64;
    if bits.get(2)? != 1 {
        return Err(BAD);
    }
    bits.get(18)?; // Linear slope, unused in the inverse-root mode.
    let slope = bits.get(18)? as i64;
    let center = bits.get(16)? as i64;
    if bits.get(8)? != 7 {
        return Err(BAD);
    }
    Ok((0..65536i64)
        .map(|x| {
            let d = x - center;
            let t = if d <= 0 {
                base - ((d * d + 32768) >> 16)
            } else {
                let q = (d * slope + 32768) >> 16;
                base + ((q * q + 32768) >> 16)
            };
            ((t + 2) >> 2).clamp(0, 16383) as u16
        })
        .collect())
}
struct Band {
    width: usize,
    gtli: usize,
    mode: usize,
    prev: Vec<usize>,
}
impl Band {
    fn decode(
        &mut self,
        raw: bool,
        reset: bool,
        streams: &mut [Bits; 4],
        out: &mut [i32],
    ) -> Res<()> {
        let [sig, g, d, s] = streams;
        let t = self.gtli;
        let mut zero = false;
        for (i, (v, chunk)) in self.prev.iter_mut().zip(out.chunks_mut(4)).enumerate() {
            if !raw && self.mode & 2 != 0 && i % 8 == 0 {
                zero = sig.get(1)? != 0
            }
            *v = if raw {
                g.get(4)?.max(t)
            } else {
                let mut code = 0;
                if !zero {
                    while g.get(1)? != 0 {
                        code += 1;
                        if code > 30 {
                            return Err(BAD);
                        }
                    }
                }
                // Vertical GCLI residuals zigzag down to the truncation level.
                let m = if !reset && self.mode & 1 != 0 {
                    t.max(*v)
                } else {
                    t
                };
                if code > 2 * (m - t) {
                    t + code
                } else if code & 1 == 1 {
                    m - (code + 1) / 2
                } else {
                    m + code / 2
                }
            };
            if *v > 15 {
                return Err(BAD);
            }
            let n = *v - t;
            if n == 0 {
                chunk.fill(0);
                continue;
            }
            // A bitplane occupies one MSB-first nibble. Spread its four bits
            // into 16-bit lanes, one lane per coefficient, before scaling.
            let mut pack = 0u64;
            for _ in 0..n {
                let byte = *d.0.get(d.1 / 8).ok_or(BAD)?;
                let bits = ((byte >> (4 - (d.1 & 4))) & 15) as u64;
                d.1 += 4;
                pack = (pack << 1) | (((bits * 0x0008000400020001) & 0x0008000800080008) >> 3);
            }
            // Inverse uniform quantization in Q16, then four fractional bits.
            let multiplier = 65536 + 65536 / ((2u32 << n) - 1);
            for lane in 0..4 {
                let val =
                    (((pack >> (lane * 16)) as u16 as u32 * multiplier) >> (16 - t)) as i32 * 16;
                let val = if val != 0 && s.get(1)? != 0 {
                    -val
                } else {
                    val
                };
                if lane < chunk.len() {
                    chunk[lane] = val
                }
            }
        }
        Ok(())
    }
}

fn lift(a: &mut [i32], temp: &mut [i32]) {
    temp[..a.len()].copy_from_slice(a);
    let (lo, hi) = temp[..a.len()].split_at(a.len().div_ceil(2));
    for (i, &v) in lo.iter().enumerate() {
        a[2 * i] = v - ((hi[i.saturating_sub(1)] + hi[i.min(hi.len() - 1)] + 2) >> 2);
    }
    for (i, &v) in hi.iter().enumerate() {
        a[2 * i + 1] = v + ((a[2 * i] + a[2 * (i + 1).min(lo.len() - 1)]) >> 1);
    }
}

fn packet(
    src: &mut &[u8],
    bands: &mut [Band],
    reset: bool,
    row: &mut [i32],
    temp: &mut [i32],
) -> Res<()> {
    let mut hdr = Bits(take(src, 7)?, 0);
    let raw = hdr.get(1)? != 0;
    let dl = hdr.get(20)?;
    let gl = hdr.get(20)?;
    let sl = hdr.get(15)?;
    let sigbits = bands
        .iter()
        .filter(|b| !raw && b.mode & 2 != 0)
        .map(|b| b.width.div_ceil(32))
        .sum::<usize>();
    let mut streams = [
        Bits(take(src, sigbits.div_ceil(8))?, 0),
        Bits(take(src, gl)?, 0),
        Bits(take(src, dl)?, 0),
        Bits(take(src, sl)?, 0),
    ];
    let mut pos = 0;
    for b in bands {
        let next = pos + b.width;
        b.decode(raw, reset, &mut streams, &mut row[pos..next])?;
        if pos != 0 {
            lift(&mut row[..next], temp)
        }
        pos = next;
    }
    if !streams.iter().all(Bits::done) {
        return Err(BAD);
    }
    Ok(())
}

type Row = [Vec<i32>; 4];
pub fn decode(
    input: &mut Input,
    data: &[u8],
    width: usize,
    height: usize,
    bits: usize,
) -> Res<Vec<u16>> {
    if bits != 14
        || width % 2 != 0
        || height % 4 != 0
        || width < 64
        || data.len() < 149
        || data[2..6] != [0xff, 0x50, 0, 34]
        || data[38..42] != [0xff, 0x12, 0, 39]
        || data[42..46] != (data.len() as u32).to_be_bytes()
        || data[50..52] != (width as u16).to_be_bytes()
        || data[52..54] != (height as u16).to_be_bytes()
        || data[54..66] != [0, 0, 0, 16, 4, 4, 8, 18, 0x44, 0x10, 0x51, 0x14]
        || data[79..99]
            != [
                0xff, 0x13, 0, 14, 14, 0x11, 0x51, 14, 0x11, 0x51, 14, 0x11, 0, 14, 0x11, 0x51,
                0xff, 0x14, 0, 52,
            ]
    {
        return Err("unsupported Nikon HE profile");
    }
    let curve = gamma(&data[66..79])?;
    let w = width / 2;
    let h = height / 2;
    let mut out = vec![0; width * height];
    let [mut prev_even, mut prev_odd, mut even, mut odd]: [Row; 4] =
        std::array::from_fn(|_| std::array::from_fn(|_| vec![0; w]));
    let mut green: [[Vec<i32>; 3]; 2] =
        std::array::from_fn(|_| std::array::from_fn(|_| vec![0; w]));
    // The current row supplies the lower neighbours for the previous
    // Bayer pair. Mirror at both ends by passing the boundary row twice.
    let mut push = |prev: &Row, cur: &Row, y: usize| {
        let [old, new] = &mut green;
        let [old_y, old_g0, old_g1] = old;
        let [new_y, new_g0, new_g1] = new;
        let [_, cr, yh, cb] = prev;
        let [yl_next, cr_next, yh_next, cb_next] = cur;
        if y < h {
            for x in 0..w {
                let right = (x + 1).min(w - 1);
                new_y[x] = yl_next[x] - ((yh[x] + yh[right] + yh_next[x] + yh_next[right]) >> 3);
                new_g0[x] = new_y[x] - ((cb[x] + cb_next[x] + cr_next[x] + cr_next[right]) >> 3);
            }
        }
        if y > 0 {
            let (y_below, green_below) = if y == h {
                (&*old_y, &*old_g0)
            } else {
                (&*new_y, &*new_g0)
            };
            for x in 0..w {
                let left = x.saturating_sub(1);
                new_g1[x] = ((old_y[x] + old_y[left] + y_below[x] + y_below[left]) >> 2) + yh[x]
                    - ((cb[left] + cb[x] + cr[x] + cr_next[x]) >> 3);
            }
            let green_above = if y == 1 { &*new_g1 } else { &*old_g1 };
            let dst = &mut out[(y - 1) * 4 * w..y * 4 * w];
            let cv = |v: i32| curve[(v + 32768).clamp(0, 65535) as usize];
            for x in 0..w {
                let g0 = old_g0[x];
                let g1 = new_g1[x];
                let red = ((g1 + g0 + old_g0[x.saturating_sub(1)] + green_above[x]) >> 2) + cr[x];
                let blue = ((g1 + g0 + new_g1[(x + 1).min(w - 1)] + green_below[x]) >> 2) + cb[x];
                dst[2 * x] = cv(red);
                dst[2 * x + 1] = cv(g0);
                dst[2 * w + 2 * x] = cv(g1);
                dst[2 * w + 2 * x + 1] = cv(blue);
            }
        }
        green.swap(0, 1);
    };
    // Eight packets share 25 subbands. Yh has no wavelet transform, and
    // its two packets use one predictor, even at the start of a slice.
    let ranges = [0..6, 6..12, 12..13, 13..19, 19..21, 21..23, 12..13, 23..25];
    let mut bands: Vec<Band> = vec![];
    for (packet, r) in ranges.iter().enumerate() {
        if packet == 6 {
            continue;
        }
        for i in 0..r.len() {
            let width = if i == 0 {
                w.div_ceil(1 << (r.len() - 1))
            } else {
                w.div_ceil(1 << (r.len() - i - 1)) / 2
            };
            bands.push(Band {
                width,
                mode: 0,
                gtli: 0,
                prev: vec![0; width.div_ceil(4)],
            });
        }
    }
    let mut offset = 149;
    let mut temp = vec![0; w];
    for pair in 0..h / 2 {
        let reset = pair % 16 == 0;
        if reset {
            let tag = input.row(data, offset, 6)?;
            if tag.get(..4) != Some(&[0xff, 0x20, 0, 4])
                || tag[4..] != (pair as u16 / 16).to_be_bytes()
            {
                return Err(BAD);
            }
            offset += 6;
        }
        let mut head = Bits(input.row(data, offset, 12)?, 0);
        let len = head.get(24)?;
        let q = head.get(8)?;
        let r = head.get(8)?;
        for (i, b) in bands.iter_mut().enumerate() {
            b.mode = head.get(2)?;
            b.gtli = q
                .saturating_sub(
                    data[99 + i * 2] as usize + usize::from((data[100 + 2 * i] as usize) < r),
                )
                .min(15);
        }
        offset += 12;
        let mut src = input.read(data.get(offset..offset + len).ok_or(BAD)?)?;
        for (idx, r) in ranges.iter().enumerate() {
            let row = if idx < 4 {
                &mut even[idx]
            } else {
                &mut odd[idx - 4]
            };
            packet(
                &mut src,
                &mut bands[r.clone()],
                reset && idx != 6,
                row,
                &mut temp,
            )?;
        }
        offset += len;
        // Invert vertical 5/3 with one pair of lookahead, leaving Yh intact.
        // Slice boundaries reset the entropy predictor, never the lifting filter.
        for c in [0, 1, 3] {
            let up = if pair == 0 { &odd[c] } else { &prev_odd[c] };
            for x in 0..w {
                even[c][x] -= (up[x] + odd[c][x] + 2) >> 2
            }
            if pair > 0 {
                for x in 0..w {
                    prev_odd[c][x] += (prev_even[c][x] + even[c][x]) >> 1
                }
            }
        }
        if pair == 0 {
            push(&even, &even, 0)
        } else {
            push(&prev_even, &prev_odd, pair * 2 - 1);
            push(&prev_odd, &even, pair * 2);
        }
        std::mem::swap(&mut prev_even, &mut even);
        std::mem::swap(&mut prev_odd, &mut odd);
    }
    if data.get(offset..) != Some(&[0xff, 0x11]) {
        return Err(BAD);
    }
    for c in [0, 1, 3] {
        for x in 0..w {
            prev_odd[c][x] += prev_even[c][x]
        }
    }
    push(&prev_even, &prev_odd, h - 1);
    push(&prev_odd, &prev_odd, h);
    Ok(out)
}
