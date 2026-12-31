# PhotoLib 多人 ZIP 上传压测

2026 年 12 月 21 日，使用 Java JAR 测试，应用与 MySQL 共用 2 个逻辑 CPU 和 2 GiB 内存。主对照使用 `21555a5` 及其加上本轮 ZIP 改动后的版本。在合入工时功能的 `399e3763` 上另做一次打包复测，结果单列。所有测试使用独立数据库与本地磁盘，未连接生产环境或真实 OSS。

**6 人同时上传混合图**时，PhotoLib 的峰值常驻内存减少 282.0 MiB，降幅 27.8%。计入 MySQL 的同时采样峰值减少 281.6 MiB，完成时间缩短 50.2%。

## 同一参数的新旧对照

每格按旧版 → 新版排列。6 人混合图和 8 人小图各跑 3 轮，按列取中位数，其余每种配置各跑 1 轮。图片数指检查时数据库中状态为 `AVAILABLE` 的照片数。输入是所有人上传的 ZIP 总大小。

| 同时上传 | 输入 MiB | 应用峰值 MiB | 应用与 MySQL 合计峰值 MiB | 耗时 s | 可用张数 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 6 人 × 20 张混合图 | 320.7 | 1014.1 → 732.1 | 1466.6 → 1185.0 | 44.1 → 22.0 | 120 → 120 |
| 8 人 × 100 张小图 | 63.2 | 506.8 → 542.3 | 964.8 → 1001.5 | 38.0 → 39.7 | 800 → 800 |
| 12 人 × 100 张小图 | 94.8 | 522.0 → 500.7 | 1022.9 → 1000.8 | 80.4 超时 → 48.0 | 1008 → 1200 |
| 4 人 × 100 张相机图 | 4749.1 | 644.8 → 571.9 | 1097.0 → 1025.4 | 310.7 → 184.3 | 400 → 400 |
| 12 人 × 100 张混合图 | 717.3 | 1021.1 → 726.6 | 1480.6 → 1188.0 | 221.1 超时 → 90.2 | 1004 → 1200 |

- **12 人小图**的观测窗口为 80 秒。旧版 10 个批次完成、192 张还在处理，优化版在 48.0 秒完成 12 个批次。旧版在同一次活动中可能向容量为 1,000 的内存队列提交 1,200 个任务，队列满后被拒的任务要等待后续恢复。新版未领取的任务保存在 MySQL。
- **4 人相机图**每包约 1.245 GB。两版均处理完 400 张。新版应用峰值降低 11.3%，完成时间缩短了 126.4 秒。新版第 20 秒至结束，每个 10 秒窗口的应用 RSS 峰值都在 557 至 573 MiB 之间。
- **12 人混合图**包含 48 张高分辨率 JPEG 和 1,152 张小图。旧版在 220 秒窗口内只完成 10 个批次，另有 196 张等待处理。新版 90.2 秒全部完成，应用峰值降低 28.8%，计入 MySQL 的峰值降低 19.8%。
- **8 人小图**的结果受 JVM 启动后占用波动影响。新版应用峰值中位数比旧版高 35.5 MiB，耗时多 1.75 秒。上传前的 RSS 中位数已是 415.0 → 489.3 MiB。按每轮上传期间采样峰值减去该轮上传前的 RSS，再取中位数，增量为 91.7 → 49.9 MiB。这个差值也受 GC 时机影响，不能据此认定小图峰值稳定下降。

### 内存上限和处理开销

| 同时上传 | 组内匿名内存峰值 MiB | 含文件缓存的组内峰值 MiB | 应用 CPU 时间 s |
| --- | ---: | ---: | ---: |
| 6 人 × 20 张混合图 | 1348.8 → 1066.2 | 1937.6 → 1652.8 | 57.6 → 26.0 |
| 8 人 × 100 张小图 | 860.6 → 897.4 | 1196.1 → 1236.2 | 45.3 → 45.8 |
| 12 人 × 100 张小图 | 919.2 → 896.5 | 1351.1 → 1359.0 | 44.0 → 57.3 |
| 4 人 × 100 张相机图 | 1001.8 → 916.6 | 2054.5 → 2055.6 | 342.7 → 202.1 |
| 12 人 × 100 张混合图 | 1370.2 → 1068.7 | 2048.0 → 2048.0 | 160.3 → 107.4 |

