"""Load the packaged JNA dependencies and exercise both RawLab file paths."""
import ctypes as c
import os
import sys
from pathlib import Path
from zipfile import ZipFile


class Result(c.Structure):
    _fields_ = [("length", c.c_uint64), ("width", c.c_int32), ("height", c.c_int32),
                ("message", c.c_char * 256)]


def verify(directory, vips, wrapper):
    dependency = c.CDLL(str(directory / vips))
    process = c.CDLL(str(directory / wrapper)).photolib_process_file
    process.argtypes = [c.c_char_p, c.c_char_p, c.c_int, c.c_int, c.c_int, c.c_uint64,
                        c.c_int, c.c_double, c.POINTER(Result)]

    def convert(source, dest, fmt):
        result = Result()
        rc = process(str(source).encode(), str(dest).encode(), fmt, 1, 1, 32768, 0, 0,
                     c.byref(result))
        if rc:
            raise RuntimeError(result.message.decode())
        data = dest.read_bytes()
        assert len(data) == result.length <= 32768 and data[:2] == b"\xff\xd8"
        assert (result.width, result.height) == (64, 96)
        return data

    jpeg = directory / "显影.jpg"
    raw = Path("backend/src/test/resources/camera/portrait.dng").resolve()
    data = convert(raw, jpeg, 5)
    # Force re-encoding by putting the input over budget with legal APP padding.
    padding = b"\xff\xef\x80\x02" + bytes(32768)
    jpeg.write_bytes(data[:2] + padding + data[2:])
    output = convert(jpeg, directory / "压缩.jpg", 1)
    assert b"\xff\xdd\x00\x04\x00\x04" in output


if __name__ == "__main__":
    # Loaded DLLs remain locked until this process exits on Windows.
    with ZipFile(sys.argv[1]) as jar:
        folder = "BOOT-INF/classes/native/windows-x86_64/"
        target = Path(os.environ["RUNNER_TEMP"])
        for name in ("libvips-42.dll", "photolib-image.dll"):
            jar.extract(folder + name, target)
    verify(target / folder, "libvips-42.dll", "photolib-image.dll")
