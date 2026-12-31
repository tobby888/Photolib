//! Canon CR3 stills. Independent Rust implementation of the CRX bitstream.
//! Container notes: https://github.com/lclevy/canon_cr3/blob/master/readme.md
//! Reference for the coding rules and testing:
//! https://github.com/LibRaw/LibRaw/blob/a8f6488f4403ea3bd8d7ec6b16e904b2e82b89b3/src/decoders/crx.cpp
//! Reference copyright 2018–2019 Alexey Danilchenko, 2019–2026 Alex Tutubalin,
//! LibRaw LLC (LGPL 2.1 or CDDL 1.0). No LibRaw code is linked.
use crate::{
    decode::{bounds, Sensor},
    mapped::Input,
    tiff::{Dir, Tiff},
    Res,
};

const BAD: &str = "invalid CR3 sample";
fn be16(b: &[u8]) -> usize {
    u16::from_be_bytes([b[0], b[1]]) as usize
}
fn be32(b: &[u8]) -> usize {
    u32::from_be_bytes(b[..4].try_into().unwrap()) as usize
}
fn be64(b: &[u8]) -> Res<usize> {
    usize::try_from(u64::from_be_bytes(b[..8].try_into().unwrap())).map_err(|_| BAD)
}
fn take<'a>(s: &mut &'a [u8], n: usize) -> Res<&'a [u8]> {
    let (result, rest) = s.split_at_checked(n).ok_or(BAD)?;
    *s = rest;
    Ok(result)
}

// Read only within each ISO-BMFF container. A JPEG sample is never a candidate.
fn next_box<'a>(s: &mut &'a [u8]) -> Res<(&'a [u8], &'a [u8])> {
    let h = take(s, 8)?;
    let n = match be32(h) {
        0 => s.len(),
        1 => be64(take(s, 8)?)?.checked_sub(16).ok_or(BAD)?,
        x => x.checked_sub(8).ok_or(BAD)?,
    };
    Ok((&h[4..], take(s, n)?))
}
fn find<'a>(mut s: &'a [u8], tag: &[u8]) -> Option<&'a [u8]> {
    while !s.is_empty() {
        let (name, body) = next_box(&mut s).ok()?;
        if name == tag {
            return Some(body);
        }
    }
    None
}
fn table(trak: &[u8]) -> Option<&[u8]> {
    find(find(find(trak, b"mdia")?, b"minf")?, b"stbl")
}
fn sample<'a>(data: &'a [u8], table: &[u8]) -> Res<&'a [u8]> {
    let sz = find(table, b"stsz")
        .and_then(|s| s.get(4..))
        .filter(|s| s.len() >= 8)
        .ok_or(BAD)?;
    if be32(&sz[4..]) != 1 {
        return Err("multi-frame CR3");
    }
    let size = match be32(sz) {
        0 => be32(sz.get(8..12).ok_or(BAD)?),
        n => n,
    };
    let off = if let Some(co) = find(table, b"co64") {
        be64(co.get(8..16).ok_or(BAD)?)?
    } else {
        be32(find(table, b"stco").and_then(|x| x.get(8..12)).ok_or(BAD)?)
    };
    data.get(off..).and_then(|s| s.get(..size)).ok_or(BAD)
}
fn ifd(data: &[u8]) -> Option<Dir<'_>> {
    let t = Tiff {
        data,
        le: data.starts_with(b"II"),
    };
    t.dir(t.u32(4)?)
}
fn camera_color(mut ctmd: &[u8]) -> Option<([f32; 3], f32)> {
    let len = |s: &[u8]| u32::from_le_bytes(s[..4].try_into().unwrap()) as usize;
    while ctmd.len() >= 12 {
        let n = len(ctmd);
        if n < 12 {
            return None;
        }
        let mut entry = take(&mut ctmd, n).ok()?;
        if entry[4..6] != [8, 0] {
            continue;
        }
        entry = &entry[12..];
        while entry.len() >= 8 {
            let n = len(entry);
            if n < 8 {
                return None;
            }
            let tag = take(&mut entry, n).ok()?;
            if len(&tag[4..]) != 0x927c {
                continue;
            }
            let b = ifd(&tag[8..])?.tag(0x4001)?;
            let a = match b.count() {
                1816 | 1820 | 1824 => 71,
                1770 | 2024 | 3656 => 85,
                3778 | 3973 | 4528 => 105,
                _ => return None,
            };
            // The ISO-dependent pedestal is stored with the RGGB gains.
            let base = a + match a {
                105 if matches!(b.val(0)?, 64..=66) => 0x227,
                105 => 0x213,
                _ => 0x2d1,
            };
            let mut black = 65535;
            for i in base..base + 4 {
                black = black.min(b.val(i)?);
            }
            let wb = [b.real(a)?, b.real(a + 1)?, b.real(a + 3)?];
            return Some((wb, if black < 4096 { black as f32 } else { 0. }));
        }
    }
    None
}