所有轮次的 cgroup `oom` 与 `oom_kill` 均为 0。大包测试中的文件缓存将组内用量推到 2 GiB 上限附近，最高记录略超过设定值。应用 RSS 降低后，文件缓存仍然可以利用空出的内存。超时组处理张数不同，CPU 秒数不宜作为完成相同工作量的比较。

### 进度查询

| 同时上传 | 查询次数 | 查询 JSON 合计 KiB | 实际响应体合计 KiB | 提交标签的响应 JSON 合计 KiB | 查询 P95 毫秒 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 6 人 × 20 张混合图 | 91 → 72 | 2127.2 → 30.4 | 211.4 → 15.7 | 155.4 → 3.1 | 36.8 → 24.0 |
| 8 人 × 100 张小图 | 99 → 132 | 11062.3 → 132.7 | 844.6 → 32.8 | 1017.8 → 4.1 | 54.1 → 30.8 |
| 12 人 × 100 张小图 | 201 → 255 | 23284.4 → 210.6 | 1761.9 → 60.3 | 1527.0 → 6.1 | 26.8 → 22.7 |
| 4 人 × 100 张相机图 | 376 → 244 | 46590.5 → 102.2 | 3506.5 → 52.2 | 510.6 → 2.1 | 26.1 → 20.8 |
| 12 人 × 100 张混合图 | 567 → 365 | 68266.5 → 232.6 | 5116.7 → 83.3 | 1528.2 → 6.2 | 25.8 → 24.9 |

8 人小图的进度查询 JSON 合计降低 98.8%，实际响应体合计降低 96.1%。轮询中只有待确认和部分失败的批次需要明细。短响应可能达不到 HTTP 压缩阈值，因此传输量与 JSON 体积的降幅不同。超时组仅展示各自观测窗口内的实际开销。

### 可选的小内存 JVM 参数

下面只跑优化版。将堆上限从 384 MiB 调到 256 MiB，并改用 Serial GC 和一级 JIT 编译。未修改项目默认配置。仅供运行 JAR 时试用，不能直接套到 GraalVM 原生可执行文件上。

```bash
java -XX:ActiveProcessorCount=2 -Xms48m -Xmx256m -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -jar photolib.jar
```

| 同时上传 | 应用峰值 MiB | 应用与 MySQL 合计峰值 MiB | 耗时 s | 可用张数 |
| --- | ---: | ---: | ---: | ---: |
| 6 人 × 20 张混合图 | 600.4 | 1052.9 | 29.6 | 120/120 |
| 8 人 × 100 张小图 | 393.1 | 852.5 | 45.6 | 800/800 |
| 12 人 × 100 张小图 | 395.8 | 896.6 | 63.8 | 1200/1200 |

6 人混合图进一步省下约 132 MiB 应用常驻内存，完成时间从 22.0 秒增到 29.6 秒。这里改变了三个 JVM 选项，只能评估组合收益。生产中还要给连接池、通知、统计导出和预览重建留余量，不能把堆上限当成进程总内存上限。

详见[逐轮记录](zip-upload-benchmark.csv)和[复现脚本](../scripts/benchmark_zip_upload.py)。

## 源码位置

| 环节 | 主要实现 |
| --- | --- |
| 解包和展开上限 | [SafeImageZipExtractor](../backend/src/main/java/cn/photolib/common/upload/SafeImageZipExtractor.java) · [BatchProcessingService](../backend/src/main/java/cn/photolib/photo/batch/BatchProcessingService.java) |
| 排队、唤醒和领取 | [ZipUploadDispatcher](../backend/src/main/java/cn/photolib/photo/ZipUploadDispatcher.java) · [V94](../backend/src/main/resources/db/migration/V94__zip_photo_queue.sql) · [PhotoUploadItemMapper](../backend/src/main/java/cn/photolib/photo/batch/PhotoUploadItemMapper.java) |
| 整理和进度计数 | [BatchUploadService](../backend/src/main/java/cn/photolib/photo/batch/BatchUploadService.java) · [PhotoUploadBatchMapper](../backend/src/main/java/cn/photolib/photo/batch/PhotoUploadBatchMapper.java) · [PhotoProcessingService](../backend/src/main/java/cn/photolib/photo/PhotoProcessingService.java) |
| 大图压缩 | [image_processor.zig](../backend/native/src/image_processor.zig) · [jpeg_stream.c](../backend/native/src/jpeg_stream.c) · [vips_bridge.c](../backend/native/src/vips_bridge.c) · [stb_bridge.c](../backend/native/src/stb_bridge.c) |
| 原图复用和 OSS | [ImageCompressor](../backend/src/main/java/cn/photolib/photo/ImageCompressor.java) · [OssThumbnailJobs](../backend/src/main/java/cn/photolib/photo/OssThumbnailJobs.java) · [AliyunObjectStorageService](../backend/src/main/java/cn/photolib/storage/AliyunObjectStorageService.java) |
| 重启和临时文件 | [StalledProcessingRecoveryJob](../backend/src/main/java/cn/photolib/photo/StalledProcessingRecoveryJob.java) · [PhotoProcessingWorkspace](../backend/src/main/java/cn/photolib/photo/PhotoProcessingWorkspace.java) · [AbandonedUploadCleanupJob](../backend/src/main/java/cn/photolib/photo/AbandonedUploadCleanupJob.java) |
| 进度查询与上传页面 | [轮询逻辑](../src/zipUploadPolling.ts) · [批量上传](../src/pages/BatchUploadPage.tsx) · [分享链接](../src/pages/SharedUploadPage.tsx) · [开放项目](../src/pages/OpenProjectUploadPage.tsx) · [站内接口](../backend/src/main/java/cn/photolib/photo/batch/BatchUploadController.java) |

