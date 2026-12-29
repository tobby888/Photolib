#!/usr/bin/env sh
set -eu

if [ "$#" -ne 2 ]; then
    echo "usage: build-native.sh OUTPUT_DIRECTORY BUILD_DIRECTORY" >&2
    exit 2
fi

SOURCE_DIRECTORY=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
OUTPUT_DIRECTORY=$1
BUILD_DIRECTORY=$2

# Ninja resolves relative paths against its own build directory, so a relative
# argument here only surfaces much later as a missing libturbojpeg.a.
mkdir -p "$OUTPUT_DIRECTORY" "$BUILD_DIRECTORY"
OUTPUT_DIRECTORY=$(CDPATH= cd -- "$OUTPUT_DIRECTORY" && pwd)
BUILD_DIRECTORY=$(CDPATH= cd -- "$BUILD_DIRECTORY" && pwd)

DEPENDENCY_DIRECTORY="$BUILD_DIRECTORY/dependencies"
# 下载的压缩包放在 target 之外、整台机器共用（和 ~/.m2 同理）：放在 target 里的话，
# 每次 clean、每个新 worktree 都要重新从 GitHub 拉。每个包都核对 SHA256，共用是安全的。
# PHOTOLIB_NATIVE_CACHE 可改位置。
ARCHIVE_DIRECTORY=${PHOTOLIB_NATIVE_CACHE:-${XDG_CACHE_HOME:-$HOME/.cache}/photolib/native-archives}
DEPENDENCY_SOURCE_DIRECTORY="$DEPENDENCY_DIRECTORY/sources"
# GitHub 慢的网络可以设 PHOTOLIB_GITHUB_MIRROR 为镜像前缀（如 https://ghfast.top/），
# 只作用于 github.com / codeload.github.com 的地址；校验和不变，镜像给错字节会直接失败。
GITHUB_MIRROR=${PHOTOLIB_GITHUB_MIRROR:-}

mkdir -p "$ARCHIVE_DIRECTORY" "$DEPENDENCY_SOURCE_DIRECTORY"

# macOS 13 及更早版本没有 sha256sum，统一走这个函数。
file_sha256() {
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum "$1" | awk '{print $1}'
    else
        shasum -a 256 "$1" | awk '{print $1}'
    fi
}

# 构建主机。Windows / Linux 两个 x86-64 目标照旧总是交叉编译；macOS arm64 目标只在
# Apple Silicon 主机上构建，这样它的宿主测试能实际运行，产物也能在本机直接加载验证。
HOST_OS=$(uname -s)
HOST_ARCH=$(uname -m)

# macOS 主机上 CMake 会用 Apple 的 ar/ranlib 打静态库，它们只认 Mach-O：给 Windows（COFF）/
# Linux（ELF）目标打出的 .a 没有可用的符号索引，最后链接时报一串 undefined symbol。
# 这里改用 zig 自带的 llvm-ar / llvm-ranlib（三种目标格式都认）。CMAKE_AR 只能是单个可执行
# 文件路径、不能带参数，所以生成两个小包装脚本。Linux 主机沿用原来的 GNU 工具链。
ARCHIVER_ARGS=
if [ "$HOST_OS" = "Darwin" ]; then
    TOOL_DIRECTORY="$BUILD_DIRECTORY/zig-tools"
    mkdir -p "$TOOL_DIRECTORY"
    printf '#!/bin/sh\nexec zig ar "$@"\n' > "$TOOL_DIRECTORY/zig-ar"
    printf '#!/bin/sh\nexec zig ranlib "$@"\n' > "$TOOL_DIRECTORY/zig-ranlib"
    chmod +x "$TOOL_DIRECTORY/zig-ar" "$TOOL_DIRECTORY/zig-ranlib"
    ARCHIVER_ARGS="-DCMAKE_AR=$TOOL_DIRECTORY/zig-ar -DCMAKE_RANLIB=$TOOL_DIRECTORY/zig-ranlib"
fi

