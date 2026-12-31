mod admission;
mod arw1;
mod arw6;
mod cr3;
mod crw;
pub mod decode;
mod fuji;
mod gpr;
mod jxl;
mod leaf;
mod legacy;
mod ljpeg;
pub mod mapped;
mod nikon;
mod olympus;
mod panasonic;
mod pentax;
mod phase;
mod samsung;
mod threefr;
mod tiff;
mod white_balance;
mod x3f;
#[cfg(test)]
const PORTRAIT_DNG: &[u8] = include_bytes!("../../../src/test/resources/camera/portrait.dng");
pub type Res<T> = Result<T, &'static str>;
mod render;
use render::View;
use std::{
    ffi::{c_char, c_void, CStr},
    fs,
    io::{Seek, Write},
    panic::catch_unwind,
    slice,
    sync::Mutex,
};
#[repr(C)]
struct FileResult {
    len: u64,
    w: i32,
    h: i32,
    message: [u8; 256],
}
extern "C" {
    fn calloc(n: usize, size: usize) -> *mut u8;
    fn free(p: *mut u8);
    fn search_jpeg(
        view: *const c_void,
        limit: usize,
        out: *mut FileResult,
        data: *mut *mut u8,
        fd: i32,
        native: i32,
    ) -> i32;
}
static LARGE: Mutex<()> = Mutex::new(());
fn status(e: &str) -> i32 {
    if e == "large" {
        2
    } else {
        1
    }
}
#[no_mangle]
unsafe extern "C" fn rr_rows(
    view: *const c_void,
    w: i32,
    h: i32,
    y: i32,
    n: i32,
    buf: *mut u8,
) -> i32 {
    catch_unwind(|| {
        let v = &*(view as *const View);
        v.stripe(
            y as usize,
            w as usize,
            h as usize,
            slice::from_raw_parts_mut(buf, (w * n * 3) as usize),
        );
        0
    })
    .unwrap_or(1)
}
#[no_mangle]
unsafe extern "C" fn rr_decode(
    src: *const u8,
    n: usize,
    dim: i32,
    limit: u64,
    buf: *mut *mut u8,
    w: *mut i32,
    h: *mut i32,
) -> i32 {
    catch_unwind(|| {
        if dim <= 0 {
            return 2;
        }
        // The memory ABI retains the complete RGB8 output during rendering.
        let _permit = admission::enter(if n > 48 << 20 { 4 } else { 2 });
        let mut s = match decode::unpack_file(
            slice::from_raw_parts(src, n),
            dim as usize,
            limit as usize,
            &mut Default::default(),
            true,
        ) {
            Ok(v) => v,
            Err(e) => return status(e),
        };
        white_balance::assist(&mut s, slice::from_raw_parts(src, n));
        if let Err(e) =
            fuji::prepare(&mut s).and_then(|_| x3f::prepare(&mut s, slice::from_raw_parts(src, n)))
        {
            return status(e);
        }
        let v = View::new(&s);
        let len = v.width * v.height * 3;
        let p = calloc(len, 1);
        if p.is_null() {
            return 3;
        }
        if catch_unwind(|| v.rows(0, v.width, v.height, slice::from_raw_parts_mut(p, len))).is_err()
        {
            free(p);
            return 1;
        }
        *buf = p;
        *w = v.width as i32;
        *h = v.height as i32;
        0
    })
    .unwrap_or(1)
}
#[no_mangle]
unsafe extern "C" fn rr_file(
    src: *const c_char,
    dst: *const c_char,
    target: u64,
    native: i32,
    out: *mut FileResult,
) -> i32 {
    catch_unwind(|| {
        let _guard = LARGE.lock().unwrap_or_else(|e| e.into_inner());
        let (Ok(path), Ok(output)) = (CStr::from_ptr(src).to_str(), CStr::from_ptr(dst).to_str())
        else {
            return 4;
        };
        let Ok(f) = fs::File::open(path) else {
            return 4;
        };
        let Ok(meta) = f.metadata() else { return 4 };
        let len = meta.len();
        if !meta.is_file() || len == 0 || len > 100 << 20 {
            return 4;
        }
        #[cfg(unix)]
        let alias = {
            use std::os::unix::fs::MetadataExt;
            fs::metadata(output).is_ok_and(|m| m.dev() == meta.dev() && m.ino() == meta.ino())
        };
        #[cfg(windows)]
        let alias = fs::File::open(output).is_ok_and(|other| {
            // FileIdInfo checks the volume and file ID, including hard links.
            use std::os::windows::io::AsRawHandle;
            extern "system" {
                fn GetFileInformationByHandleEx(
                    file: *mut c_void,
                    class: i32,
                    info: *mut u64,
                    size: u32,
                ) -> i32;
            }
            let id = |file: &fs::File| {
                let mut info = [0u64; 3];
                let ok =
                    GetFileInformationByHandleEx(file.as_raw_handle(), 18, info.as_mut_ptr(), 24);
                (ok != 0).then_some(info)
            };
            id(&other) == id(&f)
        });
        if alias {
            return 5;
        }
        let _permit = admission::enter(if native != 0 || len > 48 << 20 { 2 } else { 1 });
        let mode = if native != 0 {
            decode::Output::Native
        } else {
            decode::Output::Display
        };
        let mut s = match mapped::read(&f, len as usize, mode) {
            Ok(s) => s,
            Err("map") => return 4,
            Err(e) => return status(e),
        };
        if let Err(e) = fuji::prepare(&mut s).and_then(|_| x3f::prepare_file(&mut s, &f)) {
            return status(e);
        }
        let v = if native != 0 {
            View::native(&s)
        } else {
            View::new(&s)
        };
        (*out).w = v.width as i32;
        (*out).h = v.height as i32;
        // Keep the trial private until the complete JPEG fits the byte limit.
        // A random suffix avoids collisions with interrupted uploads.
        use std::hash::{BuildHasher, RandomState};
        let suffix = RandomState::new().hash_one(output);
        let temp = format!("{output}.{suffix:016x}.part");
        let mut options = fs::OpenOptions::new();
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            options.mode(0o600);
        }
        let Ok(mut file) = options.write(true).create_new(true).open(&temp) else {
            return 5;
        };
        #[cfg(unix)]
        let fd = std::os::fd::AsRawFd::as_raw_fd(&file);
        // A Windows HANDLE is not a CRT file descriptor. Use the memory sink.
        #[cfg(windows)]
        let fd = -1;
        let mut data = std::ptr::null_mut();
        let mut rc = search_jpeg(
            &v as *const View as *const c_void,
            target as usize,
            out,
            &mut data,
            fd,
            native,
        );
        if rc == 0 {
            let n = (*out).len;
            // A later, higher quality may have won in memory. In either
            // case discard the tail of any larger failed candidate.
            if !data.is_null()
                && file
                    .rewind()
                    .and_then(|_| file.write_all(slice::from_raw_parts(data, n as usize)))
                    .is_err()
            {
                rc = 5;
            }
            if n == 0 || n > target || file.set_len(n).is_err() {
                rc = 5;
            }
        }
        free(data);
        drop(file);
        if rc == 0 && fs::rename(&temp, output).is_err() {
            rc = 5;
        }
        if rc != 0 {
            let _ = fs::remove_file(temp);
        }
        rc
    })
    .unwrap_or(1)
}
