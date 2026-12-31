use crate::Res;

#[derive(Clone, Copy)]
pub struct Tiff<'a> {
    pub data: &'a [u8],
    pub le: bool,
}
#[derive(Clone, Copy)]
pub struct Dir<'a> {
    pub t: Tiff<'a>,
    rows: &'a [u8],
    pub next: usize,
}
#[derive(Clone, Copy)]
pub struct Tag<'a> {
    pub bytes: &'a [u8],
    size: usize,
    kind: usize,
    le: bool,
}
impl Tag<'_> {
    pub fn count(&self) -> usize {
        self.bytes.len() / self.size
    }
    pub fn val(&self, i: usize) -> Option<usize> {
        if i >= self.count() {
            return None;
        }
        let b = &self.bytes[i * self.size..];
        match self.size {
            1 => Some(b[0] as usize),
            2 => Some(if self.le {
                u16::from_le_bytes([b[0], b[1]])
            } else {
                u16::from_be_bytes([b[0], b[1]])
            } as usize),
            4 => Some(if self.le {
                u32::from_le_bytes(b[..4].try_into().ok()?)
            } else {
                u32::from_be_bytes(b[..4].try_into().ok()?)
            } as usize),
            _ => None,
        }
    }
    pub fn real(&self, i: usize) -> Option<f32> {
        if self.kind == 5 || self.kind == 10 {
            if i >= self.count() {
                return None;
            }
            let word = Self { size: 4, ..*self };
            let v = |n| {
                word.val(n).map(|x| {
                    if self.kind == 10 {
                        x as i32 as f32
                    } else {
                        x as f32
                    }
                })
            };
            let d = v(2 * i + 1)?;
            if d == 0. {
                return None;
            }
            return Some(v(2 * i)? / d);
        }
        self.val(i).map(|n| n as f32)
    }
}
impl<'a> Tiff<'a> {
    pub fn u16(&self, a: usize) -> Option<usize> {
        let v = self.data.get(a..a + 2)?.try_into().ok()?;
        Some(if self.le {
            u16::from_le_bytes(v)
        } else {
            u16::from_be_bytes(v)
        } as usize)
    }
    pub fn u32(&self, a: usize) -> Option<usize> {
        let v = self.data.get(a..a + 4)?.try_into().ok()?;
        Some(if self.le {
            u32::from_le_bytes(v)
        } else {
            u32::from_be_bytes(v)
        } as usize)
    }
    pub fn dir(&self, offset: usize) -> Option<Dir<'a>> {
        let n = self.u16(offset)?;
        if n > 4096 {
            return None;
        }
        let end = offset + 2 + n * 12;
        Some(Dir {
            t: *self,
            rows: self.data.get(offset + 2..end)?,
            next: self.u32(end).unwrap_or(0),
        })
    }
    pub fn parse(data: &'a [u8]) -> Res<(Dir<'a>, Dir<'a>)> {
        let t = Self {
            data,
            le: data.starts_with(b"II"),
        };
        if !t.le && !data.starts_with(b"MM") {
            return Err("not TIFF");
        }
        if !matches!(t.u16(2), Some(42 | 0x4f52 | 0x5352 | 85)) {
            return Err("TIFF magic");
        }
        let start = t.u32(4).ok_or("TIFF header")?;
        let root = t.dir(start).ok_or("IFD0")?;
        if data.get(8..11) == Some(b"CR\x02") {
            return Ok((root, t.dir(t.u32(12).ok_or("CR2")?).ok_or("CR2 RAW IFD")?));
        }
        // The original EOS-1Ds stores its SOF3 offset in the MakerNote;
        // both ordinary TIFF directories describe previews.
        if root.is_eos_1ds() {
            let notes = root
                .tag(34665)
                .and_then(|e| t.dir(e.val(0)?))
                .and_then(|e| e.tag(37500))
                .ok_or("1Ds MakerNote")?;
            let pos = notes.bytes.as_ptr() as usize - data.as_ptr() as usize;
            if 2 + 12 * t.u16(pos).ok_or("1Ds MakerNote")? > notes.bytes.len() {
                return Err("1Ds MakerNote");
            }
            return Ok((root, t.dir(pos).ok_or("1Ds MakerNote")?));
        }
        let mut stack = vec![start];
        let mut visited = Vec::new();
        let mut selected = None;
        let mut best = 0;
        while let Some(pos) = stack.pop() {
            if pos == 0 || visited.contains(&pos) {
                continue;
            }
            if visited.len() >= 64 {
                return Err("too many IFDs");
            }
            visited.push(pos);
            let Some(d) = t.dir(pos) else { continue };
            if d.next != 0 {
                stack.push(d.next)
            }
            if let Some(sub) = d.tag(330) {
                for k in 0..sub.count().min(32) {
                    stack.push(sub.val(k).unwrap_or(0))
                }
            }
            if d.num(0xfd03, 0) == 32803
                && d.tag(0xfd04).is_some()
                && root.text(271).contains("KODAK")
            {
                return Ok((root, d));
            }
            let photo = d.num(262, 0);
            let raw = matches!(photo, 32803 | 34892)
                || (photo == 1
                    && root.text(272).starts_with("EOSDCS")
                    && d.num(254, 0) == 0
                    && d.num(258, 0) == 8)
                || d.tag(33422).is_some()
                || (d.num(277, 1) == 1
                    && d.num(258, 0) >= 10
                    && d.num(254, 0) == 0
                    && d.num(259, 1) != 6);
            let area = d.num(256, 0).saturating_mul(d.num(257, 0));
            if raw && area > best && (d.tag(273).is_some() || d.tag(324).is_some()) {
                selected = Some(d);
                best = area
            }
        }
        Ok((root, selected.ok_or("no sensor IFD")?))
    }
}
impl<'a> Dir<'a> {
    pub(crate) fn is_eos_1ds(&self) -> bool {
        self.text(272).eq_ignore_ascii_case("Canon EOS-1DS") && self.tag(0xc612).is_none()
    }
    pub fn tag(&self, id: usize) -> Option<Tag<'a>> {
        let t = Tiff {
            data: self.rows,
            le: self.t.le,
        };
        for i in (0..self.rows.len()).step_by(12) {
            if t.u16(i)? != id {
                continue;
            }
            let kind = t.u16(i + 2)?;
            let size = *[0, 1, 1, 2, 4, 8, 1, 1, 2, 4, 8, 4, 8, 4].get(kind)?;
            if size == 0 {
                return None;
            }
            let len = t.u32(i + 4)? * size;
            let bytes = if len <= 4 {
                self.rows.get(i + 8..i + 8 + len)?
            } else {
                let pos = t.u32(i + 8)?;
                self.t.data.get(pos..pos + len)?
            };
            return Some(Tag {
                bytes,
                size,
                kind,
                le: self.t.le,
            });
        }
        None
    }
    pub fn num(&self, id: usize, default: usize) -> usize {
        self.tag(id).and_then(|x| x.val(0)).unwrap_or(default)
    }
    pub fn text(&self, id: usize) -> &'a str {
        self.tag(id)
            .and_then(|x| std::str::from_utf8(x.bytes.split(|b| *b == 0).next()?).ok())
            .unwrap_or("")
            .trim()
    }
}