get_verified_archive() {
    url=$1
    path=$2
    expected_sha256=$3
    if [ -f "$path" ]; then
        actual_sha256=$(file_sha256 "$path")
        if [ "$actual_sha256" != "$expected_sha256" ]; then
            rm -f "$path"
        fi
    fi
    if [ ! -f "$path" ]; then
        case "$url" in
            https://github.com/*|https://codeload.github.com/*)
                if [ -n "$GITHUB_MIRROR" ]; then
                    url="${GITHUB_MIRROR%/}/$url"
                fi
                ;;
        esac
        # 先下到临时文件再改名：下到一半被打断的话，共享缓存里不会留下半截文件。
        curl -fSL --connect-timeout 30 --retry 5 --retry-all-errors \
            -o "$path.part" "$url"
        mv -f "$path.part" "$path"
    fi
    actual_sha256=$(file_sha256 "$path")
    if [ "$actual_sha256" != "$expected_sha256" ]; then
        echo "checksum mismatch for $path" >&2
        exit 1
    fi
}

# 许可证正文随仓库一起分发。它们是固定文档，联网取回也只会得到同样的字节，而
# www.gnu.org / www.mozilla.org 在部分构建网络（含 GitHub Actions runner）上
# 不可达，会让整个原生构建卡在连接超时里。校验和照旧核对，防止仓库副本被改动。
verify_bundled_file() {
    path=$1
    expected_sha256=$2
    if [ ! -f "$path" ]; then
        echo "missing bundled file $path" >&2
        exit 1
    fi
    actual_sha256=$(file_sha256 "$path")
    if [ "$actual_sha256" != "$expected_sha256" ]; then
        echo "checksum mismatch for $path" >&2
        exit 1
    fi
}

LIBJPEG_ARCHIVE="$ARCHIVE_DIRECTORY/libjpeg-turbo-3.1.4.1.tar.gz"
LIBJPEG_SOURCE="$DEPENDENCY_SOURCE_DIRECTORY/libjpeg-turbo-3.1.4.1"
get_verified_archive \
    https://github.com/libjpeg-turbo/libjpeg-turbo/releases/download/3.1.4.1/libjpeg-turbo-3.1.4.1.tar.gz \
    "$LIBJPEG_ARCHIVE" \
    ecae8008e2cc9ade2f2c1bb9d5e6d4fb73e7c433866a056bd82980741571a022
if [ ! -f "$LIBJPEG_SOURCE/CMakeLists.txt" ]; then
    tar -xzf "$LIBJPEG_ARCHIVE" -C "$DEPENDENCY_SOURCE_DIRECTORY"
fi

LIBRAW_COMMIT=a8f6488f4403ea3bd8d7ec6b16e904b2e82b89b3
LIBRAW_ARCHIVE="$ARCHIVE_DIRECTORY/LibRaw-$LIBRAW_COMMIT.tar.gz"
LIBRAW_SOURCE="$DEPENDENCY_SOURCE_DIRECTORY/LibRaw-$LIBRAW_COMMIT"
get_verified_archive \
    "https://codeload.github.com/LibRaw/LibRaw/tar.gz/$LIBRAW_COMMIT" \
    "$LIBRAW_ARCHIVE" \
    7e01918f571d3a8275015825eeb01fa6c6db4b948475f165d6e8de35ace60c85
if [ ! -f "$LIBRAW_SOURCE/libraw/libraw.h" ]; then
    tar -xzf "$LIBRAW_ARCHIVE" -C "$DEPENDENCY_SOURCE_DIRECTORY"
fi

STB_COMMIT=31c1ad37456438565541f4919958214b6e762fb4
STB_ARCHIVE="$ARCHIVE_DIRECTORY/stb-$STB_COMMIT.tar.gz"
STB_SOURCE="$DEPENDENCY_SOURCE_DIRECTORY/stb-$STB_COMMIT"
get_verified_archive \
    "https://codeload.github.com/nothings/stb/tar.gz/$STB_COMMIT" \
    "$STB_ARCHIVE" \
    e4e3bba9c572a4a4148373a914d88ea0f0d11de8cc2c66739926e7eca0223319
if [ ! -f "$STB_SOURCE/stb_image.h" ]; then
    tar -xzf "$STB_ARCHIVE" -C "$DEPENDENCY_SOURCE_DIRECTORY"
fi

