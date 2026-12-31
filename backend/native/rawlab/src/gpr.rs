//! GoPro's single-tile DNG compression 9, VC-5 Bayer 12-bit log profile.
//! Format reference: https://github.com/gopro/gpr/tree/446c736a38fb14f51343605c0780d347dc602f89/source/lib
use crate::{decode::Sensor, Res};

// Codebook 17, transcribed as (prefix length, symbol) in bit-pattern order.
// Negative symbols denote zero runs. Symbol zero terminates a highpass band.
/*
Copyright 2018 GoPro, Inc.

Permission is hereby granted, free of charge, to any person obtaining a
copy of this software and associated documentation files (the "Software"),
to deal in the Software without restriction, including without limitation
the rights to use, copy, modify, merge, publish, distribute, sublicense,
and/or sell copies of the Software, and to permit persons to whom the
Software is furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included
in all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS
OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL
THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING
FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER
DEALINGS IN THE SOFTWARE.
*/
#[rustfmt::skip]
const CODES: [(u8, i16); 264] = [
    (1,-1), (2,1), (6,4), (10,14), (12,23), (15,41), (17,54), (19,69), (20,77),
    (21,85), (24,108), (25,237), (25,238), (23,101), (25,172), (25,173), (25,170), (25,171),
    (25,227), (25,162), (25,156), (25,157), (25,243), (25,134), (25,135), (25,136), (25,128),
    (25,129), (25,247), (25,127), (25,178), (25,179), (25,214), (25,118), (25,204), (25,205),
    (25,198), (25,199), (25,245), (25,246), (25,242), (25,244), (25,230), (25,119), (25,193),
    (25,194), (25,186), (25,187), (25,211), (25,190), (25,163), (25,164), (25,220), (25,221),
    (25,216), (25,217), (25,212), (25,213), (25,206), (25,208), (25,209), (25,210), (25,122),
    (25,248), (25,235), (25,148), (25,253), (25,254), (25,123), (25,124), (25,215), (25,117),
    (25,234), (25,236), (25,142), (25,143), (25,153), (25,154), (25,176), (25,177), (25,174),
    (25,175), (25,184), (25,185), (25,240), (25,241), (25,239), (25,141), (25,139), (25,140),
    (25,125), (25,126), (25,130), (25,131), (25,228), (25,229), (25,232), (25,233), (25,132),
    (25,133), (25,137), (25,138), (25,255), (26,116), (26,0), (25,249), (25,250), (25,251),
    (25,252), (25,120), (25,121), (25,222), (25,224), (25,218), (25,219), (25,200), (25,201),
    (25,191), (25,192), (25,149), (25,150), (25,151), (25,152), (25,146), (25,147), (25,144),
    (25,145), (25,165), (25,166), (25,167), (25,168), (25,158), (25,159), (25,223), (25,169),
    (25,207), (25,197), (25,202), (25,203), (25,188), (25,189), (25,225), (25,226), (25,195),
    (25,196), (25,182), (25,183), (25,231), (25,155), (25,160), (25,161), (16,48), (14,36),
    (13,30), (11,19), (9,11), (9,-32), (10,15), (12,24), (15,42), (18,62), (19,70),
    (22,94), (25,180), (25,181), (24,109), (23,102), (21,86), (20,78), (17,55), (16,49),
    (14,37), (13,31), (12,25), (15,43), (18,63), (19,71), (20,79), (21,87), (21,88),
    (17,56), (16,50), (14,38), (13,-180), (7,6), (5,3), (9,12), (11,20), (11,-100),
    (10,-60), (8,-20), (7,-12), (8,9), (10,16), (13,32), (15,44), (18,64), (19,72),
    (20,80), (22,95), (22,96), (24,110), (24,111), (23,103), (23,104), (23,105), (17,57),
    (18,65), (19,73), (20,81), (21,89), (22,97), (22,98), (17,58), (14,39), (12,26),
    (11,21), (9,13), (7,7), (6,5), (8,10), (13,33), (16,51), (18,66), (19,74),
    (20,82), (21,90), (21,91), (17,59), (15,45), (16,52), (18,67), (19,75), (20,83),
    (24,112), (24,113), (23,106), (22,99), (21,92), (18,68), (19,76), (20,84), (23,107),
    (24,114), (24,115), (22,100), (21,93), (15,46), (12,27), (13,34), (13,-320), (12,28),
    (10,17), (11,22), (14,40), (16,53), (17,60), (17,61), (15,47), (13,35), (12,29),
    (10,18), (7,8), (3,2),
];

