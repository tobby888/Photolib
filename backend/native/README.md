# PhotoLib 原生图片处理

## 构建

Maven 在 `generate-resources` 阶段运行本目录的构建脚本。需要 Zig 0.16.0、CMake 3.24+、Ninja、NASM、curl 和 tar。LibRaw 固定在 [0.23.0-Snapshot202611 的提交 a8f6488f44](https://github.com/LibRaw/LibRaw/tree/a8f6488f4403ea3bd8d7ec6b16e904b2e82b89b3)，用 `zig c++` 编译，与 libjpeg-turbo 一起静态链接到图片组件。服务器运行时无需单独安装 LibRaw。

在 `backend/` 下可单独编译。Windows PowerShell 使用

```powershell
.\native\build-native.ps1 -OutputDirectory target/generated-resources -BuildDirectory target/native-build
```

Linux 和 macOS 使用

```sh
sh native/build-native.sh target/generated-resources target/native-build
```

两套脚本均生成 `target/generated-resources/native/{windows-x86_64,linux-x86_64}/`。Apple Silicon 主机还会生成 `darwin-aarch64/`。交付时保留同目录中的 libvips 和 `native/licenses/`。依赖压缩包按 SHA-256 校验，可通过 `PHOTOLIB_NATIVE_CACHE` 指定缓存目录。升级 LibRaw 时同时核对两个脚本中的版本与摘要、上游 `Makefile.am` 的源文件清单和 `THIRD_PARTY_NOTICES.txt`。

## RAW 入库

仅允许 `photolib_process_file(format=5, output_format=1, operation=1)`，传入正数 `target_bytes`。小于目标体积的 RAW 也必须调用。LibRaw 使用相机白平衡和方向信息，将传感器数据处理成 8 位 sRGB。Zig 对这份像素直接执行已有的 libjpeg-turbo 质量搜索和按需缩放。成品为 JPEG，后续尺寸读取和 WebP 预览使用这个成品。

* 源文件最多 100 MiB。原始及可见尺寸单边最多 30,000 像素，合计最多 1 亿像素。LibRaw 默认解包预算为 256 MiB。该预算用于解码器的内存估算，进程峰值还受显影和编码影响。
* 默认可见画面超过 3,200 万像素时，单通道彩色滤光阵列（CFA）使用 LibRaw 的 `half_size`，宽、高各约减半。不能使用该模式的超限输入会被拒绝。校正像素宽高比后的工作画面也受同一上限约束。
* RAW 与 libvips 共用互斥锁，避免多个大图工作缓冲同时驻留。接口错误文案与 Java 的 `NativeImageProcessor.UPLOADER_MESSAGES` 保持一致。
* 文件后缀只用于选择上传路径。相机型号和拍摄压缩模式必须能由该版本的 LibRaw 解码。未启用可选的 Adobe DNG SDK、RawSpeed、zlib 和 JPEG XL 解码器。无法解码的文件不会改用内嵌预览充当成品。

### 索尼 α7 V（ILCE-7M5）

普通压缩与 HQ 走 ARW6。全画幅单图块样本在 `unpack()` 时需要约 836 MiB 的预算，早于半尺寸显影。桥接层核对机型、解码器、原始尺寸和数据范围后，仅对该机型的 ARW6 实例放宽到 1,024 MiB。无损压缩走 Sony LJPEG，仍使用 256 MiB。全画幅三档均允许 3,400 万像素的显影画面，避免约 3,300 万像素的照片被自动减半。JPEG 仍按目标体积压缩，必要时可缩放。

真机回归使用 [RawDB 的六张 CC0 原片](https://rawdb.dnglab.org/api/sets/Sony/ILCE-7M5)。将 `arw6` 和 `raw_modes` 中的六张 ISO 100 原片保留原文件名，平铺在同一目录。将环境变量 `PHOTOLIB_A7M5_SAMPLES` 设为该目录的绝对路径，在 `backend/` 运行 `./mvnw -Dtest=SonyA7M5RawTests test`。未设置时跳过这组测试，测试不会下载原片。
