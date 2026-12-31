//! Sony ARW 6, LLVC3 compressed and compressed HQ strips.
//! Format references (no decoder sources, headers, or code linked):
//! https://github.com/abbradar/arw6_decode/blob/main/README.md
//! https://github.com/LibRaw/LibRaw/blob/a8f6488f4403ea3bd8d7ec6b16e904b2e82b89b3/src/decoders/sony_arw6.cpp
//! The latter is copyright 2026 LibRaw LLC and Jiang Yaogeng, LGPL-2.1 or CDDL-1.0.
//! This decoder uses its own stripe layout and in-place lifting. The static sensor
//! transfer data below are first differences of the measured LLVC3 response at
//! https://github.com/abbradar/arw6_decode/blob/main/arw6_proto/delin_curve.csv
//! (SHA-256 fa3e1c76d79e40e16cb019812c4d7ad05a02fe4368ce5ed471c544856f9d00f1).
//! Cross-checked all 4096 measurements against the above LibRaw revision.

use crate::mapped::Input;
type Res<T> = Result<T, &'static str>;
const BAD: &str = "invalid Sony LLVC3 stream";

fn be16(s: &[u8]) -> usize {
    u16::from_be_bytes([s[0], s[1]]) as usize
}
fn blocks(s: &[u8]) -> usize {
    (u32::from_be_bytes([0, s[0], s[1], s[2]]) as usize) * 16
}

struct Bits<'a> {
    data: &'a [u8],
    pos: usize,
}

impl Bits<'_> {
    // Peek at most 24 bits. Short final reads are checked once per line.
    #[inline(always)]
    fn peek(&self) -> u32 {
        let start = self.pos >> 3;
        let word = match self.data.get(start..) {
            Some([a, b, c, d, ..]) => u32::from_be_bytes([*a, *b, *c, *d]),
            Some(tail) => {
                let mut buf = [0; 4];
                buf[..tail.len()].copy_from_slice(tail);
                u32::from_be_bytes(buf)
            }
            None => 0,
        };
        word << (self.pos & 7)
    }

    #[inline(always)]
    fn read(&mut self, n: u32) -> u32 {
        let v = self.peek() >> (32 - n);
        self.pos += n as usize;
        v
    }

    #[inline(always)]
    fn unary(&mut self, cap: u32) -> u32 {
        let z = self.peek().leading_zeros().min(cap);
        self.pos += (z + u32::from(z < cap)) as usize;
        z
    }

    #[inline(always)]
    fn change(&mut self, k: u32) -> u32 {
        if self.read(1) == 0 {
            return k;
        }
        if self.read(1) == 0 {
            k + 1 + self.unary(19)
        } else {
            k.saturating_sub(1 + self.unary(k.saturating_sub(1)))
        }
    }

    // Adaptive Rice groups. Signs follow the update for the next group.
    fn line(&mut self, mut out: &mut [i32], q: u32) -> Res<()> {
        let mut k = self.change(0);
        while !out.is_empty() {
            if k == 0 {
                let groups = out.len().div_ceil(4);
                let cap = usize::BITS - (groups - 1).leading_zeros();
                let exp = self.unary(cap);
                let count = if exp == cap {
                    groups
                } else if exp == 0 {
                    1
                } else {
                    (1 << exp) + self.read(exp) as usize
                };
                let len = (count * 4).min(out.len());
                out[..len].fill(0);
                out = &mut out[len..];
                if !out.is_empty() {
                    k = self.unary(19) + 1;
                }
                continue;
            }
            // Bound arithmetic throughout the six inverse lifting passes.
            if k > 19 || k + q > 20 {
                return Err(BAD);
            }
            let v = [self.read(k), self.read(k), self.read(k), self.read(k)];
            if out.len() > 4 {
                k = self.change(k);
            }
            for (i, m) in v.into_iter().enumerate() {
                let value = if m == 0 {
                    0
                } else {
                    let amplitude = if q == 0 {
                        m
                    } else {
                        (m << q) + (1 << (q - 1)) - (m & 1)
                    };
                    if self.read(1) != 0 {
                        -(amplitude as i32)
                    } else {
                        amplitude as i32
                    }
                };
                if i < out.len() {
                    out[i] = value;
                }
            }
            let n = out.len().min(4);
            out = &mut out[n..];
        }
        if self.pos > 8 * self.data.len() {
            return Err(BAD);
        }
        Ok(())
    }
}

