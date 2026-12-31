//! Leaf MOS single-exposure digital backs. Sensor samples use ordinary TIFF tiles.
//! PKTS documentation: https://github.com/exiftool/exiftool/blob/master/lib/Image/ExifTool/Leaf.pm
//! Back ID and CFA convention checked against LibRaw (LGPL 2.1 or CDDL 1.0)
//! src/metadata/mediumformat.cpp at a8f6488f4403ea3bd8d7ec6b16e904b2e82b89b3.
use crate::{decode::Sensor, tiff::Tiff, Res};
const BAD: &str = "invalid Leaf MOS profile";

#[derive(Default)]
struct Profile {
    count: usize,
    back: i32,
    planes: i32,
    red: Option<usize>,
    raw: i32,
    display: i32,
    wb: [f32; 3],
}

fn packets(mut data: &[u8], depth: usize, p: &mut Profile) -> Res<()> {
    if depth > 16 {
        return Err(BAD);
    }
    // Nested profile containers include a trailing NUL after the last packet.
    while !data.is_empty() && data != [0] {
        p.count += 1;
        if p.count > 8192 {
            return Err(BAD);
        }
        let le = match data.get(..4) {
            Some(b"PKTS") => false,
            Some(b"STKP") => true,
            _ => return Err(BAD),
        };
        let n = Tiff { data, le }.u32(48).ok_or(BAD)?;
        let key = data[8..48].split(|&b| b == 0).next().ok_or(BAD)?;
        let payload = data.get(52..52 + n).ok_or(BAD)?;
        data = &data[52 + n..];
        if payload.starts_with(b"PKTS") || payload.starts_with(b"STKP") {
            packets(payload, depth + 1, p)?;
            continue;
        }
        if n > 256 {
            continue;
        }
        let Ok(s) = std::str::from_utf8(payload) else {
            continue;
        };
        let mut words = s.trim_end_matches('\0').split_ascii_whitespace();
        let mut val = || words.next().and_then(|w| w.parse::<i32>().ok()).ok_or(BAD);
        match key {
            b"ShootObj_back_type" => p.back = val()?,
            b"CaptProf_number_of_planes" => p.planes = val()?,
            b"CaptProf_raw_data_rotation" => p.raw = val()?,
            b"ImgProf_rotation_angle" => p.display = val()?,
            b"CaptProf_mosaic_pattern" => {
                p.red = [val()?, val()?, val()?, val()?]
                    .iter()
                    .position(|&v| v == 1)
            }
            b"NeutObj_neutrals" if p.wb[0] == 0. => {
                let level = val()?;
                for x in &mut p.wb {
                    let base = val()?;
                    if base > 0 && level > 0 {
                        *x = level as f32 / base as f32;
                    }
                }
            }
            _ => {}
        }
    }
    Ok(())
}
pub fn metadata(bytes: &[u8], s: &mut Sensor) -> Res<()> {
    let mut p = Profile::default();
    packets(bytes, 0, &mut p)?;
    if p.back != 12 || p.planes != 1 || s.channels != 1 {
        return Err("unsupported Leaf back");
    }
    s.name = "Aptus 22".to_owned();
    let angle = (p.display.rem_euclid(360) - p.raw.rem_euclid(360)).rem_euclid(360);
    if angle % 90 != 0 {
        return Err(BAD);
    }
    let rotation = (angle / 90) as usize;
    s.flip = [1, 6, 3, 8][rotation];
    s.wb = p.wb;
    // The mosaic describes the stored sensor. Display rotation happens later.
    s.colors = [1; 4];
    let red = p.red.ok_or(BAD)?;
    s.colors[red] = 0;
    s.colors[3 - red] = 2;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn nested_packet_tolerates_only_terminating_nul() {
        let mut input = [0u8; 56];
        input[..4].copy_from_slice(b"PKTS");
        input[8..26].copy_from_slice(b"ShootObj_back_type");
        input[51] = 3;
        input[52..54].copy_from_slice(b"12");
        let mut profile = Profile::default();
        packets(&input, 1, &mut profile).unwrap();
        assert_eq!(profile.back, 12);
        assert!(packets(&input[..54], 1, &mut profile).is_err());
        input[55] = 1;
        assert!(packets(&input, 1, &mut profile).is_err());
    }
}
