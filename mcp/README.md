# PhotoLib MCP 服务

把 PhotoLib 的能力开放给 AI 客户端（Claude Desktop、Claude Code、Cursor 等支持
[MCP](https://modelcontextprotocol.io) 的宿主）：选题、图片需求、图库、开放项目交图、采用、
工时、统计与导出、站内消息、通讯录、好图精选、文档与文件库、成员招募、分享链接和系统管理。

用 Python + [FastMCP](https://github.com/jlowin/fastmcp) 写成，以 stdio 运行。

## 登录不用密码

MCP 服务跑在你自己的机器上，宿主只会把配置文件里的环境变量交给它。**这里不接受账号
密码**：密码写进配置文件就意味着它会被同步、被截图、被贴进群里，而且一旦泄漏丢的是整个
账号，不是一个可以单独吊销的会话。

取而代之的是浏览器登录（设备码模式）：

1. AI 调用 `photolib_login`，收到 `WAITING_FOR_APPROVAL`、站内链接和配对码（如 `ABCD-EFGH`）。
2. 在浏览器里打开链接，核对客户端、设备和发起时间。**本人手动输入配对码并批准**。
3. 告诉 AI 已批准，让它在同一服务进程中调用 `photolib_login_status`。返回 `LOGGED_IN` 后，
   凭据已保存到本机 `~/.photolib-mcp/credentials.json`。若仍在等待，批准后再查一次状态即可。

若第一步返回 `ALREADY_LOGGED_IN`，本机已有可用凭据。终端命令 `photolib-mcp login`
会自动等待批准并换取凭据，适合只读模式。

配对码必须手敲，这一步不能省：只凭链接就能批准的话，别人把他自己的配对链接发给你、你
顺手一点，他就拿到了一个以你的身份说话的令牌。配对码只出现在发起配对的那个终端上，所以
"手上有码"约等于"这台机器就是我自己的"。后端也只存配对码的哈希，猜错 5 次该次配对直接
作废，配对请求 10 分钟过期。服务端实现见
`backend/src/main/java/cn/photolib/mcp/McpAuthorizationService.java`。

拿到的令牌就是一次**普通登录**签发的会话：权限、校区范围、改密或停用后的失效全都和网页
一致。**MCP 不是一个新的权限边界**，它做不到你本人在网页上做不到的事。

要收回授权：调用 `photolib_logout`、跑 `photolib-mcp logout`，或者直接改密码
（改密会让所有会话失效）。

## 安装

需要 Python 3.10+。

```bash
cd mcp
pip install -e .
```

先把登录走一遍（也可以跳过，让 AI 在第一次用到时调 `photolib_login`）：

```bash
PHOTOLIB_BASE_URL=https://photowarehouse.cn photolib-mcp login
```

然后在宿主里登记这个服务。Claude Code：

```bash
claude mcp add photolib --env PHOTOLIB_BASE_URL=https://photowarehouse.cn -- photolib-mcp
```

Claude Desktop（`claude_desktop_config.json`）、Cursor 等用配置文件的宿主：

```json
{
  "mcpServers": {
    "photolib": {
      "command": "photolib-mcp",
      "env": { "PHOTOLIB_BASE_URL": "https://photowarehouse.cn" }
    }
  }
}
```

没装到 PATH 上时把 `command` 换成 `python`、`args` 写
`["-m", "photolib_mcp", "serve"]`，等效于 `python -m photolib_mcp serve`。
请使用安装了依赖的 Python 解释器，并确保它能找到 `photolib_mcp` 包。

装完自检：

```bash
PHOTOLIB_BASE_URL=https://photowarehouse.cn photolib-mcp doctor
```

它会打印站点地址、凭据文件位置、启用的工具分组、工具数量、后端连通性和登录状态——
宿主里连不上时，先看这一行输出，比翻宿主日志快。

输出末尾还会按**当前这套配置**给几条提示：哪些工具因为这次的设置不见了、缺哪个分组会卡住、
想换个样子该改哪个环境变量。提示只说后果，不改任何行为，也不替你决定：

```text
启用分组      : auth, photos, worklogs（3/16 组）
只读模式      : 否
已注册工具    : 44 个

提示（都只是建议，改不改由你）：
  - 开了 photos、worklogs 却没开 directory：代成员交图要 photographer_contact_id、填报工
    时要 member_contact_id。需要查成员 id 时把 directory 加进 PHOTOLIB_MCP_TOOLSETS。公
    共照片或通过 open_uploads 本人交图不需要通讯录。
```

分组名写错时 `doctor`（以及服务本身）会打一行人话并以退出码 2 结束，顺带列出所有可选值——
宿主里看到 photolib 起不来，先在终端跑一次 `doctor`。

## 版本检查与升级

从 0.2.0 起，启动服务和运行 `photolib-mcp doctor` 时会检查版本。发现新版时，服务将本机版本、
最新版本和升级方法写入标准错误流，并在 MCP 初始化指引中请宿主在本次会话首次使用时提醒一次。
是否展示提醒取决于宿主。服务不会自动安装更新或改动你的项目。

| 想做的事 | 操作 |
| --- | --- |
| 离线查看本机版本 | `photolib-mcp --version` |
| 立即检查最新版 | `photolib-mcp check-update`，跳过本地缓存。无法查询时返回退出码 1 |
| 让 AI 查询 | 调用 `auth` 组的 `photolib_check_update`，传 `refresh=true` 可跳过缓存。只读模式也可用，无需登录 |
| 禁止版本检查联网 | 在宿主或终端设置 `PHOTOLIB_MCP_CHECK_UPDATES=false`，对手动查询也生效 |

检查只向 GitHub 读取官方仓库 `master` 上的 [MCP 版本号](./photolib_mcp/VERSION)，
不带 PhotoLib 站点地址、账号、令牌或设备名。成功结果缓存 24 小时，保存在
`~/.photolib-mcp/update-check.json`。查询限时 2 秒，网络故障不会阻止服务启动。

**从源码安装的用户**请先更新 PhotoLib 源码，再用原 Python 环境在仓库根目录运行
`python -m pip install -e ./mcp`。**直接从 GitHub 安装的用户**可运行以下命令。

```bash
python -m pip install --upgrade "git+https://github.com/tobby888/Photolib.git@master#subdirectory=mcp"
```

升级后重启宿主，用 `photolib-mcp --version` 核对版本。0.1.0 没有内置检查，需先手动升级一次。

## 配置

| 环境变量 | 默认值 | 说明 |
| --- | --- | --- |
| `PHOTOLIB_BASE_URL` | `http://localhost:8080` | 站点地址，**不含** `/api/v1`。不写协议头按 https 补全 |
| `PHOTOLIB_MCP_CREDENTIALS` | `~/.photolib-mcp/credentials.json` | 凭据文件位置 |
| `PHOTOLIB_MCP_CLIENT_NAME` | `PhotoLib MCP` | 批准页上显示的客户端名字 |
| `PHOTOLIB_MCP_DEVICE_LABEL` | 本机主机名 | 批准页上显示的设备名 |
| `PHOTOLIB_MCP_TOOLSETS` | 全部 | 只启用部分分组，逗号分隔。开哪些见[收窄工具链](#收窄工具链开哪些改哪个变量什么时候关) |
| `PHOTOLIB_MCP_READ_ONLY` | `false` | 只读模式：所有写操作工具都不注册。**登录和导出也算写操作**，见[只读模式的代价](#只读模式的代价) |
| `PHOTOLIB_MCP_OPEN_BROWSER` | `true` | 登录时是否自动拉起浏览器（无桌面的机器上置 false） |
| `PHOTOLIB_MCP_CHECK_UPDATES` | `true` | 允许向 GitHub 查询 MCP 版本，设为 false 可关闭 |
| `PHOTOLIB_MCP_TIMEOUT` | `60` | 普通接口超时（秒） |
| `PHOTOLIB_MCP_TRANSFER_TIMEOUT` | `600` | 上传/下载超时（秒） |

## 0.2.0 常用流程

下表省略工具名前缀 `photolib_`。例如 `photos_list` 的完整名称是 `photolib_photos_list`。

| 任务 | 调用方式 |
| --- | --- |
| 本人向开放项目交图 | 用 `open_uploads_me` 核对本人学号，用 `open_uploads_projects` 选项目，再用 `open_uploads_project_tags` 查标签限制。调用 `open_uploads_upload` 后用 `open_uploads_status` 查进度。交过个人照片后可用 `open_uploads_declare_worklog` 申报工时。 |
| 向开放项目上传 ZIP | 调用 `open_uploads_upload_zip`，用 `open_uploads_batch` 等到 `WAITING_METADATA`，再用 `open_uploads_finish_zip` 提交标签。两次提交的 `public_photo` 应一致。公共照片不计被引，不能用来申报工时。 |
| 按拍摄者找图 | 用 `photos_photographers` 查姓名候选，再给 `photos_list` 传 `photographers` 数组。可叠加拍摄起止日期、是否被引、是否归入选题和标签。用 `photos_technical_info` 查看拍摄参数与对焦区域。 |
| 上传和整理图库 | `photos_upload` 支持 JPEG、PNG（含 APNG）、GIF 和相机 RAW，RAW 由服务端转为 JPEG。指定 `photographer_contact_id` 或传 `public_photo=true`。逐张整理见下文。 |
| 查个人工时 | `worklogs_mine` 默认按本人学号查询。传 `scope="REVIEWED"` 可查本人审核过的工时，再用 `review_action="CONFIRMED"` 或 `"REJECTED"` 区分曾批准和曾退回的记录。 |
| 分析工时与被引 | `statistics_worklog_analysis` 按工作日期分析，可用 `group_by="PROJECT"` 按选题汇总。`statistics_adoption_analysis` 默认按被引日期统计，传 `basis="PROJECT_COMPLETED"` 则按选题结束日期统计。两者都需要 `date_from` 和 `date_to`。 |
| 分享选题 | `shares_create` 创建浏览链接时用 `photo_ids` 限定图片，省略会分享整个相册。仅收图用 `purpose="UPLOAD"`。访客用 `shares_guest_open` 换取 `sessionToken`，作为后续调用的 `share_session`。可用 `shares_guest_my_uploads` 查看自己上传的照片。 |
| 管理文件库 | `docs_files_list` 查文件，`docs_files_upload` 默认成员可见。`docs_file_share_save` 单独设置分享范围、密码和有效期。用 `docs_files_preview` 预览 PDF、MP3、MP4，或用 `docs_files_download` 下载。文件库传 `public_id`，分享链接传 `share_token`。 |

**图库逐张整理**可先用 `photolib_photos_batch_prepare` 上传一组文件或一个 ZIP。
用返回的 `batch.id` 调用 `photolib_photos_batch_get`。当 `batch.status` 为 `WAITING_METADATA` 时，
核对条目的 `id` 和 `folderPath`，再调用 `photolib_photos_batch_metadata`。下例中，
第 42 条只保留“合影”，第 43 条清空标签，其余条目使用“校庆”。

```json
{
  "batch_id": "替换为批次 ID",
  "taken_at": "2026-09-01T14:30:00",
  "photographer_contact_id": 7,
  "tags": ["校庆"],
  "item_tags": {"42": ["合影"], "43": []}
}
```

整批共用一份信息时可直接用 `photolib_photos_batch_upload` 或 `photolib_photos_upload_zip`。
若后者返回 `metadataPending=true`，用原批次号查询解包进度，按上述步骤补交元数据，无需重新上传。

## 工具

默认启用 16 组共 259 个工具（150 个写、109 个读）。下节列出各组工具数和常用组合。

| 分组 | 大致内容 |
| --- | --- |
| `auth` | 登录、当前身份、再验证、改密、统一认证配置、系统枚举与限额、检查 MCP 更新（`photolib_check_update`） |
| `projects` | 选题增删改查、置顶、状态流转、相册移除与转移、选片人与选片台 |
| `requests` | 图片需求发布/批量发布、接单、交付、打回、取消 |
| `photos` | 图库检索、拍摄参数、单张/批量/ZIP 上传、元数据、标签、收藏、归档、下载、打包 |
| `open_uploads` | 开放项目本人交图、改标签、申报和查询工时 |
| `adoptions` | 采用标记、被引拍摄者与采用排行 |
| `worklogs` | 工时填报、个人查询、审核记录、管理员更正 |
| `statistics` | 总览、成员统计、工时和被引分析、导出任务 |
| `notifications` | 站内信收发、未读数、外发投递记录 |
| `directory` | 通讯录、校区、负责人校区指派 |
| `featured` | 好图精选征集、条目填报、成稿文档 |
| `docs` | 文档编辑与阅读、文件库、预览、下载和分享 |
| `recruitment` | 招募任务、报名查看与导出、对外报名通道 |
| `shares` | 分享链接管理端 + 访客端（浏览、下载、标记被引、上传） |
| `admin` | 账号、权限组、审计日志、告警、OSS 核对、性能快照、品牌、数据库备份与回滚 |
| `misc` | 说明配图、消息配图、头像、首次改密、选片改图、通用接口出口 |

## 收窄工具链：开哪些、改哪个变量、什么时候关

部分宿主限制工具数量。按任务启用分组可减少上下文占用和误操作，账号权限仍由后端判定。
如需限制成员权限，请调整他的权限组。

### 两个开关，改在宿主的配置里

| 想要的效果 | 改哪个环境变量 | 写法 |
| --- | --- | --- |
| 只注册用得上的分组 | `PHOTOLIB_MCP_TOOLSETS` | 逗号分隔，如 `auth,projects,photos`；**不写 = 全开** |
| 一个写工具都不注册 | `PHOTOLIB_MCP_READ_ONLY` | `true` / `false`（默认 `false`） |

分组名写错服务会直接启动失败，并在报错里列出可选值——宿主里看到 photolib 起不来，先看这行。

Claude Code：

```bash
claude mcp remove photolib
claude mcp add photolib \
  --env PHOTOLIB_BASE_URL=https://photowarehouse.cn \
  --env PHOTOLIB_MCP_TOOLSETS=auth,projects,requests,photos,worklogs,directory \
  -- photolib-mcp
```

Claude Desktop / Cursor 等配置文件宿主，改 `env` 里的那几行：

```json
{
  "mcpServers": {
    "photolib": {
      "command": "photolib-mcp",
      "env": {
        "PHOTOLIB_BASE_URL": "https://photowarehouse.cn",
        "PHOTOLIB_MCP_TOOLSETS": "auth,projects,requests,photos,worklogs,directory",
        "PHOTOLIB_MCP_READ_ONLY": "false"
      }
    }
  }
}
```

**改完要重启宿主**，它只在拉起服务时读一次 env。改完跑一次 `photolib-mcp doctor`
核对"启用分组 / 只读模式 / 已注册工具 N 个"这三行，末尾的提示会把这套配置的后果说一遍
（少了哪个依赖分组、只读下少了什么）——数字和你预期对不上，多半是宿主还在用旧进程。

### 分组该在什么时候打开

| 分组 | 工具数（只读下剩） | 什么时候打开 | 关掉之后 AI 就做不了 |
| --- | --- | --- | --- |
| `auth` | 9（5） | **基本别关**，见下一节 | 登录、查当前身份、再验证、查配置与更新 |
| `projects` | 19（7） | 要建/改选题、走状态流转、管相册和选片台 | 一切选题相关 |
| `requests` | 16（5） | 要发布图片需求、接单、交付、打回 | 一切需求相关 |
| `photos` | 24（6） | 要传图、检索图库、改元数据、下载打包 | 上传和下载 |
| `open_uploads` | 13（7） | 本人向开放项目交图和申报工时 | 本人交图与申报入口 |
| `adoptions` | 5（3） | 要标记采用、看采用排行 | 采用标记 |
| `worklogs` | 11（4） | 要填报、查询或审核工时 | 站内工时填报和个人查询 |
| `statistics` | 12（9） | 要看成员统计、工时与被引分析，或跑导出 | 统计与导出 |
| `notifications` | 8（5） | 要收发站内信、查未读、看外发投递记录 | 站内信 |
| `directory` | 12（5） | 查成员 ID、管校区 | 按人名找 id |
| `featured` | 14（5） | 好图精选征集期间 | 精选征集 |
| `docs` | 27（9） | 要编辑文档或分享文件 | 文档中心和文件库 |
| `recruitment` | 14（6） | 招募季：发任务、看报名、导出名单 | 招募相关 |
| `shares` | 26（11） | 要发分享链接，或用访客端验收链接效果 | 分享链接 |
| `admin` | 41（21） | 管账号、权限组、审计日志、品牌、数据库备份与回滚 | 后台管理（**也就少了一整块高风险操作**） |
| `misc` | 8（1） | 要传说明配图/消息配图/头像，或需要通用接口出口 | `photolib_api_request` 这个万能出口 |

### 分组搭配

- 保留 `auth` 可以登录、查身份、查看上传限额和检查更新。若遇到 `STEP_UP_REQUIRED`，
  可通过 `photolib_step_up` 完成再验证，有效期 15 分钟。仅绑定安全密钥时请在浏览器操作。
- 代成员交图的 `photographer_contact_id` 和站内填报工时的 `member_contact_id` 都是通讯录
  成员 ID。要按姓名查 ID，开启 `directory` 并调用 `photolib_directory_members_list`。
  公共照片及 `open_uploads` 本人交图无需通讯录。
- `photolib_projects_add_photos` 需要图片 ID，可配合 `photos` 组检索图库。
- `statistics` 组包含建导出任务、查进度和保存结果的工具。已有有效会话时，单开该组即可导出。
- `misc` 中的 `photolib_api_request` 能调用 `/api/v1` 下的接口。关闭某个业务分组后，
  仍可通过该工具调用账号获准访问的接口。

### 只读模式的代价

开启 `PHOTOLIB_MCP_READ_ONLY=true` 后，所有分组合计保留 109 个读工具。
`photolib_statistics_worklog_analysis` 虽用 POST 提交筛选条件，但只查询数据，仍可使用。

- **先在终端登录。** 登录、查询配对状态、注销和改密都会修改凭据，不在只读工具列表里。
  在终端使用与宿主相同的站点及凭据路径运行 `photolib-mcp login`，登录后再启动宿主。
- **导出和下载工具会关闭。** 这些工具可能创建任务、签发临时地址或向本机写文件。
  若需要查数据并导出报表，可保留写操作，按分组启用 `auth,statistics,directory`。
- `photolib_api_request` 在只读模式下拒绝 POST、PUT、PATCH 和 DELETE。

### 几套现成配方

照抄或者改，右边是实际注册的工具数：

| 场景 | `PHOTOLIB_MCP_TOOLSETS` | 工具数 |
| --- | --- | --- |
| 日常拍摄组（选题/需求/图库/工时） | `auth,projects,requests,photos,worklogs,directory` | 91 |
| 日常 + 统计与站内信 | `auth,projects,requests,photos,worklogs,statistics,directory,notifications` | 111 |
| 只做统计导出、期末结算 | `auth,statistics,directory` | 33 |
| 本人向开放项目交图和申报工时 | `auth,open_uploads` | 22 |
| 只整理图库 | `auth,photos,directory,projects` | 64 |
| 管理员维护窗口（用完关回去） | `auth,admin` | 50 |
| 发分享链接、验收访客端 | `auth,shares` | 35 |
| 文档中心 | `auth,docs` | 36 |
| 好图精选征集期 | `auth,featured,directory` | 35 |
| 招募季 | `auth,recruitment` | 23 |
| 只读旁观（记得先终端登录） | 不写，配 `PHOTOLIB_MCP_READ_ONLY=true` | 109 |

第一次接入建议先全开跑通一遍，确认登录和常用流程都正常，再按上表收窄——一上来就收窄，
出问题时分不清是配置错了还是没装好。

### 什么时候应该关掉

这些都是建议，关不关、什么时候关由你定：

- **宿主提示工具数超限、或者对话明显变慢变笨** → 先关那些偶尔才用的：`admin`、`shares`、
  `recruitment`、`featured`、`docs`。
- **高风险操作做完了** → 把 `admin` 关回去。数据库备份与回滚、权限组调整、重置密码都在这一组，
  它更适合"临时开、用完关"，而不是长期挂着。
- **要演示、录屏、投屏给别人看** → 至少关掉 `directory`（通讯录里是真实姓名和联系方式）和
  `admin`（审计日志、账号列表）。
- **机器要借给别人、或者是公用电脑** → 跑 `photolib-mcp logout`，或者在宿主里停用 photolib
  这个服务。凭据留在本机 `~/.photolib-mcp/credentials.json`，谁用这台机器谁就是以你的身份说话。
- **离职、换岗、或者怀疑令牌泄漏** → `photolib_logout` / `photolib-mcp logout`，或者直接改密码
  （改密会让所有会话一起失效）。
- **不再用 AI 接入** → 宿主配置里删掉 photolib 这条，再 logout 清掉本机凭据。

### 通用出口

`photolib_api_request`（在 `misc` 分组里）可以直接调任意 `/api/v1` 接口，用于工具没覆盖到的
角落。它不做参数校验，能力仍由后端权限判定；只读模式下它会拒绝写方法。优先用具体的工具——
它们带着参数校验、上传流程和用法说明。

## 开发

发布新版 MCP 时将 `photolib_mcp/VERSION` 改为三段数字版本号。安装包、CLI、MCP 服务和在线检查
共用这个文件。合并到 `master` 后，旧客户端在下次检查时即可发现更新。
在 GitHub Actions 的 Build 工作流手动勾选“仅运行 MCP 服务检查”可单独验证此包。

```bash
pip install -e ".[dev]"
pytest
```

测试全部用 `httpx.MockTransport` 打桩，不连任何真实后端；凭据路径也被 fixture 指到临时
目录，不会碰到你自己的 `~/.photolib-mcp/credentials.json`。

代码分层：

- `config.py` 环境变量 → `Settings`
- `updates.py` 版本查询、缓存和更新提示
- `credentials.py` 本机凭据文件（0600，Windows 上另外收 ACL）
- `session.py` 一条带自动续期的 HTTP 会话：拼地址、带令牌、拆信封、401 续一次再重试
- `device_login.py` 浏览器登录（发起配对 → 打开链接 → 轮询 → 落盘）
- `transfers.py` 本地文件的上传下载（按魔数判类型、直传预签名地址）
- `toolkit.py` 工具注册（统一前缀、只读模式跳过写工具）
- `tools/*.py` 每个模块一个 `register(registry)`
- `server.py` 组装 FastMCP 实例