struct Chunk<'a> {
    data: &'a [u8],
    q: [u32; 3],
}

fn chunks(packet: &[u8], n: usize, orientations: usize) -> Res<Vec<Chunk<'_>>> {
    let h = packet.get(..16).ok_or(BAD)?;
    let start = (be16(h) + 1) * 16;
    if start + blocks(&h[2..]) != packet.len()
        || h[5] != 0x40
        || h[6] as usize != orientations << 6
        || be16(&h[7..]) != n
        || h[9] != 16
        || h[10..] != [0; 6]
        || (start - 16) * 8 < n * (16 + 4 * orientations)
    {
        return Err(BAD);
    }
    let mut table = Bits {
        data: &packet[16..start],
        pos: 0,
    };
    let mut rest = &packet[start..];
    let mut result = Vec::with_capacity(n);
    for _ in 0..n {
        let len = table.read(16) as usize;
        let mut q = [0; 3];
        for value in &mut q[..orientations] {
            *value = table.read(4);
        }
        let data = rest.get(..len).ok_or(BAD)?;
        rest = &rest[len..];
        result.push(Chunk { data, q });
    }
    Ok(result)
}

// All component planes use the same canvas coordinates. The 8-row chunks
// start at row 4. The actual pixels sit symmetrically inside this canvas.
// LL, HL, LH and HH are unpacked directly into their interleaved row slots.
struct Tile<'a> {
    width: usize, // Bayer cells
    top: usize,
    end: usize,
    bands: Vec<Vec<Chunk<'a>>>,
}

impl<'a> Tile<'a> {
    fn parse(bytes: &'a [u8], width: usize, height: usize) -> Res<Self> {
        let h = bytes.get(..128).ok_or(BAD)?;
        if be16(&h[8..]) != width
            || be16(&h[10..]) * 2 != height
            || (be16(&h[12..]) >> 4) & 63 != 16
            || h[14] & 0xec != 0x6c
        {
            return Err(BAD);
        }
        let rows = height / 2;
        let n = rows.div_ceil(8) + 1;
        let top = 4 + (n * 8 - rows) / 2;
        let mut bands = Vec::with_capacity(13);
        let mut rest = &bytes[128..];
        for level in 0..5 {
            let lanes = if level == 4 { 1 } else { 3 };
            let orientations = if level == 0 || level == 4 { 1 } else { 3 };
            let record = &h[48 + level * 16..];
            if record[0] & 15 != lanes {
                return Err(BAD);
            }
            let group_size = blocks(&h[16 + level * 3..]);
            let mut group = rest.get(..group_size).ok_or(BAD)?;
            rest = &rest[group_size..];
            for lane in 0..lanes as usize {
                let size = blocks(&record[1 + 3 * lane..]);
                bands.push(chunks(group.get(..size).ok_or(BAD)?, n, orientations)?);
                group = &group[size..];
            }
        }
        Ok(Self {
            width: width / 2,
            top,
            end: top + rows,
            bands,
        })
    }

