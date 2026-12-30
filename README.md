# 阅读 Web（legado-web-remix）

可自托管的阅读 Web 应用，兼容阅读 3 的书源、订阅源和备份格式。可以在桌面或手机浏览器里读书、离线阅读、听书，也可以用订阅源浏览文章和播放视频。

本项目源自 [kukume/legado-web](https://github.com/kukume/legado-web)，书源引擎移植自 [阅读（LegadoTeam/legado）](https://github.com/LegadoTeam/legado)。服务端使用 Kotlin、Ktor 和 Exposed，支持 SQLite 和 PostgreSQL。前端使用 Vue 3、Vite、TypeScript、Pinia 和 Naive UI。

> 本项目不内置任何书源，只提供通用的规则解析工具。请遵守所在地法律，仅用于合法获取的内容。

[快速开始](#快速开始) · [功能](#功能) · [网站验证](#网站验证与-cloak) · [书源兼容性](#书源兼容性) · [从源码构建](#从源码构建与本地开发)

![桌面书架，显示本地图书封面、分组和阅读进度](docs/screenshots/bookshelf.webp)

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

升级时保留 `./data`。用 `docker run` 部署的，执行 `docker stop legado-web && docker rm legado-web` 后重新运行上面的命令。用 Compose 部署的，按 [Compose 文件](docker-compose.ghcr.yml) 开头的更新命令操作。升级后刷新旧网页，已安装的 PWA 可在「新版本已准备好」提示中点「立即刷新」，加载使用签名播放地址的新版播放器。

## 功能

### 书架与阅读

- **本地书籍与书架**：支持上传 EPUB、TXT、MOBI、AZW3、AZW、UMD、PDF。书架支持分组、书签和阅读统计，并在当前浏览器里按账号记住上次选中的分组。
- **阅读器与 PWA**：可自定义排版、背景图和亮度，也可导入阅读 App 的阅读样式。界面适配桌面和手机，提供简体中文、繁体中文和英文。通过 HTTPS 访问时可安装 PWA。在书籍详情点「离线下载」，断网时可继续读已下载的内容，联网后同步阅读进度。
- **进度同步与 OPDS**：支持多设备实时进度同步、与阅读 App 兼容的 WebDAV 阅读进度同步。OPDS 目录提供本地书籍和已缓存的在线书籍。

#### 应用图标

在「我的 → 应用图标」选用内置图标，或上传自己的 Logo。接受至少 192×192 像素、最大 5 MB 的 PNG、JPEG、WebP 或 SVG。更改只在当前设备生效，浏览器标签页会立即更新。iPhone 或 iPad 已添加到主屏幕的图标需要移除后重新添加。

![应用图标设置，显示预设图标、当前选中的青瓷和上传图片入口](docs/screenshots/app-icon.webp)

### 朗读、听书与章节视频

- **朗读**：支持浏览器语音、内置 Edge 朗读和自定义 HTTP TTS。可在「我的 → 朗读引擎」导入或订阅 HttpTTS JSON，手动刷新或开启每日更新。
- **整章连续播放**：在阅读器的「朗读设置」中，选择 Edge 或返回兼容 MP3 的 HTTP TTS 引擎，再打开「整章连续播放」。服务器用一条 MP3 流边合成边播放，播完一章后接续下一章，无需 FFmpeg。需要锁屏续听时可开启此模式，后台播放表现取决于设备和浏览器。默认使用逐段播放，返回其他音频格式的引擎请使用逐段模式。
- **音视频书源**：可在书架打开有声书或章节视频，按章节播放。章节音视频与订阅视频的服务端转发使用专用签名播放地址。

<img src="docs/screenshots/reader-read-aloud.webp" alt="手机阅读器高亮正在朗读的段落，面板中选择 Edge 并开启整章连续播放" width="320">

### 书源发现

在「发现 → 书源发现」可先按分组筛选，再搜索或选择支持发现的书源。点选该源提供的分类后浏览结果。分类和内容来自书源自己的规则，有些书源也会提供下拉框或按钮等操作。

![书源发现页面，显示分组、书源、分类和带封面的书籍结果](docs/screenshots/discover.webp)

### 订阅源

- **订阅源**：在「发现 → 订阅源 → 管理订阅源」添加 RSS 2.0 / Atom 地址，或通过 JSON 文件、链接和粘贴内容导入阅读 3 订阅源。支持文章分类、分页、已读状态、收藏、规则调试、站点登录表单和订阅源列表链接更新。
- **单页工具**：支持阅读 3 `singleUrl` 源，内联页面在隔离框中展示。页面中的 `legado://` 导入链接可交给站内导入流程确认。外部单页也可在新标签页打开。
- **订阅视频**：打开视频文章后点「解析并播放」，支持 HLS / MP4、选集和播放失败后重新取址。默认由服务端转发，站点支持跨域读取时可选择「浏览器直连」。部分原版脚本播放器可直接兼容，见[订阅视频兼容性](#订阅视频兼容性)。
- **账号隔离**：个人订阅源、已读、收藏和站点登录信息按账号保存。管理员可将自己的订阅源设为公开，供其他账号只读使用。

![订阅视频在深色界面中播放第二集，显示选集与浏览器直连选项](docs/screenshots/subscription-video.webp)

### 书源、规则与 AI

- **书源管理**：兼容阅读 3 书源 JSON 和纯 JS 书源，支持分组、订阅归属、批量选择及导入导出。管理员可预览变更后用「增量同步」或「覆盖同步」发布私有书源，按标签页导出私有或公共列表，也可以单条或批量移除公共副本。
- **规则管理**：替换规则、字典规则和 TXT 目录规则可从链接导入、订阅并刷新。书源订阅由管理员管理，朗读引擎和规则订阅由创建者管理。

![书源管理页面，显示私有书源与公共列表标签、分组、导入导出和 AI 创建入口](docs/screenshots/book-sources.webp)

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

网页版的限制：

- `webView:true`、`java.webView()`、资源嗅探需要外部浏览器（Chrome DevTools Protocol）。Compose 同时提供普通 Chromium（`browser`）和 Cloak，默认地址预填为 `http://browser:9222` 和 `http://cloak:9222`。普通网页使用 Chromium；管理员在“使用 Cloak 的站点”配置全局域名，用户在“我的 → 我的 Cloak 站点”维护个人域名。精确域名只匹配自身，`*.example.com` 仅匹配子域名。已有自定义地址保留，旧空地址在设置页补齐后保存生效。Cloak 需要许可证，免费领取地址 https://cloakbrowser.dev/free ，填进 `.env` 的 `CLOAKBROWSER_LICENSE_KEY`，挂载的 `./cloak-data` 持久化许可证和浏览器。调试端口不映射到公网。
- [Cloak 切换提示](#网站验证与-cloak)针对主页面的指定 HTTP 状态码，200 验证页、429、5xx、子资源错误、DNS 和连接超时均不触发该状态码提示。Cloak 的自动网页与人工验证共用单任务队列，完成或取消会等旧上下文关闭后释放名额。Chromium 有独立的任务路径。
- `startBrowser` / `startBrowserAwait` 等打开的网页：默认下载网页在弹窗中显示；系统设置中开启“使用远程浏览器”后，在服务器的浏览器里打开并把画面实时传到弹窗中操作（同一时间只打开一个）
- `java.toast` 在登录、按钮操作、发现页中以提示弹出；`getReadBookConfig` / `getThemeConfig` 返回默认值；`refreshBookInfo` / `refreshBookToc` / `refreshContent` 暂不自动刷新页面
- rar / 7z 解压不支持（zip 支持）；在线朗读引擎的登录界面（loginUi）暂不支持；PDF 只显示页面图像，不能选中文字、朗读
- 书源直接调用 Android 类（`Packages.android.*`）的写法无法运行（常用的 `android.util.Base64` 已提供兼容实现）

### 订阅视频兼容性

点「解析并播放」时才取址。原版订阅源可直接使用正文里的 `<video src>` 或 `<source src>`。正文生成的播放器需要执行脚本时，若源启用了 `enableJs`，服务端可试着用源自己的播放器脚本取流。

脚本取址复用「默认浏览器」Chromium（152 或更新版本），每次创建独立的临时浏览器上下文。解析页面离线运行，由服务端代发受限的同源 GET/POST。依赖第三方接口、站点登录态、外链脚本或 Android 专属能力的播放器可能仍不兼容。阅读正文中的脚本保持禁用。

临时浏览器上下文只隔离会话，不替代 Chromium 的进程沙箱。`152+` 是兼容性下限，不代表安全补丁已更新。公网多人实例请保持浏览器镜像更新，不要发布 CDP 调试端口，也不要给浏览器容器挂载宿主机敏感目录或 Docker socket。

播放发生媒体错误后会自动重新取流一次，仍失败可手动重试。默认由服务端签名转发清单、分片和密钥。「浏览器直连」由浏览器直接向上游请求媒体，失败后可手动切回转发。

源作者也可以选用扩展字段 `ruleVideo`，用阅读规则直接从文章响应提取播放地址。例如 `"ruleVideo": "@css:a.episode@href"` 会按页面顺序读取剧集链接。相对地址按文章最终地址解析。结果须为 HTTPS，路径以 `.m3u8` 或 `.mp4` 结尾。管理页会在导入时做本地规则预检，调试器可选择实际文章测试已保存的规则。

## 许可证

本仓库 fork 自 [kukume/legado-web](https://github.com/kukume/legado-web)。书源引擎代码移植自 [LegadoTeam/legado](https://github.com/LegadoTeam/legado)（GPL-3.0），本项目同样以 **GPL-3.0** 发布。JS 引擎 `htmlunit-core-js`（MPL-2.0 / Apache-2.0）的许可与源码说明见 `third_party/licenses/htmlunit-core-js/`。