struct Reader<'a> {
    data: &'a [u8],
    pos: usize,
}
impl Reader<'_> {
    #[inline(always)]
    fn peek(&self) -> u64 {
        let offset = self.pos >> 3;
        let chunk = self.data.get(offset..).unwrap_or_default();
        let word = if chunk.len() >= 8 {
            u64::from_be_bytes(chunk[..8].try_into().unwrap())
        } else {
            let mut tail = [0; 8];
            tail[..chunk.len()].copy_from_slice(chunk);
            u64::from_be_bytes(tail)
        };
        word << (self.pos & 7)
    }
    fn read(&mut self, n: usize) -> u32 {
        if n == 0 {
            return 0;
        }
        let v = self.peek() >> (64 - n);
        self.pos += n;
        v as u32
    }
    #[inline(always)]
    fn rice(&mut self, k: usize, qp: bool) -> Res<usize> {
        let bits = self.peek();
        let q = bits.leading_zeros() as usize;
        let escape = if qp { 23 } else { 41 };
        if q > escape {
            return Err(BAD);
        }
        self.pos += q + 1;
        if q == escape {
            return Ok(self.read(if qp { 8 } else { 21 }) as usize);
        }
        self.pos += k;
        let rem = if k == 0 {
            0
        } else {
            (bits << (q + 1)) >> (64 - k)
        };
        Ok((q << k) + rem as usize)
    }
    fn run(&mut self, state: &mut usize, left: usize) -> Res<usize> {
        let power = |s: usize| {
            if s < 16 {
                s / 4
            } else if s < 24 {
                s / 2 - 4
            } else {
                s - 16
            }
        };
        if self.read(1) == 0 {
            return Ok(0);
        }
        let mut n = 1;
        while self.read(1) != 0 {
            n += 1 << power(*state);
            if n > left {
                return Ok(left);
            }
            *state = (*state + 1).min(31);
            if n == left {
                return Ok(n);
            }
        }
        n += self.read(power(*state)) as usize;
        *state = state.saturating_sub(1);
        if n > left {
            return Err(BAD);
        }
        Ok(n)
    }
}