    fn unpack(
        &self,
        input: &mut Input<'_>,
        dst: &mut [i32],
        base: usize,
        level: usize,
        lane: usize,
    ) -> Res<()> {
        let pitch = self.width;
        let step = 8 >> level.saturating_sub(1);
        let count = if level == 0 { 1 } else { 3 };
        let len = pitch / step;
        let first = (base - 4) / 8;
        let last = first + dst.len() / pitch / 8;
        for (i, ch) in self.bands[level * 3 + lane][first..last].iter().enumerate() {
            let mut bits = Bits {
                data: if ch.data.is_empty() {
                    &[]
                } else {
                    input.read(ch.data)?
                },
                pos: 0,
            };
            let c = base + 8 * i;
            for band in 0..count {
                let phase = if band == 0 { 0 } else { step / 2 };
                let x = if count == 3 && band != 1 { len } else { 0 };
                let start = (c.max(self.top) - phase).next_multiple_of(step) + phase;
                for y in (start..(c + 8).min(self.end)).step_by(step) {
                    let p = (y - base) * pitch + x;
                    let row = &mut dst[p..p + len];
                    if ch.data.is_empty() {
                        row.fill(0);
                    } else {
                        bits.line(row, ch.q[band])?;
                    }
                    if level == 0 {
                        let mut acc = 0i32;
                        for v in row {
                            acc += *v as i16 as i32;
                            if acc.abs() > (1 << 20) {
                                return Err(BAD);
                            }
                            *v = acc;
                        }
                    }
                }
            }
        }
        Ok(())
    }

    fn reconstruct(
        &self,
        input: &mut Input<'_>,
        work: &mut [i32],
        tmp: &mut [i32],
        base: usize,
        lane: usize,
    ) -> Res<()> {
        self.unpack(input, work, base, 0, lane)?;
        let pitch = self.width;
        let lo = self.top.max(base);
        let hi = self.end.min(base + work.len() / pitch);
        for level in 1..=3 {
            self.unpack(input, work, base, level, lane)?;
            let step = 8 >> level;
            let len = pitch / step;
            // Undo vertical lifting in place, then interleave each horizontal row.
            for phase in [0, step] {
                let start = (lo - phase).next_multiple_of(2 * step) + phase;
                for y in (start..hi).step_by(2 * step) {
                    let a = if y < lo + step { y + step } else { y - step };
                    let b = if y + step >= hi { y - step } else { y + step };
                    if a >= hi || b < lo {
                        return Err(BAD);
                    }
                    let p = (y - base) * pitch;
                    let prev = (a - base) * pitch;
                    let next = (b - base) * pitch;
                    for x in 0..len {
                        let sum = work[prev + x] + work[next + x];
                        work[p + x] += if phase == 0 {
                            -((sum + 2) >> 2)
                        } else {
                            sum >> 1
                        };
                    }
                }
            }
            for y in (lo.next_multiple_of(step)..hi).step_by(step) {
                let p = (y - base) * pitch;
                let row = &mut work[p..p + len];
                let (low, high) = row.split_at_mut(len / 2);
                for x in 0..low.len() {
                    low[x] -= (high[x.saturating_sub(1)] + high[x] + 2) >> 2;
                }
                for x in 0..low.len() {
                    tmp[2 * x] = low[x];
                    tmp[2 * x + 1] = high[x] + ((low[x] + low[(x + 1).min(low.len() - 1)]) >> 1);
                }
                row.copy_from_slice(&tmp[..len]);
            }
        }
        Ok(())
    }
}

// Process independent stripes. The inverse transforms spread a sample by
// at most 2*(4+2+1) rows. Bayer green prediction needs one further row.
const HALO: usize = 16;
const ROWS: usize = 192;