## 改动和取舍

- 上传仍然使用原来的签名 PUT。图库、分享链接、开放项目共用串行解包器。保留逐个文件写盘的做法，将原先每张图分配一次的 64 KiB 解压缓冲改为整包复用，输入端另有一个 64 KiB 的读缓冲。哈希计算和写盘同步进行，压缩包和解出的图片都不需要整份读进 Java 堆。目录、macOS 元数据和非图片文件仍跳过，但解压这些条目实际产生的数据也算进展开总量。共享解包器的招募流程也遵守这项总量限制。
- 解包和压图可以同时进行。已上传待解包的 ZIP 由批次状态表示，待压图的照片 ID 随条目一起写入 MySQL 的 `photo_processing_queue`。解包器只投递一个工作任务，压图按本地线程数领取，避免一次活动投递几千个 Future。调度器每处理一张重新排队，单张上传可以优先执行。图片处理线程池的队列容量仍为 1,000。大量小图时会多出领取任务的数据库操作，压图吞吐取决于照片内容、磁盘与数据库延迟。
- 处理完成后，照片状态、条目状态和批次计数在同一事务里更新。中间进度按成功或失败递增，最后一张按全部条目复核。重复图片、处理中删除、失败重试和单项整理都有单独的回归测试。清理过期待整理文件前先认领条目，避免和刚提交标签的用户争用同一文件。
- 小图、GIF 和 APNG 沿用既有保留规则，ZIP 路径在处理期间借用已验证文件。只有服务端能写入 ZIP 解出的单张原片。OSS 可以直接用它生成 AVIF 预览，省去重新上传一份预览输入。成品与原片相同且桶内复制成功时，不必再次从应用服务器传输成品。复制失败仍从本地文件上传。单图上传时浏览器仍可反复 PUT 原片，因此服务端校验落盘内容后独立写入成品，并用成品对象生成预览。
- 常规 JPEG 优先逐行解码、编码。编码结果超过目标大小时，回到原有质量和尺寸搜索。大图和带旋转信息的 JPEG 在释放解码器后再优化霍夫曼表，避免解码与编码的整图系数缓冲同时存活。CMYK 转 RGB 复用同一块像素内存。普通 PNG 从文件解码并复用 STB 返回的编码缓冲。原生库由多个入口共用，单图压缩也会受益。复杂图片有机会触发额外的编码尝试，耗时可能上升。
- 站内上传进度读 `GET /api/v1/photos/batches/{id}?compact=true`，待整理时返回文件名、文件夹与条目 ID，部分失败时只列出失败项。处理和成功状态只返回计数等摘要。原完整接口保留。三处前端上传页在等待解包时每 5 次轮询将间隔从 2 秒放宽到 4、8、15 秒，之后保持 15 秒。提交整理后仍每 2 秒检查一次。

## 部署和恢复

