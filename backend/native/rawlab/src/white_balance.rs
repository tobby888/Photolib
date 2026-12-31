//! Public camera white-balance fields and a neutral-patch fallback.
//! Format references: https://exiftool.sourceforge.net/TagNames/Nikon.html
//! and LibRaw a8f6488f44, src/metadata/{nikon,epson}.cpp.
use crate::tiff::{Dir, Tiff};

fn first_dir(data: &[u8]) -> Option<Dir<'_>> {
    let file = Tiff {
        data,
        le: data.starts_with(b"II"),
    };
    if !file.le && !data.starts_with(b"MM") || file.u16(2)? != 42 {
        return None;
    }
    file.dir(file.u32(4)?)
}

pub fn read(data: &[u8], name: &str) -> Option<[f32; 3]> {
    // RX100 III: prefer the documented, unshifted daylight preset over
    // gray-world on night skies. Leave Auto, manual shifts and ambiguous
    // records on the usual preview path. See THIRD_PARTY_NOTICES.md.
    if name == "DSC-RX100M3" {
        let root = first_dir(data)?;
        if !root.text(271).eq_ignore_ascii_case("SONY") {
            return None;
        }
        let exif = root.t.dir(root.tag(34665)?.val(0)?)?;
        if exif.num(0xa403, 0) != 1 || exif.num(0x9208, 0) != 1 {
            return None;
        }
        let note = exif.tag(37500)?.bytes;
        let pos = note.as_ptr() as usize - data.as_ptr() as usize;
        let maker = root.t.dir(pos)?;
        let shift = maker.tag(0x2014)?;
        if maker.num(0x0115, 0) == 0x10
            && maker.num(0xb054, 0) == 5
            && shift.count() == 2
            && shift.bytes == [0; 8]
        {
            return Some([2.414062, 1., 1.789062]);
        }
        return None;
    }
    // Samsung NX MakerNote records per-channel offsets and RGGB readings.
    if name.starts_with("NX") || name.starts_with("EK-") {
        let root = first_dir(data)?;
        if !root.text(271).starts_with("SAMSUNG") {
            return None;
        }
        let bytes = root.t.dir(root.tag(34665)?.val(0)?)?.tag(37500)?.bytes;
        let note = Tiff {
            data: bytes,
            le: root.t.le,
        }
        .dir(0)?;
        let base = note.tag(0xa020)?;
        let level = note.tag(0xa021)?;
        let gain = |k| -> Option<f32> { Some(level.val(k)?.checked_sub(base.val(k)?)? as f32) };
        let rgb = [gain(0)?, gain(1)?, gain(3)?];
        return rgb.iter().all(|v| *v > 0.).then_some(rgb);
    }
    // DCS stores a neutral response per illuminant, addressed by
    // the selected balance mode in the Kodak private directory.
    if name.starts_with("DCS") {
        let root = first_dir(data)?;
        let vendor = root.t.dir(root.tag(0x8290)?.val(0)?)?;
        let mode = vendor.num(0x3fc, 5);
        if mode > 5 {
            return None;
        }
        let neutral = vendor.tag(0x848 + mode)?;
        let (r, g, b) = (neutral.real(0)?, neutral.real(1)?, neutral.real(2)?);
        if r.min(g).min(b) > 0.0 {
            return Some([(g * g / r).floor(), g.floor(), (g * g / b).floor()]);
        }
    }
    if name.starts_with("PENTAX ") {
        let root = first_dir(data)?;
        let note = root.t.dir(root.num(34665, 0))?.tag(37500)?.bytes;
        if note.starts_with(b"AOC\0") {
            let pos = note.as_ptr() as usize - data.as_ptr() as usize;
            let wb = root.t.dir(pos + 6)?.tag(0x201)?;
            return Some([wb.real(0)?, wb.real(1)?, wb.real(3)?]);
        }
    }
    let epson = name.starts_with("R-D1");
    if !epson && !name.starts_with("NIKON ") && !name.starts_with("COOLPIX ") {
        return None;
    }
    let root = first_dir(data)?;
    let exif = root.t.dir(root.tag(0x8769)?.val(0)?)?;
    let note = exif.tag(0x927c)?.bytes;
    let [r, g, b] = if epson {
        // Epson offsets are absolute within the outer TIFF. The two
        // unsigned gains have different fixed-point scale factors.
        if !note.starts_with(b"EPSON\0") {
            return None;
        }
        let offset = (note.as_ptr() as usize).checked_sub(data.as_ptr() as usize)?;
        let file = Tiff {
            data: data.get(..offset + note.len())?,
            le: root.t.le,
        };
        let tag = file.dir(offset + 8)?.tag(0x0e80)?;
        let levels = Tiff {
            data: tag.bytes,
            le: file.le,
        };
        [
            levels.u16(48)? as f32 * (567. / 65536.),
            1.,
            levels.u16(50)? as f32 * (431. / 65536.),
        ]
    } else {
        // The Nikon type 3 MakerNote starts a separate TIFF at byte 10.
        let dir = if note.starts_with(b"Nikon\0\x02") {
            first_dir(note.get(10..)?)?
        } else if name.starts_with("NIKON D1") {
            // Early D1 series offsets are relative to the original TIFF.
            root.t
                .dir(note.as_ptr() as usize - data.as_ptr() as usize)?
        } else {
            return None;
        };
        if let Some(rb) = dir.tag(0x000c) {
            // WB_RBLevels contains R, B, G, G as unsigned rationals.
            if rb.count() != 4 || rb.bytes.len() != 32 {
                return None;
            }
            [rb.real(0)?, rb.real(2)?, rb.real(1)?]
        } else {
            // Earlier unencrypted ColorBalance layouts (D100, D2H, D70).
            let tag = dir.tag(0x0097)?;
            let [r, g, b] = match tag.bytes.get(..4)? {
                b"0100" => [72, 76, 74], // RBGG
                b"0102" => [10, 12, 16], // RGGB
                b"0103" => [20, 22, 24], // RGBG
                _ => return None,
            };
            let levels = Tiff {
                data: tag.bytes,
                le: dir.t.le,
            };
            [
                levels.u16(r)? as f32,
                levels.u16(g)? as f32,
                levels.u16(b)? as f32,
            ]
        }
    };
    if g <= 0. {
        return None;
    }
    let levels = [r / g, 1., b / g];
    levels
        .iter()
        .all(|v| (0.3..5.).contains(v))
        .then_some(levels)
}