impl Tile<'_> {
    fn render(
        &self,
        mut input: Input<'_>,
        out: &mut [u16],
        stride: usize,
        left: usize,
        first_row: usize,
    ) -> Res<()> {
        let w = self.width;
        let mut work = vec![0; (ROWS + 2 * HALO + 16) * w];
        let mut green_pair = vec![0; w * 2];
        let mut tmp = vec![0; w];
        for (i, dest) in out.chunks_mut(2 * stride * ROWS).enumerate() {
            let y0 = self.top + first_row + i * ROWS;
            let y1 = y0 + dest.len() / (2 * stride);
            let base = 4 + (y0.saturating_sub(4 + HALO) / 8) * 8;
            let end = 4 + ((y1 + HALO).min(self.end) - 4).next_multiple_of(8);
            let size = (end - base) * w;
            let low = &mut work[..size];
            self.reconstruct(&mut input, low, &mut tmp, base, 0)?;
            // Only two green detail rows are live. An odd green uses the
            // previous row of detail, an even green the next row of odd.
            let (mut prev, mut curr) = green_pair.split_at_mut(w);
            let write = |dest: &mut [u16], y: usize, detail: &[i32], low: &[i32]| {
                let row = &mut dest[(y - y0) * stride * 2 + left..];
                let p = (y - base) * w;
                let down = if y + 1 == self.end { p } else { p + w };
                for x in 0..w {
                    let l = x.saturating_sub(1);
                    let sum = low[p + l] + low[p + x] + low[down + l] + low[down + x];
                    row[2 * x + 1] = (low[p + x] + 2048).clamp(0, 4095) as u16;
                    row[2 * x + stride] = (detail[x] + (sum >> 2) + 2048).clamp(0, 4095) as u16;
                }
            };
            let start = (y0 - 1 - 4) / 8;
            let stop = ((y1 + 1).min(self.end) - 4).div_ceil(8);
            for k in start..stop {
                let ch = &self.bands[12][k];
                let mut bits = Bits {
                    data: if ch.data.is_empty() {
                        &[]
                    } else {
                        input.read(ch.data)?
                    },
                    pos: 0,
                };
                let c = 4 + 8 * k;
                for y in c.max(self.top)..(c + 8).min(self.end).min(y1 + 1) {
                    if ch.data.is_empty() {
                        curr.fill(0);
                    } else {
                        bits.line(curr, ch.q[0])?;
                    }
                    if y == self.top {
                        prev.copy_from_slice(curr);
                    }
                    if y >= y0 {
                        let p = (y - base) * w;
                        for x in 0..w {
                            let r = (x + 1).min(w - 1);
                            let sum = curr[x] + prev[x] + curr[r] + prev[r];
                            low[p + x] -= (sum + 4) >> 3;
                        }
                    }
                    if y > y0 {
                        write(dest, y - 1, prev, low);
                    }
                    std::mem::swap(&mut prev, &mut curr);
                }
            }
            if y1 == self.end {
                write(dest, y1 - 1, prev, low);
            }
            // The two green samples stay in 12-bit code space until both
            // chroma passes have used their mean. No full RGB plane exists.
            for lane in 1..=2 {
                self.reconstruct(&mut input, low, &mut tmp, base, lane)?;
                for (j, row) in dest.chunks_exact_mut(2 * stride).enumerate() {
                    let p = (y0 + j - base) * w;
                    for x in 0..w {
                        let cell = left + 2 * x;
                        let a = row[cell + 1] as usize;
                        let b = row[cell + stride] as usize;
                        let index = (((a + b) >> 1) as i32 + 2 * low[p + x]).clamp(0, 4095);
                        if lane == 1 {
                            row[cell] = LINEAR[index as usize];
                        } else {
                            row[cell + stride + 1] = LINEAR[index as usize];
                            row[cell + 1] = LINEAR[a];
                            row[cell + stride] = LINEAR[b];
                        }
                    }
                }
            }
        }
        Ok(())
    }
}

