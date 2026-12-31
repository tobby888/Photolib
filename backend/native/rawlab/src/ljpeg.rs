// ISO/IEC 10918-1 lossless sequential JPEG. Decode one sample row at a
// time so CR2 slices and partial DNG tiles do not need a second frame.
use crate::Res;

struct Codes {
    fast: [u16; 1024],
    first: [usize; 17],
    end: [usize; 17],
    start: [usize; 17],
    symbols: Vec<u8>,
}
impl Codes {
    fn parse(counts: &[u8], symbols: &[u8]) -> Res<Self> {
        let mut book = Self {
            fast: [0; 1024],
            first: [0; 17],
            end: [0; 17],
            start: [0; 17],
            symbols: symbols.to_vec(),
        };
        let (mut k, mut code) = (0, 0);
        for bits in 1..=16 {
            code *= 2;
            book.first[bits] = code;
            book.start[bits] = k;
            for _ in 0..counts[bits - 1] {
                if code >= 1 << bits || symbols[k] > 16 {
                    return Err("bad Huffman code");
                }
                if bits <= 10 {
                    let s = 10 - bits;
                    book.fast[code << s..(code + 1) << s]
                        .fill(((bits as u16) << 8) | symbols[k] as u16);
                }
                k += 1;
                code += 1;
            }
            book.end[bits] = code;
        }
        Ok(book)
    }
    #[inline(always)]
    fn delta(&self, b: &mut Entropy, src: &[u8], legacy: bool) -> Res<i32> {
        if b.left < 32 {
            b.refill(src)?
        }
        let code = b.peek(16);
        let entry = self.fast[code >> 6];
        let n = if entry != 0 {
            b.left -= (entry >> 8) as i32;
            (entry & 255) as i32
        } else {
            let mut i = 11;
            while i <= 16 && (code >> (16 - i)) >= self.end[i] {
                i += 1
            }
            if i == 17 {
                return Err("invalid prefix");
            }
            b.left -= i as i32;
            self.symbols[self.start[i] + (code >> (16 - i)) - self.first[i]] as i32
        };
        if n == 0 {
            return Ok(0);
        }
        if n == 16 && !legacy {
            return Ok(-32768);
        }
        let v = b.peek(n) as i32;
        b.left -= n;
        Ok(if v < (1 << (n - 1)) {
            v + 1 - (1 << n)
        } else {
            v
        })
    }
}
struct Entropy {
    pos: usize,
    reg: u64,
    left: i32,
    fill: i32,
}
impl Entropy {
    fn refill(&mut self, src: &[u8]) -> Res<()> {
        if let Some(s) = src.get(self.pos..self.pos + 4) {
            if !s.contains(&255) {
                self.reg = (self.reg << 32) | u32::from_be_bytes(s.try_into().unwrap()) as u64;
                self.left += 32;
                self.pos += 4;
                return Ok(());
            }
        }
        while self.left <= 56 {
            let byte = src.get(self.pos).copied();
            if byte.is_none() || byte == Some(255) && src.get(self.pos + 1) != Some(&0) {
                if self.left >= 32 {
                    break;
                }
                if self.left <= self.fill {
                    return Err("truncated JPEG scan");
                }
                self.reg <<= 32 - self.left;
                self.fill += 32 - self.left;
                self.left = 32;
                break;
            }
            let v = byte.unwrap();
            self.pos += 1 + usize::from(v == 255);
            self.reg = (self.reg << 8) | v as u64;
            self.left += 8;
        }
        Ok(())
    }
    #[inline(always)]
    fn peek(&self, n: i32) -> usize {
        ((self.reg >> (self.left - n)) as usize) & ((1usize << n) - 1)
    }
}
fn word(s: &[u8]) -> usize {
    u16::from_be_bytes([s[0], s[1]]) as usize
}
pub fn size(src: &[u8]) -> Res<(usize, usize, usize)> {
    let mut pos = 2;
    if !src.starts_with(&[255, 216]) {
        return Err("missing SOI");
    }
    while let Some(h) = src.get(pos..pos + 4) {
        let n = word(&h[2..]);
        if n < 2 || h[0] != 255 {
            break;
        }
        if h[1] == 0xc3 && n >= 8 {
            let d = src.get(pos + 4..pos + 10).ok_or("bad frame")?;
            return Ok((word(&d[3..]) * d[5] as usize, word(&d[1..]), d[0] as usize));
        }
        pos += 2 + n;
    }
    Err("no SOF3")
}
pub fn rows(
    input: &mut crate::mapped::Input,
    src: &[u8],
    legacy: bool,
    limit: usize,
    write: impl FnMut(usize, &[u16]) -> Res<()>,
) -> Res<()> {
    scan_rows(input, src, legacy, limit, false, write)
}
fn scan_rows(
    input: &mut crate::mapped::Input,
    src: &[u8],
    legacy: bool,
    limit: usize,
    canon422: bool,
    mut write: impl FnMut(usize, &[u16]) -> Res<()>,
) -> Res<()> {
    let (stride, height, precision) = size(src)?;
    if stride == 0 || height == 0 || stride * height > limit || !(2..=16).contains(&precision) {
        return Err("bad JPEG geometry");
    }
    let mut tables: [Option<Codes>; 4] = [None, None, None, None];
    let mut nc = 0;
    let mut paired = false;
    let mut rest = &src[2..];
    let mut restart = 0;
    let scan = loop {
        let h = rest.get(..4).ok_or("bad JPEG header")?;
        if h[0] != 255 {
            return Err("JPEG marker");
        }
        let end = word(&h[2..]) + 2;
        let mut d = rest.get(4..end).ok_or("short segment")?;
        rest = &rest[end..];
        match h[1] {
            0xc3 => {
                nc = *d.get(5).ok_or("SOF")? as usize;
                if !(1..=4).contains(&nc) || d.len() != 6 + nc * 3 {
                    return Err("components");
                }
                paired = nc == 3 && d[7] == 0x21;
                if d[6..].chunks(3).skip(paired as usize).any(|c| c[1] != 17) {
                    return Err("subsampling");
                }
            }
            0xdd if d.len() == 2 => restart = word(d),
            0xc4 => {
                while !d.is_empty() {
                    let counts = d.get(1..17).ok_or("DHT")?;
                    let end = 17 + counts.iter().map(|v| *v as usize).sum::<usize>();
                    let symbols = d.get(17..end).ok_or("DHT short")?;
                    *tables.get_mut(d[0] as usize).ok_or("DHT id")? =
                        Some(Codes::parse(counts, symbols)?);
                    d = &d[end..];
                }
            }
            0xda => break d,
            _ => (),
        }
    };
    if nc == 0 || scan.len() != 4 + nc * 2 || scan[0] as usize != nc {
        return Err("multiscan");
    }
    if canon422 && !paired {
        return Err("Canon sRAW sampling");
    }
    let pred = scan[scan.len() - 3];
    let shift = scan[scan.len() - 1] & 15;
    if !(1..=7).contains(&pred) || shift as usize >= precision {
        return Err("predictor");
    }
    let mut codes = Vec::new();
    for i in 0..nc {
        codes.push(
            tables
                .get((scan[i * 2 + 2] >> 4) as usize)
                .and_then(Option::as_ref)
                .ok_or("missing codebook")?,
        );
    }
    let mut b = Entropy {
        pos: 0,
        reg: 0,
        left: 0,
        fill: 0,
    };
    let mut line = vec![0u16; stride];
    let mut up = line.clone();
    let mut scaled = Vec::new();
    if shift != 0 {
        scaled.resize(stride, 0u16)
    }
    let mid = 1i32 << (precision - shift as usize - 1);
    if paired {
        if pred != 1 || restart != 0 || shift != 0 || stride % 6 != 0 {
            return Err("unsupported YCC scan");
        }
        let mut seed = [mid; 3];
        for y in 0..height {
            let offset = b.pos;
            let scan = input.row(rest, offset, stride * 8 + 16)?;
            b.pos = 0;
            let [mut luma, mut u, mut v] = seed;
            for (x, quad) in line.chunks_exact_mut(6).enumerate() {
                let first = luma + codes[0].delta(&mut b, scan, false)?;
                luma = first + codes[0].delta(&mut b, scan, false)?;
                u += codes[1].delta(&mut b, scan, false)?;
                v += codes[2].delta(&mut b, scan, false)?;
                if x == 0 {
                    seed = [first, u, v]
                }
                if b.left < b.fill {
                    return Err("YCC short");
                }
                if canon422 {
                    if (first | luma | u | v) as u32 >= 32768 {
                        return Err("Canon sRAW range");
                    }
                    quad.copy_from_slice(&[first as u16, u as u16, v as u16, luma as u16, 0, 0]);
                    continue;
                }
                let cb = (u - 16383) as f32;
                let cr = (v - 16383) as f32;
                for (p, l) in quad.chunks_exact_mut(3).zip([first as f32, luma as f32]) {
                    p[0] = (l + 1.402 * cr) as u16;
                    p[1] = (-0.71414_f32).mul_add(cr, (-0.34414_f32).mul_add(cb, l)) as u16;
                    p[2] = (l + 1.772 * cb) as u16;
                }
            }
            write(y, &line)?;
            b.pos += offset;
        }
        return Ok(());
    }
    let mut interval = 0;
    for y in 0..height {
        let offset = b.pos;
        let scan = input.row(rest, offset, stride * 8 + 16)?;
        b.pos = 0;
        let mut first = y == 0;
        if restart > 0 && interval == restart {
            if b.left < b.fill
                || scan.get(b.pos) != Some(&255)
                || !matches!(scan.get(b.pos + 1), Some(0xd0..=0xd7))
            {
                return Err("restart marker");
            }
            b.left = 0;
            b.fill = 0;
            b.pos += 2;
            interval = 0;
            first = true;
        }
        interval += stride / nc;
        if restart > 0 && interval > restart {
            return Err("mid-row restart");
        }
        for i in 0..nc {
            let a = if first { mid } else { up[i] as i32 };
            line[i] = (a + codes[i].delta(&mut b, scan, legacy)?) as u16;
        }
        if first || pred == 1 {
            match codes.as_slice() {
                [a] => horizontal(&mut line, [a], &mut b, scan, legacy)?,
                [a, c] => horizontal(&mut line, [a, c], &mut b, scan, legacy)?,
                [a, c, d] => horizontal(&mut line, [a, c, d], &mut b, scan, legacy)?,
                [a, c, d, e] => horizontal(&mut line, [a, c, d, e], &mut b, scan, legacy)?,
                _ => return Err("components"),
            }
        } else {
            for x in (nc..stride).step_by(nc) {
                for (i, code) in codes.iter().enumerate() {
                    let p = x + i;
                    let a = line[p - nc] as i32;
                    let u = up[p] as i32;
                    let ul = up[p - nc] as i32;
                    let estimate = match pred {
                        2 => u,
                        3 => ul,
                        4 => a + u - ul,
                        5 => a + ((u - ul) >> 1),
                        6 => u + ((a - ul) >> 1),
                        _ => (a + u) >> 1,
                    };
                    line[p] = (estimate + code.delta(&mut b, scan, legacy)?) as u16;
                }
            }
        }
        if b.left < b.fill {
            return Err("short scan");
        }
        if shift == 0 {
            write(y, &line)?
        } else {
            for (i, v) in line.iter().enumerate() {
                scaled[i] = v << shift
            }
            write(y, &scaled)?;
        }
        std::mem::swap(&mut line, &mut up);
        b.pos += offset;
    }
    Ok(())
}