#[derive(Clone, Copy, Default)]
struct Block<'a> {
    data: &'a [u8],
    step: i32,
}

// Check the complete layout before allocating a sensor plane. Section sizes
// are measured in 32-bit words. Codeblocks occupy optional, negated tags.
fn blocks(mut bytes: &[u8], w: usize, h: usize) -> Res<[[Block<'_>; 10]; 4]> {
    bytes = bytes.strip_prefix(b"VC-5").ok_or("VC5 signature")?;
    let mut bands = [[Block::default(); 10]; 4];
    let (mut channel, mut index, mut step) = (4, 10, 0);
    let mut count = 0;
    let mut header = 0;
    // A 2x2 Bayer cell maps to GS, R-G, B-G and the green difference.
    // Profile requires 12-bit log samples, 16-bit LL, and shifts 0,2,2.
    while !bytes.is_empty() {
        let (p, rest) = bytes.split_at_checked(4).ok_or("VC5 tag")?;
        bytes = rest;
        let tag = i16::from_be_bytes([p[0], p[1]]);
        let mut t = tag.unsigned_abs();
        let mut n = u16::from_be_bytes([p[2], p[3]]) as usize;
        if t & 0x2000 != 0 {
            n |= ((t & 255) as usize) << 16;
            t &= 0xff00;
        }
        match t {
            12 if n == 4 => header |= 1,
            20 if n == w => header |= 2,
            21 if n == h => header |= 4,
            84 if n == 4 => header |= 8,
            106 if n == 2 => header |= 16,
            107 if n == 2 => header |= 32,
            108 if n == 1 => header |= 64,
            102 if n == 12 => header |= 128,
            109 if n == 0x2800 => header |= 256,
            35 if n == 16 => header |= 512,
            62 if n < 4 => channel = n,
            48 if n < 10 => index = n,
            53 => step = n as i32,
            0x2000 | 0x2100 | 0x2400 if n * 4 <= bytes.len() => {}
            0x4004 => bytes = bytes.get(n * 4..).ok_or("VC5 UUID")?,
            0x6000 => {
                if header != 1023 || channel >= 4 || index >= 10 || (index != 0 && step == 0) {
                    return Err("VC5 parameters");
                }
                let field = &mut bands[channel][index];
                if n == 0 || !field.data.is_empty() {
                    return Err("VC5 duplicate block");
                }
                let (data, rest) = bytes.split_at_checked(n * 4).ok_or("VC5 short block")?;
                *field = Block { data, step };
                bytes = rest;
                count += 1;
            }
            _ => return Err("unsupported VC5 profile"),
        }
    }
    if count != 40 {
        return Err("VC5 missing band");
    }
    let expected = (w.div_ceil(16) * h.div_ceil(16) * 2).next_multiple_of(4);
    if bands.iter().any(|b| b[0].data.len() != expected) {
        return Err("VC5 lowpass size");
    }
    Ok(bands)
}

#[derive(Clone, Copy)]
struct Sym {
    bits: u16,
    run: u16,
    value: i16,
}
struct Book {
    direct: [Sym; 2048],
    long: [(u32, Sym); 264],
}
static BOOK: Book = {
    let none = Sym {
        bits: 0,
        run: 0,
        value: 0,
    };
    let mut b = Book {
        direct: [none; 2048],
        long: [(0, none); 264],
    };
    // A complete prefix tree in bit order covers [0, 2^32).
    // Include the sign in the short-code table to avoid a second read.
    let mut i = 0;
    let mut key = 0u64;
    while i < CODES.len() {
        let (len, v) = CODES[i];
        let bits = len as usize;
        let a = v as i64;
        let value = if v > 0 {
            a + a * a * a * 768 / (255 * 255 * 255)
        } else {
            0
        };
        let sym = Sym {
            bits: bits as u16 + (v > 0) as u16,
            run: if v > 0 { 1 } else { (-v) as u16 },
            value: value as i16,
        };
        b.long[i] = (key as u32, sym);
        let mut at = (key >> 21) as usize;
        key += 1 << (32 - bits);
        if sym.bits <= 11 {
            while at < (key >> 21) as usize {
                b.direct[at] = sym;
                if v > 0 && (at >> (11 - sym.bits)) & 1 != 0 {
                    b.direct[at].value = -sym.value;
                }
                at += 1;
            }
        }
        i += 1;
    }
    assert!(key == 1 << 32);
    b
};

#[derive(Default)]
struct Runs<'a> {
    src: Block<'a>,
    pos: usize,
    zeros: usize,
}
impl Runs<'_> {
    #[inline]
    fn symbol(&mut self) -> Res<Sym> {
        let rest = &self.src.data[self.pos / 8..];
        let word = if let Some(p) = rest.first_chunk::<8>() {
            u64::from_be_bytes(*p)
        } else {
            let mut tmp = [0u8; 8];
            tmp[..rest.len()].copy_from_slice(rest);
            u64::from_be_bytes(tmp)
        };
        let head = ((word << (self.pos % 8)) >> 32) as u32;
        let mut e = BOOK.direct[(head >> 21) as usize];
        if e.bits == 0 {
            let i = BOOK.long.partition_point(|&(start, _)| start <= head);
            e = BOOK.long[i - 1].1;
            if (head >> (32 - e.bits)) & 1 != 0 {
                e.value = -e.value;
            }
        }
        self.pos += e.bits as usize;
        if self.pos > self.src.data.len() * 8 {
            return Err("VC5 entropy exhausted");
        }
        Ok(e)
    }
    fn row(&mut self, out: &mut [i32]) -> Res<()> {
        let mut p = 0;
        while p < out.len() {
            if self.zeros > 0 {
                let n = self.zeros.min(out.len() - p);
                out[p..p + n].fill(0);
                self.zeros -= n;
                p += n;
                continue;
            }
            let e = self.symbol()?;
            if e.run == 0 {
                return Err("VC5 early band end");
            }
            self.zeros = e.run as usize - 1;
            out[p] = (e.value as i32 * self.src.step).clamp(-32768, 32767);
            p += 1;
        }
        Ok(())
    }
    fn finish(&mut self) -> Res<()> {
        if self.zeros > 0
            || self.symbol()?.run != 0
            || self.pos.div_ceil(32) * 4 != self.src.data.len()
        {
            return Err("VC5 invalid band end");
        }
        Ok(())
    }
}

