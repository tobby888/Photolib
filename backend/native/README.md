# PhotoLib 原生图片处理

## 构建

Maven 在 `generate-resources` 阶段运行本目录的构建脚本。需要 Zig 0.16.0、CMake 3.24+、Ninja、NASM、curl 和 tar。LibRaw 0.22.3 用 `zig c++` 编译，与 libjpeg-turbo 一起静态链接到图片组件。服务器运行时无需单独安装 LibRaw。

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

* 源文件最多 100 MiB。原始及可见尺寸单边最多 30,000 像素，合计最多 1 亿像素。LibRaw 的原始像素缓冲限制为 256 MiB，整次处理还会使用额外工作内存。
* 可见画面超过 3,200 万像素时，单通道彩色滤光阵列（CFA）使用 LibRaw 的 `half_size`，宽、高各约减半。不能使用该模式的超限输入会被拒绝。校正像素宽高比后的工作画面也受 3,200 万像素上限约束。
* RAW 与 libvips 共用互斥锁，避免多个大图工作缓冲同时驻留。接口错误文案与 Java 的 `NativeImageProcessor.UPLOADER_MESSAGES` 保持一致。
* 文件后缀只用于选择上传路径。相机型号和拍摄压缩模式必须能由该版本的 LibRaw 解码。未启用可选的 Adobe DNG SDK、RawSpeed、zlib 和 JPEG XL 解码器。无法解码的文件不会改用内嵌预览充当成品。