1. 部署时由 Flyway 执行 V97，原有 ZIP 和 FTP 待办并入统一图片队列。使用单实例，沿用 `PHOTO_PROCESSING_THREADS=1`。保持 `PHOTO_PROCESSING_TEMPORARY_DIRECTORY` 指向持久磁盘上的同一个绝对路径。不要把它放进 tmpfs 或会在发版时清空的位置。数据库保存排队状态，恢复时还需要这份本地文件。
2. 峰值空间要覆盖各批次尚未整理或压图的解压文件。使用本地存储还要为上传包、原图、成品和预览留出磁盘。默认每包最多 100 张，压缩包不超过 1,500,000,000 字节。根据磁盘容量在后台设置活动上传限额。预览重建与上传有独立的工作线程，两者的内存仍会叠加，建议错开。
3. 上传完成到确认标签之间保持页面打开。关闭页面会停止轮询，不会替用户提交尚未确认的元数据。整理成功提交后可由后台继续处理。
4. 启动和每隔 30 秒都会检查尚未领取的任务。已领取而中断的照片沿用卡单恢复，默认至少等待 15 分钟，每 5 分钟扫描，默认最多重新提交 1 次。Linux 支持安全目录句柄时，重试解包前会清理该批次未提交、未被引用的受管临时图片。遇到路径链接、数据库引用或缺少安全目录句柄时保留原文件。
5. 如需回退到不认识 V97 队列的旧版，先停止新上传，确认下列两个计数都为零，并等已领取的处理完成。按项目数据库版本回退方案恢复匹配的队列表和 Flyway 历史。

```sql
SELECT COUNT(*) AS pending_photos FROM photo_processing_queue;
SELECT COUNT(*) AS zip_processing FROM photo_upload_batch
WHERE mode = 'ZIP' AND status = 'PROCESSING';
```

## 图像质量和恢复检查

从新旧 JAR 中提取对应的 Linux 图片库，用相同的 libvips 和独立进程逐张调用 `photolib_process_file`。下表是 10 MiB 成品目标下单次进程的最大 RSS，含测试程序和动态库。它不包含 Spring 或 MySQL，不能和前面的整机测试直接相加。

| 样图 | 分辨率 | 旧版 MiB | 新版 MiB |
| --- | ---: | ---: | ---: |
| 相机 JPEG | 4672 × 7008 | 151.2 | 26.8 |
| 大幅基线 JPEG | 8256 × 5504 | 306.5 | 102.2 |
| 大幅渐进式 JPEG | 8256 × 5504 | 540.6 | 209.0 |
| 有旋转标记的 JPEG | 4672 × 7008 | 353.3 | 144.1 |
| CMYK JPEG | 4000 × 2667 | 106.7 | 76.6 |
| 带透明通道的 PNG | 6000 × 4000 | 231.7 | 208.8 |
| 走 libvips 的透明 PNG | 7300 × 4900 | 117.3 | 117.7 |

Linux 的 13 组默认目标和 8 组额外目标均逐字节一致，Windows 的 12 组默认目标 SHA-256 也一致。覆盖了方向、CMYK、渐进扫描、透明 PNG 和回退到较低编码质量的场景。样本不能证明所有图片都逐字节一致。少数高细节图片在较低体积目标下会重新解码，例如 6000 × 4000、目标 4,500,000 字节的样图峰值仍约为 246 MiB。损坏头部与无法创建输出文件的测试均按预期返回错误。

新增 [ImageCompressorTests](../backend/src/test/java/cn/photolib/photo/ImageCompressorTests.java) 回归用例。用同一个 19 × 259 渐进 JPEG 校验成品恰好等于上限、降质量和 EXIF 旋转三条路径。三个预期摘要由旧版本生成。

同一套队列实现另做了三次 Linux 应用验证，均使用隔离的 MySQL 和本地存储。

- 4 人各 100 张，正常重启时已完成 48 张，还有 352 张在排队。重启后 400 张全部可用，没有消耗卡单重试次数。
- 同样 400 张，进程被强制结束时 56 张可用，343 张在队列里，1 张正在处理。重启后 400 张全部可用，只有中断的那一张发生了卡单重试。为了缩短实验，这次把卡单阈值设为 1 分钟、扫描间隔设为 3 秒。两次重启测试原图、成品、预览三组摘要逐组相同，临时路径和队列均归零。
- 一个包同时放入有效图片、重复图、损坏图、无关文本和 macOS 元数据。最终 1 张可用、2 条失败，旧接口返回全部 3 条，精简接口只返回 2 条失败记录。其他普通账号读取两种接口均得到 403。Linux 重试解包时只清理了模拟中断留下的受管图片，保留了无关文件、符号链接和链接目标。

## 测试制品与回归范围

逐轮记录包含 25 轮原始测试和 1 轮合入主线后的复测。每轮重新启动，使用本机空库。原始测试的新版 15 轮合计 9,800 张次全部入库，均无卡单重试或残留的条目临时路径。旧版 10 轮中有 2 轮到时仍未完成。相同输入的所有完整轮次，原图、成品和预览的摘要分别一致。只在同一工作负载、相同 JVM 配置下比较版本。

