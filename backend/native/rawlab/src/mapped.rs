// The file entry point expects an immutable local original for the duration
// of the call. The buffer entry point borrows memory from its caller instead.
use crate::decode::Output;
#[cfg(unix)]
use std::os::fd::AsRawFd;
use std::{ffi::c_void, fs::File, slice};
#[cfg(unix)]
extern "C" {
    fn mmap(addr: *mut c_void, len: usize, prot: i32, flags: i32, fd: i32, off: i64)
        -> *mut c_void;
    fn munmap(addr: *mut c_void, len: usize) -> i32;
}
#[cfg(windows)]
extern "system" {
    fn CreateFileMappingW(
        file: *mut c_void,
        attrs: *mut c_void,
        protect: u32,
        high: u32,
        low: u32,
        name: *const u16,
    ) -> *mut c_void;
    fn MapViewOfFile(
        mapping: *mut c_void,
        access: u32,
        high: u32,
        low: u32,
        size: usize,
    ) -> *mut c_void;
    fn CloseHandle(handle: *mut c_void) -> i32;
    fn UnmapViewOfFile(base: *mut c_void) -> i32;
}
struct Mapping(*mut c_void, #[cfg(unix)] usize);
impl Drop for Mapping {
    fn drop(&mut self) {
        unsafe {
            #[cfg(unix)]
            munmap(self.0, self.1);
            #[cfg(windows)]
            UnmapViewOfFile(self.0);
        }
    }
}
/// # Safety
/// The file must remain unchanged and at least len bytes long until return.
pub unsafe fn read_sensor(f: &File, len: usize) -> crate::Res<crate::decode::Sensor> {
    read(f, len, Output::Sensor)
}
pub(crate) unsafe fn read(
    f: &File,
    len: usize,
    output: Output,
) -> crate::Res<crate::decode::Sensor> {
    // PROT_READ | MAP_PRIVATE. The owner drops the mapping immediately after
    // unpack, including on early return. Only owned pixel data escapes.
    #[cfg(windows)]
    let p = {
        use std::{os::windows::io::AsRawHandle, ptr};
        const PAGE_READONLY: u32 = 2;
        const FILE_MAP_READ: u32 = 4;
        let mapping = CreateFileMappingW(
            f.as_raw_handle(),
            ptr::null_mut(),
            PAGE_READONLY,
            0,
            0,
            ptr::null(),
        );
        if mapping.is_null() {
            return Err("map");
        }
        // Windows keeps the mapping alive for the lifetime of the view.
        let view = MapViewOfFile(mapping, FILE_MAP_READ, 0, 0, len);
        CloseHandle(mapping);
        view
    };
    #[cfg(unix)]
    let p = mmap(std::ptr::null_mut(), len, 1, 2, f.as_raw_fd(), 0);
    if p as isize == -1 || p.is_null() {
        return Err("map");
    }
    let owner = Mapping(
        p,
        #[cfg(unix)]
        len,
    );
    let data = slice::from_raw_parts(owner.0.cast(), len);
    let mut input = Input {
        file: Some(f),
        base: data.as_ptr() as usize,
        length: len,
        ..Input::default()
    };
    let mut s = crate::decode::unpack_target(data, 30000, 100_000_000, &mut input, output)?;
    if output != Output::Sensor {
        crate::white_balance::assist(&mut s, data);
    }
    Ok(s)
}

pub(crate) fn read_exact_at(f: &File, buf: &mut [u8], pos: u64) -> std::io::Result<()> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::FileExt;
        f.read_exact_at(buf, pos)
    }
    #[cfg(windows)]
    {
        use std::{io::ErrorKind, os::windows::fs::FileExt};
        let mut n = 0;
        while n < buf.len() {
            match f.seek_read(&mut buf[n..], pos + n as u64) {
                Ok(0) => return Err(ErrorKind::UnexpectedEof.into()),
                Ok(count) => n += count,
                Err(e) if e.kind() == ErrorKind::Interrupted => continue,
                Err(e) => return Err(e),
            }
        }
        Ok(())
    }
}

