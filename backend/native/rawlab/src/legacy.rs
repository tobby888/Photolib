// MRW container and Kodak DCR 65000, independently implemented against the
// file layouts described in LibRaw metadata/minolta.cpp, decoders/kodak_decoders.cpp.
use crate::{
    decode::{bounds, unpack, Sensor},
    tiff::Tiff,
    Res,
};

pub fn minolta(
    input: &mut crate::mapped::Input,
    data: &[u8],
    dim: usize,
    limit: usize,
) -> Res<Sensor> {
    let hdr = Tiff { data, le: false };
    let end = 8 + hdr.u32(4).ok_or("MRM")?;
    let mut i = 8;
    let (mut w, mut h, mut bpp, mut name, mut flip) = (0, 0, 0, String::new(), 1);
    let mut wb = [0.; 3];
    for _ in 0..128 {
        if i == end {
            break;
        }
        let n = hdr.u32(i + 4).ok_or("MRM length")?;
        let block = Tiff {
            data: data.get(i + 8..i + 8 + n).ok_or("MRM block")?,
            le: false,
        };
        match &data[i..i + 4] {
            b"\0PRD" => {
                h = block.u16(8).ok_or("PRD")?;
                w = block.u16(10).ok_or("PRD")?;
                bpp = *block.data.get(16).ok_or("PRD")? as usize
            }
            b"\0TTW" => {
                let tif = Tiff {
                    le: block.data.starts_with(b"II"),
                    ..block
                };
                let d = tif.dir(tif.u32(4).ok_or("TTW")?).ok_or("MRW IFD")?;
                name = d.text(272).to_owned();
                flip = d.num(274, 1)
            }
            b"\0WBG" => wb = [4, 6, 10].map(|j| block.u16(j).unwrap_or(0) as f32),
            _ => (),
        }
        i += 8 + n;
    }
    bounds(w, h, dim, limit)?;
    if i != end || !matches!(bpp, 12 | 16) {
        return Err("MRW geometry");
    }
    let mut pixels = vec![0; w * h];
    let strip = data
        .get(end..end + (w * h * bpp).div_ceil(8))
        .ok_or("short MRW")?;
    for (part, dst) in strip.chunks(4096 * bpp).zip(pixels.chunks_mut(32768)) {
        unpack(input.read(part)?, dst, bpp, false)?;
    }
    let mut s = Sensor {
        white_level: 65535.,
        name,
        w,
        h,
        pixels,
        codec: "MRW",
        flip,
        wb,
        channels: 1,
        area: [0, 0, w, h],
        colors: [0, 1, 1, 2],
        xtrans: None,
        black: 0.,
        matrix: [1., 0., 0., 0., 1., 0., 0., 0., 1.],
    };
    s.calibrate();
    Ok(s)
}

pub fn dcr(
    input: &mut crate::mapped::Input,
    data: &[u8],
    dst: &mut [u16],
    w: usize,
    le: bool,
) -> Res<()> {
    let mut offset = 0;
    for row in dst.chunks_exact_mut(w) {
        let data = input.row(data, offset, w * 3 + 16)?;
        let mut pos = 0;

        for chunk in row.chunks_mut(256) {
            let n = chunk.len().next_multiple_of(4);
            let sizes = data.get(pos..pos + n / 2).ok_or("DCR header")?;
            if sizes.iter().any(|v| v & 15 > 12 || v >> 4 > 12) {
                for octet in chunk.chunks_mut(8) {
                    let t = Tiff {
                        data: data.get(pos..pos + 12).ok_or("DCR octet")?,
                        le,
                    };
                    pos += 12;
                    let codes: [u16; 6] = std::array::from_fn(|k| t.u16(k * 2).unwrap() as u16);
                    for (i, val) in octet.iter_mut().enumerate() {
                        *val = if i < 2 {
                            [i, i + 2, i + 4]
                                .into_iter()
                                .fold(0, |a, k| a << 4 | codes[k] >> 12)
                        } else {
                            codes[i - 2] & 4095
                        }
                    }
                }
                continue;
            }
            pos += n / 2;
            let mut bits = 0u64;
            let mut available = 0;
            let mut left = [0i32; 2];
            let mut step = if n % 8 == 0 { 4 } else { 2 };
            for i in 0..n {
                let len = (sizes[i / 2] >> (4 * (i % 2))) & 15;
                if available < len || step == 2 {
                    let bytes = data.get(pos..pos + step).ok_or("DCR short")?;
                    for pair in bytes.chunks_exact(2) {
                        bits |= (u16::from_be_bytes([pair[0], pair[1]]) as u64) << available;
                        available += 16;
                    }
                    pos += step;
                    step = 4;
                }
                let mask = (1 << len) - 1;
                let code = (bits & mask) as i32;
                bits >>= len;
                available -= len;
                left[i % 2] += if code * 2 < mask as i32 {
                    code - mask as i32
                } else {
                    code
                };
                if i < chunk.len() {
                    chunk[i] = u16::try_from(left[i % 2]).map_err(|_| "DCR range")?
                }
            }
        }
        offset += pos;
    }
    Ok(())
}