| CSV 中的版本 | 含义 |
| --- | --- |
| `stock` | 旧版，384 MiB 堆 |
| `bundle` | 新版对照包，384 MiB 堆 |
| `slim` | 新版对照包，256 MiB 堆，Serial GC 与一级 JIT |
| `clean` | 干净重建的压测包，384 MiB 堆 |
| `slimstock` 和 `slimclean` | 旧版和干净重建的压测包都采用小内存参数的追加对照 |
| `pr` | 在 `399e3763` 上重新构建，包含工时 V93 和 ZIP 队列 V94，384 MiB 堆 |

主对照采用完整前后端 JAR。打包检查发现增量构建的新版对照包中还有旧版前端生成的散列文件。在干净目录重建压测包后，去掉了 304 个旧静态文件。两份新版 JAR 中 1,408 个后端类与资源、依赖库、614 个当前静态文件均逐字节相同。此处对照只调用 API。干净重建的压测包另跑了 6 人混合图和 12 人小图，共 1,320 张全部完成，应用峰值分别为 689.1 和 515.2 MiB。追加复测独立列在 CSV 中，未混入前面的中位数。

相同小内存参数下，8 人小图再测一次，应用峰值为 394.2 → 392.4 MiB，耗时为 43.9 → 47.8 秒。两版峰值接近，优化版用时更长。

### 原始压测版本

- 前端 625 项测试通过，TypeScript、Vite 生产构建、干净检出的 ESLint 检查通过。
- Linux 使用同一份构建产物、测试类和依赖，在隔离目录运行 JUnit 全套测试。1,553 项中 1,550 项通过，3 项真实 OSS 测试跳过，安全目录句柄清理测试通过。
- Windows Maven 测试 1,553 项，1,549 项通过，4 项跳过。3 项要求真实 OSS 凭据，1 项要求文件系统支持安全目录句柄。OSS 桶内复制、失败回退、预览源选择和计时封装使用替身验证。
- Windows 上用独立 MySQL 8.0.44 验证压测 JAR、启用 Spring AOT 的 JAR 和 GraalVM 原生可执行文件，三者分别通过全部 22 项黑盒行为测试。原生程序用 `-Ob` 快速构建，仅做行为验证。Linux 并发数据均来自 JVM 上运行的 JAR。

### 在最新主线上复测

原始压测包使用了当时空闲的 V93。主线的工时功能已占用 V93，因此 ZIP 迁移顺延为 V94。请使用含两份迁移的构建产物。原始压测包仅用于对照，若已对某个数据库执行过旧版 ZIP V93，升级前须单独核对 Flyway 历史。

- 在干净目录运行 Maven 打包。Windows 后端 1,570 项测试中 1,566 项通过，跳过上述 4 项。前端 630 项测试、ESLint 和生产构建通过。新 JAR 在独立 MySQL 上通过 22 项黑盒行为测试。
- 逐字节对比两次干净构建的照片、存储、分享、开放上传、通用上传模块及原生图片库，321 个文件一致。ZIP 队列的 SQL 内容未变。
- 12 人各上传 100 张小图，47.942 秒全部可用。应用峰值 552.8 MiB，应用与 MySQL 同时采样峰值 1,051.6 MiB。无 OOM、卡单重试或条目临时路径残留，三组文件摘要与相同输入的完整轮次一致。该轮只用于检查主线整合后的行为。
- 本次复测 JAR 的 SHA-256 为 `3fdcb4d614114413f67939f7fd3558c2785bb60117de054616226e1e11652773`。原始 `clean` 压测包的 SHA-256 为 `a066c19a8ffd749648f0fb314799b2a16fe48dae6ef9ecb0665e3589a2e5f724`。

## 测试设计与复现

在本机 Windows 的 WSL2 Ubuntu 上测试，JAR 与 Linux x86-64 原生图片库由同一套工具链构建。每轮新建一个空 MySQL 8.0.46 数据目录和本地对象存储，运行 Flyway、创建不同账号、预热登录与常用查询后再同时开始。应用、MySQL 和测试管理进程共用两个固定逻辑 CPU，CPU 配额 200%，cgroup v2 内存上限 2 GiB，交换空间上限 0。压测客户端在组外。MySQL InnoDB 缓冲池 128 MiB、连接上限 50，仅测试实例关闭 binlog 并设置 `innodb_flush_log_at_trx_commit=2`。这些数据库设置用于对照实验。