// For cameras without readable as-shot levels, estimate a single
// illuminant from matched near-neutral patches. The preview contributes no
// image detail. This step runs only when developing, never on pure unpack.
use crate::decode::Sensor;
pub fn assist(s: &mut Sensor, data: &[u8]) {
    if s.wb[1] <= 0. && matches!(s.codec, "ARW2" | "packed" | "NEF") && s.channels == 1 {
        if let Some(gain) = neutral(s, data) {
            s.wb = gain;
        }
    }
    if s.channels == 1 && s.xtrans.is_none() && s.black > 0. && s.black.fract() == 0. {
        // A nearly black frame may be dominated by read noise. Do the
        // pedestal subtraction before colour interpolation in that case.
        let black = s.black as u16;
        let mut avg = 0u64;
        let mut n = 0u64;
        for p in s.pixels.iter().step_by(509) {
            avg += p.saturating_sub(black) as u64;
            n += 1;
        }
        if (avg as f32) < (n as f32) * (s.white() - s.black) * 0.01 {
            for p in &mut s.pixels {
                *p = (*p).max(black);
            }
        }
    }
}
extern "C" {
    fn pl_thumb(
        src: *const u8,
        n: usize,
        dst: *mut u8,
        cap: usize,
        w: *mut u32,
        h: *mut u32,
    ) -> i32;
}
fn neutral(s: &Sensor, data: &[u8]) -> Option<[f32; 3]> {
    let root = first_dir(data)?;
    let preview = if root.text(271).eq_ignore_ascii_case("SONY") {
        root
    } else if root.text(271).starts_with("NIKON") {
        let note = root.t.dir(root.num(0x8769, 0))?.tag(0x927c)?.bytes;
        if !note.starts_with(b"Nikon\0\x02") {
            return None;
        }
        let dir = first_dir(note.get(10..)?)?;
        dir.t.dir(dir.tag(0x11)?.val(0)?)?
    } else {
        return None;
    };
    let p = preview.num(513, 0);
    let n = preview.num(514, 0);
    if !(100..=4_194_304).contains(&n) {
        return None;
    }
    let src = preview.t.data.get(p..p + n)?;
    let mut jpg = vec![0; 512 * 512 * 3];
    let (mut w, mut h) = (0, 0);
    if unsafe { pl_thumb(src.as_ptr(), n, jpg.as_mut_ptr(), jpg.len(), &mut w, &mut h) } != 0 {
        return None;
    }
    let (w, h) = (w as usize, h as usize);
    let [_, _, aw, ah] = s.area;
    let widescreen = w * 9 == h * 16 && (aw * 2).abs_diff(ah * 3) < ah / 10;
    if w < 32
        || h < 32
        || aw < 128
        || ah < 128
        || (!widescreen && (w * ah).abs_diff(h * aw) > w * ah / 25)
    {
        return None;
    }
    let m = crate::decode::inverse(s.matrix)?;
    // A wider window helps when the in-camera preview is lens-corrected.
    fit::<false>(s, &jpg, w, h, m).or_else(|| fit::<true>(s, &jpg, w, h, m))
}
fn fit<const BROAD: bool>(
    s: &Sensor,
    jpg: &[u8],
    w: usize,
    h: usize,
    m: [f32; 9],
) -> Option<[f32; 3]> {
    let [l, mut t, aw, mut ah] = s.area;
    // Some cameras retain all 3:2 sensor rows but embed a 16:9 crop.
    if w * 9 == h * 16 && (aw * 2).abs_diff(ah * 3) < ah / 10 {
        let height = aw * h / w;
        t += (ah - height) / 2;
        ah = height;
    }
    let cells = if BROAD { 8 } else { 4 };
    let radius = usize::from(BROAD);
    let mut samples = Vec::new();
    let mut dark = Vec::new();
    let stride = (w / if BROAD { 90 } else { 120 }).max(1);
    for y in (2..h - 2).step_by(stride) {
        for x in (2..w - 2).step_by(stride) {
            // Smooth small alignment and lens correction errors before
            // selecting the most neutral patches.
            let mut sum = [0u16; 3];
            for j in y - radius..=y + radius {
                for i in x - radius..=x + radius {
                    for c in 0..3 {
                        sum[c] += jpg[3 * (j * w + i) + c] as u16;
                    }
                }
            }
            let pix = sum.map(|v| if BROAD { ((v + 4) / 9) as u8 } else { v as u8 });
            let lo = *pix.iter().min()?;
            let hi = *pix.iter().max()?;
            if lo < if BROAD { 4 } else { 43 } || hi > 222 || hi - lo > 40 {
                continue;
            }
            let xx = (l + (2 * x + 1) * aw / (2 * w)) & !1;
            let yy = (t + (2 * y + 1) * ah / (2 * h)) & !1;
            let mut v = [0.; 3];
            let d = (aw / w / if BROAD { 4 } else { 8 }).clamp(1, 10) * 2;
            let margin = d * cells / 2;
            if xx < margin || yy < margin || xx + margin >= s.w || yy + margin >= s.h {
                continue;
            }
            for y0 in 0..cells {
                for x0 in 0..cells {
                    let j = yy + y0 * d + (d / 4) * 2 - margin;
                    let i = xx + x0 * d + (d / 4) * 2 - margin;
                    for k in 0..4 {
                        v[s.colors[k]] += s.pixels[(j + k / 2) * s.w + i + k % 2] as f32;
                    }
                }
            }
            v[1] *= 0.5;
            v = v.map(|c| c / (cells * cells) as f32 - s.black);
            if v.iter()
                .any(|&v| v < if BROAD { 1. } else { 12. } || v > 0.92 * (s.white() - s.black))
            {
                continue;
            }
            // In a very dark preview, inverse gamma alone would exaggerate
            // channel ratios. Use the linear toe of the sRGB curve there.
            let lin = [0, 1, 2].map(|i| {
                let f = pix[i] as f32 / 255.;
                if !BROAD || lo >= 30 {
                    f.powf(2.1)
                } else if f <= 0.04045 {
                    f / 12.92
                } else {
                    ((f + 0.055) / 1.055).powf(2.4)
                }
            });
            let gain = [0, 1, 2].map(|i| {
                (m[3 * i] * lin[0] + m[3 * i + 1] * lin[1] + m[3 * i + 2] * lin[2]) / v[i]
            });
            let (r, b) = (gain[0] / gain[1], gain[2] / gain[1]);
            if (0.55..4.8).contains(&r) && (0.55..4.8).contains(&b) {
                let item = (hi - lo, r, b);
                if BROAD && (lo < 12 || v.iter().any(|a| *a < 2.)) {
                    dark.push(item);
                } else {
                    samples.push(item);
                }
            }
        }
    }
    // Do not let near-black pixels outvote a well-exposed minority.
    // Only rely on shadow ratios if no usable brighter pool exists.
    if samples.len() < 32 && dark.len() >= 32 {
        samples = dark;
    }
    if samples.len() < 32 {
        return None;
    }
    samples.sort_unstable_by_key(|p| p.0);
    samples.truncate((samples.len() / 5).clamp(64, 1500));
    let mid = samples.len() / 2;
    samples.sort_unstable_by(|a, b| a.1.total_cmp(&b.1));
    let r = samples[mid].1;
    samples.sort_unstable_by(|a, b| a.2.total_cmp(&b.2));
    let b = samples[mid].2;
    let inliers = samples
        .iter()
        .filter(|p| (p.1 / r - 1.).abs() < 0.13 && (p.2 / b - 1.).abs() < 0.13)
        .count();
    // Require a substantial agreeing population when pooling the
    // wider, noisier shadow sample, even if its relative share is lower.
    if inliers >= mid {
        return Some([r, 1., b]);
    }
    if !BROAD || inliers < 16 || inliers * 5 < samples.len() {
        return None;
    }
    // For low-consensus shadow fits on the A7S II, damp a shift
    // toward daylight using the existing near-black fallback. Avoid
    // pulling tungsten estimates further towards blue.
    if inliers * 3 < samples.len() && s.name == "ILCE-7SM2" {
        let [red, _, blue] = Sensor::A7S2_LOW_LIGHT;
        if r > red && b < blue {
            return Some([(r + red) * 0.5, 1., (b + blue) * 0.5]);
        }
    }
    Some([r, 1., b])
}