/// Decode the exact byte span of the TIFF CFA strip to row-major, linear u16.
pub fn decode(input: &mut Input<'_>, data: &[u8], w: usize, h: usize) -> Res<Vec<u16>> {
    if data.len() < 512 || w > 30000 || h > 30000 || w * h > 100_000_000 {
        return Err(BAD);
    }
    let u32le = |off: usize| u32::from_le_bytes(data[off..off + 4].try_into().unwrap()) as usize;
    let count = u32le(0);
    if !(1..=16).contains(&count) {
        return Err(BAD);
    }
    let mut tiles = Vec::new();
    let mut area = 0;
    for k in 0..count {
        let rec = 8 + 24 * k;
        let offset = u32le(rec);
        let (x, y, tw, th) = (
            u32le(rec + 8),
            u32le(rec + 12),
            u32le(rec + 16),
            u32le(rec + 20),
        );
        if u32le(rec + 4) != 0
            || offset < 512
            || x > w
            || y > h
            || tw > w - x
            || th > h - y
            || tw < 16
            || th < 32
            || tw % 16 != 0
            || (x | y | th) & 1 != 0
            || tiles
                .iter()
                .any(|&(a, b, r, d, _)| x < r && y < d && x + tw > a && y + th > b)
        {
            return Err(BAD);
        }
        let tile = Tile::parse(data.get(offset..).ok_or(BAD)?, tw, th)?;
        tiles.push((x, y, x + tw, y + th, tile));
        area += tw * th;
    }
    if area != w * h {
        return Err(BAD);
    }
    let mut out = vec![0; area];
    let threads = std::thread::available_parallelism().map_or(1, |n| n.get().min(4));
    for (x, y, _, end, tile) in tiles {
        let rows = ((end - y) / 2).div_ceil(threads);
        let tile = &tile;
        std::thread::scope(|scope| -> Res<()> {
            let mut handles = Vec::new();
            for (i, part) in out[y * w..end * w].chunks_mut(2 * rows * w).enumerate() {
                // One reusable file window per worker, shared by all 13 bands.
                let reader = input.fork();
                handles.push(
                    std::thread::Builder::new()
                        .spawn_scoped(scope, move || tile.render(reader, part, w, x, i * rows))
                        .map_err(|_| "ARW6 thread")?,
                );
            }
            for worker in handles {
                worker.join().map_err(|_| BAD)??;
            }
            Ok(())
        })?;
    }
    Ok(out)
}