// Synthesize adjacent even and odd samples. One-sided extrapolation
// replaces the centered first difference at each boundary.
#[inline(always)]
fn pair(a: i32, b: i32, c: i32, location: usize, detail: i32) -> [i32; 2] {
    let (center, d) = match location {
        0 => (a, 3 * a - 4 * b + c),
        2 => (c, 4 * b - a - 3 * c),
        _ => (b, a - c),
    };
    [
        center + ((d + 4) >> 3) + detail,
        center + ((4 - d) >> 3) - detail,
    ]
}

// Each new lowpass image expands over its predecessor in the tail rows
// of the destination. Only three old rows need to survive at once.
fn expand(rows: &mut [&mut [u16]], w: usize, bands: [Block<'_>; 3], scaled: bool) -> Res<()> {
    let n = w.div_ceil(2);
    let m = rows.len().div_ceil(2);
    let [mut lh, mut hl, mut hh] = bands.map(|src| Runs {
        src,
        ..Default::default()
    });
    let mut low: [Vec<i32>; 3] = std::array::from_fn(|_| vec![0; 2 * n]);
    let mut high = vec![0; 2 * n];
    let mut middle = [vec![0; 2 * n], vec![0; 2 * n]];
    let mut loaded = 0;
    for y in 0..m {
        let k = y.saturating_sub(1).min(m - 3);
        while loaded < k + 3 {
            low.rotate_left(1);
            let old = &rows[rows.len() - m + loaded];
            for (dst, &v) in low[2][..n].iter_mut().zip(old.iter()) {
                *dst = v as i16 as i32;
            }
            lh.row(&mut low[2][n..])?;
            loaded += 1;
        }
        hl.row(&mut high[..n])?;
        hh.row(&mut high[n..])?;
        for i in 0..2 * n {
            let [a, b] = pair(low[0][i], low[1][i], low[2][i], y - k, high[i]);
            middle[0][i] = (a >> 1).clamp(-32768, 32767);
            middle[1][i] = (b >> 1).clamp(-32768, 32767);
        }
        for (dst, row) in rows[2 * y..].iter_mut().zip(&middle) {
            let (l, d) = row.split_at(n);
            let clamp = |v: i32| {
                if scaled {
                    (v * 2).clamp(-32768, 32767) as u16
                } else {
                    (v >> 1).clamp(0, 16383) as u16
                }
            };
            dst[..2].copy_from_slice(&pair(l[0], l[1], l[2], 0, d[0]).map(clamp));
            for ((out, triple), &delta) in dst[2..2 * (n - 1)]
                .chunks_exact_mut(2)
                .zip(l.windows(3))
                .zip(&d[1..])
            {
                let [a, b] = pair(triple[0], triple[1], triple[2], 1, delta);
                out[0] = clamp(a);
                out[1] = clamp(b);
            }
            let [a, b] = pair(l[n - 3], l[n - 2], l[n - 1], 2, d[n - 1]).map(clamp);
            dst[2 * n - 2] = a;
            if w == 2 * n {
                dst[2 * n - 1] = b;
            }
        }
    }
    lh.finish()?;
    hl.finish()?;
    hh.finish()
}

fn component(rows: &mut [&mut [u16]], bands: &[Block<'_>; 10]) -> Res<()> {
    let w = rows[0].len();
    let h = rows.len();
    let nx = w.div_ceil(8);
    let ny = h.div_ceil(8);
    let ll = bands[0].data;
    for (row, src) in rows[h - ny..].iter_mut().zip(ll.chunks_exact(nx * 2)) {
        for (out, p) in row.iter_mut().zip(src.chunks_exact(2)) {
            *out = u16::from_be_bytes([p[0], p[1]]);
        }
    }
    for (divisor, bands) in [4, 2, 1].into_iter().zip(bands[1..].chunks_exact(3)) {
        expand(
            &mut rows[h - h.div_ceil(divisor)..],
            w.div_ceil(divisor),
            [bands[0], bands[1], bands[2]],
            divisor != 1,
        )?;
    }
    Ok(())
}

fn bayer(rows: &mut [u16], n: usize, lut: &[u16], gbrg: bool) {
    let mut tmp = vec![0; 4 * n];
    for raw in rows.chunks_exact_mut(n * 4) {
        tmp.copy_from_slice(raw);
        for i in 0..n {
            let g = tmp[i] as i32;
            let diff = |k: usize| tmp[n * k + i] as i32 - 2048;
            let sample = |x: i32| lut[(g + x).clamp(0, 4095) as usize];
            let (r, b) = (sample(2 * diff(1)), sample(2 * diff(2)));
            let (g1, g2) = (sample(diff(3)), sample(-diff(3)));
            let [a, b, c, d] = if gbrg { [g1, b, r, g2] } else { [r, g1, g2, b] };
            raw[2 * i] = a;
            raw[2 * i + 1] = b;
            raw[2 * (n + i)] = c;
            raw[2 * (n + i) + 1] = d;
        }
    }
}

pub fn decode(data: &[u8], s: &Sensor) -> Res<Vec<u16>> {
    let (w, h) = (s.w, s.h);
    if w < 48 || h < 48 || w % 2 != 0 || h % 2 != 0 {
        return Err("VC5 geometry");
    }
    let shift = match s.white_level as u32 {
        4095 => 4,
        16383 => 2,
        _ => return Err("VC5 white point"),
    };
    let gbrg = match s.colors {
        [1, 2, 0, 1] => true,
        [0, 1, 1, 2] => false,
        _ => return Err("VC5 CFA"),
    };
    let bands = blocks(data, w, h)?;
    let mut out = vec![0u16; w * h];
    // Disjoint quarters of each output row pair hold the four channels.
    let mut channels: [Vec<&mut [u16]>; 4] = std::array::from_fn(|_| Vec::with_capacity(h / 2));
    for row in out.chunks_exact_mut(w * 2) {
        for (channel, lane) in channels.iter_mut().zip(row.chunks_exact_mut(w / 2)) {
            channel.push(lane);
        }
    }
    std::thread::scope(|scope| -> Res<()> {
        let mut jobs = Vec::new();
        for (mut channel, blocks) in channels.into_iter().zip(bands) {
            jobs.push(scope.spawn(move || component(&mut channel, &blocks)));
        }
        for job in jobs {
            job.join().map_err(|_| "VC5 worker")??;
        }
        Ok(())
    })?;
    let lut: [u16; 4096] = std::array::from_fn(|i| {
        let lin = 65535.0 * (113.0f64.powf(i as f64 / 4095.0) - 1.0) / 112.0;
        (lin as f32 as u16) >> shift
    });
    std::thread::scope(|scope| {
        for rows in out.chunks_mut(w * 2 * h.div_ceil(8)) {
            scope.spawn(|| bayer(rows, w / 2, &lut, gbrg));
        }
    });
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn reader(data: &[u8]) -> Runs<'_> {
        Runs {
            src: Block { data, step: 12 },
            ..Default::default()
        }
    }

    #[test]
    fn signed_codes_and_terminator() {
        // +1, -1, end marker.
        let input = ((0b100101u32 << 26) | 0x03114ba3).to_be_bytes();
        let mut r = reader(&input);
        let mut row = [0; 2];
        r.row(&mut row).unwrap();
        assert_eq!(row, [12, -12]);
        r.finish().unwrap();
        let mut short = reader(&input[..3]);
        short.row(&mut row).unwrap();
        assert!(short.finish().is_err());
        assert!(reader(&input).row(&mut [0; 3]).is_err());
    }

    #[test]
    fn zero_runs_cross_rows_but_not_bands() {
        // Run of 12 zeros followed by a 26-bit terminator.
        let input = (((0x69u64 << 26) | 0x03114ba3) << 31).to_be_bytes();
        let mut r = reader(&input);
        let mut row = [-1; 6];
        r.row(&mut row).unwrap();
        assert_eq!(row, [0; 6]);
        assert!(r.finish().is_err());
        r.row(&mut row).unwrap();
        r.finish().unwrap();
    }

    #[test]
    fn cfa_order_and_clipping() {
        let lut: [u16; 4096] = std::array::from_fn(|i| i as u16);
        let mut a = [2000, 4000, 2, 2047];
        let mut b = a;
        bayer(&mut a, 1, &lut, false);
        bayer(&mut b, 1, &lut, true);
        assert_eq!(a, [4095, 1999, 2001, 0]);
        assert_eq!(b, [1999, 0, 4095, 2001]);
    }
}
