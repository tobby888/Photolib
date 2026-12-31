use crate::{ljpeg, tiff::Dir, Res};

pub struct Sensor {
    pub name: String,
    pub codec: &'static str,
    pub w: usize,
    pub h: usize,
    pub area: [usize; 4], // x,y,width,height
    pub flip: usize,
    pub colors: [usize; 4],
    pub channels: usize,
    pub xtrans: Option<[usize; 36]>,
    pub pixels: Vec<u16>,
    pub black: f32,
    pub white_level: f32,
    pub wb: [f32; 3],
    pub matrix: [f32; 9],
}
pub fn bounds(w: usize, h: usize, dim: usize, limit: usize) -> Res<()> {
    if w < 2 || h < 2 {
        return Err("empty");
    }
    if w > dim.min(30000) || h > dim.min(30000) || w * h > limit.min(100_000_000) {
        return Err("large");
    }
    Ok(())
}
pub fn unpack(src: &[u8], dst: &mut [u16], bits: usize, le: bool) -> Res<()> {
    if src.len() * 8 < dst.len() * bits {
        return Err("packed short");
    }
    match bits {
        16 => {
            for (p, s) in dst.iter_mut().zip(src.chunks_exact(2)) {
                *p = if le {
                    u16::from_le_bytes([s[0], s[1]])
                } else {
                    u16::from_be_bytes([s[0], s[1]])
                }
            }
        }
        8 => {
            for (p, v) in dst.iter_mut().zip(src) {
                *p = *v as u16
            }
        }
        9..=15 => {
            let (mut r, mut n, mut j) = (0u32, 0, 0);
            for p in dst {
                while n < bits {
                    r = r << 8 | src[j] as u32;
                    j += 1;
                    n += 8
                }
                n -= bits;
                *p = ((r >> n) & ((1 << bits) - 1)) as u16
            }
        }
        _ => return Err("bits"),
    }
    Ok(())
}
fn arw2(input: &mut crate::mapped::Input, src: &[u8], raw: &mut [u16], d: Dir) -> Res<()> {
    if src.len() < raw.len() || raw.len() % 32 != 0 {
        return Err("ARW2 size");
    }
    let knees = d.tag(0x7010).ok_or("missing ARW2 curve")?;
    let mut lut = [0u16; 2048];
    let mut v = 0u32;
    for i in 1..4096 {
        let step = (0..4)
            .filter(|k| i > ((knees.val(*k).unwrap_or(0) >> 2) & 4095))
            .count();
        v += 1 << step;
        if i % 2 == 0 {
            lut[i / 2] = v.min(65535) as u16
        }
    }
    for (part, dst) in src.chunks(65536).zip(raw.chunks_mut(65536)) {
        for (input, out) in input
            .read(part)?
            .chunks_exact(32)
            .zip(dst.chunks_exact_mut(32))
        {
            for (color, packet) in input.chunks_exact(16).enumerate() {
                let mut r = u128::from_le_bytes(packet.try_into().unwrap());
                let max = r as usize & 2047;
                let min = (r >> 11) as usize & 2047;
                let hi = (r >> 22) as usize & 15;
                let lo = (r >> 26) as usize & 15;
                if max < min || hi == lo {
                    return Err("ARW2 indices");
                }
                let shift = (usize::BITS - (max - min).leading_zeros()).saturating_sub(7);
                r >>= 30;
                for i in 0..16 {
                    let x = if i == hi {
                        max
                    } else if i == lo {
                        min
                    } else {
                        let p = min + (((r as usize) & 127) << shift);
                        r >>= 7;
                        p.min(2047)
                    };
                    out[2 * i + color] = lut[x];
                }
            }
        }
    }
    Ok(())
}
fn cr2(
    input: &mut crate::mapped::Input,
    src: &[u8],
    dst: &mut [u16],
    d: Dir,
    w: usize,
    h: usize,
    lead: usize,
) -> Res<()> {
    let slice = d.tag(0xc640);
    let n = d.num(0xc640, 0);
    let stride = if n > 0 {
        slice.and_then(|s| s.val(1)).ok_or("CR2 slice")?
    } else {
        w
    };
    if stride == 0 || stride > w || n * stride >= w {
        return Err("slice size");
    }
    let mut pos = 0;
    ljpeg::rows(input, src, false, w * h, |_, mut row| {
        while !row.is_empty() {
            let block = (pos / (stride * h)).min(n);
            let offset = pos - block * stride * h;
            let width = if block == n {
                w - block * stride
            } else {
                stride
            };
            let take = (width - offset % width).min(row.len());
            let i = (offset / width) * w + block * stride + offset % width;
            // The 1D III has two leading samples in raster order. Apply the
            // displacement after slice mapping so it can cross row boundaries.
            let skip = lead.saturating_sub(i).min(take);
            let start = i.saturating_sub(lead);
            dst[start..start + take - skip].copy_from_slice(&row[skip..take]);
            pos += take;
            row = &row[take..];
        }
        Ok(())
    })?;
    if pos != w * h {
        return Err("CR2 short");
    }
    Ok(())
}
fn tile(
    input: &mut crate::mapped::Input,
    src: &[u8],
    pixels: &mut [u16],
    image: (usize, usize),
    origin: (usize, usize),
    size: (usize, usize),
    sony: bool,
    legacy: bool,
) -> Res<()> {
    // Small tiles contain a header and entropy data in the same window.
    let mut borrowed = crate::mapped::Input::default();
    let (input, src) = if src.len() <= 256 * 1024 {
        (&mut borrowed, input.read(src)?)
    } else {
        (input, src)
    };
    let (x, y) = origin;
    let (tw, th) = size;
    let (w, nc) = image;
    let count = (w - x).min(tw) * nc;
    let height = th.min((pixels.len() / (w * nc)) - y);
    let sw = w * nc;
    let (cols, rows, _) = ljpeg::size(src)?;
    if sony && (cols != 2 * tw || rows * 2 != th) {
        return Err("Sony tile shape");
    }
    let stride = if cols * rows == tw * th * nc {
        tw * nc
    } else if cols * rows == count * height {
        count
    } else {
        return Err("tile geometry");
    };
    ljpeg::rows(input, src, legacy, tw * th * nc, |r, line| {
        if sony {
            if r * 2 >= height {
                return Ok(());
            }
            let a = (y + r * 2) * sw + x;
            for (j, quad) in line.chunks_exact(4).take(count / 2).enumerate() {
                let p = a + 2 * j;
                pixels[p..p + 2].copy_from_slice(&quad[..2]);
                if r * 2 + 1 < height {
                    pixels[p + sw..p + sw + 2].copy_from_slice(&quad[2..])
                }
            }
        } else if stride == cols {
            if r < height {
                let a = (y + r) * sw + x * nc;
                pixels[a..a + count].copy_from_slice(&line[..count])
            }
        } else {
            for (k, v) in line.iter().enumerate() {
                let p = r * cols + k;
                if p / stride < height && p % stride < count {
                    pixels[(y + p / stride) * sw + x * nc + p % stride] = *v
                }
            }
        }
        Ok(())
    })
}
// DNG ColorMatrix maps XYZ into camera space. Compose with linear sRGB
// primaries, normalize for a neutral target, then invert the 3x3 transform.
fn camera_to_rgb(tag: crate::tiff::Tag) -> Option<[f32; 9]> {
    if tag.count() != 9 {
        return None;
    }
    let xyz = [
        [0.4124564, 0.3575761, 0.1804375],
        [0.2126729, 0.7151522, 0.072175],
        [0.0193339, 0.119192, 0.9503041],
    ];
    let mut m = [0.; 9];
    for i in 0..3 {
        let row = &mut m[3 * i..3 * i + 3];
        for j in 0..3 {
            let weight = tag.real(i * 3 + j)?;
            for c in 0..3 {
                row[c] += weight * xyz[j][c];
            }
        }
        let sum = row.iter().sum::<f32>();
        if sum < 0.0001 {
            return None;
        }
        for c in row {
            *c /= sum;
        }
    }
    inverse(m)
}
pub(crate) fn inverse(m: [f32; 9]) -> Option<[f32; 9]> {
    let [a, b, c, d, e, f, g, h, i] = m;
    let inv = [
        e * i - f * h,
        c * h - b * i,
        b * f - c * e,
        f * g - d * i,
        a * i - c * g,
        c * d - a * f,
        d * h - e * g,
        b * g - a * h,
        a * e - b * d,
    ];
    let det = a * inv[0] + b * inv[3] + c * inv[6];
    if det.abs() < 1e-6 {
        return None;
    }
    let out = inv.map(|x| x / det);
    out.iter().all(|x| x.abs() < 16.).then_some(out)
}
impl Sensor {
    pub const A7S2_LOW_LIGHT: [f32; 3] = [1.94, 1., 2.68];
    pub fn display_step(&self) -> usize {
        let limit = if self.name == "ILCE-7M5" {
            34_000_000
        } else {
            32_000_000
        };
        if self.area[2] * self.area[3] > limit {
            2
        } else {
            1
        }
    }
    pub fn sample_pitch(&self) -> usize {
        ((self.area[2] * self.area[3] / 100000) as f32)
            .sqrt()
            .max(3.) as usize
            | 1
    }
    pub fn white(&self) -> f32 {
        if self.codec == "RAF DBP" {
            return 4095.;
        }
        if self.name == "NIKON D6" && self.black < 500. {
            return 4095.;
        }
        self.white_level
    }
    pub fn calibrate(&mut self) {
        for line in include_str!("sensors.tsv").lines() {
            let Some((name, values)) = line.split_once('\t') else {
                continue;
            };
            // Some DNG and PEF pairs share model and dimensions but differ
            // in active area, colour response and nominal white level.
            let (name, codec) = name.split_once('|').unwrap_or((name, self.codec));
            if codec != self.codec || !self.name.eq_ignore_ascii_case(name) {
                continue;
            }
            let mut f = values.split_whitespace().map(|v| v.parse::<f32>().unwrap());
            if (f.next().unwrap() as usize, f.next().unwrap() as usize) != (self.w, self.h) {
                // RAF packing modes can change the optical margins. Carry
                // over only the same X-Trans model's colour response. Any
                // exact match later in the table still takes precedence.
                if self.codec == "RAF" && self.xtrans.is_some() {
                    for (dst, value) in self.matrix.iter_mut().zip(f.skip(4 + 1 + 4)) {
                        *dst = value;
                    }
                }
                continue;
            }
            for v in &mut self.area {
                *v = f.next().unwrap() as usize
            }
            if self.black == 0. {
                self.black = f.next().unwrap()
            } else {
                f.next();
            }
            for v in &mut self.colors {
                *v = f.next().unwrap() as usize
            }
            for v in &mut self.matrix {
                *v = f.next().unwrap()
            }
            self.white_level = f.next().unwrap();
            break;
        }
    }
}
pub fn decode(data: &[u8], dim: usize, limit: usize) -> Res<Sensor> {
    unpack_file(data, dim, limit, &mut Default::default(), false)
}
pub(crate) fn unpack_file(
    data: &[u8],
    dim: usize,
    limit: usize,
    input: &mut crate::mapped::Input,
    display: bool,
) -> Res<Sensor> {
    unpack_target(
        data,
        dim,
        limit,
        input,
        if display {
            Output::Display
        } else {
            Output::Sensor
        },
    )
}