// With the left predictor, keep the last complete component group in
// registers instead of consulting the row above for every sample.
fn horizontal<const N: usize>(
    line: &mut [u16],
    codes: [&Codes; N],
    b: &mut Entropy,
    scan: &[u8],
    legacy: bool,
) -> Res<()> {
    let mut prev: [u16; N] = line[..N].try_into().unwrap();
    for group in line[N..].chunks_exact_mut(N) {
        for i in 0..N {
            prev[i] = prev[i].wrapping_add(codes[i].delta(b, scan, legacy)? as u16);
            group[i] = prev[i];
        }
    }
    Ok(())
}

// EOS 7D sRAW. Entropy prediction follows SOF rows, but the decoded
// pairs fill vertical CR2 slices. Only interpolate after reassembly.
pub fn sraw7(
    input: &mut crate::mapped::Input,
    src: &[u8],
    d: crate::tiff::Dir,
    root: crate::tiff::Dir,
    dim: usize,
    limit: usize,
) -> Res<crate::decode::Sensor> {
    let (stride, h, bits) = size(src)?;
    let w = stride / 3;
    crate::decode::bounds(w, h, dim, limit.min(32_000_000))?;
    let slices = d.tag(0xc640).ok_or("sRAW slices")?;
    let n = slices.val(0).ok_or("sRAW slices")?;
    let step = slices.val(1).unwrap_or(0);
    let tail = slices.val(2).unwrap_or(0);
    if bits != 15
        || stride % 6 != 0
        || step == 0
        || step % 4 != 0
        || tail > step
        || tail == 0
        || tail % 4 != 0
        || step * n + tail != w * 2
    {
        return Err("sRAW layout");
    }
    let notes = root
        .t
        .dir(root.num(34665, 0))
        .and_then(|e| e.tag(37500))
        .ok_or("sRAW maker note")?;
    let m = root
        .t
        .dir(notes.bytes.as_ptr() as usize - root.t.data.as_ptr() as usize)
        .ok_or("sRAW metadata")?;
    let cd = m
        .tag(0x4001)
        .filter(|b| b.count() == 1337 && b.val(0) == Some(7))
        .ok_or("sRAW ColorData")?;
    // ColorData v7 holds distinct RGGB gains for the final white balance
    // and the camera's encoded YCC planes. Both are needed for development.
    let wb = [63, 64, 66].map(|i| cd.real(i).unwrap_or(0.));
    let gain = [78, 79, 80, 81].map(|i| cd.val(i).unwrap_or(0));
    let max = *gain.iter().max().unwrap();
    if gain.contains(&0) || max > 4096 {
        return Err("sRAW gain");
    }
    let mul = [0, 1, 3].map(|c| (gain[c] * max / 1024) as i32);
    // Slice lengths count encoded samples, four per two pixels. Scatter
    // each predictor row directly to the final RGB-sized allocation.
    let mut pixels = vec![0u16; stride * h];
    let (mut x, mut y, mut col) = (0, 0, 0);
    scan_rows(input, src, false, w * h * 3, true, |_, mut line| {
        while !line.is_empty() {
            let end = (x + step / 2).min(w);
            let len = ((end - col) * 3).min(line.len());
            let start = (w * y + col) * 3;
            pixels[start..start + len].copy_from_slice(&line[..len]);
            line = &line[len..];
            col += len / 3;
            if col == end {
                y += 1;
                if y == h {
                    y = 0;
                    x = end;
                }
                col = x;
            }
        }
        Ok(())
    })?;
    // Half-rate chroma, rounded up on ties. The 7D uses signed Q14
    // conversion coefficients and Q10 gains before the usual WB stage.
    for row in pixels.chunks_exact_mut(stride) {
        for i in (0..stride).step_by(6) {
            for c in [1, 2] {
                let left = row[i + c];
                let right = row.get(i + c + 6).copied().unwrap_or(left);
                row[i + c + 3] = (left + right + 1) >> 1;
            }
            for p in row[i..i + 6].chunks_exact_mut(3) {
                let y = p[0] as i32;
                let u = ((p[1] as i32 - 16384) * 4 + 8) as i16 as i32;
                let v = ((p[2] as i32 - 16384) * 4 + 8) as i16 as i32;
                let delta = [
                    50 * u + 22929 * v,
                    -5640 * u - 11751 * v,
                    29040 * u - 101 * v,
                ];
                for c in 0..3 {
                    p[c] = (((y + (delta[c] >> 14)) * mul[c]) >> 10).clamp(0, 32767) as u16;
                }
            }
        }
    }
    Ok(crate::decode::Sensor {
        name: root.text(272).to_owned(),
        codec: "CR2 sRAW 4:2:2",
        w,
        h,
        area: [0, 0, w, h],
        flip: root.num(274, 1),
        colors: [0, 1, 1, 2],
        channels: 3,
        xtrans: None,
        pixels,
        black: 0.,
        white_level: 16383.,
        wb,
        matrix: [
            1.92050, -1.04135, 0.12086, -0.24697, 1.75935, -0.51239, -0.00695, -0.48955, 1.49651,
        ],
    })
}