BUNDLED_LICENSE_DIRECTORY="$SOURCE_DIRECTORY/licenses"
GPL_LICENSE="$BUNDLED_LICENSE_DIRECTORY/GPL-3.0.txt"
LGPL_LICENSE="$BUNDLED_LICENSE_DIRECTORY/LGPL-3.0.txt"
MPL_LICENSE="$BUNDLED_LICENSE_DIRECTORY/MPL-2.0.txt"
verify_bundled_file \
    "$GPL_LICENSE" \
    3972dc9744f6499f0f9b2dbf76696f2ae7ad8af9b23dde66d6af86c9dfb36986
verify_bundled_file \
    "$LGPL_LICENSE" \
    e3a994d82e644b03a792a930f574002658412f62407f5fee083f2555c5f23118
verify_bundled_file \
    "$MPL_LICENSE" \
    fab3dd6bdab226f1c08630b1dd917e11fcb4ec5e1e020e2c16f83a0a13863e85

VIPS_VERSION=1.3.2
VIPS_WINDOWS_ARCHIVE="$ARCHIVE_DIRECTORY/sharp-libvips-win32-x64-$VIPS_VERSION.tgz"
VIPS_WINDOWS_SOURCE="$DEPENDENCY_SOURCE_DIRECTORY/sharp-libvips-win32-x64-$VIPS_VERSION"
get_verified_archive \
    "https://registry.npmmirror.com/@img/sharp-libvips-win32-x64/-/sharp-libvips-win32-x64-$VIPS_VERSION.tgz" \
    "$VIPS_WINDOWS_ARCHIVE" \
    bcae355919358e0406c1674d0beaf841e9b11f321f8a54b927cddf4935c27668
if [ ! -f "$VIPS_WINDOWS_SOURCE/package/lib/libvips-42.dll" ]; then
    mkdir -p "$VIPS_WINDOWS_SOURCE"
    tar -xzf "$VIPS_WINDOWS_ARCHIVE" -C "$VIPS_WINDOWS_SOURCE"
fi

VIPS_LINUX_ARCHIVE="$ARCHIVE_DIRECTORY/sharp-libvips-linux-x64-$VIPS_VERSION.tgz"
VIPS_LINUX_SOURCE="$DEPENDENCY_SOURCE_DIRECTORY/sharp-libvips-linux-x64-$VIPS_VERSION"
get_verified_archive \
    "https://registry.npmmirror.com/@img/sharp-libvips-linux-x64/-/sharp-libvips-linux-x64-$VIPS_VERSION.tgz" \
    "$VIPS_LINUX_ARCHIVE" \
    8cf0eafeaca832b68942fe1a770fb5f3b490504d3a9f2e3f56ee8784c9d65c45
if [ ! -f "$VIPS_LINUX_SOURCE/package/lib/libvips-cpp.so.8.18.3" ]; then
    mkdir -p "$VIPS_LINUX_SOURCE"
    tar -xzf "$VIPS_LINUX_ARCHIVE" -C "$VIPS_LINUX_SOURCE"
fi

BUILD_DARWIN_ARM64=OFF
if [ "$HOST_OS" = "Darwin" ] && [ "$HOST_ARCH" = "arm64" ]; then
    BUILD_DARWIN_ARM64=ON
    VIPS_DARWIN_ARCHIVE="$ARCHIVE_DIRECTORY/sharp-libvips-darwin-arm64-$VIPS_VERSION.tgz"
    VIPS_DARWIN_SOURCE="$DEPENDENCY_SOURCE_DIRECTORY/sharp-libvips-darwin-arm64-$VIPS_VERSION"
    get_verified_archive \
        "https://registry.npmmirror.com/@img/sharp-libvips-darwin-arm64/-/sharp-libvips-darwin-arm64-$VIPS_VERSION.tgz" \
        "$VIPS_DARWIN_ARCHIVE" \
        529c803101fd8b3b9f7b0056c87ba3e3c97b3b9aac8730db34f555b677dd8ca1
    if [ ! -f "$VIPS_DARWIN_SOURCE/package/lib/libvips-cpp.8.18.3.dylib" ]; then
        mkdir -p "$VIPS_DARWIN_SOURCE"
        tar -xzf "$VIPS_DARWIN_ARCHIVE" -C "$VIPS_DARWIN_SOURCE"
    fi
    VIPS_DARWIN_LIBRARY="$VIPS_DARWIN_SOURCE/package/lib/libvips-cpp.8.18.3.dylib"
    mkdir -p \
        "$OUTPUT_DIRECTORY/native/darwin-aarch64" \
        "$OUTPUT_DIRECTORY/native/licenses/sharp-libvips/darwin-arm64"
    cp -f "$VIPS_DARWIN_LIBRARY" \
        "$OUTPUT_DIRECTORY/native/darwin-aarch64/libvips-cpp.8.18.3.dylib"
    for manifest in README.md package.json versions.json; do
        cp -f "$VIPS_DARWIN_SOURCE/package/$manifest" \
            "$OUTPUT_DIRECTORY/native/licenses/sharp-libvips/darwin-arm64/$manifest"
    done