// The DC band predicts from its north/west neighbours. Detail bands use
// a vertical map of Rice parameters and send runs of zero coefficients.
struct Rice<'a> {
    input: Input<'a>,
    data: &'a [u8],
    bit: usize,
    above: Vec<i32>,
    values: Vec<i32>,
    history: Vec<u8>,
    k: usize,
    state: usize,
    first: i32,
    y: usize,
}
impl<'a> Rice<'a> {
    fn new(input: &Input<'a>, data: &'a [u8], w: usize) -> Self {
        Self {
            // Each wavelet band advances independently. Small streams are
            // cheaper to borrow directly than to reserve a whole read window.
            input: if data.len() < 64 * 1024 {
                Input::default()
            } else {
                input.fork()
            },
            data,
            bit: 0,
            above: vec![0; w + 1],
            values: vec![0; w + 1],
            history: vec![0; w + 1],
            k: 0,
            state: 0,
            first: 0,
            y: 0,
        }
    }
    fn line(&mut self, dc: bool, qp: bool) -> Res<&[i32]> {
        let Self {
            above,
            values,
            history,
            ..
        } = self;
        let (mut k, mut state, first, y) = (self.k, self.state, self.first, self.y);
        let w = above.len() - 1;
        // A Rice escape needs 63 bits plus at most one zero-run flag.
        // Non-empty runs cover extra pixels, so this also bounds their cost.
        let start = self.bit >> 3;
        let mut r = Reader {
            data: self.input.row(self.data, start, 8 * w + 8)?,
            pos: self.bit & 7,
        };
        let mut west = if dc { above[0] } else { 0 };
        let mut x = 0;
        while x < w {
            let marker = !qp
                && x + 1 < w
                && if dc {
                    west == above[x] && west == above[x + 1]
                } else {
                    west | above[x] | above[x + 1] == 0
                };
            if marker {
                let run = r.run(&mut state, w - x)?;
                values[x..x + run].fill(west);
                history[x..x + run].fill(0);
                x += run;
                if x == w {
                    break;
                }
            }
            let pred = if !dc {
                0
            } else if y == 0 {
                west
            } else if marker {
                above[x]
            } else {
                let north = above[x];
                let corner = if x == 0 { first } else { above[x - 1] };
                (west + north - corner).clamp(north.min(west), north.max(west))
            };
            let code = r.rice(k, qp)?;
            let z = (code + usize::from(!dc && marker)) as i32;
            west = pred + ((z >> 1) ^ -(z & 1));
            if west.abs() > 1 << 21 {
                return Err(BAD);
            }
            values[x] = west;
            let metric = if dc && x + 1 < w && y != 0 {
                (code >> 1) + above[x].abs_diff(above[x + 1]) as usize
            } else {
                code
            };
            let quotient = metric >> k;
            k += usize::from(quotient > 2) + usize::from(quotient > 5);
            if k > 0 && metric < (1 << (k - 1)) {
                k -= 1;
            }
            if !dc && history[x + 1] as usize > k + 1 {
                k += 1;
            }
            k = k.min(if qp { 7 } else { 15 });
            history[x] = k as u8;
            x += 1;
        }
        if r.pos > r.data.len() * 8 {
            return Err(BAD);
        }
        self.bit = (start << 3) + r.pos;
        self.first = above[0];
        self.y += 1;
        self.k = k;
        self.state = state;
        std::mem::swap(above, values);
        Ok(&above[..w])
    }
}
struct Stream<'a> {
    data: &'a [u8],
    scale: i32,
    mult: i32,
}
fn qscale(q: usize) -> i32 {
    ([40, 45, 51, 57, 64, 72][q % 6] << (q / 6)) >> 6
}
// Version 2 stores one predictive quantizer map per tile. Each coarser
// level pools a power-of-two number of adjacent vertical entries.
struct Quant {
    stride: usize,
    scales: Vec<Vec<i32>>,
}
fn quantizers(input: &Input<'_>, data: &[u8], w: usize, h: usize, levels: usize) -> Res<Quant> {
    let stride = w.div_ceil(8);
    let rows = h.div_ceil(2);
    let mut grid = Vec::with_capacity(stride * rows);
    let mut reader = Rice::new(input, data, stride);
    for _ in 0..rows {
        grid.extend_from_slice(reader.line(true, true)?);
    }
    let mut scales = Vec::new();
    for level in 1..=levels {
        let n = 1 << (level - 1);
        let mut cells = Vec::with_capacity(stride * rows.div_ceil(n));
        for y in (0..rows).step_by(n) {
            for x in 0..stride {
                let sum: i32 = (0..n)
                    .map(|j| grid[(y + j).min(rows - 1) * stride + x] + 4)
                    .sum();
                let q = sum / n as i32;
                if !(0..=90).contains(&q) {
                    return Err("CR3 quantizer");
                }
                cells.push(qscale(q as usize));
            }
        }
        scales.push(cells);
    }
    Ok(Quant { stride, scales })
}
fn marker<'a>(hdr: &mut &'a [u8], kind: u8) -> Res<&'a [u8]> {
    let sig = take(hdr, 4)?;
    if sig[0] != 0xff || ![kind, 16 + kind].contains(&sig[1]) || !matches!(be16(&sig[2..]), 8 | 16)
    {
        return Err(BAD);
    }
    take(hdr, be16(&sig[2..]))
}

fn streams<'a>(
    hdr: &mut &[u8],
    tile: &mut &'a [u8],
    lane: usize,
    levels: usize,
) -> Res<Vec<Stream<'a>>> {
    let h = marker(hdr, 2)?;
    if h[4] >> 4 != lane as u8 || h[4] & 14 != 8 {
        return Err("CR3 plane encoding");
    }
    let mut component = take(tile, be32(h))?;
    let mut stream = Vec::new();
    for i in 0..=3 * levels {
        let b = marker(hdr, 3)?;
        if b[4] as usize >> 4 != i {
            return Err(BAD);
        }
        let size = be32(b);
        let pad = if b.len() == 16 {
            be16(&b[12..])
        } else {
            be32(&b[4..]) & 0x7ffff
        };
        let data = &take(&mut component, size)?[..size.checked_sub(pad).ok_or(BAD)?];
        let mult = if b.len() == 16 {
            be16(&b[6..]) as i32
        } else {
            0
        };
        let scale = if b.len() == 16 {
            be32(&b[8..]) as i32
        } else if levels > 0 {
            if b[4] & 8 != 0 {
                return Err("CR3 adaptive quantization");
            }
            let q = (be32(&b[4..]) >> 19) & 255;
            if q > 78 {
                return Err(BAD);
            }
            qscale(q)
        } else {
            1
        };
        stream.push(Stream { data, scale, mult });
    }
    Ok(stream)
}