- 默认两版都用 GraalVM JDK 25 的 JVM 运行 JAR，`-XX:ActiveProcessorCount=2 -Xms48m -Xmx384m`，`PHOTO_PROCESSING_THREADS=1`。每个用户都走签票、签名上传、确认、解包、带标签提交元数据和轮询。客户端在每次查询结束后等待 2 秒再轮询，分别记录解压后的 JSON 字节和 HTTP 响应体字节，不含响应头。每条记录的 `poll_wire_kib` 包含已压缩或按原样传输的响应体。旧版会忽略 `compact=true`。该对照没有计算前端退避带来的额外收益。
- 计时从开始签票到所有批次被观察到完成或超时，包含本机传输和轮询间隔。等 4 秒再检查入库、原图、成品、预览和临时路径。轮询有 2 秒间隔，所以实测耗时可能略长于设定超时。超时表示在观测窗口内未完成，不能推断这些照片永久丢失。
- 应用峰值取从启动到观测结束的 Linux 进程 `VmHWM`，含 JVM 堆、堆外内存、原生图片库和映射页。脚本约每 20 ms 读取两个进程的 RSS。`sampled_peak_mib` 是上传开始到结束后 4 秒的应用采样峰值，`sampled_rise_mib` 是它与上传前一次采样之差。应用与 MySQL 的合计为同一轮采样两项之和的最高值，可能重复计算共享页。cgroup 的 `memory.peak` 还包括可回收的文件缓存，尤其写入大 ZIP 时会接近上限。不能用 2 GiB 减去 RSS 合计来推算服务器剩余内存。
- 小图取仓库的 `Diagram.jpg`。混合组每包前四张为 6000×4000 的普通 JPEG、4672×7008 的相机照片、8256×5504 的基线及渐进式 JPEG，剩余为小图。每张都在 JPEG 注释段写入不同编号，保留像素和 EXIF，确保经过正常的 SHA-256 查重。相机大包交替装入两幅 4672×7008 JPEG。每组复用有限的场景，真实相机样图不随仓库分发，替换样图会改变压缩率和内存峰值。
- 脚本在服务停止后分原图、成品、预览三组统计文件数量、对每个文件算 SHA-256，再对排序后的摘要列表算摘要，消除对象随机命名的影响。原始记录中的 `content_signature` 是对这三组统计按 Python `json.dumps(files, sort_keys=True)` 序列化后再算的 SHA-256。

### 重跑

在一台独立测试机上准备 Linux、Python 3.11+、systemd 用户会话、支持 `memory.peak` 的 cgroup v2、`taskset`、MySQL 8 的 `mysqld` 和 `mysql`、可运行项目的 JDK。用普通用户在仓库根目录运行。脚本只使用临时目录、随机口令和回环地址，完成后清理测试数据库。大包测试前先检查 `/var/tmp` 的磁盘余量。每轮只运行一个版本。

```bash
# 同一构建环境下分别在旧版本、当前版本的独立检出中执行
(cd backend && ./mvnw -DskipTests package)
JAR="$PWD/backend/target/photolib-backend-0.1.0-SNAPSHOT.jar"

# 复用仓库小图即可重跑
python3 scripts/benchmark_zip_upload.py --jar "$JAR" --case small --users 8 --count 100 --timeout 130
python3 scripts/benchmark_zip_upload.py --jar "$JAR" --case small --users 12 --count 100 --timeout 80

# mixed 读取 high-quality-fits.jpg、camera.jpg、large.jpg、progressive.jpg
# event 交替读取 camera.jpg 和 normal.jpg，使用 ZIP 存储模式，每包仍须符合图库限额
INPUTS=/path/to/test-jpegs
python3 scripts/benchmark_zip_upload.py --jar "$JAR" --inputs "$INPUTS" --case mixed --users 6 --count 20 --timeout 130
python3 scripts/benchmark_zip_upload.py --jar "$JAR" --inputs "$INPUTS" --case mixed --users 12 --count 100 --timeout 220
python3 scripts/benchmark_zip_upload.py --jar "$JAR" --inputs "$INPUTS" --case event --users 4 --count 100 --timeout 900
```

对旧版复测时也用本次提供的脚本。输出为单行 JSON。存在请求错误、OOM、临时路径未清空、恢复重试、数量不符时，脚本返回非零。比较时使用相同样图、相同参数。额外加上 `--heap 256 --small-jvm` 可单独验证小内存配置。