fi

VIPS_WINDOWS_DLL="$VIPS_WINDOWS_SOURCE/package/lib/libvips-42.dll"
VIPS_WINDOWS_IMPORT="$VIPS_WINDOWS_SOURCE/package/lib/libvips.lib"
VIPS_LINUX_LIBRARY="$VIPS_LINUX_SOURCE/package/lib/libvips-cpp.so.8.18.3"
mkdir -p \
    "$OUTPUT_DIRECTORY/native/windows-x86_64" \
    "$OUTPUT_DIRECTORY/native/linux-x86_64" \
    "$OUTPUT_DIRECTORY/native/licenses/sharp-libvips/windows-x64" \
    "$OUTPUT_DIRECTORY/native/licenses/sharp-libvips/linux-x64" \
    "$OUTPUT_DIRECTORY/native/licenses/libjpeg-turbo" \
    "$OUTPUT_DIRECTORY/native/licenses/libraw" \
    "$OUTPUT_DIRECTORY/native/licenses/stb" \
    "$OUTPUT_DIRECTORY/native/licenses/common"
cp -f "$VIPS_WINDOWS_DLL" \
    "$OUTPUT_DIRECTORY/native/windows-x86_64/libvips-42.dll"
cp -f "$VIPS_LINUX_LIBRARY" \
    "$OUTPUT_DIRECTORY/native/linux-x86_64/libvips-cpp.so.8.18.3"
for manifest in README.md package.json versions.json; do
    cp -f "$VIPS_WINDOWS_SOURCE/package/$manifest" \
        "$OUTPUT_DIRECTORY/native/licenses/sharp-libvips/windows-x64/$manifest"
    cp -f "$VIPS_LINUX_SOURCE/package/$manifest" \
        "$OUTPUT_DIRECTORY/native/licenses/sharp-libvips/linux-x64/$manifest"
done
cp -f "$LIBJPEG_SOURCE/LICENSE.md" \
    "$OUTPUT_DIRECTORY/native/licenses/libjpeg-turbo/LICENSE.md"
cp -f "$LIBJPEG_SOURCE/README.ijg" \
    "$OUTPUT_DIRECTORY/native/licenses/libjpeg-turbo/README.ijg"
for license in COPYRIGHT LICENSE.CDDL LICENSE.LGPL; do
    cp -f "$LIBRAW_SOURCE/$license" "$OUTPUT_DIRECTORY/native/licenses/libraw/$license"
done
cp -f "$STB_SOURCE/LICENSE" \
    "$OUTPUT_DIRECTORY/native/licenses/stb/LICENSE"
cp -f "$GPL_LICENSE" \
    "$OUTPUT_DIRECTORY/native/licenses/common/GPL-3.0.txt"
cp -f "$LGPL_LICENSE" \
    "$OUTPUT_DIRECTORY/native/licenses/common/LGPL-3.0.txt"
cp -f "$MPL_LICENSE" \
    "$OUTPUT_DIRECTORY/native/licenses/common/MPL-2.0.txt"