// The response is unity through code 1427, then represented by 8-bit deltas.
static LINEAR: [u16; 4096] = {
    let mut table = [0u16; 4096];
    let mut i = 1;
    while i < 4096 {
        table[i] = table[i - 1] + if i < 1428 { 1 } else { DELTA[i - 1428] as u16 };
        i += 1;
    }
    table
};
#[rustfmt::skip]
const DELTA: [u8;2668] = [
    2,1,1,1,1,1,1,1,2,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,2,1,1,1,1,1,1,1,
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,2,1,1,1,1,1,1,1,2,1,1,1,1,1,1,1,
    1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,2,1,1,1,1,1,2,1,
    1,1,2,1,1,1,1,1,2,1,1,1,1,1,2,1,1,1,2,1,1,1,2,1,2,1,1,2,1,1,1,1,
    2,1,1,1,1,1,2,1,1,1,2,1,1,1,2,1,1,1,2,1,1,1,2,1,2,1,1,2,1,1,1,1,
    2,1,1,1,1,1,2,1,2,1,1,2,1,1,2,1,1,1,2,1,1,1,2,1,1,1,2,1,1,1,2,1,
    1,1,2,1,1,1,2,1,2,1,1,2,1,1,2,1,2,1,1,2,1,2,1,2,2,1,2,1,2,1,2,1,
    2,1,1,2,1,2,1,2,2,1,2,1,2,1,2,1,1,1,2,1,1,2,1,2,1,2,1,2,1,2,1,2,
    1,2,1,2,1,1,2,1,2,1,1,2,1,2,1,2,2,1,2,1,2,1,2,1,2,1,1,2,1,2,1,2,
    2,1,2,1,2,2,2,1,2,2,2,1,2,2,1,2,2,1,2,1,2,2,1,2,2,1,2,1,2,2,2,1,
    2,2,2,1,2,2,1,2,2,1,2,1,2,2,2,1,2,2,2,1,2,2,1,2,2,1,2,1,2,2,1,2,
    2,1,2,1,2,2,2,1,2,2,2,1,2,2,2,2,2,1,2,2,2,2,2,1,2,2,2,1,2,2,2,2,
    2,2,2,2,2,2,2,1,2,2,2,1,2,2,2,2,2,1,2,2,2,2,2,2,2,1,2,2,2,2,2,2,
    2,1,2,2,2,2,2,1,2,2,2,1,2,2,2,2,2,2,2,2,2,2,2,2,2,2,2,2,2,2,2,2,
    2,2,2,2,2,2,2,2,2,2,2,2,2,2,2,2,3,2,2,2,2,2,2,2,2,2,2,2,2,2,2,2,
    2,2,2,2,2,2,2,2,2,2,2,2,2,2,3,2,3,2,2,3,2,2,2,2,3,2,2,2,2,2,3,2,
    2,2,3,2,2,2,3,2,2,2,3,2,2,2,3,2,3,2,2,3,2,2,3,2,2,2,3,2,2,2,3,2,
    2,2,3,2,2,2,3,2,3,2,2,3,2,3,2,3,2,3,2,3,2,2,3,2,2,2,3,2,2,3,2,3,
    2,3,2,3,2,2,3,2,3,2,2,3,2,2,3,2,3,2,2,3,2,3,2,3,2,3,2,3,2,3,2,3,
    3,2,3,2,3,3,2,3,3,2,3,2,3,3,3,2,3,3,3,2,3,3,2,3,2,3,2,3,2,3,3,2,
    3,3,3,2,3,3,2,3,2,3,2,3,2,3,3,2,3,3,3,2,3,3,3,3,3,2,3,3,3,3,3,2,
    3,3,3,2,3,3,3,3,3,2,3,3,3,3,3,3,3,2,3,3,3,3,3,3,3,2,3,3,3,3,3,3,
    3,3,3,3,3,3,3,3,3,2,3,3,3,3,3,3,4,3,3,3,3,3,3,3,3,3,3,3,3,3,3,3,
    4,3,3,3,3,3,3,3,4,3,3,3,3,3,3,3,4,3,3,3,3,3,4,3,3,3,4,3,3,3,4,3,
    3,3,4,3,3,3,4,3,3,3,4,3,3,3,4,3,4,3,3,4,3,3,4,3,4,3,3,4,3,3,4,3,
    4,3,3,4,3,4,3,4,3,4,3,4,3,4,3,4,3,4,3,4,3,4,3,4,3,4,3,4,3,4,3,4,
    4,3,4,3,4,4,3,4,3,4,3,4,3,4,4,3,4,4,4,3,4,4,3,4,4,3,4,3,4,4,4,4,
    4,3,4,4,4,4,4,3,4,4,4,3,4,4,4,4,4,3,4,4,4,4,4,4,4,4,4,4,4,4,4,3,
    4,4,4,3,4,4,4,4,4,4,4,4,4,4,4,4,5,4,4,4,4,4,4,4,5,4,4,4,4,4,4,4,
    4,4,4,4,4,4,5,4,4,4,5,4,4,4,5,4,4,4,5,4,4,4,5,4,5,4,4,5,4,4,5,4,
    5,4,4,5,4,4,5,4,4,4,5,4,4,5,4,5,4,5,4,5,4,5,4,5,4,5,4,5,4,5,4,5,
    5,4,5,4,5,5,4,5,4,5,4,5,4,5,5,4,5,5,5,4,5,5,5,4,5,5,5,4,5,5,5,4,
    5,5,5,4,5,5,5,5,5,4,5,5,5,5,5,5,5,4,5,5,5,5,5,5,5,5,5,5,5,5,5,5,
    5,5,5,5,5,5,5,5,6,5,5,5,5,5,5,5,6,5,5,5,5,5,6,5,5,5,6,5,5,5,6,5,
    5,5,6,5,5,5,6,5,6,5,5,6,5,5,6,5,6,5,5,6,5,6,5,6,5,6,5,6,5,6,5,6,
    5,6,5,6,5,6,6,5,6,6,6,5,6,6,5,6,5,6,5,6,5,6,6,6,6,5,6,6,6,6,6,5,
    6,6,6,5,6,6,6,6,6,5,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,7,6,
    6,6,7,6,6,6,6,6,6,6,6,6,6,6,7,6,7,6,6,7,6,6,7,6,7,6,6,7,6,6,7,6,
    6,6,7,6,6,7,6,7,6,7,6,7,6,7,6,7,7,6,7,6,7,7,6,7,7,6,7,6,7,7,7,6,
    7,7,7,6,7,7,7,6,7,7,7,6,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,
    7,7,7,7,7,7,7,7,8,7,7,7,7,7,8,7,7,7,8,7,7,7,8,7,8,7,7,8,7,7,8,7,
    8,7,7,8,7,8,7,8,7,8,7,8,7,8,8,7,8,8,8,7,8,8,7,8,8,7,8,7,8,8,8,7,
    8,8,8,7,8,8,8,8,8,7,8,8,8,8,8,8,8,8,8,8,8,8,8,8,8,8,8,8,8,8,9,8,
    8,8,9,8,8,8,9,8,8,8,9,8,8,8,9,8,9,8,8,9,8,9,8,9,8,9,8,9,8,9,8,9,
    8,9,8,9,8,9,9,8,9,9,9,8,9,9,9,9,9,8,9,9,9,9,9,8,9,9,9,8,9,9,9,9,
    10,9,9,9,9,9,9,9,10,9,9,9,9,9,10,9,9,9,10,9,9,9,10,9,9,9,10,9,9,10,9,10,
    9,10,9,10,9,10,9,10,9,10,9,10,9,10,10,9,10,10,10,9,10,10,10,9,10,10,10,9,10,10,10,10,
    10,10,10,10,10,10,10,10,10,10,10,10,10,10,11,10,10,10,11,10,10,10,11,10,11,10,10,11,10,10,11,10,
    11,10,10,11,10,11,10,11,10,11,10,11,10,11,10,11,11,10,11,10,11,11,11,11,11,10,11,11,11,11,11,11,
    11,10,11,11,11,11,11,11,12,11,11,11,11,11,12,11,11,11,12,11,11,11,12,11,11,11,12,11,11,12,11,12,
    12,11,12,11,12,12,11,12,11,12,11,12,11,12,12,12,12,11,12,12,12,12,12,12,12,11,12,12,12,12,12,12,
    12,12,12,12,12,12,13,12,12,12,13,12,12,12,13,12,13,12,12,13,12,13,12,13,12,13,12,13,12,13,12,13,
    13,12,13,12,13,13,13,13,13,12,13,13,13,13,13,13,13,13,13,13,13,13,13,13,14,13,13,13,13,13,14,13,
    13,13,14,13,13,14,13,14,13,14,13,14,13,14,13,14,13,14,13,14,13,14,14,14,14,13,14,14,14,14,14,14,
    14,14,14,14,14,14,14,14,14,14,14,14,14,14,15,14,15,14,14,15,14,15,14,15,14,15,14,15,14,15,14,15,
    15,14,15,14,15,15,15,14,15,15,15,14,15,15,15,15,15,15,15,15,15,15,16,15,15,15,16,15,15,15,16,15,
    16,15,15,16,15,16,15,16,15,16,15,16,15,16,16,16,16,15,16,16,16,16,16,16,16,15,16,16,16,16,16,16,
    17,16,16,16,16,16,17,16,17,16,16,17,16,17,16,17,16,17,16,17,16,17,17,16,17,17,17,16,17,17,17,17,
    17,17,17,17,17,17,17,17,18,17,17,17,17,17,18,17,18,17,17,18,17,18,17,18,18,17,18,17,18,18,18,17,
    18,18,18,17,18,18,18,18,18,18,18,18,18,18,19,18,18,18,19,18,18,18,19,18,19,18,18,19,18,19,19,18,
    19,19,19,18,19,19,19,19,19,18,19,19,19,19,19,19,20,19,19,19,19,19,20,19,20,19,19,20,19,20,19,20,
    20,19,20,19,20,20,20,20,20,19,20,20,20,20,20,20,21,20,20,20,20,20,21,20,20,20,21,20,20,21,20,21,
    21,20,21,20,21,21,21,21,21,20,21,21,21,21,21,21,21,21,21,21,21,21,22,21,22,21,21,22,21,22,21,22,
    22,21,22,21,22,22,22,22,22,21,22,22,22,22,22,22,23,22,22,22,22,22,23,22,23,22,22,23,22,23,23,22,
    23,23,23,22,23,23,23,23,23,22,23,23,23,23,24,23,23,23,24,23,23,24,23,24,24,23,24,23,24,24,24,23,
    24,24,24,23,24,24,24,24,25,24,24,24,24,24,25,24,25,24,24,25,24,25,25,24,25,25,25,24,25,25,25,25,
    25,25,25,25,25,25,26,25,25,25,26,25,25,26,25,26,26,25,26,25,26,26,26,26,26,26,26,26,26,26,27,26,
    26,26,27,26,26,27,26,27,26,27,26,27,26,27,27,27,27,26,27,27,27,27,28,27,27,27,28,27,27,28,27,28,
    28,27,28,27,28,28,28,27,28,28,28,27,28,28,29,28,28,28,29,28,28,29,28,29,29,28,29,28,29,29,29,29,
    29,28,29,29,29,29,30,29,30,29,29,30,29,30,29,30,30,29,30,29,30,30,30,30,30,30,30,30,30,30,31,30,
    31,30,30,31,30,31,31,30,31,31,31,30,31,31,31,31,31,31,31,31,31,32,31,32,31,32,31,32,31,32,32,32,
    32,31,32,32,32,32,33,32,32,32,33,32,32,33,33,32,33,33,33,32,33,33,33,33,33,33,33,33,33,34,33,34,
    33,34,33,34,33,34,34,34,34,33,34,34,34,34,35,34,34,34,35,34,34,35,35,34,35,35,35,34,35,35,35,35,
    36,35,35,35,35,36,35,36,35,36,35,36,35,36,36,36,36,36,36,36,36,37,36,37,36,37,36,37,36,37,37,37,
    37,36,37,37,37,37,38,37,37,37,38,37,37,38,38,38,38,37,38,38,38,38,39,38,38,38,39,38,38,39,39,38,
    39,39,39,38,39,39,39,39,40,39,39,39,39,40,39,40,40,39,40,39,40,40,41,40,40,40,41,40,40,41,40,41,
    41,40,41,40,41,41,41,41,42,41,41,41,41,42,41,42,42,41,42,41,42,42,42,42,43,42,42,42,42,43,43,42,
    43,43,43,42,43,43,43,43,44,43,43,43,43,44,44,43,44,44,44,43,44,44,45,44,44,44,45,44,44,45,45,44,
    45,45,45,44,45,45,46,45,46,45,45,46,45,46,46,46,46,45,46,46,46,47,46,47,46,47,46,47,46,47,47,47,
    47,47,47,47,47,48,47,48,48,47,48,47,48,48,48,48,49,48,48,48,48,87,11,48,49,49,49,48,49,49,50,49,
    50,49,49,50,49,50,50,50,50,50,50,50,50,51,50,51,51,50,51,50,51,51,51,51,52,51,51,51,51,52,52,52,
    52,51,52,52,52,53,52,53,52,53,52,53,52,53,53,53,53,53,53,53,53,54,54,53,54,54,54,53,54,55,54,55,
    54,55,54,55,54,55,55,55,55,55,55,55,55,56,56,55,56,56,56,55,56,57,56,57,56,57,56,57,56,57,57,57,
    57,57,57,57,57,58,58,58,58,57,58,58,
];

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn flat_tile_crosses_stripe_edges() {
        let h = ROWS * 2 + 7;
        let bands = (0..13)
            .map(|_| {
                (0..h.div_ceil(8) + 1)
                    .map(|_| Chunk {
                        data: &[],
                        q: [0; 3],
                    })
                    .collect()
            })
            .collect();
        let tile = Tile {
            width: 8,
            top: 8,
            end: 8 + h,
            bands,
        };
        // Decode a sub-tile and ensure the untouched left column survives.
        let mut canvas = vec![0; 18 * 2 * h];
        tile.render(Input::default(), &mut canvas, 18, 2, 0)
            .unwrap();
        for row in canvas.chunks_exact(18) {
            assert_eq!(row[..2], [0; 2]);
            assert_eq!(row[2..], [2469; 16]);
        }
    }
    #[test]
    fn rice_lines_cannot_consume_adjacent_chunks() {
        let mut bits = Bits { data: &[0], pos: 7 };
        assert!(bits.line(&mut [0; 128], 0).is_err());
    }
}