// The DSC-F828 has fixed-size RGBE samples in an SRF container. The camera
// stores both stream parameters inside the file. Use the documented SRF
// word sequence for this exact camera layout (sony_load_raw, LibRaw).
fn srf_words(seed: u32) -> impl Iterator<Item = u32> {
    let mut state = [0u32; 127];
    let mut v = seed;
    for slot in &mut state[..4] {
        v = v.wrapping_mul(48_828_125).wrapping_add(1);
        *slot = v
    }
    let mut high = (state[0] ^ state[2]) >> 31;
    state[3] = state[3] << 1 | high;
    for i in 4..127 {
        high = (state[i - 3] ^ state[i - 1]) >> 31;
        state[i] = (state[i - 4] ^ state[i - 2]) << 1 | high;
    }
    let mut i = 0;
    std::iter::from_fn(move || {
        let word = state[i] ^ state[(i + 64) % 127];
        state[i] = word;
        i = (i + 1) % 127;
        Some(word)
    })
}
pub fn srf(input: &mut crate::mapped::Input, data: &[u8], dim: usize, limit: usize) -> Res<Sensor> {
    let hdr = Tiff { data, le: true };
    let d = hdr.dir(hdr.u32(4).ok_or("SRF")?).ok_or("SRF IFD")?;
    let (w, h) = (d.num(256, 0), d.num(257, 0));
    if d.text(271) != "SONY"
        || d.text(272) != "DSC-F828"
        || (w, h) != (3360, 2460)
        || d.num(279, 0) != 2 * w * h
    {
        return Err("SRF model");
    }
    bounds(w, h, dim, limit)?;
    let payload = data.get(862144..862144 + w * h * 2).ok_or("SRF length")?;
    let be = Tiff { data, le: false };
    let word = be
        .u32(200896 + data[200896] as usize * 4)
        .ok_or("SRF info")?;
    let mut head = [0u8; 40];
    for (i, (block, mask)) in head
        .chunks_exact_mut(4)
        .zip(srf_words(word as u32))
        .enumerate()
    {
        block.copy_from_slice(&((be.u32(164600 + i * 4).unwrap() as u32) ^ mask).to_be_bytes());
    }
    let stream = u32::from_le_bytes(head[22..26].try_into().unwrap());
    let mut pixels = Vec::with_capacity(w * h);
    let mut masks = srf_words(stream);
    for part in payload.chunks(65536) {
        for (pair, mask) in input.read(part)?.chunks_exact(4).zip(&mut masks) {
            let two = u32::from_be_bytes(pair.try_into().unwrap()) ^ mask;
            if two & 0xc000c000 != 0 {
                return Err("bad SRF data");
            }
            pixels.extend([(two >> 16) as u16, two as u16]);
        }
    }
    let mut s = Sensor {
        white_level: 65535.,
        name: d.text(272).to_owned(),
        w,
        h,
        pixels,
        codec: "SRF",
        flip: d.num(274, 1),
        wb: [0.; 3],
        channels: 1,
        area: [6, 0, 3287, h],
        colors: [1, 0, 2, 1],
        xtrans: None,
        black: 491.,
        matrix: [1., 0., 0., 0., 1., 0., 0., 0., 1.],
    };
    s.calibrate();
    Ok(s)
}

// P-series KDC: the EXIF dimensions refer to the stored mosaic. The base
// address and displacement are separate fields of the strip descriptor.
pub fn kdc(
    input: &mut crate::mapped::Input,
    root: crate::tiff::Dir,
    d: crate::tiff::Dir,
    dim: usize,
    limit: usize,
) -> Res<Sensor> {
    let exif = root.t.dir(root.num(34665, 0)).ok_or("KDC Exif")?;
    let (w, h) = (exif.num(40962, 0), exif.num(40963, 0));
    bounds(w, h, dim, limit)?;
    let index = d.tag(0xfd04).ok_or("KDC strip")?;
    let offset = index.val(4).ok_or("KDC base")? + index.val(12).ok_or("KDC offset")?;
    let row = (w * 12).div_ceil(8);
    let src = root
        .t
        .data
        .get(offset..offset + h * row)
        .ok_or("KDC short")?;
    let mut pixels = vec![0; w * h];
    for (line, dst) in src.chunks_exact(row).zip(pixels.chunks_exact_mut(w)) {
        unpack(input.read(line)?, dst, 12, false)?;
    }
    let wb = exif
        .tag(37500)
        .and_then(|note| {
            let start = note.bytes.as_ptr() as usize - root.t.data.as_ptr() as usize;
            let vendor = root.t.dir(start)?;
            let levels = root.t.dir(vendor.num(0xff00, 0))?.tag(0xff05)?;
            Some([levels.real(0)?, levels.real(1)?, levels.real(2)?])
        })
        .unwrap_or_default();
    let mut s = Sensor {
        name: root.text(272).to_owned(),
        codec: "KDC",
        w,
        h,
        area: [0, 0, w, h],
        flip: d.num(274, 1),
        colors: [2, 1, 1, 0],
        channels: 1,
        xtrans: None,
        pixels,
        black: 0.,
        white_level: 4095.,
        wb,
        matrix: [1., 0., 0., 0., 1., 0., 0., 0., 1.],
    };
    s.calibrate();
    Ok(s)
}