/// Parse headers directly in the read-only mapping. For sequential payloads
/// use positional reads into a reusable window instead of faulting in every
/// mapped page. A buffer caller just borrows the original slice.
#[derive(Default)]
pub(crate) struct Input<'f> {
    file: Option<&'f File>,
    base: usize,
    length: usize,
    offset: usize,
    buf: Vec<u8>,
}
impl Input<'_> {
    pub fn fork(&self) -> Self {
        Self {
            file: self.file,
            base: self.base,
            length: self.length,
            ..Self::default()
        }
    }
    pub fn read<'a>(&'a mut self, bytes: &'a [u8]) -> crate::Res<&'a [u8]> {
        self.window(bytes, 96 * 1024, 512 * 1024)
    }
    // Large JPEG XL tiles may be scattered in file order. Keep only
    // one compressed tile per worker, with no speculative read-ahead.
    pub fn tile<'a>(&'a mut self, bytes: &'a [u8]) -> crate::Res<&'a [u8]> {
        self.window(bytes, 0, 4 * 1024 * 1024)
    }
    fn window<'a>(
        &'a mut self,
        bytes: &'a [u8],
        window: usize,
        limit: usize,
    ) -> crate::Res<&'a [u8]> {
        let Some(f) = self.file else { return Ok(bytes) };
        if bytes.len() > limit {
            return Ok(bytes);
        }
        let pos = (bytes.as_ptr() as usize)
            .checked_sub(self.base)
            .ok_or("bad read")?;
        let left = self.length.checked_sub(pos).ok_or("bad offset")?;
        if bytes.len() > left {
            return Err("short file");
        }
        if pos < self.offset || pos + bytes.len() > self.offset + self.buf.len() {
            self.offset = pos;
            // Avoid speculative reads beyond a large, complete tile.
            let size = left.min(window.max(bytes.len()));
            self.buf.resize(size, 0);
            read_exact_at(f, &mut self.buf, pos as u64).map_err(|_| "read error")?;
        }
        let at = pos - self.offset;
        Ok(&self.buf[at..at + bytes.len()])
    }

    // Reserve the worst-case encoded row. The entropy reader retains its
    // bit offset across rows and checks the real end of the strip.
    pub fn row<'a>(
        &'a mut self,
        strip: &'a [u8],
        start: usize,
        max: usize,
    ) -> crate::Res<&'a [u8]> {
        self.window(
            strip
                .get(start..(start + max).min(strip.len()))
                .ok_or("short strip")?,
            (96 * 1024).max(max.saturating_mul(2)),
            512 * 1024,
        )
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn bounded_reads_and_independent_cursors() {
        let path = std::env::temp_dir().join(format!("raw-window-{}", std::process::id()));
        let data: Vec<u8> = (0..600000).map(|n| (n % 251) as u8).collect();
        std::fs::write(&path, &data).unwrap();
        let f = File::open(&path).unwrap();
        std::fs::remove_file(path).unwrap();
        let mut a = Input {
            file: Some(&f),
            base: data.as_ptr() as usize,
            length: data.len(),
            ..Default::default()
        };
        let mut b = a.fork();
        for offset in [0, 131060, 270001, 300, 599994] {
            let expected = &data[offset..(offset + 512).min(data.len())];
            assert_eq!(a.row(&data, offset, 512).unwrap(), expected);
            assert_eq!(b.read(&data[..512]).unwrap(), &data[..512]);
        }
        assert!(a.row(&data, data.len() + 1, 1).is_err());
        assert!(a.buf.capacity() <= 96 * 1024);
        let mut c = a.fork();
        assert_eq!(c.read(&data[..200000]).unwrap(), &data[..200000]);
        assert_eq!(c.buf.len(), 200000);
    }
}
