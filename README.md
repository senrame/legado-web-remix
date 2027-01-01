# 阅读 Web（legado-web-remix）

可自托管的多用户阅读 Web 应用，兼容阅读 3 的书源、订阅源、净化规则和备份格式。支持在桌面与手机浏览器里阅读文本与漫画、离线阅读、整章连续朗读、有声书后台续播、章节视频播放，以及使用订阅源浏览图文、图集、音频和视频。

本项目源自 [kukume/legado-web](https://github.com/kukume/legado-web)，书源引擎移植自 [阅读（LegadoTeam/legado）](https://github.com/LegadoTeam/legado)。服务端使用 Kotlin、Ktor 和 Exposed，支持 SQLite 和 PostgreSQL。前端使用 Vue 3、Vite、TypeScript、Pinia 和 Naive UI。

> 本项目不内置任何书源，只提供通用的规则解析工具。请遵守所在地法律，仅用于合法获取的内容。

[快速开始](#快速开始) · [功能](#功能) · [漫画阅读](#漫画阅读) · [听书与视频](#朗读听书与章节视频) · [订阅源](#订阅源) · [网站验证](#网站验证与-cloak) · [书源兼容性](#书源兼容性) · [从源码构建](#从源码构建与本地开发)

![桌面书架，显示本地与在线图书封面、分组、媒体类型筛选胶囊及底部全局有声书迷你播放条](docs/screenshots/bookshelf.webp)

截图来自当前版本的独立演示实例。界面和阅读正文分别用 [Noto Sans CJK SC 与 Noto Serif CJK SC](https://github.com/notofonts/noto-cjk) 渲染，字体采用 SIL Open Font License 1.1。

## 快速开始

在部署目录运行即可。镜像由本仓库的 GitHub Actions 构建，支持 amd64 / arm64；无需下载源码或 Compose 文件。

```bash
docker run -d --name legado-web --restart unless-stopped --pull always \
  -p 8955:8080 -v ./data:/data \
  -e TZ=Asia/Shanghai -e PUID=1000 -e PGID=1000 \
  ghcr.io/senrame/legado-web-remix:latest
```

打开 `http://localhost:8955`（远程部署时把 `localhost` 换成服务器地址）。**第一个注册的账号是管理员。** 可修改 `8955` 和 `./data` 来更换宿主机端口和数据目录，`PUID` / `PGID` 填宿主机上数据目录使用的 UID / GID（可用 `id` 查看）。

需要浏览器渲染书源、远程网页登录或兼容旧版订阅播放器时，下载 [docker-compose.ghcr.yml](docker-compose.ghcr.yml)，在同一目录运行：

```bash
docker compose -f docker-compose.ghcr.yml up -d legado-web browser
```

这会启动 Legado 和 Chromium；需要 Cloak 时，在 `.env` 配置 `CLOAKBROWSER_LICENSE_KEY` 后再启动 `cloak` 服务。上面两种方式二选一，避免占用同一个端口。

升级时保留 `./data`。用 `docker run` 部署的，执行 `docker stop legado-web && docker rm legado-web` 后重新运行上面的命令。用 Compose 部署的，按 [Compose 文件](docker-compose.ghcr.yml) 开头的更新命令操作。升级后刷新旧网页，已安装的 PWA 可在「新版本已准备好」提示中点「立即刷新」，加载新版客户端与播放器。

## 功能

### 书架与阅读

- **本地书籍与书架**：支持上传 EPUB、TXT、MOBI、AZW3、AZW、UMD、PDF。书架支持网格/列表视图、分组管理、按媒体类型（全部 / 文本 / 漫画 / 听书 / 视频）快捷筛选、书签和阅读统计，并在当前浏览器按账号记住上次选中的分组。
- **混合型书源按章适配**：支持在同一本书内按章节实际内容自动切换文本阅读器、漫画阅读器、听书页或视频页，不会因为某一章返回媒体地址就把整本书永久改写为视频。
- **阅读器与 PWA**：支持上下滚动、左右分页、上下分页、自定义排版/背景图/亮度，也可导入阅读 App 样式。界面适配桌面与手机，提供简体中文、繁体中文和英文。通过 HTTPS 访问时可安装 PWA；离线下载与 PWA 封面缓存按账号严格隔离，断网可读已下载内容，联网自动同步进度。封面与缩略图采用低优先级可中止拉取，离开页面即释放连接。
- **进度同步与 OPDS**：支持多设备 SSE 实时进度同步、与阅读 App 兼容的 WebDAV 阅读进度同步。OPDS 目录提供本地书籍和已缓存的在线书籍。

#### 应用图标

在「我的 → 应用图标」选用内置图标，或上传自己的 Logo。接受至少 192×192 像素、最大 5 MB 的 PNG、JPEG、WebP 或 SVG。更改只在当前设备生效，浏览器标签页会立即更新。iPhone 或 iPad 已添加到主屏幕的图标需要移除后重新添加。

![应用图标设置，显示预设图标、当前选中的青瓷和上传图片入口](docs/screenshots/app-icon.webp)

### 漫画阅读

- **五种阅读模式**：支持条漫滚动、单页左开、单页右开（日漫）、双页左开、双页右开；支持首图单页居中、宽幅跨页图自动单页显示、双向跨章翻页、章节内页码进度条，以及双击/双指内联缩放与全屏灯箱查看器。
- **切图解密与加载优化**：服务端内置无头 `android.graphics.*`（`Bitmap`、`BitmapFactory`、`Canvas`、`Matrix`、`Paint`、`Rect`、`RectF`）兼容层，无需修改原版书源的 `imageDecode` 脚本即可直接还原混淆切图；配合按账号隔离的 64 MiB 有界服务端图片缓存、章节 `Referer` 透传、前端优先级并发加载队列、尺寸记忆与单图失败手动重试。

![漫画双页右开阅读模式，并排显示两页插画及顶部标题栏与底部章节页码进度条](docs/screenshots/comic-reader.webp)

### 朗读、听书与章节视频

- **朗读与整章连续播放**：支持浏览器语音、内置 Edge 朗读和自定义 HTTP TTS，可在「我的 → 朗读引擎」导入或订阅 HttpTTS JSON（支持手动刷新或每日更新）。在阅读器「朗读设置」中选用 Edge 或返回兼容 MP3 的 HTTP TTS 并打开「整章连续播放」，服务器通过持续 MP3 流边合成边播并自动接续下一章，无需 FFmpeg；返回其他音频格式的引擎请保持默认逐段模式。

<img src="docs/screenshots/reader-read-aloud.webp" alt="手机阅读器高亮正在朗读的段落，面板中选择 Edge 并开启整章连续播放" width="320">

- **有声书与全局后台迷你播放条**：支持跨页面持久播放——离开听书页回到书架、发现或设置页时，底部自动显示全局迷你播放条，可随时暂停/继续、切集或一键无重载返回完整播放页；与朗读、视频自动互斥，退出登录自动清理。完整播放页支持 LRC 同步歌词滚动高亮与点击跳转、`±15s` 快进/快退、倍速、睡眠定时、片头/片尾跳过、下一章预取及系统 MediaSession 锁屏控制。

![有声书播放页，显示同步 LRC 歌词高亮、进度条、快进快退、倍速、定时与目录入口](docs/screenshots/audiobook-player.webp)

- **章节视频播放器**：原生兼容标准 HLS、多画质主清单（自动/手动清晰度切换）、无 `.m3u8` 扩展名或 `.php` 等动态接口返回的 HLS、Base64 内联 M3U8、DASH/MPD 与直连 MP4；自动识别 DRM 加密流并提示，支持内联 AES 密钥与伪装分片头剥离。播放器内置 `±10s` 快进/快退、倍速与长按临时 2x、画面填充切换、片头/片尾跳过、画中画（PiP）、滚轮防误切集、选集抽屉，以及失败自动重解析并保留此前播放进度。书源脚本调用 `java.openVideoPlayer()` 时也可直接唤起站内播放器。章节音视频服务端转发均使用专用 HMAC 签名票据。

![章节视频深色播放界面，显示多画质 HLS 画面、底部进度与清晰度/倍速/跳过片头尾控制栏及右侧切集与选集栏](docs/screenshots/video-player.webp)

### 书源发现

在「发现 → 书源发现」可先按分组筛选，再搜索或选择支持发现的书源。点选分类后浏览结果，支持书源自定义的下拉框、输入框、开关与按钮操作。切换书源、切到订阅源标签或离开页面时，在途发现请求会自动中止释放连接。

![书源发现页面，显示分组、书源、分类和带封面的书籍结果](docs/screenshots/discover.webp)

### 订阅源

- **订阅管理与单页工具**：在「发现 → 订阅源 → 管理订阅源」添加 RSS 2.0 / Atom 地址，或通过 JSON 文件、链接和粘贴内容导入阅读 3 订阅源。支持分类、分页、已读、收藏、规则调试、站点登录表单和订阅源更新链接。支持 `singleUrl` 单页源，内联页面隔离展示，页面中的 `legado://` 导入链接可转交站内导入确认。
- **统一自研订阅视频播放器**：点击视频文章后直接在站内统一播放器中展示封面与播放控制，支持 HLS / MP4、`±10s` 快进/快退、倍速、画中画、选集胶囊，以及在播放器工具栏内一键切换「浏览器直连」或「重新解析」。下方文章简介按真实内容高度自适应展开，不再嵌套滚动框。部分原版脚本播放器可直接兼容，见[订阅视频兼容性](#订阅视频兼容性)。

![订阅视频在深色界面中使用统一自研播放器展示封面舞台、底部自定义控制栏（快进快退、倍速、直连、画中画、全屏）与自适应展开简介](docs/screenshots/subscription-video.webp)

- **原生图集阅读器与图文混排**：图集/漫画类订阅文章自动脱离 iframe，使用原生图集阅读器展示，支持 `竖滑 / 网格 / 单页` 切换、代理开关、优先级并发队列、失败重试与全屏灯箱；普通图文混排文章同样自适应高度展开并支持点击插图进入灯箱。

![订阅源原生图集阅读器，网格模式展示多张图集卡片，顶部提供竖滑/网格/单页切换、代理与大图灯箱入口](docs/screenshots/rss-gallery.webp)

- **订阅音频播放**：自动识别正文 `<audio>` / `<source>` 及播客 `<enclosure>` 音频轨，走服务端签名音频票据转发，提供多轨切换、`±15s` 跳转、倍速并与听书/视频播放互斥。
- **防慢源阻塞与账号隔离**：订阅列表缩略图走低优先级队列且不进入 SW 封面缓存，服务端对封面与缩略图实施短超时（6s 读 / 8s 调用）和同域 20 秒快速失败冷却，选中超时或不可达图源时不会阻塞书架或其他操作。个人订阅源、已读、收藏和站点登录态按账号隔离，管理员可将自己的订阅源设为公开供其他账号只读使用。

### 书源、规则与 AI

- **书源与分组管理**：兼容阅读 3 书源 JSON 和纯 JS 书源，支持分组筛选、订阅来源标记、批量选择与导入导出；内置「分组管理」弹窗，可快速重命名、合并或清理杂乱分组。管理员可预览变更后用「增量同步」或「覆盖同步」发布私有书源，按标签页导出私有或公共列表，也可单条或批量移除公共副本。
- **规则管理**：替换规则、字典规则和 TXT 目录规则支持从链接导入、订阅与定期刷新。正文净化替换规则在 JVM 上启用 `UNICODE_CHARACTER_CLASS` 对齐 Android ART/ICU 正则行为，避免通用净化规则误删纯中文段落。书源订阅由管理员管理，朗读引擎和规则订阅由创建者管理。

![书源管理页面，显示私有书源与公共列表标签、分组管理、导入导出和 AI 创建入口](docs/screenshots/book-sources.webp)

#### AI 检测、修复与创建书源

在「我的 → AI 模型」可配置 OpenAI 兼容服务。模型按账号保存，密钥加密存储。

- 在私有书源的「AI 检测」中点「开始检测」，依次检查搜索、详情、目录和正文。只有失败阶段会调用模型生成修复规则，通过复测后可比对规则差异再保存。需要执行确认的 JavaScript 会先展示代码，确认后重新校验。遇到站点验证时，先完成验证再重试。
- 有发现分类的私有书源可用「AI 检测发现」单独检查和修复指定分类的规则。批量检测也可从失败结果进入修复队列。
- 「AI 创建书源」根据带搜索表单的网站和测试书名生成规则，经四阶段校验后手动保存。

![AI 修复演示，显示四阶段校验和搜索列表选择器的修改前后差异](docs/screenshots/ai-repair.webp)

### 备份与还原

- 在「我的 → 备份与还原」使用本地 ZIP 或 WebDAV。阅读 App 兼容项包括书架、阅读进度、分组、书签、书源、规则、书源订阅以及订阅源与收藏（`rssSources.json`、`rssStar.json`）。网页版的订阅已读状态一并备份。还原的订阅源归当前账号，站点 Cookie 和登录信息需重新配置。
- 可选用独立的备份密码加密保存朗读引擎、AI 模型及其 API 密钥和订阅配置。还原时输入同一密码。
- 批量导入订阅源、刷新更新链接和还原备份共用同账号队列，每个账号最多一项运行、两项等待。本地上传和 WebDAV 拉取的 ZIP 会流式写入临时文件，每份上限 100 MiB，解压累计上限 256 MiB、最多 1,024 个条目，已识别的单文件上限 64 MiB。每个服务实例最多同时暂存四份 ZIP。

## 从源码构建与本地开发

如需用仓库源码构建，运行 `docker compose up -d --build legado-web browser`。如果使用自己 fork 发布的 GHCR 镜像，可在 `.env` 中设置 `LEGADO_IMAGE=ghcr.io/<用户名>/<仓库名>:latest`，并使用 `docker-compose.ghcr.yml`。

### 本地开发

需要 JDK 21、Node 22.12+。

```bash
# 后端（开发时用 18080 端口，与前端代理一致；数据在 ./data）
PORT=18080 ./gradlew :server:run

# 前端（5173 端口，/api 自动代理到 18080，可用 LEGADO_API 修改）
cd web && npm install && npm run dev
```

```bash
# 检查缺少的翻译；加 -- --write 自动补上繁体、把缺少英文的条目写到 scripts/i18n-todo.json
cd web && npm run i18n
```

打包成单个 jar（包含前端）：

```bash
./gradlew :server:buildFatJar -PwithWeb
java -jar server/build/libs/legado-web.jar
```

## 配置

`server/src/main/resources/application.yaml`，均可用环境变量覆盖：

| 环境变量 | 默认值 | 说明 |
| --- | --- | --- |
| `PORT` | 8080 | 端口 |
| `LEGADO_DATA_DIR` | ./data | 数据目录（SQLite 数据库、缓存、自动生成的 JWT 密钥） |
| `LEGADO_DB_TYPE` | sqlite | `sqlite` 或 `postgres` |
| `LEGADO_DB_URL` | - | JDBC 地址，如 `jdbc:postgresql://localhost:5432/legado` |
| `LEGADO_DB_USER` / `LEGADO_DB_PASSWORD` | - | PostgreSQL 账号 |
| `LEGADO_JWT_SECRET` | 自动生成 | JWT 密钥（更换后所有用户需重新登录） |
| `LEGADO_ENGINE_SECRET` | 自动生成 | 书源登录信息的加密密钥，保存在 `dataDir/.engine-secret`，迁移数据时请一并保留 |
| `LEGADO_CORS` | - | 允许跨域的前端地址（前后端分开部署时使用） |
| `LEGADO_AUTH_TRUSTED_PROXIES` | 空 | 登录和注册限流信任的反代 IP，以逗号分隔的 IPv4 或 IPv6 地址填写 |
| `LEGADO_SEARCH_CACHE_TTL_MINUTES` | 60 | 单书源搜索结果的内存缓存有效分钟数，`0` 禁用；按用户隔离，重启清空，总计最多 5000 条、每用户最多 500 条，按 LRU 淘汰 |
| `LEGADO_CAPTCHA_DISABLED` | false | 设为 `true` 时忽略“系统设置”里的人机验证（Cap 服务不可用、管理员登录不了时临时使用） |

Docker Compose 可在同目录 `.env` 中设置 `LEGADO_SEARCH_CACHE_TTL_MINUTES=60`；直接运行 jar 时通过进程环境变量设置。修改后重启生效。成功的空结果也缓存，失败和超时不缓存；编辑、删除、启停或重新导入书源（含订阅刷新）会清除该书源所有用户的缓存，“重新搜索”绕过读取并保存新结果。

### 入站反代与登录限流

两个 Compose 文件默认直接发布 Legado 的端口，可信代理列表为空。直接访问时，登录和注册按 Legado 实际看到的连接 IP 限流。

如果通过反代提供服务，且要按客户端分别限流，**请在升级并切换流量之前**设置 `LEGADO_AUTH_TRUSTED_PROXIES`。必须填写 Legado 的 TCP 连接实际看到的上一跳源 IP（容器或 NAT 转换后的地址），并列出转发链中其他受信任的代理地址。如果上一跳未列入，来自同一代理连接地址的客户端会共用一个 IP 限流计数。可信地址应专用于会正确写入转发头的代理流量；如果容器网关会把反代请求和直接访问映射到同一个源地址，请先让后端端口仅对反代开放。两个 Compose 文件均可从同目录 `.env` 读取此变量；`docker run` 用 `-e` 传入，直接运行 jar 时设置进程环境变量。配置后重新启动进程或重建容器。

在公网入口用实际客户端地址重写 `X-Forwarded-For`，例如单层 Nginx 使用 `proxy_set_header X-Forwarded-For $remote_addr;`。后续受信任的代理将它看到的上一跳地址追加到右侧。Legado 从右向左跳过受信任的代理，用遇到的第一个其他 IP 限流。无法从受信任的一侧确定客户端 IP 时，也按连接 IP 限流。以前使用 `X-Real-IP`、`True-Client-IP` 或 `Client-IP` 的部署，请让受信任的代理将经过验证的客户端地址写入 `X-Forwarded-For`。

## 代理、网站验证与网站账号

- 代理：管理员在后台“系统设置”的“代理”中维护代理列表（名称 + `http|socks4|socks5://[用户名:密码@]主机:端口`），可选全局代理和不走代理的网站（`主机名` 或 `*.后缀`）。每个书源在编辑页的“代理”中选择“跟随全局”“不使用代理”或列表中的某个代理；普通用户只能选列表里的名称，不能自己填地址。优先级：规则里写的 `proxy`（阅读的 `socks5://host:port@用户名@密码` 格式）> 书源设置 > 全局代理
- 书源请求、`webView` 和远程浏览器使用同一个代理，Cloudflare 等验证通过后的 Cookie（与出口 IP、User-Agent 绑定）才能继续使用。浏览器不支持带账号密码的 SOCKS 代理，此时浏览器相关的请求会直接报错，不会绕过代理
- 网站验证：书源请求遇到 Cloudflare 等的 JS 质询页时，自动用浏览器（需配置“浏览器调试地址”）打开同一网址等待通过，保存 Cookie 和浏览器的 User-Agent 后重试；同一网站同时只解一次。最多等约 45 秒仍未通过时，改为在远程浏览器弹窗中由用户手动完成，失败后一分钟内不再自动尝试
- 网站账号：在“我的 → 网站账号”中输入任意网址，用远程浏览器登录后保存 Cookie，书源请求会带上这些 Cookie；也可查看、删除已保存的 Cookie。Cookie 按用户分开保存。之后请求被重定向到登录页时会提示登录已失效

### 网站验证与 Cloak

启用 Cloak 需要在 Compose 的 `.env` 中配置 `CLOAKBROWSER_LICENSE_KEY` 并启动 `cloak` 服务。默认 Chromium 访问主页面收到 HTTP 401、403 或 418 且 Cloak 已配置时，界面会提示「切换到 Cloak 并记住此站点」。确认后会用 Cloak 重试。普通用户保存到「我的 → 我的 Cloak 站点」，管理员保存到全局站点列表。

若网站仍要求验证或登录，可在远程浏览器里按站点要求操作，再点「完成」保存会话。是否能继续访问由目标站点决定。下面用演示站点展示切换提示。

![默认浏览器遇到演示站点的访问验证，弹窗显示 Cloak 切换按钮及个人列表提示](docs/screenshots/cloak-switch.webp)

## 书源兼容性

网页版的兼容能力与限制：

- `webView:true`、`java.webView()`、`@webjs:` 与资源嗅探需要外部浏览器（Chrome DevTools Protocol）。资源嗅探模式下同样会在页面加载完成后按规则延迟执行书源 JS，并传递 `@webjs:` 的上一步 `result` 上下文与渐进等待。Compose 同时提供普通 Chromium（`browser`）和 Cloak（`cloak`，含 `--start-maximized` 与 `shm_size: 2gb`），默认地址预填为 `http://browser:9222` 和 `http://cloak:9222`。普通网页使用 Chromium；管理员在“使用 Cloak 的站点”配置全局域名，用户在“我的 → 我的 Cloak 站点”维护个人域名。精确域名只匹配自身，`*.example.com` 仅匹配子域名。已有自定义地址保留，旧空地址在设置页补齐后保存生效。Cloak 需要许可证，免费领取地址 https://cloakbrowser.dev/free ，填进 `.env` 的 `CLOAKBROWSER_LICENSE_KEY`，挂载的 `./cloak-data` 持久化许可证和浏览器。调试端口不映射到公网。
- [Cloak 切换提示](#网站验证与-cloak)针对主页面的指定 HTTP 状态码，200 验证页、429、5xx、子资源错误、DNS 和连接超时均不触发该状态码提示。Cloak 的自动网页与人工验证共用单任务队列，完成或取消会等旧上下文关闭后释放名额。Chromium 有独立的任务路径。
- `startBrowser` / `startBrowserAwait` 等打开的网页：默认下载网页在弹窗中显示；系统设置中开启“使用远程浏览器”后，在服务器的浏览器里打开并把画面实时传到弹窗中操作（同一时间只打开一个）
- `java.toast` 在登录、按钮操作、发现页中以提示弹出；`java.openVideoPlayer()` 支持唤起站内视频播放器；`getReadBookConfig` / `getThemeConfig` 返回默认值；`refreshBookInfo` / `refreshBookToc` / `refreshContent` 暂不自动刷新页面
- rar / 7z 解压不支持（zip 支持）；在线朗读引擎的登录界面（loginUi）暂不支持；PDF 只显示页面图像，不能选中文字、朗读
- 书源直接调用大多数 Android 专属类（`Packages.android.*`）的写法无法运行；常用的 `android.util.Base64` 以及漫画切图解密用到的无头 `android.graphics.*`（`Bitmap`、`BitmapFactory`、`Canvas`、`Matrix`、`Paint`、`Rect`、`RectF`）已提供兼容实现

### 订阅视频与音频兼容性

视频在点击播放时才取址。原版订阅源可直接使用正文里的 `<video src>`、`<source src>`、`<audio>` 或播客 `<enclosure>`。正文生成的视频播放器需要执行脚本时，若源启用了 `enableJs`，服务端可试着用源自己的播放器脚本取流。

脚本取址复用「默认浏览器」Chromium（152 或更新版本），每次创建独立的临时浏览器上下文。解析页面离线运行，由服务端代发受限的同源 GET/POST 并透传站点 Cookie。依赖第三方接口、外链脚本或 Android 专属能力的播放器可能仍不兼容。阅读正文中的脚本保持禁用。

临时浏览器上下文只隔离会话，不替代 Chromium 的进程沙箱。`152+` 是兼容性下限，不代表安全补丁已更新。公网多人实例请保持浏览器镜像更新，不要发布 CDP 调试端口，也不要给浏览器容器挂载宿主机敏感目录或 Docker socket。

播放发生媒体错误后会自动重新取流一次，仍失败可在播放器内点击重新解析。默认由服务端通过 HMAC 签名票据转发清单、分片、密钥和动态 HLS/音频流；站点支持跨域读取时可在播放器工具栏内手动切换「浏览器直连」，直连失败后可手动切回转发。

源作者也可以选用扩展字段 `ruleVideo`，用阅读规则直接从文章响应提取播放地址。例如 `"ruleVideo": "@css:a.episode@href"` 会按页面顺序读取剧集链接。相对地址按文章最终地址解析。结果须为 HTTPS，支持 `.m3u8` / `.mp4` 及返回 HLS 清单的动态地址。管理页会在导入时做本地规则预检，调试器可选择实际文章测试已保存的规则。

## 许可证

本仓库 fork 自 [kukume/legado-web](https://github.com/kukume/legado-web)。书源引擎代码移植自 [LegadoTeam/legado](https://github.com/LegadoTeam/legado)（GPL-3.0），本项目同样以 **GPL-3.0** 发布。JS 引擎 `htmlunit-core-js`（MPL-2.0 / Apache-2.0）的许可与源码说明见 `third_party/licenses/htmlunit-core-js/`。
