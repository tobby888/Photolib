# PhotoLib 原生图片处理

## 构建

Maven 在 `generate-resources` 阶段调用本目录的脚本，将 [RawLab V165](rawlab/) 编入原有图片组件，Java 仍通过 JNA 调用。Rust 负责 RAW 解包和显影，Zig 和 C 负责调度与 JPEG 压缩。构建和运行均无需 LibRaw。

源码来自 PhotolibRawLab 的 `v165`（`26a5be22e157bff92996d7591dea1802d2e342d5`），随主库一同检出。构建不依赖相邻的实验库目录。

请先安装 Zig 0.16.0、[rustup](https://rustup.rs/)、CMake 3.24+、Ninja、NASM、curl 和 tar，并确保命令在 `PATH` 中。macOS 还需要 Xcode 命令行工具和 `patch`。构建脚本通过 rustup 为 stable 工具链安装缺少的目标。离线构建前可用以下命令预装，并提前缓存依赖压缩包。

```sh
rustup toolchain install stable --profile minimal
rustup target add --toolchain stable x86_64-pc-windows-gnu x86_64-unknown-linux-gnu
# 仅限 Apple Silicon 构建主机
rustup target add --toolchain stable aarch64-apple-darwin
```

在 `backend/` 下可单独编译。Windows PowerShell 使用

```powershell
.\native\build-native.ps1 -OutputDirectory target/generated-resources -BuildDirectory target/native-build
```

Linux 和 macOS 使用

```sh
sh native/build-native.sh target/generated-resources target/native-build
```

两套脚本均生成 `target/generated-resources/native/{windows-x86_64,linux-x86_64}/`。Apple Silicon 主机还会生成 `darwin-aarch64/`。交付时保留同目录中的 libvips 和 `native/licenses/`。依赖压缩包按 SHA-256 校验，可通过 `PHOTOLIB_NATIVE_CACHE` 指定缓存目录。RawLab 的熵解码扩展使用 libjpeg-turbo 3.1.4.1 的内部接口，Apple Silicon 版本还使用 NEON 扩展和渐进式解码补丁。升级依赖时请同步核对构建脚本、[补丁和源文件校验值](rawlab/CMakeLists.txt)、[JPEG XL 依赖清单](rawlab/tiles.cmake)及[第三方声明](THIRD_PARTY_NOTICES.txt)。

## JPEG 压缩

灰度和三通道 JPEG 使用 RawLab。符合目标体积的文件保留原始字节，重编码时按 EXIF 校正方向，并按实际输出长度选择压缩质量，必要时缩小尺寸。CMYK 和 YCCK 沿用原有处理流程。

对超出目标不超过 5% 的小型基线 JPEG，若无需旋转且不超过 400 万像素，会先尝试只优化哈夫曼编码，保留量化系数。RGB 的 ICC 配置超出 4 MiB 或占满目标体积时，改由 libvips 处理。

达到 1 亿像素、单边达到 30,000 像素或预计解码缓冲超过 128 MiB（JPEG 按每像素 3 字节估算）时，仍由 libvips 处理。PNG、GIF 和缩略图流程不变。各平台使用的优化不同，应在目标系统上验证性能和内存占用。

在 `backend/` 运行 `./mvnw -Dtest=ImageCompressorTests,CameraRawTests test` 可验证压缩和 RAW 入库。Windows PowerShell 使用 `.\mvnw.cmd "-Dtest=ImageCompressorTests,CameraRawTests" test`。

## RAW 入库

仅允许 `photolib_process_file(format=5, output_format=1, operation=1)`，传入正数 `target_bytes`。小于目标体积的 RAW 也必须显影为 JPEG。后续尺寸读取和预览使用该成品。

* 源文件最多 100 MiB，传感器尺寸单边最多 30,000 像素，总计最多 1 亿像素。默认可见画面超过 3,200 万像素时，显影宽高各约减半。
* RAW 与 libvips 共用互斥锁，避免多个大图工作缓冲同时驻留。接口错误文案与 Java 的 `NativeImageProcessor.UPLOADER_MESSAGES` 保持一致。
* 文件后缀只用于选择上传路径。解码支持取决于机型和拍摄模式。部分 DNG 的 JPEG XL 图块由 libjxl 解码。无法解码的 RAW 会报错，不会用内嵌预览充当成品。

### 索尼 α7 V（ILCE-7M5）

普通压缩与 HQ 走 ARW6，无损压缩走 Sony LJPEG。该机型的显影阈值为 3,400 万像素，避免约 3,300 万像素的全画幅照片被自动减半。JPEG 仍按目标体积压缩，必要时可缩放。

真机回归使用 [RawDB 的六张 CC0 原片](https://rawdb.dnglab.org/api/sets/Sony/ILCE-7M5)。将 `arw6` 和 `raw_modes` 中的六张 ISO 100 原片保留原文件名，平铺在同一目录。将环境变量 `PHOTOLIB_A7M5_SAMPLES` 设为该目录的绝对路径，在 `backend/` 运行 `./mvnw -Dtest=SonyA7M5RawTests test`。未设置时跳过这组测试，测试不会下载原片。