#[derive(Clone, Copy, PartialEq)]
pub(crate) enum Output {
    Sensor,
    Display,
    Native,
}

pub(crate) fn unpack_target(
    data: &[u8],
    dim: usize,
    limit: usize,
    input: &mut crate::mapped::Input,
    output: Output,
) -> Res<Sensor> {
    let display = output != Output::Sensor;
    if data.starts_with(b"FOVb") {
        return crate::x3f::decode(input, data, dim, limit);
    }
    if crate::phase::matches(data) {
        return crate::phase::decode(input, data, dim, limit);
    }
    if data.starts_with(b"II") && data.get(274..283) == Some(b"DSC-F828\0") {
        return crate::legacy::srf(input, data, dim, limit);
    }
    if data.starts_with(b"\0MRM") {
        return crate::legacy::minolta(input, data, dim, limit);
    }
    if data.get(6..14) == Some(b"HEAPCCDR") {
        return crate::crw::decode(input, data, dim, limit);
    }
    if data.starts_with(b"IIRO") || data.starts_with(b"IIRS") {
        return crate::olympus::decode(input, data, dim, limit);
    }
    if data.get(4..8) == Some(b"ftyp") {
        return crate::cr3::decode(input, data, dim, limit);
    }
    if data.starts_with(b"FUJIFILMCCD-RAW ") {
        return crate::fuji::decode(input, data, dim, limit);
    }
    if data.starts_with(b"IIU\0") {
        return crate::panasonic::decode(input, data, dim, limit);
    }
    if crate::arw1::matches(data) {
        return crate::arw1::decode(input, data, dim, limit);
    }
    let (root, d) = crate::tiff::Tiff::parse(data)?;
    if root.is_eos_1ds() {
        let offset = d.tag(0x81).and_then(|t| t.val(0)).ok_or("1Ds offset")?;
        let raw = data.get(offset..).ok_or("1Ds offset")?;
        // Zero means the payload extends to the end of the file.
        let raw = match d.num(0x82, 0) {
            0 => raw,
            len => raw.get(..len).ok_or("1Ds length")?,
        };
        // Each two-component JPEG row contains two successive Bayer rows.
        let (stride, rows, bits) = ljpeg::size(raw)?;
        if (stride, rows, bits) != (8164, 1359, 12) {
            return Err("1Ds geometry");
        }
        let wb = d.tag(0xa4);
        let (w, h) = (stride / 2, rows * 2);
        bounds(w, h, dim, limit)?;
        let mut s = Sensor {
            name: root.text(272).to_owned(),
            codec: "Canon TIFF",
            w,
            h,
            area: [0, 0, w, h],
            flip: root.num(274, 1),
            colors: [1, 0, 2, 1],
            channels: 1,
            xtrans: None,
            pixels: vec![0; w * h],
            black: 0.,
            white_level: 4095.,
            wb: [0, 1, 2].map(|i| wb.and_then(|t| t.real(i)).unwrap_or(0.)),
            matrix: [0.; 9],
        };
        s.calibrate();
        cr2(input, raw, &mut s.pixels, d, w, h, 0)?;
        return Ok(s);
    }
    if d.num(0xfd03, 0) == 32803 && root.text(271).contains("KODAK") {
        return crate::legacy::kdc(input, root, d, dim, limit);
    }
    // Adobe DNG conversion retains Make but writes standard JPEG tiles.
    let sony = root.tag(0xc612).is_none() && root.text(271).eq_ignore_ascii_case("SONY");
    let canon = data.get(8..11) == Some(b"CR\x02");
    let dng = root.tag(0xc612);
    if dng.is_none() && d.num(259, 1) == 7 && root.text(271).eq_ignore_ascii_case("Hasselblad") {
        return crate::threefr::decode(input, data, dim, limit);
    }
    let kodak = root.text(271).eq_ignore_ascii_case("KODAK");
    let compression = match d.num(259, 1) {
        32770 if root.text(271).eq_ignore_ascii_case("SAMSUNG") && d.tag(0xa010).is_none() => 1,
        32773 if root.text(271).starts_with("SAMSUNG TECHWIN") && d.tag(0xa010).is_none() => 1,
        code => code,
    };
    if root.text(271).eq_ignore_ascii_case("SAMSUNG")
        && matches!(compression, 32770 | 32772 | 32773)
    {
        return crate::samsung::decode(input, data, dim, limit);
    }
    let leaf = root
        .tag(0x8606)
        .filter(|t| t.bytes.starts_with(b"PKTS") || t.bytes.starts_with(b"STKP"));
    if !canon
        && !(kodak && root.text(272).starts_with("EOSDCS"))
        && leaf.is_none()
        && dng.is_none()
        && d.num(262, 0) != 32803
        && d.tag(33422).is_none()
    {
        return Err("not a camera image");
    }
    if compression == 65535
        && (root.text(271).to_ascii_uppercase().starts_with("PENTAX")
            || (root.text(271).starts_with("RICOH IMAGING ")
                && root.text(272).starts_with("PENTAX ")))
    {
        return crate::pentax::decode(input, data, dim, limit);
    }
    let tiled = d.tag(324).is_some();
    let offsets = d.tag(if tiled { 324 } else { 273 }).ok_or("offsets")?;
    let sizes = d.tag(if tiled { 325 } else { 279 }).ok_or("sizes")?;
    let block = |i: usize| -> Res<&[u8]> {
        let p = offsets.val(i).ok_or("offset")?;
        let len = sizes.val(i).ok_or("length")?;
        // Some camera DNGs count the active columns only in StripByteCounts.
        // Accept row padding only if one uncompressed strip ends exactly at EOF.
        if dng.is_some()
            && !tiled
            && compression == 1
            && offsets.count() == 1
            && sizes.count() == 1
            && d.num(258, 0) == 16
            && d.num(277, 1) == 1
        {
            let width = d.num(256, 0);
            let height = d.num(257, 0);
            if let Some(active) = d.tag(0xc68d).and_then(|a| a.val(3)) {
                if width <= 30000
                    && active < width
                    && len == active * height * 2
                    && p + width * height * 2 == data.len()
                {
                    return Ok(&data[p..]);
                }
            }
        }
        data.get(p..p + len).ok_or("truncated image")
    };
    let first = block(0)?;
    let (w, h, bits) = if canon {
        let (w, h, bits) = ljpeg::size(first)?;
        if bits == 15 && root.text(272) == "Canon EOS 7D" {
            return ljpeg::sraw7(input, first, d, root, dim, limit);
        }
        let stride = if let Some(slice) = d.tag(0xc640) {
            slice.val(0).unwrap_or(0) * slice.val(1).unwrap_or(0) + slice.val(2).unwrap_or(0)
        } else {
            0
        };
        if stride > 0 && w / 2 == stride && w % 2 == 0 {
            (stride, h * 2, bits)
        } else {
            (w, h, bits)
        }
    } else {
        (d.num(256, 0), d.num(257, 0), d.num(258, 16))
    };
    // The D100 stores ten 12-bit samples and one padding byte per
    // packet in its uncompressed NEF, despite the 34713 tag.
    let d100 = compression == 34713
        && root.text(272) == "NIKON D100"
        && (w, h, bits) == (3034, 2024, 12)
        && first.len() == 4864 * h
        && d.num(277, 1) == 1;
    let w = if d100 { 3040 } else { w };
    bounds(w, h, dim, limit)?;
    let channels = if canon { 1 } else { d.num(277, 1) };
    let ycc = sony && compression == 7 && d.num(262, 0) == 6 && channels == 3 && tiled;
    // Some linear DNGs store one full JPEG XL image in StripOffsets.
    // Keep it to one bounded RGB16 frame and reject incomplete strip tables.
    let jxl_strip = compression == 52546
        && !tiled
        && bits == 16
        && offsets.count() == 1
        && sizes.count() == 1
        && d.num(278, h) >= h
        && d.tag(258)
            .is_some_and(|t| t.count() == 3 && (0..3).all(|i| t.val(i) == Some(16)));
    let linear_tiles = matches!(compression, 7 | 52546)
        && dng.is_some()
        && matches!(bits, 10 | 12 | 16)
        && (tiled || jxl_strip)
        && channels == 3
        && d.num(262, 0) == 34892
        && w * h <= 50_000_000;
    if !linear_tiles
        && channels != 1
        && !(channels == 3 && (d.num(262, 0) == 34892 || ycc) && w * h <= 32_000_000)
    {
        return Err("channels");
    }
    let model = if root.text(272).is_empty() {
        root.text(0xc614)
    } else {
        root.text(272)
    };
    let mut s = Sensor {
        white_level: 65535.,
        name: model.to_owned(),
        codec: if dng.is_some() { "DNG" } else { "" },
        xtrans: None,
        w,
        h,
        area: [0, 0, w, h],
        flip: root.num(274, d.num(274, 1)),
        colors: [0, 1, 1, 2],
        channels,
        pixels: vec![],
        black: 0.,
        wb: [0.; 3],
        matrix: [1.65, -0.45, -0.2, -0.15, 1.45, -0.30, 0.02, -0.44, 1.42],
    };
    if dng.is_some() {
        if let Some(matrix) = root
            .tag(0xc622)
            .or_else(|| root.tag(0xc621))
            .and_then(camera_to_rgb)
        {
            s.matrix = matrix;
        }
        s.white_level = d.num(0xc61d, (1usize << bits.min(16)) - 1).clamp(1, 65535) as f32;
    }
    if let Some(a) = d.tag(0xc68d) {
        if let (Some(y), Some(x), Some(b), Some(r)) = (a.val(0), a.val(1), a.val(2), a.val(3)) {
            if x < r && y < b && r <= w && b <= h {
                s.area = [x, y, r - x, b - y]
            }
        }
    }
    if let Some(c) = d.tag(33422).filter(|_| channels == 1) {
        if c.count() == 36 && dng.is_some() {
            let repeat = d.tag(33421).ok_or("CFA size")?;
            if repeat.val(0) != Some(6) || repeat.val(1) != Some(6) {
                return Err("CFA size");
            }
            let mut map = [0; 36];
            let mut counts = [0; 3];
            for (i, cell) in map.iter_mut().enumerate() {
                // CFAPattern is anchored at the active area origin.
                let x = (i % 6 + 6 - s.area[0] % 6) % 6;
                let y = (i / 6 + 6 - s.area[1] % 6) % 6;
                *cell = c.val(6 * y + x).filter(|v| *v < 3).ok_or("CFA")?;
                counts[*cell] += 1;
            }
            if counts != [8, 20, 8] {
                return Err("non X-Trans");
            }
            s.xtrans = Some(map);
        } else {
            if c.count() != 4 {
                return Err("non Bayer");
            }
            let phase = if dng.is_some() {
                (s.area[0] & 1) | ((s.area[1] & 1) << 1)
            } else {
                0
            };
            for i in 0..4 {
                s.colors[i] = c.val(i ^ phase).filter(|v| *v < 3).ok_or("CFA")?;
            }
        }
    }
    if let Some(b) = d.tag(0xc61a).or_else(|| d.tag(0x7310)) {
        let n = b.count().clamp(1, 4);
        s.black = (0..n).map(|k| b.real(k).unwrap_or(0.)).sum::<f32>() / n as f32;
    }
    if let Some(b) = root.tag(0xc628).or_else(|| d.tag(0xc628)) {
        for i in 0..3 {
            s.wb[i] = b.real(i).filter(|&v| v > 0.).map_or(0., |v| 1. / v)
        }
    } else if let Some(b) = d.tag(0x7313) {
        s.wb = [0, 1, 3].map(|i| b.real(i).unwrap_or(0.))
    } else if let Some(wb) = crate::white_balance::read(data, &s.name) {
        s.wb = wb;
    } else if canon {
        if let Some(notes) = root.t.dir(root.num(34665, 0)).and_then(|e| e.tag(37500)) {
            let p = notes.bytes.as_ptr() as usize - data.as_ptr() as usize;
            if let Some(m) = root.t.dir(p) {
                if let Some(b) = m.tag(0x4001) {
                    let a = match b.count() {
                        582 => 25,
                        653 => 34,
                        1353 if b.val(0) == Some(14) => 63, // ColorData8, EOS 1300D family
                        796 | 674 | 692 | 702 | 1227 | 1250 | 1251 | 1273 | 1275 | 1337 | 1338
                        | 1346 | 1312 | 1313 | 1316 | 1506 | 1519 | 1556 | 1560 | 1592 | 1602 => 63,
                        _ => 71,
                    };
                    s.wb = [a, a + 1, a + 3].map(|i| b.real(i).unwrap_or(0.));
                    // The 5120-byte compact-camera ColorData is typed as
                    // UNDEFINED, but its RGGB values are 16-bit words.
                    let cd = crate::tiff::Tiff {
                        data: b.bytes,
                        le: root.t.le,
                    };
                    if b.bytes.len() == 5120 && matches!(cd.u16(0), Some(0xfffc | 0xfffd)) {
                        s.wb = [71, 72, 74].map(|i| cd.u16(i * 2).unwrap() as f32);
                        let start = if cd.u16(0) == Some(0xfffd) { 264 } else { 333 };
                        s.black = (start..start + 4)
                            .map(|i| cd.u16(i * 2).unwrap() as f32)
                            .sum::<f32>()
                            * 0.25;
                    }
                    // ColorData8 v13 carries a mode-dependent pedestal.
                    // The per-channel values start at word 0x30a. Use the
                    // common minimum, leaving the channel offsets in the CFA.
                    let pedestal = match (b.count(), b.val(0)) {
                        (1273, Some(10)) => Some(251), // ColorData v10
                        (1592, Some(13)) => Some(778),
                        _ => None,
                    };
                    if let Some(offset) = pedestal {
                        let levels = [0, 1, 2, 3].map(|i| b.val(offset + i).unwrap_or(0));
                        let low = *levels.iter().min().unwrap();
                        if (1..4096).contains(&low) && levels.iter().all(|&x| x - low < 64) {
                            s.black = low as f32;
                        }
                    }
                    // ColorData 15 changes the pedestal with the capture mode.
                    if b.count() == 1602 && b.val(0) == Some(15) {
                        s.black = (326..330).map(|i| b.val(i).unwrap() as f32).sum::<f32>() * 0.25;
                    }
                    // ColorData v10/11 may deliberately set all gains to unity.
                    // For automatic development only, require the two reported
                    // camera fields to agree before substituting an illuminant.
                    if display
                        && a == 63
                        && matches!(b.val(0), Some(10 | 11))
                        && (63..67).all(|i| b.val(i) == Some(1024))
                    {
                        let auto = [68, 69, 70, 71].map(|i| b.val(i).unwrap_or(0));
                        if auto == [73, 74, 75, 76].map(|i| b.val(i).unwrap_or(0))
                            && auto[1] == 1024
                            && auto[2] == 1024
                            && (512..=4608).contains(&auto[0])
                            && (512..=4608).contains(&auto[3])
                        {
                            s.wb = [auto[0] as f32, 1024., auto[3] as f32];
                        }
                    }
                }
                if let Some(b) = m.tag(224) {
                    let x = b.val(5).unwrap_or(0);
                    let y = b.val(6).unwrap_or(0);
                    let right = b.val(7).unwrap_or(0);
                    let bottom = b.val(8).unwrap_or(0);
                    if x < right && y < bottom && right < w && bottom < h {
                        s.area = [x, y, right + 1 - x, bottom + 1 - y]
                    }
                }
            }
        }
    }
    if ycc || sony && compression == 32766 {
        s.black *= 2.
    }
    if ycc {
        s.wb = [1.; 3];
    }
    if let Some(tag) = leaf {
        crate::leaf::metadata(tag.bytes, &mut s)?;
    }
    s.calibrate();
    // Nikon MakerNote 0x003d is expressed in the camera's 14-bit units.
    if dng.is_none() && s.name.starts_with("NIKON ") && matches!(bits, 12 | 14) {
        // Identical geometry across the 12- and 14-bit NEF modes.
        // A single white level in the sensor table would clip or underexpose.
        if matches!(
            s.name.as_str(),
            "NIKON D3" | "NIKON D5500" | "NIKON D7100" | "NIKON Z fc"
        ) {
            s.white_level = ((1 << bits) - 1) as f32;
        }
        if let Some(levels) = crate::nikon::maker(data).and_then(|m| m.tag(0x3d)) {
            if levels.count() == 4 {
                let values = [0, 1, 2, 3].map(|k| levels.val(k).unwrap_or(usize::MAX));
                if values.iter().all(|x| *x > 0 && *x <= 4095) {
                    s.black = values.iter().sum::<usize>() as f32 / (4 << (14 - bits)) as f32;
                }
            }
        }
    }
    if s.name == "NIKON D6" {
        s.black = if bits == 12 { 252. } else { 1008. }
    }
    if channels == 1 && d.num(262, 0) == 34892 {
        s.colors = [1; 4];
        s.wb = [1.; 3];
        s.matrix = [1., 0., 0., 0., 1., 0., 0., 0., 1.];
    }
    let [x, y, cw, ch] = s.area;
    if cw < 2 || ch < 2 || x + cw > w || y + ch > h {
        return Err("crop");
    }
    if compression == 9
        && dng.is_some()
        && channels == 1
        && tiled
        && offsets.count() == 1
        && sizes.count() == 1
        && root.text(271).eq_ignore_ascii_case("GoPro")
    {
        s.codec = "VC-5";
        s.pixels = crate::gpr::decode(first, &s)?;
    } else if linear_tiles && compression == 52546 {
        crate::jxl::decode(
            d,
            &mut s,
            input,
            if kodak { Output::Sensor } else { output },
        )?;
        if matches!(
            s.codec,
            crate::jxl::REDUCED | crate::jxl::RGB10 | crate::jxl::RGB12
        ) {
            return Ok(s);
        }
    } else if sony && compression == 32766 {
        s.codec = "ARW6";
        s.pixels = crate::arw6::decode(input, first, w, h)?;
    } else if d100 {
        s.codec = "NEF padded";
        s.pixels = vec![0; w * h];
        for (line, dst) in first.chunks_exact(4864).zip(s.pixels.chunks_exact_mut(w)) {
            for (packet, out) in input
                .read(line)?
                .chunks_exact(16)
                .zip(dst.chunks_exact_mut(10))
            {
                if packet[15] != 0 {
                    return Err("bad D100 padding");
                }
                unpack(&packet[..15], out, 12, false)?;
            }
        }
    } else if compression == 34713 {
        if bits == 12 && first.len() == w * h * 3 && s.name.starts_with("NIKON ") {
            return crate::nikon::small(input, data, first, s);
        }
        s.codec = if first.starts_with(&[0xff, 0x10, 0xff, 0x50]) {
            "NEF HE"
        } else {
            "NEF"
        };
        s.pixels = crate::nikon::decode(input, data, first, w, h, bits, s.area[3])?;
    } else {
        let legacy = dng.is_some_and(|v| v.bytes.get(..2) < Some(&[1, 1][..]));
        // Smaller edge tiles, legacy predictors and reshaped SOF3 rows
        // require the general lossless JPEG layout below.
        if display
            && !kodak
            && !legacy
            && linear_tiles
            && compression == 7
            && (crate::jxl::can_reduce(d, &s, output) || crate::jxl::compact(d, &s, output))
        {
            match crate::jxl::decode(d, &mut s, input, output) {
                Ok(()) => return Ok(s),
                Err("linear tile geometry") => s.pixels = Vec::new(),
                Err(err) => return Err(err),
            }
        }
        s.pixels = vec![0; w * h * channels];
        if canon {
            s.codec = "CR2";
            let lead = if s.name == "Canon EOS-1D Mark III" && (w, h) == (3984, 2622) {
                2
            } else {
                0
            };
            cr2(input, first, &mut s.pixels, d, w, h, lead)?;
        } else if compression == 32769
            && bits == 12
            && first.len() * 10 == w * h * 16
            && channels == 1
        {
            s.codec = "ERF";
            for (block, out) in first.chunks(131072).zip(s.pixels.chunks_mut(81920)) {
                for (packet, dst) in input
                    .read(block)?
                    .chunks_exact(16)
                    .zip(out.chunks_exact_mut(10))
                {
                    unpack(&packet[..15], dst, 12, false)?;
                }
            }
        } else if compression == 65000 && channels == 1 {
            s.codec = "DCR";
            crate::legacy::dcr(input, first, &mut s.pixels, w, d.t.le)?;
        } else if sony && compression == 32767 && first.len() == w * h {
            s.codec = "ARW2";
            arw2(input, first, &mut s.pixels, d)?;
        } else {
            let tw = if tiled { d.num(322, w) } else { w };
            let th = if tiled {
                d.num(323, h)
            } else {
                d.num(278, h).min(h)
            };
            if tw == 0 || th == 0 || tw > 30000 || th > 30000 || tw * th > 100_000_000 {
                return Err("block geometry");
            }
            let across = w.div_ceil(tw);
            let n = across * h.div_ceil(th);
            if n > 100000 || offsets.count() != n || sizes.count() != n {
                return Err("strip count");
            }
            if compression == 7 {
                s.codec = if ycc {
                    "Sony YCC"
                } else if sony {
                    "Sony lossless"
                } else {
                    "LJPEG"
                };
                // Independent tile bands write directly into disjoint parts of
                // the final plane. No full-size tile or image scratch buffers.
                let bands = h.div_ceil(th);
                let rows = bands.div_ceil(4) * th;
                let per_band = rows * w * channels;
                let decode_band = |input: &mut crate::mapped::Input,
                                   first: usize,
                                   pixels: &mut [u16]|
                 -> Res<()> {
                    for row in (first..(first + rows).min(h)).step_by(th) {
                        for col in 0..across {
                            let src = block(row / th * across + col)?;
                            let height = if tiled { th } else { th.min(h - row) };
                            tile(
                                input,
                                src,
                                pixels,
                                (w, channels),
                                (col * tw, row - first),
                                (tw, height),
                                sony && !ycc,
                                legacy,
                            )?;
                        }
                    }
                    Ok(())
                };
                if bands == 1 || w * h < 1_000_000 {
                    for (i, pixels) in s.pixels.chunks_mut(per_band).enumerate() {
                        decode_band(input, i * rows, pixels)?;
                    }
                } else {
                    std::thread::scope(|scope| -> Res<()> {
                        let mut jobs = Vec::new();
                        for (i, pixels) in s.pixels.chunks_mut(per_band).enumerate() {
                            let mut reader = input.fork();
                            jobs.push(
                                scope.spawn(move || decode_band(&mut reader, i * rows, pixels)),
                            );
                        }
                        for job in jobs {
                            job.join().map_err(|_| "JPEG worker")??;
                        }
                        Ok(())
                    })?;
                }
            } else if matches!(compression, 1 | 32767) {
                s.codec = "packed";
                for i in 0..n {
                    let src = block(i)?;
                    let x = i % across * tw;
                    let y = i / across * th;
                    let rows = th.min(h - y);
                    let stride = src.len() / if tiled { th } else { rows };
                    let bits =
                        if (sony || s.name.starts_with("NIKON ") || s.name.starts_with("PENTAX "))
                            && stride == tw * 2
                        {
                            16
                        } else {
                            bits
                        };
                    let used = (tw * channels * bits).div_ceil(8);
                    if stride < used {
                        return Err("short row");
                    }
                    for j in 0..rows {
                        let a = ((y + j) * w + x) * channels;
                        let dst = &mut s.pixels[a..a + tw.min(w - x) * channels];
                        let line = input.read(&src[j * stride..][..used])?;
                        if s.name.starts_with("COOLPIX P") && bits == 12 && line.len() % 4 == 0 {
                            let mut bytes = line.to_vec();
                            for word in bytes.chunks_exact_mut(4) {
                                word.reverse()
                            }
                            unpack(&bytes, dst, bits, false)?;
                        } else {
                            unpack(line, dst, bits, d.t.le && s.name != "DSC-R1")?;
                        }
                    }
                }
            } else {
                return Err("compression");
            }
        }
    }
    let kodak_curve = if kodak {
        d.tag(0x123)
            .or_else(|| root.tag(0x123))
            .or_else(|| root.t.dir(root.num(0x8290, 0))?.tag(0x90d))
    } else {
        None
    };
    if let Some(linear) = d.tag(0xc618).filter(|lut| lut.count() > 0).or(kodak_curve) {
        let lut: Vec<_> = (0..linear.count().min(65536))
            .map(|k| linear.val(k).unwrap_or(0) as u16)
            .collect();
        for p in &mut s.pixels {
            // Linear DNG codes above the table use its final entry.
            let index = if kodak || (dng.is_some() && channels == 3) {
                (*p as usize).min(lut.len().saturating_sub(1))
            } else {
                *p as usize
            };
            *p = *lut.get(index).ok_or("linearization")?
        }
    }
    if s.pixels.len() != w * h * channels {
        return Err("sample count");
    }
    if display && dng.is_some() && channels == 1 && s.white_level <= 4095. {
        let _ = subtract_black(&mut s, d);
    }
    Ok(s)
}

