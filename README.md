# PhotoLib

面向校园摄影部门的一站式图片工作站，串联选题立项、图片需求发布、多人接单、图片上传与管理、采纳统计、工时确认和数据导出。

![PhotoLib 业务流程](./Diagram.jpg)

## 快速导航

- [功能概览](#功能概览)
- [账号与权限](#账号与权限)
- [技术架构](#技术架构)
- [本地开发](#本地开发)
- [构建与部署](#构建与部署)
- [生产环境配置](#生产环境配置)
- [相机直传与 RAW 入库](#相机直传与-raw-入库)
- [成员招募与公开报名页](#成员招募与公开报名页)
- [AI 客户端接入（MCP）](#ai-客户端接入mcp)
- [旧系统数据迁移](#旧系统数据迁移)
- [验证与文档](#验证与文档)

## 功能概览

- **选题与需求**：创建选题项目，按一个或多个校区发布图片需求，支持同一需求由多人接受和交付。
- **图片工作流**：支持单图、批量文件和 ZIP 上传，提供 EXIF 拍摄时间读取、单图 SHA-256 重复校验、检索、归档和限时下载。
- **图片详情**支持曝光分析、色彩分析、专业示波器、拍摄参数、质量参考和文件信息。可在画面上取色、检查接近黑白端点的区域、调节斑马纹和对焦峰值阈值，也可以将相机对焦点与推测的清晰区域叠加对照。
- **项目相册与采纳**：一张图片可归属多个项目相册；相册归属与采纳标记相互独立。
- **通讯录与工时**：拍摄者和工时成员来自校区通讯录，历史记录保留姓名与学号快照；部长或管理员可确认、退回工时。
- **统计与导出**：按成员统计图片采纳与已确认工时，通过异步任务生成 XLSX 或图片 ZIP。
- **通知与协作**：支持站内通知、管理广播、富文本消息，并通过企业微信自建应用推送到成员的企业微信。
- **成员招募**：部长可自定义报名表并限时发布，同学无需登录即可在公开页填写并上传原图作品，详见[成员招募与公开报名页](#成员招募与公开报名页)。
- **管理员面板**：与图库工作台分开的一套界面（`/#/admin`，图库顶栏和头像菜单里有入口，面板里随时可以返回图库）。首页是可自定义的数据面板——注册用户、在线人数、实时 / 峰值 QPS、出入站流量、错误率、响应时间、热门接口、JVM 与磁盘占用、每日新注册等，管理员可以自己增减、排列小面板（数值卡片、占用率、趋势图、状态码分布、热门接口、快捷入口、便签）并设告警阈值，布局按人保存。账号、注册码与审核、权限组、校区、品牌与页面定制、两步验证、审计日志、数据备份和上传限额各占一页。流量类数据记在后端进程内存里，重启清零，OSS 直传和直链下载不计入。
- **数据库备份**：每天凌晨 0 点自动把整库业务数据备份到对象存储，系统管理员可手动备份、下载、导入外部备份文件或回滚，详见[数据库备份与回滚](#数据库备份与回滚)。该能力仅对系统管理员开放，不出现在权限面板。
- **AI 客户端接入**：仓库自带 MCP 服务，AI 客户端经浏览器批准后即可按成员本人的权限调用系统能力，详见[AI 客户端接入（MCP）](#ai-客户端接入mcp)。
- **安全控制**：使用访问令牌与 HttpOnly 刷新令牌、首次登录强制改密、登录失败限速与锁定、写操作与登录尝试全量审计、私有对象存储预签名 URL、乐观锁和幂等键。

## 账号与权限

系统保留三种兼容角色，并通过权限组进一步控制功能权限与数据范围：

| 角色 | 代码 | 默认职责 |
| --- | --- | --- |
| 管理员 | `ADMIN` | 管理账号、权限组、校区及全部业务资源，查看审计与告警 |
| 摄影部正副部长 | `MINISTER` | 管理项目和需求，维护项目相册与采纳记录，确认工时并导出统计 |
| 校区负责人 | `CAMPUS_MANAGER` | 处理授权校区内的需求、图片、通讯录与工时 |

首次启动时只创建管理员账号，其他账号由管理员创建，不提供公开注册。权限判断以后端为最终边界，前端隐藏按钮不代表授权。

例外：成员招募的公开报名页面向未登录访客开放，是系统中唯一的匿名写入口，其边界与限流要求见[成员招募与公开报名页](#成员招募与公开报名页)。

## 技术架构

| 层级 | 技术 |
| --- | --- |
| 前端 | React 19、TypeScript、Vite 7、Ant Design 6、Axios |
| 后端 | Java 21、Spring Boot 4、Spring Security、MyBatis-Plus |
| 数据 | MySQL 8、Flyway |
| 文件与通知 | 阿里云 OSS、本地磁盘存储、阿里云 DirectMail |
| 图片处理 | PhotoLib RawLab V165（Rust、Zig、C）、libjpeg-turbo、libjxl、stb、libvips、JNA |
| 导出与任务 | Apache POI、异步导出、异步 ZIP 处理 |

所有 REST API 使用 `/api/v1` 前缀。前端采用 Hash Router，既可由 Vite 独立运行，也可打包进 Spring Boot Fat JAR 后从服务根路径访问。

### 原生图片处理

成品图压缩、缩略图生成和后台预览图重建使用 `backend/native/` 的原生组件。新上传走 `photoProcessingExecutor`，全库预览维护走独立的 `previewRegenerationExecutor`。小于或等于成品目标体积的普通 JPEG、PNG 保留原始字节和 EXIF，宽高会按 EXIF 方向换算。普通灰度和三通道 JPEG 由 RawLab V165 使用 libjpeg-turbo 压缩，重编码时按 EXIF 校正方向，并根据实际编码长度选择质量和尺寸。CMYK 和 YCCK 仍由原有流程处理。普通 PNG 通过固定版本的 stb 从文件解码，保留透明通道。

JPEG 和 PNG 需要重新编码时，若达到 100 MP、任一边达到 30,000 像素或预计解码缓冲超过 128 MiB（JPEG 按每像素 3 字节计算），则由 libvips 8.18.3 按需缩小并校正方向。需要校正方向的 CMYK、YCCK 和 PNG 也走 libvips。libvips 输出 JPEG 时使用 4:2:0，在释放解码器后单独优化霍夫曼表。PNG 使用无损 compression 9。所有本地缩略图也走 libvips。原生层仍限制输入 100 MiB、输出 256 MiB、10 亿像素及单边 100,000 像素，关闭 libvips 缓存，并串行执行 libvips 操作。超出流式处理阈值的隔行 PNG 会被拒绝。大幅渐进式 JPEG 需要整幅图的 DCT 系数，估算时考虑色度抽样，系数超过 384 MiB 时提示改用基线 JPEG。该限制只覆盖系数缓冲，运行时还要为其他内存留出空间。

构建阶段会生成并打包以下 x86-64 组件：

```text
native/windows-x86_64/photolib-image.dll
native/windows-x86_64/libvips-42.dll
native/linux-x86_64/libphotolib-image.so
native/linux-x86_64/libvips-cpp.so.8.18.3
```

应用启动后按系统和架构加载对应组件。在 Apple Silicon 上构建时还会打包本机的 `native/darwin-aarch64/` 组件。Linux 运行环境需要 glibc 2.28+、`libstdc++.so.6`（至少提供 `GLIBCXX_3.4.22`）与 `libgcc_s.so.1`。首次原生构建需联网下载并校验锁定版本的 libjpeg-turbo、libjxl、stb、libvips 及相关依赖，后续可复用本地缓存。GPL、LGPL 和 MPL 许可正文随仓库分发在 `backend/native/licenses/`，构建时仅在本地校验 SHA-256。Windows/Linux 发布流水线应分别在目标系统实际加载组件并运行图片处理测试，不能只检查另一平台资源是否存在。

`PHOTO_PROCESSING_THREADS` 的取值范围是 1～32，默认 1。每个线程都可能持有一张高像素图片的原生像素缓冲，提高线程数前应先评估内存峰值并使用真实相机图片压测。

**多人上传 ZIP** 时，图库、分享链接和开放项目共用一个串行解包线程，压图使用[统一图片队列](#活动连拍与统一图片队列)（Flyway V97）。解包和压图可同时进行，单张上传仍可优先处理。2 核 2 GiB 且 MySQL 同机时建议保留默认线程数，将 `PHOTO_PROCESSING_TEMPORARY_DIRECTORY` 指向重启后仍存在的磁盘目录，避免内存盘。标签确认前请保持上传页面打开。详见[并发压测、恢复行为和部署注意事项](docs/ZIP_UPLOAD_BENCHMARK.md)。

在 Linux x86-64 上，图库 ZIP 解包每累计写完至少 64 MiB 图片建立一个检查点。从第二个检查点起，若系统 `MemAvailable` 低于 200 MiB，程序会向内核提示可回收较早写完的临时文件缓存。下一次检查仍然偏低时再提示一次。实际回收由内核决定，文件仍保留到后续处理。读不到内存指标或系统不支持时继续原有流式解包，上传限额和图片处理线程数不变。

管理员可在「性能分析 → 性能快照」下载事件明细、系统指标和采集说明。排查解包时的内存压力，可对照进程 RSS、系统 MemAvailable、文件缓存和 Swap 读数。采集说明列出了已记录的丢失样本、最长间隔及慢写入批次数，字段含义见 [API 文档](API.md)。

## 本地开发

### 环境要求

- Node.js 20+
- Java 21
- MySQL 8
- 构建后端或运行后端测试需要 Zig 0.16.0、rustup（Rust stable）、CMake 3.24+、Ninja、NASM、curl 和 tar。macOS 还需要 Xcode 命令行工具和 patch。Maven 构建时自动补装缺少的 Rust 目标，详见[原生组件构建](backend/native/README.md#构建)。

### 1. 创建数据库

```sql
CREATE DATABASE photolib
  CHARACTER SET utf8mb4
  COLLATE utf8mb4_0900_ai_ci;
```

数据库结构由 Flyway 在后端启动时自动创建和升级。

### 2. 配置并启动后端

先复制示例配置：

```powershell
Copy-Item backend\.env.example backend\.env
```

编辑 `backend/.env`，至少设置数据库连接、管理员初始密码和本地存储签名密钥，并为本地开发增加：

```properties
SPRING_PROFILES_ACTIVE=local
DB_URL=jdbc:mysql://localhost:3306/photolib?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true&useSSL=false
DB_USERNAME=root
DB_PASSWORD=your_mysql_password
ADMIN_INITIAL_PASSWORD=replace_with_a_strong_password
LOCAL_STORAGE_SIGNING_SECRET=replace_with_a_random_secret
```

启动后端：

```powershell
cd backend
.\mvnw.cmd spring-boot:run
```

Linux 使用 `./mvnw spring-boot:run`。服务地址为 `http://localhost:8080/api/v1`，健康检查地址为 `http://localhost:8080/api/v1/actuator/health`。

> 首次登录后必须修改初始密码。不要在生产环境使用默认密码、默认签名密钥或 `local` Profile。

### 3. 启动前端

在项目根目录执行：

```bash
npm ci
npm run dev
```

访问 `http://localhost:5173`。Vite 会将 `/api` 请求代理至本地后端；前后端分离部署时可通过 `VITE_API_BASE_URL` 指定 API 地址。

## 构建与部署

### 构建 Fat JAR

在开发机完成生产构建：

```powershell
cd backend
.\mvnw.cmd clean package
```

Linux 使用 `./mvnw clean package`。Maven 会自动安装隔离的 Node.js/npm、构建 React 前端、编译 Windows/Linux x86-64 原生图片组件，并生成：

```text
backend/target/photolib-backend-0.1.0-SNAPSHOT.jar
```

该 JAR 已包含后端、React 前端、分析 Worker、wasm-vips 加载器和全部 4 个 WASM 模块，以及两套服务端原生图片组件。在配置好数据库、存储和应用环境变量后，运行 `java -jar photolib-backend-0.1.0-SNAPSHOT.jar` 即可同时提供网页和 API。部署服务器不需要 Node.js、Maven、Rust、Zig、WASM CDN 或独立的前端服务。除 Java 21 外，Linux 仍须提供上文列出的 glibc、`libstdc++` 与 `libgcc_s` 运行库。

### 图片详情的分析与部署验证

- 进入静态图片详情页时，预览、主色和图表共享同一份图片。浏览器将其解码为 sRGB，以最长边 960 像素为上限采样，不放大小图，跳过完全透明的像素。曝光支持线性和对数坐标、RGB 叠加和分通道显示。示波器提供亮度波形、RGB Parade 和矢量图。
- 查看 Lab、质量页或发起成品复核时，Worker 按需加载核心 `vips.wasm` 做 Lab 转换和 Sobel 边缘检测。HEIF、JXL 和 resvg 模块一同打包，分析已解码的图片时无需请求它们。加载器、模块、许可证和版本信息放在同一个按内容哈希命名的 `/assets/vips-…/` 目录里。
- 打开「质量 → 对焦检查」。绿框标出相机记录的位置，黄虚框标出推测合焦区。「对焦对照」统计落在黄虚框内的相机点中心。对焦后重新构图、拍摄对象移动、锐化和高反差纹理都会影响重合情况，请放大检查主体细节。「清晰度热力图」的暖色代表该图中细节较突出的区域。
- 支持佳能 EOS / PowerShot 的部分 AFInfo、索尼 FocusLocation、尼康带坐标的部分 AFInfo2 和富士 FocusPixel。机身记录可能只有选中位置，只有明确的合焦记录才标为合焦。缺少可用坐标时仍可分析画面。纹理不足或没有突出区域时省略推测框。
- 有下载权限时可以点击「成品复核」，沿用成品下载授权和审计，在本地逐行分块复核曝光、质量数值、推测合焦区及热力图。支持最多 4800 万像素、最长边 16384 像素的静态成品。复核后放大可查看成品，同一张图切换复核结果时复用已下载文件。主色、取色、示波器、对焦峰值等画面辅助仍取自预览。
- 上传时保存可展示的拍摄参数和成品信息。旧图在首次访问时按需读取，已删除的原图、上传前已转码或已清除的 EXIF 可能无法恢复。GIF 和 APNG 动图显示帧数、单轮时长和平均帧率，保留播放控制，不用首帧代表整段动图的曝光。
- 验证单 JAR 部署时，在 HTTPS 或 localhost 下打开图片详情，选择「色彩 → Lab」。支持跨源隔离的浏览器应显示 `libvips · WASM`，网络面板中 `vips.wasm` 来自当前站点且类型为 `application/wasm`。浏览器缺少共享内存、普通 HTTP 或模块加载失败时，会自动使用 JavaScript 计算。

### GitHub Actions 自动打包

`.github/workflows/build.yml` 在推送 `master`、推送 `v*` tag、提交 PR 或手动触发（workflow_dispatch）时运行：

- **前端检查**：`npm ci` + `npm run lint` + `npm run build`，再切到 Node 22 跑 `npm test`（前端单测用 `--experimental-strip-types` 直接执行 `.ts`，Node 20 不支持该开关）。
- **打包 JAR**：安装 JDK 21 与原生工具链（Rust stable、Zig、Ninja、NASM，CMake 由 runner 自带），执行 `./mvnw clean verify -Dphotolib.it.target=jar`。该命令同时跑后端测试（H2 内存库，不连 MySQL/OSS）、构建 React 前端并编译 Windows/Linux 两套原生图片组件，打包后再用 `java -jar` 启动 JAR 跑[行为测试](#原生镜像测试)（连 job 里的 MySQL 8 服务容器）；随后校验 JAR 内确实含有前端资源和两套原生库，最后把 JAR、Surefire / Failsafe 报告作为 workflow artifact 上传。
- **验证 Windows 图片库** 在 Windows runner 上加载打包 JAR 中的 libvips 和 PhotoLib DLL，使用竖版 DNG 验证显影、方向和 JPEG 重编码。
- **构建原生二进制**：用 GraalVM 25 在宿主机完成前端、原生图片库与 Spring AOT，再在 AlmaLinux 8（glibc 2.28）容器内链接 `photolib` 可执行文件，校验伴随动态库与 glibc 版本后，在宿主机上启动这个可执行文件、跑与 JAR **完全相同**的行为测试，通过后才上传原生发布包。
- **发布 Release**：只在推送 `v*` tag 时执行，且要等前端、JAR、Windows 图片库和原生二进制检查全部通过。
  它直接取上一步的 workflow artifact（不重新构建），把附件按 tag 改名为 `photolib-backend-<tag>.jar` 后，
  用 `gh release create --generate-notes` 发布。带连字符的 tag（如 `v1.2.0-rc.1`）按预发布处理。

### 原生镜像测试

原生镜像（GraalVM Native Image）有两层测试，CI 与本地 `mvnw` 跑的是同一套：

- **构建配置单测**（`mvnw test` 的一部分，CI 的「打包 JAR」任务里执行）：
  `NativeRuntimeHintsTests` 守住实机验证过的具体运行时提示；`NativeImageBuildConfigurationTests` 按产物全量扫描 `target/classes`——
  每个 Flyway 迁移、邮件模板、前端静态文件都被资源提示覆盖，每个项目类型的数组类型都已注册（Jackson 序列化不可变列表需要），
  JNA 结构体 / 接口可反射与代理，所有 `RuntimeHintsRegistrar` 都被 `@ImportRuntimeHints` 引用，没有 Bean 使用会被 Spring AOT
  在构建期固化的 `@ConditionalOnProperty` / `@ConditionalOnExpression` / `@Profile`，当前平台的原生图片库已打包且只打包本平台的，
  以及 `pom.xml` 的 native profile 仍带着运行时依赖的 `buildArgs`。
- **行为测试**（`backend/src/test/java/cn/photolib/behavior/*BehaviorIT`，由 Failsafe 执行）：把打包好的制品当黑盒进程启动——
  JAR 用 `java -jar`，原生镜像直接运行 `photolib` 可执行文件——给它一个临时的空 MySQL 库（跑完删除）和本地磁盘存储，
  按生产方式（不开 `local` profile）经 HTTP 走一遍：健康检查、运行时决定的 Actuator 暴露、前端页面与静态资源、认证边界与中文错误信息、
  管理员首次改密、账号 / 选题 / 需求状态流转、JPEG/PNG 上传并由原生图片库读尺寸生成预览、工时退回与确认、采用、XLSX 与 ZIP 导出、
  按选题设置公式的工资计算与导出、站内通知、审计日志、管理面板指标。两种制品用同一组断言，JAR 能过而镜像不能过的就是原生镜像的行为差异。

```bash
cd backend
# 对 JAR 跑行为测试（需要一个可建库删库的 MySQL 8，默认 jdbc:mysql://127.0.0.1:3306、root、空密码）
./mvnw verify -Dphotolib.it.target=jar
# 编出原生可执行文件并对它跑同一套行为测试（需要 GraalVM 25；Windows 需在 VS x64 开发者命令行里执行）
./mvnw verify -Pnative -Dphotolib.it.target=native
# 指定 MySQL；也可以用环境变量 PHOTOLIB_IT_DB_URL / PHOTOLIB_IT_DB_USERNAME / PHOTOLIB_IT_DB_PASSWORD
./mvnw verify -Dphotolib.it.target=jar -Dphotolib.it.db.url=jdbc:mysql://127.0.0.1:3307 -Dphotolib.it.db.password=secret
# 已有制品时只跑行为测试（不重新构建）；-Dphotolib.it.artifact=... 可指向任意 JAR / 可执行文件
./mvnw failsafe:integration-test failsafe:verify -Dphotolib.it.target=native
```

其他开关：`-DskipUnitTests=true` 只跑行为测试，`-DskipNativeBuild=true` 复用已编好的原生可执行文件，
`-Dphotolib.it.keepDatabase=true` 测试后保留数据库便于排查。被测进程的日志在 `backend/target/behavior-it/<制品>-<时间>/application.log`，
它的工作目录是空目录，不会读到开发机上的 `backend/.env`；外部服务（OSS、企业微信、SMTP、统一认证）的环境变量也会被清掉。

发布一个版本只需推 tag：

```bash
git tag v1.0.0 && git push origin v1.0.0
```

工作流固定了 Zig 版本与 SHA-256 校验值，升级 Zig 时需同步修改 `ZIG_VERSION` 与 `ZIG_SHA256`；
Node 版本 `BUILD_NODE_VERSION` 应与 `backend/pom.xml` 的 `node.version` 保持一致。
runner 有意保持默认的 UTC 时区：应用的业务时钟写死在 `Asia/Shanghai`，凡是和业务时钟比较的时间都必须用注入的 `Clock` 算，不能用 `LocalDateTime.now()`；CI 跑在 UTC 上正好把这类混用暴露出来。
附件名里的 tag 只是给下载者看的，JAR 内部版本号仍来自 `backend/pom.xml`。

### Linux systemd 示例

建议使用专用用户和 `/opt/photolib` 部署目录，将 JAR 与生产 `.env` 放入该目录，并确保服务账号对图片处理临时目录具有读写权限。

```ini
[Unit]
Description=PhotoLib
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=photolib
Group=photolib
WorkingDirectory=/opt/photolib
ExecStart=/usr/bin/java -jar /opt/photolib/photolib.jar
Restart=on-failure
RestartSec=5
SuccessExitStatus=143

[Install]
WantedBy=multi-user.target
```

加载服务并验证：

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now photolib
sudo systemctl status photolib
curl --fail http://127.0.0.1:8080/api/v1/actuator/health
```

打包后的前端从 `http://服务器地址:8080/` 访问，页面路由形如 `/#/projects`。生产环境应在 HTTPS 反向代理后运行，并只允许反向代理访问应用端口。

前端静态资源的缓存与压缩由应用自己负责（`StaticResourceConfig`），反向代理原样转发即可，不要改写这些响应头：

- `/assets/*`：文件名带内容哈希，返回 `Cache-Control: public, max-age=31536000, immutable`；构建时已生成 `.br` / `.gz`，按浏览器的 `Accept-Encoding` 直接返回（带 `Content-Encoding` 和 `Vary: Accept-Encoding`）。代理上的 gzip 不会对已压缩的响应重复压缩。
- `index.html`（以及 forward 到它的各条前端路由）：`Cache-Control: no-cache` + 按内容计算的 `ETag`，每次打开都回源确认，内容没变只回 304。发版后浏览器因此总能拿到引用新文件名的入口。
- 入口文档和 `/assets/**` 会返回 `Cross-Origin-Opener-Policy: same-origin` 与 `Cross-Origin-Embedder-Policy: credentialless`。反向代理需保留这两个头和 WASM 的 MIME 类型。`credentialless` 兼容图库的跨域签名图片。读取像素的详情页和成品复核仍需 OSS/CDN 允许站点来源的 GET CORS。

## 生产环境配置

敏感配置只能通过环境变量、JAR 工作目录下受限权限的 `.env` 或密钥管理服务注入，不要提交到版本库。

| 环境变量 | 说明 |
| --- | --- |
| `DB_URL`、`DB_USERNAME`、`DB_PASSWORD` | MySQL 连接配置 |
| `ADMIN_INITIAL_PASSWORD` | 首次启动管理员密码，必须使用强随机值 |
| `AUTH_SECURE_COOKIE` | 非 `local`/`test` 环境必须为 `true` |
| `LOGIN_MAX_IDENTIFIER_FAILURES` | 单个账号连续失败多少次后锁定，默认 `5` |
| `LOGIN_MAX_ADDRESS_FAILURES` | 单个客户端地址累计失败多少次后锁定，默认 `40` |
| `LOGIN_FAILURE_WINDOW` | 失败计数窗口，默认 `15m` |
| `LOGIN_LOCK_DURATION` | 锁定时长，默认 `15m` |
| `MFA_ENCRYPTION_KEY` | 两步验证里验证器 App 密钥的加密密钥，Base64 编码的 32 字节随机数（`openssl rand -base64 32`）。不配置就不能绑定验证器 App，也不能打开全站两步验证。**启用后不要更换**：换了之后所有人都要重新绑定；和数据库备份分开保管，但一样要备份 |
| `MFA_WEBAUTHN_RP_ID` | 安全密钥 / 通行密钥绑定的站点域名，例如 `photowarehouse.cn`。生产环境务必配置；留空时按浏览器请求的 Origin 推断，只适合本地开发 |
| `MFA_WEBAUTHN_ORIGINS` | 允许的页面来源，逗号分隔，例如 `https://photowarehouse.cn`；留空时取 `https://<MFA_WEBAUTHN_RP_ID>` |
| `MFA_TRUSTED_DEVICE_TTL` | 登录时"信任此浏览器"的有效期，默认 `30d`，每次凭它登录都顺延 |
| `MFA_STEP_UP_TTL` | 敏感操作验证一次后的信任期，默认 `15m` |
| `STORAGE_MODE` | 本地开发使用 `local`，生产使用 `oss` |
| `OSS_BUCKET`、`OSS_ENDPOINT`、`OSS_PUBLIC_ENDPOINT` | 私有 Bucket、服务端 Endpoint 和浏览器访问 Endpoint |
| `OSS_CDN_DOMAIN` | 可选，阿里云 CDN 加速域名（如 `cdn.example.com` 或 `https://cdn.example.com`），源站挂载在私有 OSS Bucket 上。预览图、大图和常规下载走 CDN；直传（PUT）、数据库备份和性能快照始终直连 OSS |
| `OSS_CDN_AUTH_KEY` | 阿里云 CDN「URL 鉴权 A 方式」主密钥；启用 `OSS_CDN_DOMAIN` 时必填，防止私有 Bucket 匿名暴露 |
| `OSS_CDN_AUTH_TTL` | 与阿里云 CDN 控制台 A 方式「鉴权 URL 有效时长」一致的时长，默认 `30m`（1800 秒，对应控制台默认值），至少 `1s` |
| `OSS_ACCESS_KEY_ID`、`OSS_ACCESS_KEY_SECRET` | 最小权限 RAM 用户凭据 |
| `OSS_CORS_ALLOWED_ORIGINS` | 允许浏览器直传的站点来源；生产环境应显式配置 |
| `OSS_SIGNATURE_WINDOW` | 预签名 GET 的签发时刻取整窗口，默认 `5m`，必须小于下载链接 TTL。同一窗口内同一对象签出的 URL 完全相同，浏览器缓存才能命中；设为 `0` 恢复逐次签名 |
| `PREVIEW_COMPRESSION_RATIO` | 本地磁盘模式的 WebP 预览质量，取值 `(0, 1]`，默认 `0.6` |
| `PREVIEW_BOOTSTRAP_RETRY_DELAY` | 启动三方 profile 核对失败后的后台重试间隔，默认 `30s` |
| `STARTUP_MISSING_OBJECT_CLEANUP_ENABLED` | 每次启动是否清理"成品图已在对象存储中丢失"的图片记录，默认 `true`；设为 `false` 完全关闭 |
| `STARTUP_MISSING_OBJECT_CLEANUP_MAX_RATIO` | 上述清理的缺失占比熔断阈值，默认 `0.2` |
| `STARTUP_MISSING_OBJECT_CLEANUP_MIN_ABSOLUTE` | 低于该绝对张数时不按占比熔断，默认 `20` |
| `MISSING_UPLOAD_SCAN_ENABLED` | 是否定时扫描"停在上传中、但原图在对象存储里确认不存在"的图片记录并软删，默认 `true`。这类记录会一直挡住同一张图重传（查重按 SHA-256）；设为 `false` 只是让它们继续积着，不影响上传本身 |
| `MISSING_UPLOAD_SCAN_DELAY_MS` | 上述扫描的间隔毫秒数，默认 `900000`（15 分钟） |
| `MISSING_UPLOAD_SCAN_INITIAL_DELAY_MS` | 上述扫描在启动那一轮之后、第一次定时之前的等待毫秒数，默认 `300000`（5 分钟） |
| `FAILED_UPLOAD_RETENTION_ENABLED` | 是否定时清理"处理失败、原图却还在对象存储里"的图片记录，默认 `true`。超过保留期没人重试的记录会被软删（写 `audit_log`，可改回 `deleted=0` 恢复），它的原图对象随之删除；设为 `false` 则这些记录一直留在图库里显示"处理失败" |
| `FAILED_UPLOAD_RETENTION_DAYS` | 上述记录的保留天数，默认 `7`，至少为 `1` |
| `FAILED_UPLOAD_RETENTION_DELAY_MS` | 上述清理的间隔毫秒数，默认 `3600000`（1 小时） |
| `FAILED_UPLOAD_RETENTION_INITIAL_DELAY_MS` | 上述清理在启动后第一次运行前的等待毫秒数，默认 `600000`（10 分钟） |
| `STALLED_PROCESSING_RECOVERY_ENABLED` | 是否接手"停在处理中、本进程却没有任务在处理"的图片（JVM 重启、执行器拒收、处理中出现 Error），默认 `true`。启动时跑一次，之后定时跑 |
| `STALLED_PROCESSING_STALE_AFTER_MINUTES` | `updated_at` 早于多少分钟才算卡住，默认 `15`。本进程排队中的图片无论等多久都不会被接手，这个阈值只是第二道保护 |
| `STALLED_PROCESSING_MAX_RESUBMITS` | 每张图最多自动重新提交几次，默认 `1`，设 `0` 表示直接标为处理失败。次数落库（`photo.processing_recoveries`），防止一张会让进程崩溃的图片使服务每次重启都再崩一次；上传者重新提交时清零 |
| `STALLED_PROCESSING_DELAY_MS` / `STALLED_PROCESSING_INITIAL_DELAY_MS` | 上述任务的间隔与首次等待毫秒数，默认都是 `300000`（5 分钟） |
| `PHOTO_PROCESSING_THREADS` | 原生图片处理线程数，取值 1～32，默认 1 |
| `PHOTO_PROCESSING_TEMPORARY_DIRECTORY` | ZIP 解压与图片处理临时目录 |
| `WECOM_CORP_ID` | 企业微信企业 ID（管理后台「我的企业」页底部） |
| `WECOM_AGENT_ID` | 自建应用的 AgentId（应用详情页） |
| `WECOM_SECRET` | 自建应用的 Secret，用于换取 `access_token`；不要提交到仓库 |
| `WECOM_SITE_BASE_URL` | 通知里跳转链接的站点地址（不含路径），留空则消息只有正文。不写协议头时按 `https` 补全 |
| `WECOM_MESSAGE_TYPE` | `markdown`（默认）或 `text`。markdown 只有企业微信客户端支持，见下 |
| `WECOM_TOKEN_REFRESH_AHEAD` | `access_token` 的提前续期量，默认 `5m` |
| `WECOM_CONNECT_TIMEOUT`、`WECOM_READ_TIMEOUT` | 调用企业微信接口的超时，默认 `5s` / `10s` |
| `DIRECTMAIL_*` | DirectMail 地域、发信地址和访问凭据；V38 起仅用于重试历史邮件投递记录 |
| `DATABASE_BACKUP_ENABLED` | 是否每天凌晨 0 点自动备份数据库，默认 `true` |
| `DATABASE_BACKUP_CRON` | 自动备份的 Spring 6 段 Cron，默认 `0 0 0 * * *`（Asia/Shanghai） |
| `DATABASE_BACKUP_RETENTION` | 备份文件保留时长，默认 `30d` |
| `DATABASE_BACKUP_MINIMUM_RETAINED` | 无论保留期都至少保留的成功备份份数，默认 `7` |
| `DATABASE_BACKUP_MAX_UPLOAD_BYTES` | 管理员导入备份文件的压缩后体积上限，默认 `512MB` |
| `DATABASE_BACKUP_MAX_DECOMPRESSED_BYTES` | 导入文件解压后的体积上限，默认 `2GB`，用于挡住压缩炸弹 |

### 登录防护与审计

`/api/v1/auth/login` 是匿名接口，应用内做了两层：

- **失败计数与锁定**（`login_attempt` 表，V31）。按账号和按客户端地址分别计数：账号维度防止某个账号被逐个试密码，地址维度防止同一客户端拿一个弱口令扫一批账号——后者永远不会触发账号维度的阈值。登录成功只清除账号计数，地址计数继续生效，避免刚好猜中一次就把整轮扫描的记录抹掉。计数落在数据库而不是内存里：进程内计数每次发布都会清零，也不在多实例之间共享，而那正是爆破需要的窗口。
- **失败登录进审计**。`/api/v1/auth/login` 不再被审计拦截器排除，成功和失败都会写 `audit_log`（失败时 `operator_id` 为空、`status` 为 401），并在 `detail_json` 里记录被尝试的账号标识，**不记录密码或任何请求体**。`/api/v1/auth/refresh` 仍然排除——它按会话定时触发，记录它只会淹没日志。

锁定期间的返回信息对"账号不存在"和"密码错误"一视同仁，不透露剩余时间，避免变成账号是否存在的探测口。

这两层同样是纵深防护，**不替代网关限流**：应用只能看到已经到达它的请求。同时注意登录审计会增加 `audit_log` 的写入量，请一并纳入该表的保留与清理策略。

### 两步验证

管理员在「管理员面板 → 两步验证」打开全站开关后生效，关着的时候整套机制不起作用，已绑定的设备会保留。

- **按权限组决定**：「权限管理」里每个权限组可设为不使用 / 建议启用 / 强制启用。系统管理员组固定强制；勾选了「删除、归档和恢复图库图片」「管理需求图片」「新建、编辑、发布和删除选题」「删除需求」中任何一项的权限组也固定强制——这些权限能打开要求验证的删除操作，不强制的话删除就完全不用验证。内置的部长组和校区负责人组默认都持有其中的权限，升级后即为强制。打开全站开关前，操作的管理员必须先在头像菜单的「两步验证」里绑好自己的设备；打开时还要再输一次登录密码、并用设备确认一次。
- **验证方式**：任意验证器 App（Microsoft Authenticator、Google Authenticator 等，扫码绑定，标准 TOTP），或安全密钥 / 通行密钥（浏览器自带的"插入 USB 密钥 / 用手机扫码"窗口，需要 HTTPS 域名）。不需要接入任何第三方平台，也没有短信或邮件费用。
- **什么时候要验证**：已绑定的成员在没有信任过的浏览器上登录；删除图库图片、删除选题、删除需求；进入管理员面板；批准 MCP 客户端配对。敏感操作验证一次后 15 分钟内不再询问。登录时可以勾选"信任此浏览器"，30 天内在这台浏览器登录不再验证，30 天没有登录自动失效。
- **开启前已登录的会话**：两步验证对某个账号生效后（全站开关打开、所在组改为建议 / 强制、或本人在别的浏览器绑定了设备），这个账号此前签发、没通过第二步的会话会被登出，登录页提示"账号已启用两步验证，请重新登录"。在其中完成绑定或验证的那个会话不受影响。
- **安全提醒**：添加或删除验证设备、以及有人输对密码却连续输错验证码被锁定时，本人会收到站内信（绑定了企业微信的同时收到企业微信消息）。
- **强制组没绑定**：登录后只能进入绑定页，连首次改密都排在绑定之后。建议组没绑定：每次登录后看到一次建议页，可以跳过。
- **丢了手机**：请联系管理员重置密码。重置密码会同时清除该成员的全部验证设备和信任的浏览器，他重新登录后按所在权限组的要求重新绑定。唯一的管理员自己丢了设备时，需要在服务器上直接改库：`UPDATE mfa_setting SET enabled = FALSE WHERE id = 1;`（临时关闭全站开关），登录后重新绑定再打开。
- 验证码输错沿用登录失败的阈值与锁定时长（`LOGIN_MAX_IDENTIFIER_FAILURES` 等），按账号单独计数，重新输入密码不会清零。登录第二步和登录后的再验证分开计数：别人在登录页故意输错，锁不住本人已登录会话里的操作。

### 数据库备份与回滚

每天凌晨 0 点（Asia/Shanghai）自动把整库业务数据备份到对象存储（生产为 OSS，本地为磁盘），对象放在 `backups/{年}/{月}/` 前缀下。系统管理员可在「管理员面板 → 数据备份」手动发起备份、下载备份文件，或把数据库回滚到某个备份。该能力只对系统管理员开放，**没有对应的权限码**，因此不会出现在权限面板，也无法授予自定义权限组。

- 备份是**逻辑备份**：纯 JDBC 导出，不依赖服务器上安装 `mysqldump`；内容是 gzip 压缩的 JSON Lines，只含数据不含表结构。表结构仍由 Flyway 负责，因此**只能回滚到与当前数据库结构版本一致的备份**，跨迁移版本的备份在界面上不可回滚。
- `flyway_schema_history`、`database_backup`、`database_restore` 三张表既不导出也不回滚：前者由 Flyway 维护，后两者若被回滚会把"为这次回滚刚生成的兜底备份"一起抹掉。
- 回滚前会自动生成一份 `PRE_RESTORE` 兜底备份，误操作后可以用它再退回来；备份文件的大小与 SHA-256 校验不通过时直接中止，不会改动数据。
- 回滚在单个事务里完成：先清空备份清单中的每张表再逐表写回，中途失败整体回滚，不会留下"删了一半"的库。执行期间会话级外键校验被临时关闭，结束后必定恢复。
- 回滚只替换数据库，不会删除对象存储里的图片文件；但数据库中已不存在的图片记录将无法访问，且回滚后所有登录会话可能失效。
- 备份与回滚同一时刻只允许一个在跑。并发控制依赖进程内互斥锁与库内"是否已有任务在执行"的检查，**当前假设单实例部署**；若要多实例部署，必须先改成数据库层的抢占锁。
- 超过 `DATABASE_BACKUP_RETENTION` 的备份对象会在下一次备份后自动删除，记录保留并标记为 `EXPIRED`；无论保留期如何，最近 `DATABASE_BACKUP_MINIMUM_RETAINED` 份成功备份不会被清理。
- 备份失败会写入管理员告警 `DATABASE_BACKUP_FAILED`，回滚失败写入 `DATABASE_RESTORE_FAILED`。

**导入外部备份文件**：管理员可以把下载下来的备份文件重新上传（「导入备份文件」），校验通过后它会成为一条 `UPLOADED` 备份记录，再按普通备份回滚。导入与回滚刻意分成两步——上传和"用它覆盖整库"是两个决定。文件必须**完整**通过下列校验才会入库，任何一条不过就直接拒绝、不留记录：

- 体积不超过 `DATABASE_BACKUP_MAX_UPLOAD_BYTES`，且解压后不超过 `DATABASE_BACKUP_MAX_DECOMPRESSED_BYTES`。
- 以 gzip 魔数开头，且是完整的 gzip 归档（截断或被改写的文件会在 CRC/长度校验时暴露）。
- 清单行的格式名与格式版本可识别，声明的表非空，且不含 `flyway_schema_history`、`database_backup`、`database_restore`。
- 结构版本与迁移条数与当前库一致。
- 清单里的每张表都存在于当前库，且在文件中**恰好出现一次**。
- 每张表的字段集合与当前表结构完全一致（不缺字段、不含多余字段），字段类型属于同一兼容族（BOOLEAN/TINYINT 这类等价表示视为相同，JSON 之类的 OTHER 类型按通配处理）。
- 每行的字段数量与表头一致，取值只能是 null、字符串、数字、布尔或 `{"b64":"..."}`；表尾声明的行数必须与实际行数相符。

导入时会记录文件的 SHA-256，之后回滚仍会重新校验对象的大小与摘要，因此"导入后对象被改动"同样会在改数据之前被拦下。

### 企业微信通知接入

通知外发走**企业微信自建应用**。站内信对所有成员照常落库，绑定了企业微信的成员额外收到一条应用消息。

**1. 建自建应用，拿三个值**

1. 用管理员账号登录 <https://work.weixin.qq.com/> → 「应用管理」→「应用」→「自建」→「创建应用」，选可见范围（**没在可见范围里的成员收不到消息**，接口会返回 `invaliduser`）。
2. 在应用详情页拿到 `AgentId` 和 `Secret`（Secret 只在创建时和「查看」时展示一次，需管理员在企业微信客户端确认）。
3. 在「我的企业」页面底部拿到 `企业ID`（corpid）。

对应 `WECOM_CORP_ID`、`WECOM_AGENT_ID`、`WECOM_SECRET`。

**2. 配好可信 IP**

应用详情页的「企业可信IP」要填服务器公网出口 IP，否则调接口会返回 `errcode 60020`。

**3. access_token 怎么来**

用 corpid + 应用 secret 调 `gettoken`，本项目由 `WeComAccessTokenProvider` 自动完成，**不需要手工申请或填写 token**：

```bash
curl "https://qyapi.weixin.qq.com/cgi-bin/gettoken?corpid=<企业ID>&corpsecret=<应用Secret>"
```

返回 `{"errcode":0,"access_token":"...","expires_in":7200}`。要点：

- token 按「应用」隔离，用哪个应用的 secret 换出来的 token 就只能操作哪个应用。
- 有效期 7200 秒，且**必须缓存**：`gettoken` 有频率限制，重复签发还会作废旧 token。本项目在进程内缓存并提前 `WECOM_TOKEN_REFRESH_AHEAD`（默认 5 分钟）续期，并发下一次过期最多只打一次 `gettoken`。
- 服务端返回 `40014 / 42001 / 41001` 时视为 token 失效，作废缓存并用新 token 重试一次；其它错误码直接落到投递记录的 `last_error` 里，重试只会放大限频。
- 上面那条 curl 只用于验证凭据是否正确。**不要**把换出来的 token 写进配置——它两小时就过期，而且会被应用自己的续期挤掉。

**4. 绑定成员**

在后台「成员管理」里给每个人填「企业微信 UserID」（企业微信管理后台「通讯录」中该成员的账号，不是姓名也不是手机号）。没绑定的成员只收站内信，不产生投递记录。

**5. 消息格式**

默认发 `markdown` 消息：标题、加粗、引用、链接都能正常渲染，读起来接近站内信。两条限制值得知道：

- **markdown 消息只有企业微信客户端能看。** 在微信里通过「企业微信消息」插件收消息的成员会看到"当前版本不支持该消息类型"。有这种成员就把 `WECOM_MESSAGE_TYPE` 设成 `text` 全局退回纯文本。
- **企业微信 markdown 不支持图片。** 管理消息正文里的消息图片会显示成 `[图片]` 占位，收件人点消息末尾的「查看详情」回站内看完整内容。

正文超过 2048 字节会被截断，但标题和末尾的链接一定保留 —— 内容越长越需要那个链接。

`app_user.email` 是登录凭据，也是清算单和上传链接工时邮件的收件地址。除这两类 SMTP 邮件外，现有站内通知的外发仍走企业微信；DirectMail 配置仅用于重试 V38 之前遗留的邮件记录。

### 我的工时

在「工作空间 → 我的工时」查看统一认证中心登记的学号下的工时。站内填报、他人代填、开放项目和外部上传链接的申报都按工作人员学号匹配。你为别人填报的工时归入对方的学号，创建上传链接也不会把访客的工时算在你名下。

查询本人记录无需上传或申报权限。尚未分配工作台权限的成员登记学号后，可从登录后的权限提示页进入「我的工时」。未登记学号或无法核对时，页面提示暂不可用，补录后可重新检查。

可按申报时间、工作日期、选题、关键词和当前状态筛选。展开「详情」可以核对历次提交、退回、批准的时间、申报时长和退回原因。列表显示最近一次申报时间，旧记录中的近似时间标有「约」。

有工时审核权限的成员还可切换到「我审核的」，按审核时间查找「我批准过」或「我退回过」的工时。例如，你退回一条工时，重交后另一位审核人批准了它，这条记录仍可在「我退回过」中找到，当前状态为「已确认」。各状态的条数和时长按全部匹配记录汇总，同一条工时只计算一次。

### 工资计算

统计面板「工资计算」页签（管理员和部长，权限 `SALARY_CALCULATE`）：选好选题结束时间、写好工资公式，点「开始计算」，按选题结算——范围内结束的每个选题里，每位有工时或被引记录的成员按公式算一次。默认公式是 `max(工时 * 20, 被引张数 * 10)`；公式里可以用拍摄时长、修图时长、工时、被引张数、上传张数、工时条数、待审核时长 / 条数等字段，`+ - * /`、比较，以及 max、min、round、floor、ceil、abs、if 等函数（编辑框下方点一下就能插入，边写边检查并用示例值试算）。结果存成一份快照（之后再审核工时不影响它），可以在页面里按选题或按成员查看明细，也可以导出 XLSX（第一张汇总，之后每个选题一张 sheet）。接口见 API.md §12.7。

### 清算单（站内信 / 邮件 SMTP / PDF）

统计面板「成员核算」页的「发送清算单」：部长和管理员按筛选器挑出收件人，每人收到一份只含本人记录的清算单（参与的选题，分「已结束」「未结束」两组，标出每个选题里的图是本人上传、通过上传链接上传、他人代传 / 直接传到选题，还是后来从图库或其他选题添加进选题的；工时的每次申报时间、退回原因、审核记录；被引明细，图片可点开详情页）。工时和被引按所属选题的结束时间清算：只计入在清算时间内结束的选题，选题没结束的记录不出现。发送方式可以单选站内信或邮件，也可以两种都发；站内信收件人在消息中心点开即可查看，并能下载 PDF。发送人也可以在弹窗里把选中的人导出成 PDF（多人时打包成 ZIP）。管理员可以在「管理员面板 → 邮件模板」里改主题和 HTML 正文（站内信、邮件和 PDF 共用），实时预览、发测试邮件给自己，或恢复内置模板。

PDF 在浏览器里生成（按 A4 分页截图，正文里的链接保留为可点链接），服务器不需要安装中文字体；文字因此不能选中复制。

只发站内信不需要下面的配置。推荐使用独立的统一邮件服务 [PhotolibMail](https://github.com/tobby888/PhotolibMail) 托管发信服务商与全生态邮件模板（在 `backend/.env` 中配置以下三项即可自动接管全部发信与模板读取，后台「邮件模板」页将自动切换为托管入口）：

| 变量 | 说明 |
|---|---|
| `MAIL_SERVICE_URL` | PhotolibMail 内网基地址，同机部署推荐 `http://127.0.0.1:8092` |
| `MAIL_SERVICE_PUBLIC_URL` | PhotolibMail 控制台对外 HTTPS 地址（如 `https://mail.example.com`），供后台跳转 |
| `MAIL_SERVICE_TOKEN` | 在 PhotolibMail 控制台「接入应用」为 PhotoLib 签发的 API Token |

若未启用 PhotolibMail，也可在 `backend/.env` 中直接配置本地 SMTP：

| 变量 | 说明 |
|---|---|
| `SMTP_HOST` | SMTP 服务器，例如 `smtp.qq.com`、`smtp.163.com`、`smtp.exmail.qq.com` |
| `SMTP_PORT` | 465（SSL）或 587（STARTTLS），默认 465 |
| `SMTP_USERNAME` | 发信邮箱地址，同时作为发件人 |
| `SMTP_PASSWORD` | 邮箱密码；QQ / 163 / 腾讯企业邮等要填邮箱后台生成的**授权码** |
| `SMTP_SSL` / `SMTP_STARTTLS` | 465 端口用 `SMTP_SSL=true`；587 端口用 `SMTP_SSL=false`、`SMTP_STARTTLS=true` |
| `SMTP_FROM_NAME` | 发件人显示名，留空用面板品牌名称 |
| `SMTP_CONCURRENCY` / `SMTP_SEND_INTERVAL` | 同时发信的连接数（默认 2，最大 8）与每个连接两封之间的间隔（默认 1s），按服务商的频率限制调整 |
| `SMTP_SITE_BASE_URL` | 邮件里「登录查看」按钮和图片 / 选题链接用的站点地址，留空沿用 `WECOM_SITE_BASE_URL`；都没有时邮件里不带链接 |

`SMTP_HOST`、`SMTP_USERNAME`、`SMTP_PASSWORD` 缺一项时界面上只能选站内信，接口也会拒绝发邮件，不会排队后全部失败。改完 `.env` 需重启服务。SMTP 服务器的可用性不计入 `/actuator/health`。

收件人是系统账号，发邮件的要在「账号管理」里填好邮箱（两种都发时没邮箱的人只收站内信）；工时、被引和参与的选题按**账号姓名**匹配（工时的成员姓名、被引和图片的拍摄者姓名），同名的两个账号无法区分，界面上会标出并禁止发送。

### 上传链接工时通知与邮件模板

- 通过上传链接申报工时后，系统在申报事务提交后发送申报回执；工时通过审核后，再发送一封通过通知。回执默认包含选题、拍摄和修图时长、申报事由、服务端记录的 IP 和浏览器 `User-Agent`，并提示非本人申报时及时联系部长。登录后直接申报的工时不发这两类邮件。
- 收件人必须是申报姓名唯一匹配的启用账号，且已绑定邮箱。无匹配、存在重名或未绑定邮箱时不发，不会转发给链接创建人。邮件复用上述 SMTP 配置，异步按次发送；未配置或发送失败不影响申报和审核，不会加入清算单的投递队列或自动重试。
- 「管理员面板 → 邮件模板 → 公共模板」编辑统一版式，品牌名称和 Logo 取自品牌设置；「邮件内容」分别编辑工时申报、工时通过和清算单的主题与正文。两个子面板都支持预览、发送测试邮件给自己和恢复默认值。
- 已经保存的独立完整清算单 HTML 保持原样，不套入新版式。要改为使用公共版式，可将其改成正文片段，或恢复内置清算单内容。

### 阿里云 OSS 检查清单

- 使用私有 Bucket 和专用 RAM 用户，不使用主账号 AccessKey。
- RAM 用户需要目标 Bucket 对象的 `PutObject`、`GetObject`、`DeleteObject` 权限；当前巡检按数据库中的精确 key 执行 HEAD，不需要 `ListObjects`。HEAD/GetObjectMeta 读取对象元数据使用 `oss:GetObject`（指定版本时才是 `oss:GetObjectVersion`）。若允许应用自动检查/补充 Bucket 与 CORS，还需相应的 Bucket/CORS 读取或写入权限。生产也可由基础设施预先配置 Bucket/CORS，并让应用只做对象操作。
- `OSS_ENDPOINT` 可使用后端同地域内网 Endpoint；`OSS_PUBLIC_ENDPOINT` 必须是浏览器可访问的公网 Endpoint，既可填阿里云官方地域地址（如 `https://oss-cn-hangzhou.aliyuncs.com`），也可填直接绑定在目标 Bucket 上的自定义 CNAME 域名（如 `https://oss.example.com`，需在 OSS 控制台完成域名绑定并托管 HTTPS 证书；若域名挂载了 CDN 请改填 `OSS_CDN_DOMAIN`）。
- 使用官方地域 Endpoint 时只填写地域地址，不包含 Bucket 名称，并确保 Bucket 与 Endpoint 属于同一地域。
- CORS 至少允许站点来源发起 `PUT`、`GET`、`HEAD`，并允许上传所需请求头。
- 浏览器上传的 `Content-Type` 必须与后端生成预签名 URL 时返回的值完全一致。

### 阿里云 CDN 加速配置（可选）

当在私有 OSS Bucket 前挂载阿里云 CDN 时，预览图、选片大图、动图及常规文件下载将通过 CDN 分发；**浏览器直传（PUT）、服务端读写、数据库备份下载和性能快照下载始终直连 OSS，不经过 CDN**。

1. **环境变量**：
   - `OSS_CDN_DOMAIN`：CDN 加速域名，如 `cdn.photowarehouse.cn` 或 `https://cdn.photowarehouse.cn`（不带路径和查询串）。
   - `OSS_CDN_AUTH_KEY`：阿里云 CDN「URL 鉴权 A 方式」主密钥（启用 CDN 时必填）。
   - `OSS_CDN_AUTH_TTL`：与 CDN 控制台「鉴权 URL 有效时长」保持一致（默认 `30m`，即控制台默认值 `1800` 秒）。
2. **阿里云 CDN 控制台必配项**：
   - **源站配置**：源站选择对应私有 OSS Bucket 域名（回源 Host 保持为该 Bucket 域名），建议开启 HTTPS 回源。
   - **回源配置 → 阿里云 OSS 私有 Bucket 回源**：开启并选择同账号授权（CDN 自动代签回源，应用下发的是 CDN A 方式鉴权链接，不会触发 OSS 双重签名冲突）。
   - **访问控制 → URL 鉴权**：开启 **A 方式**，填入与 `OSS_CDN_AUTH_KEY` 一致的主密钥；有效时长与 `OSS_CDN_AUTH_TTL` 保持一致（默认 1800 秒）。**切勿在未开启 URL 鉴权的情况下开启私有 Bucket 回源**，否则整个私有 Bucket 将对外匿名可读。
   - **回源配置 → 重写回源参数（或性能优化 → 过滤参数）**：开启忽略参数以提升缓存命中率的同时，**保留参数 `response-content-disposition`**（并勾选保留回源参数），确保单张/文件下载时的中文文件名生效。`auth_key` 由 CDN 边缘鉴权后自动剥离，不影响边缘缓存命中。
   - **缓存配置 → HTTP 响应头**：添加 `Access-Control-Allow-Origin`（设为站点来源如 `https://photowarehouse.cn`，不要漏配）和 `Access-Control-Allow-Methods: GET, HEAD`。图片详情页的直方图会以 CORS 模式请求预览图，若 CDN 边缘缓存了无 CORS 头的响应，详情页直方图会跨域失败。
   - **缓存配置 → 缓存过期时间**：建议对 `/thumbnails/` 目录配置较长缓存（如 30 天，缩略图对象 key 含代际和随机 UUID 不可变），`/photos/` 可按需配置 7～30 天；同时可按需通过 HTTP 响应头为 `/thumbnails/` 下发 `Cache-Control: private, max-age=600`（不超过 `download-url-ttl - signature-window`）以控制浏览器本地缓存。
   - **HTTPS 配置**：为 CDN 加速域名配置 SSL 证书并开启强制 HTTPS 跳转。

OSS 模式使用图片处理持久化生成 AVIF 预览。缩放边界为长边 1600、短边 1200，保持比例，较小的图保留现有尺寸。原对象和转存对象使用同一个私有 Bucket。继续使用 `OSS_ACCESS_KEY_ID` 和 `OSS_ACCESS_KEY_SECRET`。Bucket 所在地域需支持 AVIF，RAM 权限需包含 `oss:PostProcessTask`、目标 Bucket 的 `oss:PutBucket` 和目标对象的 `oss:PutObject`。GIF 首帧转换仍会将 PNG 暂存到 `temporary/avif-previews/`，该前缀需要读写和删除权限。可给此临时前缀设置生命周期，回收实例异常中止时留下的对象。管理后台会显示凭据异常和 AVIF 转存权限告警。

单图上传和裁切在服务端写好成品后，直接用成品对象异步生成 AVIF，省去重复上传一份临时源文件。单图的原片 PUT 签名可能仍有效，不能直接拿该对象转存。ZIP 内的单张原片仅由服务端写入，可在压缩期间并行转存，原片超限或不适用时再尝试成品。照片发布无需等待预览。AVIF 对象通过 HEAD 核验后，按当前成品对象和预览 profile 挂接。预览待生成、失败或不适用时，允许访问成品的页面可回退到成品。浏览器通过普通签名 GET 读取持久化对象。

切换到 OSS AVIF profile 时，启动核对将已有预览迁移到新代际，再原子切换照片引用和数据库 profile。转存对象用专用前缀、MIME 和大小识别，暂存检查点另外校验内容 SHA-256。存储故障保留现有预览引用，启动核对会在独立执行器中重试。磁盘模式继续用原有本地 WebP 预览和 `PREVIEW_COMPRESSION_RATIO`。如需用测试 Bucket 验证真实转存，在 `backend/.env` 中配置其凭据并同时设置 `OSS_INTEGRATION_TEST=true` 和 `OSS_AVIF_INTEGRATION_TEST=true`。

运行期巡检不会因为对象大小碰巧一致而跳过 HEAD。明确确认对象缺失或 profile 不匹配时，才会在照片 version/key/size 与数据库 profile 都未变化的前提下 CAS 清空引用并提交修复；权限、网络或服务端 HEAD 异常会记录错误、写入管理员告警并保留旧引用。CAS 清空后的旧预览对象不承诺自动删除，需要由独立的孤儿对象维护流程处理。启动重建、巡检和定向修复共用进程内互斥维护锁；跨实例的新上传由 profile 行 CAS 保护，滚动切换还会核对 eligible 照片集合。V23 会把无法确定历史编码器的已有数据标为 `legacy/unknown`，因此升级后的首次后台核对会执行一次安全重建；V24 会逐图持久化暂存检查点，所有检查点（包括本轮刚生成的对象）在切换前都必须验证 MIME、大小、SHA-256 和完整 profile 元数据；V25 为清理增加可恢复 claim，并在原子切换中用行锁核对未被其他实例认领的精确检查点，防止复验后的对象被另一实例删除。调整压缩倍率或部署 V23～V25 前，应确认对象存储权限、磁盘空间和服务器资源充足。

## 相机直传与 RAW 入库

单图、需求交付、开放项目、上传链接、批量文件和 ZIP 均可上传相机 RAW。网页只规范化 MIME 并传输原始字节。主站校验原件后，由 RawLab V165 解包和显影，再按目标体积编码为 JPEG。缩略图和后续预览使用成品，查重仍按原始文件计算。原件按临时对象清理策略回收，摄影师应另存需要长期保留的 RAW。解码器、机型和像素限制见 [原生组件说明](backend/native/README.md)。

独立服务 `photolib_ftp` 使用 PhotolibIdp 登录，接收相机显式 FTPS 上传。主站默认禁用其[专用接口](API.md#24-相机直传)。启用时用 `openssl rand -hex 32` 生成独立密钥，在两端设置相同的 `PHOTOLIB_FTP_TOKEN`。只有受信任的 FTP 服务应能访问此路径。配置主站用户同步及 `PROJECT_OPEN_UPLOAD`，确保摄影师已在 IdP 登记学号，且相应应用有权读取。主站不接收或存储相机密码。Caddy、证书授权、FTP 数据库与防火墙配置见 `photolib_ftp/README.md`。

### 活动连拍与统一图片队列

FTP 消费者向主站申请上传票据，将原件直接 PUT 到 OSS，保存照片编号后调用 `complete`。主站在同一事务中将照片置为 `PROCESSING` 并把编号写入 `photo_processing_queue`。网页、分享链接、开放项目、FTP 和 ZIP 共用这张表。单张互动上传优先，同一优先级按入队顺序领取。原片留在对象存储或 ZIP 工作目录。

主站仍按单实例部署。升级前停止旧进程并备份数据库，保留处理工作目录。Flyway V97 将原有 ZIP 和 FTP 待办合并后移除旧表。回退旧版时须同时恢复匹配的数据库结构和待办。事务提交后、应用启动时和每 30 秒唤醒本地消费者。每个原生处理线程就绪后才取一张，重启前未领取的照片仍在队列中，领取后中断的照片由卡单恢复任务接手。

### 阿里云 ECI 应急处理

默认 `ECI_ENABLED=false`，主站独立处理全部上传。启用后主站每 5 秒统计未领取且仍在处理中的 RAW 和超过成品目标大小的 JPEG。无需压缩的 JPEG、PNG、GIF、编辑、预览重建和招募附件不计入。以下 SQL 按默认目标 10 MiB 核对积压。

```sql
SELECT COUNT(*) FROM photo_processing_queue q JOIN photo p ON p.id = q.photo_id
WHERE p.deleted = 0 AND p.status = 'PROCESSING'
  AND (p.content_type = 'image/x-camera-raw'
       OR (p.content_type = 'image/jpeg' AND p.size > 10485760));
```

| 待领取数 | 动作 | 新建实例规格 | Go 并发数 |
| --- | --- | --- | --- |
| 0～2 | 停止领取，等待在途处理结束后释放 | — | — |
| 3～10 | 维持原状态 | — | — |
| 11～30 | 尚无实例时申请一台 | 2 vCPU / 4 GiB | 1 |
| 31～100 | 尚无实例时申请一台 | 4 vCPU / 8 GiB | 2 |
| 101 及以上 | 尚无实例时申请一台 | 8 vCPU / 16 GiB | 4 |

主站在准备制品和核对云端实例后重新统计积压，按最新数量决定是否申请及规格。主站和 ECI 竞争领取同一队列，本地处理始终继续。主站为每张图片分配 5 分钟租约，流式发送已校验原片。工作进程失败、回传文件无效或租约到期时改由本地处理，迟到或重复回传返回 409。回传结束后，释放实例无需再等本地校验、存储、预览或批次提交。

#### 管理与费用保护

系统管理员在 **管理员面板 → 安全与运维 → ECI 调度** 查看队列、实例、在途任务和异常。暂停会阻止新申请和领取，等在途任务回传后释放。强制释放会核对当前实例 ID，立即撤销授权、将未回传的任务交给本地，并在调度时强制删除实例。两种操作都会保持暂停，重启后仍有效，需手动恢复。

- 连续 5 分钟未收到通过校验的成品，主站回收实例并暂停调度。请检查制品、内网和工作进程后再恢复。工作进程也会在连续 5 分钟没有成功提交时自行退出。单台实例的云端运行上限为 1 小时。
- Flyway V98 增加 `eci_schedule`。创建请求发出前记录 1 小时保护期。若创建结果未知或主站异常退出，保护期内只清理本部署的旧实例，不重复申请。已知实例删除失败后每 30 秒重试，数据库计数或其它实例的查询故障不会阻断重试。
- 停用 ECI 或更改地域、部署标识前，先暂停调度并核对旧实例已经终止。关闭 `ECI_ENABLED` 后主站不会调用云接口。可在阿里云按原地域和 `photolib-eci-deployment` 标签核实。面板展示主站调度状态，实际计费以[阿里云计费规则](https://help.aliyun.com/zh/eci/product-overview/elastic-container-instances/)和账单为准。

#### 上线顺序

1. 在 [Deplyt](https://github.com/tobby888/Deplyt) 配置私有 OSS 写入权限、独立的 `ECI_DEPLOY_TOKEN` 和 HTTPS 反向代理路径 `POST /v1/deploy/photolib-eci`。在 [PhotolibECI](https://github.com/tobby888/PhotolibECI) 配置同名 Actions Secret 及变量 `PHOTOLIB_DEPLOY_URL`。合并 PR 或直接推送到 `main` 时发布一次 Linux amd64 程序及运行库，OSS 对象为 `deplyt/photolib/eci/photolib-eci-linux-amd64.tar.gz`。
2. 通过新版 Deplyt 发布主站 JAR。它会将 JAR 中的 `libvips-cpp.so.8.18.3` 和 `libphotolib-image.so` 分别上传到 `deplyt/photolib/eci/native/<该文件的 SHA-256>/<文件名>`。确认三个私有对象都带有 `x-oss-meta-sha256`。手动安装的 JAR 也应先经 Deplyt 归档，保证库与主站版本一致。
3. 主站、ECI 和制品 Bucket 须在同一地域。主站需能访问 ECI VPC 接入点和 OSS 内网。ECI 需能访问同地域内网镜像、OSS 和主站，无需公网 IP 或入站端口。主站内网端口仅对工作实例的安全组开放，公网反向代理应阻断 `/api/v1/internal/eci/` 及其子路径。主站只接受携带当前实例令牌的内网直连请求。
4. 首次使用 ECI 时完成服务关联角色授权。按 [环境变量模板](backend/.env.example) 填写下表并在 JAR 进程启用 `ECI_ENABLED=true`。无需创建 ACR 仓库、构建镜像或填写镜像地址。

| 变量 | 要求 |
| --- | --- |
| `ECI_REGION_ID`、`ECI_VSWITCH_ID`、`ECI_SECURITY_GROUP_ID` | 目标地域及同一 VPC 内的交换机、安全组 |
| `ECI_DEPLOYMENT_ID` | 每个部署独占，2～64 位小写字母、数字或中间短横线。启动时主站会清理同一 `photolib-eci-deployment` 标签的旧实例 |
| `ECI_MAIN_URL` | 私网 IPv4 的 HTTP 地址，含端口，如 `http://10.0.0.10:8080` |
| `ECI_BUCKET` | Deplyt 写入的私有制品 Bucket |
| `ECI_ACCESS_KEY_ID`、`ECI_ACCESS_KEY_SECRET` | 主站专用 RAM 凭据，授予 `eci:CreateContainerGroup`、`eci:DescribeContainerGroups`、`eci:DeleteContainerGroup` 和制品桶内 `deplyt/photolib/eci/*` 的 `oss:GetObject` |

主站在申请实例前检查三个 OSS 对象的摘要，并用运行中 JAR 的库文件计算对应的对象键。制品缺失或不匹配时继续本地处理，30 秒后重试。实例使用阿里云提供的[内网基础镜像](https://help.aliyun.com/zh/e-hpc/e-hpc-next/use-cases/e-hpc-cromwell-instant-gatk-best-practices) `registry-vpc.<地域>.aliyuncs.com/eci_open/centos:7`。各地域的[公共镜像](https://help.aliyun.com/zh/eci/user-guide/image/)供应可能不同。[CentOS 7 已结束维护](https://www.centos.org/centos-linux-eol/)，仅使用其非特权用户运行下载、校验和解包工具，业务进程使用随包提供的 Ubuntu 22.04 加载器、glibc 和 C++ 运行库。

[CreateContainerGroup](https://help.aliyun.com/zh/eci/developer-reference/api-eci-2018-08-08-createcontainergroup/) 没有 ECS 的 UserData 字段。主站通过只读 ConfigFileVolume 下发 Base64 编码的 `user-data.sh`，以容器 Command 和 Arg 执行。脚本用有效期 10 分钟的 OSS 内网 HTTPS 签名地址下载运行包和两份图片库，逐一验证 SHA-256 后解包启动。工作进程无需长期云凭据，图片和结果仍直接走主站内网 HTTP。

#### 本地联调

在 [PhotolibECI](https://github.com/tobby888/PhotolibECI) 仓库用 `CGO_ENABLED=1 go build -o /tmp/photolib-eci .` 构建对应平台的工作进程。在本机私网网卡上运行以下命令，将 IP 换为自己的地址。测试使用临时目录、H2 和模拟云客户端，实际启动 Spring 和 Go，经 HTTP 传输合成 DNG 和 JPEG。

```sh
cd backend
./mvnw -Dtest=EciPhotoHttpTests -Dphotolib.test-worker=/tmp/photolib-eci -Dphotolib.test-ip=10.0.0.10 test
```

## 成员招募与公开报名页

部长设计报名表并限时发布，同学不登录就能在公开页填写、上传原图作品；提交后的报名集中在工作站内查看。这是系统中唯一对匿名访客开放写操作的功能，上线前请完整读完本节。

### 启用步骤

这个功能没有开关，部署新版本后即可用：

1. **执行迁移**：启动后端时 Flyway 自动应用 `V27`～`V30`。`V27` 会同时给内置权限组授权——`ADMIN`、`MINISTER`、`CAMPUS_MANAGER` 得到 `RECRUITMENT_VIEW`，`ADMIN`、`MINISTER` 额外得到 `RECRUITMENT_PUBLISH`。
2. **按需扩大发布权限**：在后台"权限组"的**成员招募**分类下勾选 `RECRUITMENT_PUBLISH`，即可让其他权限组创建和发布招募。
3. **创建并发布**：在侧边栏"成员招募"里新建 → 保存草稿 → 检查报名表 → 发布。只有状态为 `PUBLISHED` 且当前时间落在 `[开始时间, 截止时间)` 内的招募才会出现在公开页。
4. **分发公开页地址**：`https://你的站点/#/recruitment`（前端使用 Hash Router，`#` 不能省略）。登录页也提供"我要报名"入口。已登录用户访问该地址会被重定向回工作站。

发布后为了不影响正在填表的同学，报名表题目、学号项和上传项会被冻结，只能再改名称、说明和时间。关闭招募会立即停止接收新报名，并把该招募下所有未提交的草稿置为过期，已提交的报名不受影响。

### 相关配置

**没有新增环境变量**，但以下既有配置会直接影响这个功能：

| 配置 | 默认值 | 对招募的影响 |
| --- | --- | --- |
| `photolib.storage.upload-url-ttl` | `15m` | 同学浏览器直传对象存储的预签名 URL 有效期。**最需要评估的一项**，见下方说明 |
| `photolib.storage.download-url-ttl` | `15m` | 部内查看报名时，作品预览图和下载链接的有效期 |
| `OSS_CORS_ALLOWED_ORIGINS` | `*` | 公开页与工作站同源，通常无需额外配置；如果收窄到具体来源，必须包含同学实际访问的站点来源 |
| `photolib.recruitment.upload-recovery-delay-ms` | `60000` | 重新派发重启后卡在处理中的上传批次；启动延迟 `upload-recovery-initial-delay-ms`，默认 `60000` |
| `photolib.recruitment.temporary-cleanup-delay-ms` | `300000` | 回收签名已过期的临时上传对象；启动延迟 `temporary-cleanup-initial-delay-ms`，默认 `60000` |
| `photolib.recruitment.upload-cleanup-delay-ms` | `3600000` | 回收过期未提交草稿占用的对象；启动延迟 `upload-cleanup-initial-delay-ms`，默认 `600000` |
| `photolib.recruitment.upload.max-image-count` | `20` | 一次报名最多上传几张图片 |
| `photolib.recruitment.upload.max-image-bytes` | `20971520`（20 MiB） | 单张图片上限 |
| `photolib.recruitment.upload.max-archive-bytes` | `209715200`（200 MiB） | ZIP 上限 |
| `photolib.recruitment.upload.max-expanded-bytes` | `419430400`（400 MiB） | ZIP 解压后总大小上限，防解压炸弹 |

这四项**不再沿用图库的额度**。图库允许 100 张 × 100 MiB 或 1.5 GB 的 ZIP，那是给部内成员整理一次拍摄用的；报名交作品用不到，而这条链路不需要登录。按 `DRAFT_CREATE` 每 IP 每 10 分钟 8 个草稿算，沿用图库额度意味着单个 IP 十分钟内可申领约 80 GiB 的预签名 PUT 额度。当前默认把这个量级压到约 3 GiB。

调大之前请把上面这笔账重算一遍，并确认网关限流规则跟得上。报名页展示和前端预校验的数字都由服务端随任务下发（`uploadLimits`），改配置后前端会自动跟随，不需要另外改文案。

关于 `upload-url-ttl`：实际有效期取 `min(该配置, 7 天硬上限, 草稿剩余有效期)`。默认 15 分钟意味着一个 1.5 GB 的 ZIP 需要约 13 Mbit/s 的持续上行才能传完，校园网或宿舍网络达不到时同学会看到上传失败。**开启招募前请用一个真实大小的样本包实测**，需要时调大这个值——它同时作用于图库批量上传，调整前请一并评估。

对象存储的 RAM 权限与现有图库一致（`PutObject`、`GetObject`、`DeleteObject`），不需要新增授权。招募附件使用独立前缀：临时对象在 `temporary/recruitments/{草稿ID}/{批次ID}/`，通过校验的最终对象在 `recruitments/applications/{草稿ID}/`。

### 网关必须承担的防护

`/api/v1/public/recruitments/**` 完全匿名。应用内的 `AnonymousRecruitmentRateLimiter` 只是**有界的纵深防护，不能替代网关限流**：

- 它按访客的真实 IP 计数：请求来自本机回环地址（同机 nginx）时取 nginx 用 `$remote_addr` 覆盖写入的 `X-Real-IP`，其余情况取容器上报的 `remoteAddr`；刻意不看客户端可以预填的 `X-Forwarded-For`。所以 nginx 必须带上 `proxy_set_header X-Real-IP $remote_addr;`。拿到的若是内网/回环地址（代理没传真实 IP），会被判定为共享地址并**直接放行**，而不是把所有同学限流在一起。IPv6 按 /64 归并。
- 代码里写的额度是**一位访客**的量。校园网、宿舍、活动现场的 Wi-Fi 常常几十上百人共用一个出口 IP，按 IP 计数时额度会乘以「系统管理 → 上传限额 → 匿名访问限速 → 同一 IP 按多少位访客计」（默认 30，改完 30 秒内生效）。有同一 Wi-Fi 下的人反映「请求过于频繁」就调大它；按链接、按账号的计数器不受它影响。
- 进程内最多跟踪 4096 个 key，超出后新出现的 key 同样放行，以避免把状态耗尽变成全站匿名不可用。

因此**必须**在反向代理或网关上为这些路径配置独立的分布式限流，`/api/v1/auth/login` 同理。

评估限流强度时请把额度换算成流量：每个草稿可申领的上传额度见上方 `photolib.recruitment.upload.*`（默认约 400 MiB），`DRAFT_CREATE` 是每位访客每 10 分钟 8 个草稿，按默认的「每个 IP 30 位访客」就是单 IP 每 10 分钟 240 个草稿、约 94 GiB。限流规则没配到位时，这就是敞口的量级；不需要照顾共享 Wi-Fi 的部署可以把那个系数调小。

同时注意：审计拦截器会为每一次匿名写操作写入一行 `audit_log`（`operator_id` 为空、`resource_type` 为 `RECRUITMENTS`），登录尝试也会写入（`resource_type` 为 `AUTH`）。每行带打码后的请求参数（最多约 8 千字），请为该表制定保留与清理策略。

### 数据与隐私

- 学号经 NFKC 归一化、去空白并转大写后，在同一个招募内唯一。这只是防止重复报名的输入约束，**不构成身份认证**，不要当作实名信息使用。
- 作品按原始字节保存，不压缩、不转码，仅具有 `RECRUITMENT_VIEW` 权限的成员可通过短时签名 URL 预览和下载；对象存储 Bucket 保持私有。
- 报名内容在部内以纯文本 Markdown 渲染，不解析外部链接。

### 上线前检查

- 用测试 Bucket 验证私有访问、CORS 的 `PUT`/`GET`/`HEAD`、签名域名可从浏览器访问，以及浏览器 PUT 的 `Content-Type` 与签名时完全一致（ZIP 固定为 `application/zip`）。
- 确认网关限流规则已对 `/api/v1/public/recruitments/**` 和 `/api/v1/auth/login` 生效。
- 确认 `photolib.recruitment.upload.*` 的额度符合本次招募的实际需要，并按上方公式核算过单 IP 敞口。
- 用真实大小的图片和 ZIP 走通一次完整报名，确认 `upload-url-ttl` 足够。
- 在无痕窗口以未登录状态访问 `/#/recruitment`，确认只能看到应当公开的招募。

## AI 客户端接入（MCP）

仓库里的 `mcp/` 是一个 [MCP](https://modelcontextprotocol.io) 服务，把 PhotoLib 的能力
（选题、需求、图库与开放项目交图、采用、工时、统计导出、站内信、通讯录、好图精选、文档与文件库、
成员招募、分享链接、系统管理）开放给支持 MCP 的 AI 客户端——Claude Desktop、Claude Code、
Cursor 等。用 Python + FastMCP 写成，以 stdio 运行。完整说明见 [mcp/README.md](./mcp/README.md)。

### 让 AI 帮你装

把下面这段原样发给你的 AI 客户端，它会自己完成安装、登记和登录：

```text
请帮我安装并配置 PhotoLib 的 MCP 服务：

1. 进入本仓库的 mcp/ 目录，执行 `pip install -e .`（需要 Python 3.10+）。
2. 把它登记到我的 MCP 宿主里，服务名 photolib，命令 photolib-mcp，
   环境变量 PHOTOLIB_BASE_URL=https://photowarehouse.cn（换成我们实际的站点地址）。
   - Claude Code：claude mcp add photolib --env PHOTOLIB_BASE_URL=<站点地址> -- photolib-mcp
   - Claude Desktop / Cursor：写进配置文件的 mcpServers，格式见 mcp/README.md
3. 执行 `photolib-mcp doctor` 确认站点连得上、工具都注册成功，
   并把末尾那几条针对当前配置的提示读给我听。
4. 重启宿主让它加载这个服务，然后调用 photolib_login 工具，
   把浏览器链接和配对码给我——我会在浏览器里自己批准。
5. 我确认已批准后，请调用 photolib_login_status 完成登录，核对返回的账号。
```

第 4 步是这套接入唯一需要你动手的地方：AI 拿不到你的密码，也不能替你批准。

### 登录方式

首次使用时，AI 调用 `photolib_login` 获取站内链接和配对码。用浏览器打开链接，核对客户端与
设备信息，**手动输入配对码并批准**。随后让 AI 在同一服务进程中调用 `photolib_login_status`
换取令牌，返回 `LOGGED_IN` 即登录成功。凭据保存在本机 `~/.photolib-mcp/credentials.json`。

配对码必须手敲，这一步不能省：只凭链接就能批准的话，别人把他自己的配对链接发给你、你顺手
一点，他就拿到了一个以你的身份说话的令牌。配对码只出现在发起配对的那个终端上，后端也只存
它的哈希，猜错 5 次该次配对作废，配对请求 10 分钟过期。

拿到的令牌就是一次普通登录签发的会话：权限、校区范围、改密或停用后的失效都和网页完全一致。
**MCP 不是一个新的权限边界**，AI 做不到你本人在网页上做不到的事；批准动作本身会进审计日志。
要收回授权，调用 `photolib_logout`、跑 `photolib-mcp logout`，或者直接改密码。

### MCP 更新提醒

从 0.2.0 起，启动服务和运行 `photolib-mcp doctor` 时会检查 MCP 新版本。可用
`photolib-mcp check-update` 立即查询，或通过只读工具 `photolib_check_update` 查看更新方法。
需要离线使用时设置 `PHOTOLIB_MCP_CHECK_UPDATES=false`。详见[版本检查与升级](./mcp/README.md#版本检查与升级)。

### 收窄开放范围

0.2.0 默认注册 16 组共 259 个工具（150 个写、109 个读）。如果宿主限制工具数量，可以在
宿主配置的 `env` 里设置以下环境变量，**改完要重启宿主**。

```bash
# 只开这次用得上的分组（不写 = 全开；分组名写错服务会直接启动失败并列出可选值）
PHOTOLIB_MCP_TOOLSETS=auth,projects,requests,photos,worklogs,directory
# 只让 AI 查数据，不让它改（写操作工具根本不会注册）
PHOTOLIB_MCP_READ_ONLY=true
```

- 本人向开放项目交图和申报工时可只开 `auth,open_uploads`。代成员交图或填报工时要查通讯录
  成员 ID 时，加上 `directory`。
- 只读模式不注册登录、导出和下载工具。先用相同站点配置在终端运行 `photolib-mcp login`。
  如需统计导出，可以保留写操作并只开 `auth,statistics,directory`。
- 账号权限由后端判定。`misc` 中的 `photolib_api_request` 能直接调用 `/api/v1` 下的接口。

运行 `photolib-mcp doctor` 可核对当前分组、工具数及登录状态。更多用法见
[0.2.0 常用流程](./mcp/README.md#020-常用流程)和[分组配方](./mcp/README.md#几套现成配方)。

## 旧系统数据迁移

旧 PhotoWarehouse（PostgreSQL + 阿里云 OSS）的迁移脚本位于 `scripts/`，采用可重入的两阶段流程：

1. `migrate_photowarehouse.py export` 从旧 PostgreSQL 导出完整 JSON 包。
2. `migrate_photowarehouse.py import` 先复制 OSS 对象，再把可映射业务数据写入新 MySQL，并归档旧库原始行。
3. `restore_project_photos.py` 根据旧标签规则重建 `photo_project` 多对多归属。

执行前必须备份数据库与 Bucket，并先启动一次新后端，让 Flyway 升级到最新版本。完整命令、环境变量、幂等规则和核对步骤见 [PhotoWarehouse 服务器迁移](./docs/PHOTO_WAREHOUSE_SERVER_MIGRATION.md)；字段映射与历史决策见 [迁移工作记录](./docs/PHOTO_WAREHOUSE_MIGRATION_WORKLOG.md)。

## 关键业务约束

- 图库接受 JPG、JPEG、PNG、GIF 和相机 RAW。单图默认最大 100 MiB，静态成品图默认目标体积为 10 MiB。
- 单次批量上传最多 100 张；ZIP 最大 1.5 GB，展开后总量最大 10 GiB。
- 图片原图和导出下载地址均为短时有效的签名 URL，默认有效期 15 分钟。
- 临时原图默认保留 30 天；只清理已成功生成可用图片且满足到期条件的原始对象。
- 项目相册归属由 `photo_project` 维护；加入相册、标记采纳和取消采纳是相互独立的操作。
- 只有进行中的项目可发布需求或新增采纳记录；项目完成后会锁定相关状态。
- 统计只计入已确认工时和有效采纳记录，系统不计算薪资或酬劳。
- 预览图生成失败只影响这一张照片：照片仍然可用，图库改为直接展示成品图，后台会继续重试生成预览。
- 每次启动会核对一遍成品图是否仍在对象存储中；仅当精确 HEAD 确认对象不存在时，才把该记录软删除（`deleted=1`，可改回 `0` 恢复）并写入审计。已被项目采纳的照片只告警不删除；若缺失比例超过阈值（判定为存储配置异常），则一张都不删并写管理员告警。
- 招募报名的作品按原始字节保存，不压缩、不转码；数量与体积限制与图库批量上传一致（1～100 张、单张最大 100 MiB、ZIP 最大 1.5 GB、展开后最大 10 GiB）。
- 同一个招募任务内，归一化后的学号只能提交一次；招募发布后报名表结构不可再改，关闭后立即停止接收新报名。

## 验证与文档

常用检查：

```powershell
# 前端类型检查与生产构建
npm run build

# 前端静态检查
npm run lint

# 后端测试
cd backend
.\mvnw.cmd test

# MCP 服务测试（不连真实后端）
cd mcp
pytest -q
```

主要文档：

- [接口文档](./API.md)：认证、数据结构、接口、状态流转与校验规则。
- [项目说明](./HELP.md)：角色、业务线与原始需求。
- [后端说明](./backend/README.md)：后端启动方式与实现范围。
- [MCP 服务](./mcp/README.md)：AI 客户端接入、浏览器登录与工具分组。
- [测试说明](./docs/TESTING.md)：专项手工用例与验证建议。
- [旧系统迁移](./docs/PHOTO_WAREHOUSE_SERVER_MIGRATION.md)：PhotoWarehouse 导出、导入与项目照片归属恢复。

## 项目结构

```text
PhotoLib/
├── src/                       # React 前端
├── backend/
│   ├── native/                # RawLab、libjpeg-turbo、libjxl、stb、libvips 图片组件
│   └── src/
│       ├── main/java/         # Spring Boot 业务代码
│       ├── main/resources/    # 配置与 Flyway 迁移
│       └── test/              # 后端测试
├── mcp/                       # PhotoLib 的 MCP 服务（Python + FastMCP）
├── scripts/                   # QA、迁移与维护脚本
├── docs/                      # 测试、迁移与技术记录
├── API.md                     # REST API 契约
├── HELP.md                    # 产品背景与原始需求
└── Diagram.jpg                # 业务流程图
```

# 奶龙

本项目欢迎所有的奶家人加入。在项目的 `MilkDragon`目录下可以提交大量的奶龙。大家可以在pr里面注明这次提交是奶龙，作者会秒合并的。

![](./MilkDragon/惊鸿一瞥.jpg)