// Number of low-pass samples after each analysis stage. Internal tile
// boundaries include the following lifting neighbour, aligned to a pair
// if one more decomposition follows.
fn width(n: usize, l: usize, levels: usize, right: bool) -> usize {
    if l == 0 {
        n
    } else if !right {
        n.div_ceil(1 << l)
    } else if l == levels {
        (n - 1).div_ceil(1 << l) + 1
    } else {
        (n - 1).div_ceil(2 << l) * 2 + 1
    }
}

fn inverse_row(out: &mut [i32], low: &[i32], high: &[i32], left: usize) {
    let even = |i: usize| {
        let l = high[(left + i).saturating_sub(1)];
        let r = high[(left + i).min(high.len() - 1)];
        low[i] - ((l + r + 2) >> 2)
    };
    for (x, pair) in out.chunks_mut(2).enumerate() {
        pair[0] = even(x);
        if pair.len() == 2 {
            let next = even((x + 1).min(low.len() - 1));
            pair[1] = high[left + x] + ((pair[0] + next) >> 1);
        }
    }
}

struct Band<'a> {
    reader: Rice<'a>,
    stream: &'a Stream<'a>,
    quant: Option<&'a Quant>,
    level: usize,
    left: usize,
    dc: bool,
    row: Vec<i32>,
}
impl<'a> Band<'a> {
    fn new(
        input: &Input<'a>,
        stream: &'a Stream<'a>,
        w: usize,
        dc: bool,
        quant: Option<&'a Quant>,
        level: usize,
        left: bool,
    ) -> Self {
        Self {
            reader: Rice::new(input, stream.data, w),
            stream,
            quant,
            level,
            left: left as usize,
            dc,
            row: vec![0; w],
        }
    }
    fn next(&mut self) -> Res<&[i32]> {
        if self.stream.data.is_empty() {
            return Ok(&self.row);
        }
        let i = self.reader.y;
        let raw = self.reader.line(self.dc, false)?;
        if self.quant.is_none() && self.stream.scale == 1 {
            return Ok(raw);
        }
        for (x, (val, &q)) in self.row.iter_mut().zip(raw).enumerate() {
            let factor = if let Some(m) = self.quant {
                let col = x.saturating_sub(self.left) >> (3 - self.level);
                let step = m.scales[self.level - 1][i * m.stride + col.min(m.stride - 1)];
                (self.stream.scale as i64 + ((step as i64 * self.stream.mult as i64) >> 3))
                    .clamp(1, 0x168000) as i32
            } else {
                self.stream.scale
            };
            *val = q.saturating_mul(factor).clamp(-(1 << 20), 1 << 20);
        }
        Ok(&self.row)
    }
}

// A 5/3 inverse stage needs only the current and following even lines
// and the high-frequency lines adjacent to them. Pull another input line
// only when crossing a pair boundary, at each resolution independently.
enum Plane<'a> {
    Base(Band<'a>),
    Stage(Box<Stage<'a>>),
}
struct Stage<'a> {
    low: Plane<'a>,
    hl: Band<'a>,
    lh: Band<'a>,
    hh: Band<'a>,
    y: usize,
    h: usize,
    left: usize,
    even: Vec<i32>,
    odd: Vec<i32>,
    high: Vec<i32>,
    next_even: Vec<i32>,
    next_high: Vec<i32>,
}