// Preserve fractional, per-site DNG pedestals in low bit-depth sensors.
// Apply to the display buffer only. 12 bits + 4 fractional bits fit u16.
fn subtract_black(s: &mut Sensor, d: Dir<'_>) -> Option<()> {
    let block = d.tag(0xc619)?;
    let tag = d.tag(0xc61a)?;
    if block.val(0)? != 2 || block.val(1)? != 2 || tag.count() != 4 || s.w % 2 != 0 {
        return None;
    }
    let parity = (s.area[0] & 1) | ((s.area[1] & 1) << 1);
    let mut offset = [0; 4];
    for (k, item) in offset.iter_mut().enumerate() {
        let a = tag.real(k ^ parity)?;
        if !(0.0..s.white_level).contains(&a) {
            return None;
        }
        *item = (a * 16.).round() as u16;
    }
    for (y, row) in s.pixels.chunks_exact_mut(s.w).enumerate() {
        let [a, b] = [offset[(y & 1) * 2], offset[(y & 1) * 2 + 1]];
        for chunk in row.chunks_exact_mut(2) {
            chunk[0] = (chunk[0].min(4095) << 4).saturating_sub(a);
            chunk[1] = (chunk[1].min(4095) << 4).saturating_sub(b);
        }
    }
    s.white_level = (s.white_level - s.black) * 16.;
    s.black = 0.;
    Some(())
}