build_target() {
    name=$1
    system_name=$2
    zig_target=$3
    relative_output=$4
    vips_link_library=$5
    run_host_tests=$6
    system_processor=$7
    library_rpath=${8:-}
    target_build_directory="$BUILD_DIRECTORY/$name"
    libjpeg_build_directory="$target_build_directory/libjpeg-turbo"
    wrapper_build_directory="$target_build_directory/wrapper"
    native_output="$OUTPUT_DIRECTORY/$relative_output"

    # libjpeg-turbo 在 CMAKE_SYSTEM_NAME=Windows 时把安装前缀强制成
    # "c:/libjpeg-turbo-gcc64"。在 Linux 主机上交叉编译 Windows 目标时，
    # configure_package_config_file 里的 file(RELATIVE_PATH) 不认这种带盘符的
    # 路径，配置阶段就会失败。我们只 build turbojpeg-static、从不 install，
    # 所以显式给一个构建目录下的绝对路径即可，对产物没有影响。
    # shellcheck disable=SC2086 # ARCHIVER_ARGS 有意按空格拆成多个 -D 参数（路径来自 BUILD_DIRECTORY，不含空格时才安全）
    CC="zig cc -target $zig_target" cmake $ARCHIVER_ARGS \
        -S "$LIBJPEG_SOURCE" \
        -B "$libjpeg_build_directory" \
        -G Ninja \
        -DCMAKE_BUILD_TYPE=Release \
        -DCMAKE_INSTALL_PREFIX="$libjpeg_build_directory/install" \
        -DCMAKE_SYSTEM_NAME="$system_name" \
        -DCMAKE_SYSTEM_PROCESSOR="$system_processor" \
        -DENABLE_SHARED=OFF \
        -DENABLE_STATIC=ON \
        -DWITH_ARITH_DEC=OFF \
        -DWITH_ARITH_ENC=OFF \
        -DWITH_JAVA=OFF \
        -DWITH_SIMD=ON \
        -DWITH_TESTS=OFF \
        -DWITH_TOOLS=OFF \
        -DWITH_TURBOJPEG=ON
    cmake --build "$libjpeg_build_directory" --target turbojpeg-static

    # shellcheck disable=SC2086
    CC="zig cc -target $zig_target" CXX="zig c++ -target $zig_target" cmake $ARCHIVER_ARGS \
        -S "$SOURCE_DIRECTORY" \
        -B "$wrapper_build_directory" \
        -G Ninja \
        -DCMAKE_BUILD_TYPE=Release \
        -DCMAKE_SYSTEM_NAME="$system_name" \
        -DCMAKE_SYSTEM_PROCESSOR="$system_processor" \
        -DPL_LIBRARY_RPATH="$library_rpath" \
        -DPL_LIBJPEG_SOURCE="$LIBJPEG_SOURCE" \
        -DPL_LIBJPEG_BUILD="$libjpeg_build_directory" \
        -DPL_LIBRAW_SOURCE="$LIBRAW_SOURCE" \
        -DPL_STB_SOURCE="$STB_SOURCE" \
        -DPL_VIPS_LINK_LIBRARY="$vips_link_library" \
        -DPL_BUILD_HOST_TESTS="$run_host_tests" \
        -DPL_ZIG_TARGET="$zig_target" \
        -DPL_NATIVE_OUTPUT="$native_output"
    cmake --build "$wrapper_build_directory" --target photolib-native
}

# 宿主测试只能在与目标同平台的主机上执行（Linux 主机跑不了 Mach-O，macOS 主机跑不了 ELF）。
LINUX_HOST_TESTS=OFF
if [ "$HOST_OS" = "Linux" ] && [ "$HOST_ARCH" = "x86_64" ]; then
    LINUX_HOST_TESTS=ON
fi

build_target \
    windows-x86_64 \
    Windows \
    x86_64-windows-gnu \
    native/windows-x86_64/photolib-image.dll \
    "$VIPS_WINDOWS_IMPORT" \
    OFF \
    x86_64

build_target \
    linux-x86_64 \
    Linux \
    x86_64-linux-gnu.2.28 \
    native/linux-x86_64/libphotolib-image.so \
    "$VIPS_LINUX_LIBRARY" \
    "$LINUX_HOST_TESTS" \
    x86_64

# sharp-libvips 的 dylib 安装名是 @rpath/libvips-cpp.8.18.3.dylib；运行时两者被解压到同一
# 临时目录，所以包装层带上 @loader_path 作为 rpath 即可定位到它。
if [ "$BUILD_DARWIN_ARM64" = "ON" ]; then
    build_target \
        darwin-aarch64 \
        Darwin \
        aarch64-macos \
        native/darwin-aarch64/libphotolib-image.dylib \
        "$VIPS_DARWIN_LIBRARY" \
        ON \
        aarch64 \
        @loader_path
fi