impl<'a> Plane<'a> {
    fn new(
        input: &Input<'a>,
        s: &'a [Stream<'a>],
        w: usize,
        h: usize,
        left: bool,
        right: bool,
        q: Option<&'a Quant>,
    ) -> Self {
        let levels = s.len() / 3;
        let mut plane = Self::Base(Band::new(
            input,
            &s[0],
            width(w, levels, levels, right),
            true,
            q,
            levels,
            false,
        ));
        for (l, d) in (1..=levels).rev().zip(s[1..].chunks_exact(3)) {
            let pitch = width(w, l - 1, levels, right);
            let lw = width(w, l, levels, right);
            let hw = pitch / 2 + usize::from(right) + usize::from(left);
            let row = || vec![0; pitch];
            plane = Self::Stage(Box::new(Stage {
                low: plane,
                hl: Band::new(input, &d[0], hw, false, q, l, left),
                lh: Band::new(input, &d[1], lw, false, q, l, false),
                hh: Band::new(input, &d[2], hw, false, q, l, left),
                y: 0,
                h: h.div_ceil(1 << (l - 1)),
                left: left as usize,
                even: row(),
                odd: row(),
                high: row(),
                next_even: row(),
                next_high: row(),
            }));
        }
        plane
    }
    fn next(&mut self) -> Res<&[i32]> {
        let d = match self {
            Self::Base(b) => return b.next(),
            Self::Stage(s) => s,
        };
        let y = d.y;
        d.y += 1;
        if y == 0 {
            inverse_row(&mut d.even, d.low.next()?, d.hl.next()?, d.left);
            inverse_row(&mut d.high, d.lh.next()?, d.hh.next()?, d.left);
            for (v, &high) in d.even.iter_mut().zip(&d.high) {
                *v -= (high + 1) >> 1;
            }
        }
        if y % 2 == 0 {
            return Ok(&d.even);
        }
        if y + 1 == d.h {
            for i in 0..d.odd.len() {
                d.odd[i] = d.high[i] + d.even[i];
            }
        } else {
            inverse_row(&mut d.next_even, d.low.next()?, d.hl.next()?, d.left);
            if y + 2 < d.h {
                inverse_row(&mut d.next_high, d.lh.next()?, d.hh.next()?, d.left);
            } else {
                d.next_high.copy_from_slice(&d.high);
            }
            for i in 0..d.odd.len() {
                d.next_even[i] -= (d.high[i] + d.next_high[i] + 2) >> 2;
                d.odd[i] = d.high[i] + ((d.even[i] + d.next_even[i]) >> 1);
            }
            std::mem::swap(&mut d.even, &mut d.next_even);
            std::mem::swap(&mut d.high, &mut d.next_high);
        }
        Ok(&d.odd)
    }
}
pub fn decode(input: &mut Input<'_>, data: &[u8], dim: usize, limit: usize) -> Res<Sensor> {
    let input = &*input;
    let mut black = 0.;
    let mut movie = find(data, b"moov").ok_or(BAD)?;
    let mut best = None;
    let mut largest = 0;
    let (mut model, mut orientation, mut wb) = ("Canon", 1, [0.; 3]);
    while !movie.is_empty() {
        let (tag, body) = next_box(&mut movie)?;
        if tag == b"uuid" {
            if let Some(root) = body.get(16..).and_then(|s| find(s, b"CMT1")).and_then(ifd) {
                model = root.text(272);
                orientation = root.num(274, 1);
            }
        } else if tag == b"trak" {
            let Some(stbl) = table(body) else { continue };
            let Some(entries) = find(stbl, b"stsd").and_then(|s| s.get(8..)) else {
                continue;
            };
            if find(entries, b"CTMD").is_some() {
                if let Some(levels) = camera_color(sample(data, stbl)?) {
                    (wb, black) = levels;
                }
            }
            let Some(raw) = find(entries, b"CRAW").and_then(|s| s.get(82..)) else {
                continue;
            };
            let Some(c) = find(raw, b"CMP1") else {
                continue;
            };
            if c.len() < 32 || c[25] >> 4 != 4 {
                continue;
            }
            let size = be32(&c[8..]).saturating_mul(be32(&c[12..]));
            if size > largest {
                best = Some((c, stbl));
                largest = size;
            }
        }
    }
    let (c, stbl) = best.ok_or(BAD)?;
    let (w, h, tw, th) = (
        be32(&c[8..]),
        be32(&c[12..]),
        be32(&c[16..]),
        be32(&c[20..]),
    );
    bounds(w, h, dim, limit)?;
    let layout = (c[25] & 15) as usize;
    let depth = c[24];
    let levels = c[26] as usize;
    if layout > 3
        || !(9..=14).contains(&depth)
        || levels > 3
        || !matches!(be16(&c[4..]), 256 | 512)
        || (tw | th | w | h) & 1 != 0
        || tw < 44
        || tw > w
        || th < 44
        || th > h
        || (levels > 0 && th != h)
    {
        return Err("unsupported CR3 mode");
    }
    let mut raw = sample(data, stbl)?;
    let mut hdr = take(&mut raw, be32(&c[28..]))?;
    let pixels = std::sync::Mutex::new(vec![0u16; w * h]);
    let bias = 1i32 << (depth - 1);
    let mut id = 0;
    for y in (0..h).step_by(th) {
        for x in (0..w).step_by(tw) {
            let (cols, rows) = ((w - x).min(tw) / 2, (h - y).min(th) / 2);
            if cols < 22 || rows < 22 {
                return Err(BAD);
            }
            let header = marker(&mut hdr, 1)?;
            if be16(&header[4..]) != id {
                return Err("CR3 tile header");
            }
            id += 1;
            let mut tile = take(&mut raw, be32(header))?;
            let quant = if header.len() == 16 {
                if be16(&header[6..]) != 0x4000 || levels == 0 {
                    return Err(BAD);
                }
                let qp = take(&mut tile, be32(&header[8..]))?;
                take(&mut tile, be16(&header[12..]))?;
                Some(quantizers(input, qp, cols, rows, levels)?)
            } else {
                None
            };
            // Four independent planes share a bounded output buffer. Lock
            // only to interleave a finished batch, never during entropy work.
            let pixels = &pixels;
            let quant = quant.as_ref();
            std::thread::scope(|scope| -> Res<()> {
                let mut jobs = Vec::new();
                for lane in 0..4 {
                    let s = streams(&mut hdr, &mut tile, lane, levels)?;
                    if s[0].data.is_empty() {
                        return Err(BAD);
                    }
                    let parity = lane ^ layout;
                    let origin = (y + (parity >> 1)) * w + x + (parity & 1);
                    let run = move || -> Res<()> {
                        let mut plane = Plane::new(input, &s, cols, rows, x > 0, x + tw < w, quant);
                        const BATCH: usize = 16;
                        let mut batch = vec![0u16; BATCH * cols];
                        for start in (0..rows).step_by(BATCH) {
                            let block = &mut batch[..(rows - start).min(BATCH) * cols];
                            for row in block.chunks_exact_mut(cols) {
                                for (p, &v) in row.iter_mut().zip(plane.next()?) {
                                    *p = (bias + v).clamp(0, 2 * bias - 1) as u16;
                                }
                            }
                            let mut dest = pixels.lock().map_err(|_| BAD)?;
                            for (i, row) in block.chunks_exact(cols).enumerate() {
                                let a = origin + 2 * (start + i) * w;
                                for (j, &v) in row.iter().enumerate() {
                                    dest[a + 2 * j] = v;
                                }
                            }
                        }
                        Ok(())
                    };
                    if cols * rows < 65536 {
                        run()?;
                    } else {
                        jobs.push(
                            std::thread::Builder::new()
                                .spawn_scoped(scope, run)
                                .map_err(|_| BAD)?,
                        );
                    }
                }
                for job in jobs {
                    job.join().map_err(|_| BAD)??;
                }
                Ok(())
            })?;
        }
    }
    let pixels = pixels.into_inner().map_err(|_| BAD)?;
    let mut sensor = Sensor {
        white_level: 65535.,
        name: model.to_owned(),
        codec: if levels == 0 { "CR3" } else { "CR3 C-RAW" },
        w,
        h,
        area: [0, 0, w, h],
        flip: orientation,
        colors: [0, 1, 2, 3].map(|v| [0, 1, 1, 2][v ^ layout]),
        channels: 1,
        xtrans: None,
        pixels,
        black,
        wb,
        matrix: [1.65, -0.45, -0.2, -0.15, 1.45, -0.30, 0.02, -0.44, 1.42],
    };
    sensor.calibrate();
    Ok(sensor)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn odd_wavelet_row_reflects_both_edges() {
        let mut row = [0; 5];
        inverse_row(&mut row, &[10, 20, 30], &[4, -4], 0);
        assert_eq!(row, [8, 18, 20, 22, 32]);
    }
    #[test]
    fn rice_escape_is_limited() {
        let mut code = Reader {
            data: &[0, 0, 1, 0xab],
            pos: 0,
        };
        assert_eq!(code.rice(1, true), Ok(0xab));
        assert!(code.rice(1, false).is_err());
    }
}
