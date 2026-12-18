# ACCEPT-041：视频与短剧播放第 2 阶段与第 3 阶段验收记录

- **审查基线**：`da75834783ae53059f16d34de7c6be4519495a1a`（`main`）
- **开发分支**：`feat/video-drama-playback`
- **验证日期**：2026-12-18
- **交付范围**：
  - **第 2 阶段（扩展兼容性）**：受控视频媒体转发（默认关闭）、RFC 8216 标准 HLS 清单重写、过期地址单次自动续签、1s/3s 退避重试、逐集观看历史与跨设备版本冲突仲裁、清空记录重置代数防复活、并发限流与脱敏诊断；
  - **第 3 阶段（优化手机操作）**：竖屏上下滑切集（12% 视口阈值 + 边缘与抽屉排除）、长按临时 2x 倍速、3x 倍速、PiP 能力探测与不支持自动隐藏、实体音量键提示、受控下一集预解析（默认省流关闭）与无障碍增强。

---

## 1. 阶段交付与关键落点

### 1.1 第 2 阶段（提交 `0adc4a0`）
- **受控媒体转发（默认关闭）**：[VideoMediaProxy.kt](../../server/src/main/kotlin/io/legado/server/VideoMediaProxy.kt)、[ServerConfig.kt](../../server/src/main/kotlin/io/legado/server/ServerConfig.kt)、[ConfigFile.kt](../../server/src/main/kotlin/io/legado/server/ConfigFile.kt)
  - 全局默认关闭（`LEGADO_VIDEO_PROXY_ENABLED` / `video.proxy_enabled` 默认 `false`），仅对后台显式配置了域名、端口与协议白名单的书源签发短期会话绑定句柄（`GET/HEAD /api/video/media/{handle}`），严禁开放任意 URL 代理；
  - 首次请求与每一跳重定向均重检协议、端口、白名单域名及 DNS 解析 IP（阻断本机、私网、链路本地、CGNAT、IPv6 ULA 与云元数据 `169.254.169.254`）；
  - 严格请求头隔离：仅注入书源获准的 `User-Agent` / `Referer` / 同域授权上游 Cookie，绝不透传本站会话 Cookie、Authorization 或任意客户端头，绝不回传上游 `Set-Cookie`；
  - MP4 零落盘流式透传，支持 `HEAD`、单段 `Range`（`200`/`206`/`416`）与客户端断开立即中止上游下载；
  - RFC 8216 标准 `HlsPlaylistRewriter` 逐行与属性列表解析（非简单全局正则替换），覆盖主清单、相对路径、变体、`#EXT-X-MEDIA` 音轨/字幕、`#EXT-X-MAP` 初始化段、`#EXT-X-I-FRAME-STREAM-INF` 与 `#EXT-X-BYTERANGE`，保留查询参数；遇到非 `METHOD=NONE` 的 `#EXT-X-KEY` / `#EXT-X-SESSION-KEY`（AES/DRM）立即返回 `422 unsupported_format`；
  - 会话级并发保护（默认单会话 1 条活动主流 + 4 条 HLS 分片并发，超限返回 `429 video_busy` + `Retry-After`）、登出/改源立即撤销句柄（`401 session_expired`），以及脱敏运行诊断接口 `GET /api/video/diagnostics`（不记录正文、密钥或完整 URL）；
  - 设置项沿用现有网页后台（[WebDavSettingsPage.tsx](../../web/src/WebDavSettingsPage.tsx) 新增「视频与短剧受控转发（默认关闭）」区块）。
- **过期续签与退避重试**：[videoPlayback.ts](../../web/src/videoPlayback.ts)、[videoProgress.ts](../../web/src/videoProgress.ts)、[VideoPlayerScreen.tsx](../../web/src/VideoPlayerScreen.tsx)
  - 媒体播放中收到 `410/403`（含 HLS.js 分片加载返回 `410/403`）或过期时间窗口内中断时，按原集仅自动重解析 1 次（`forceRefresh: true`）并无缝恢复原播放秒数；
  - 解析超时或临时 5xx 异常最多自动重试 2 次（`1s`、`3s` 退避），权限拒绝/登录失效/格式不支持/用户取消绝不循环重试，切集或卸载立即取消挂起定时器。
- **逐集观看历史与跨设备冲突仲裁**：[DatabaseSchema.kt](../../server/src/main/kotlin/io/legado/server/DatabaseSchema.kt)、[Database.kt](../../server/src/main/kotlin/io/legado/server/Database.kt)、[Routes.kt](../../server/src/main/kotlin/io/legado/server/Routes.kt)
  - 新增 `video_episode_history` 与 `video_series_revision` 表（SQLite / PostgreSQL 兼容 DDL，重复启动幂等，升级与回滚无需删库）；
  - `PUT /api/reading-progress` 对视频按 `baseRevision` 与 `resetRevision` 校验：同设备串行发送时动态读取最新 `serverRevision` 避免自冲突；另一台设备已推进版本时返回 `409 progress_conflict`，前端弹出「采用最新进度 / 保留本机进度」提示条，绝不按最大集数或最大秒数强行覆盖；清空记录同步清空逐集历史并递增 `reset_revision`，拦截旧设备清空前的离线补传。

### 1.2 第 3 阶段（提交 `1e052c8`）
- **移动端手势与倍速**：[videoGestures.ts](../../web/src/videoGestures.ts)、[VideoPlayerScreen.tsx](../../web/src/VideoPlayerScreen.tsx)、[video-player.css](../../web/src/video-player.css)
  - 按实际视频宽高（`height > width * 1.05`）自动启用/建议竖屏滑切模式；上滑下一集、下滑上一集，要求纵向位移超过视口高度 `12%`（最低 `60px`）且纵向明显大于横向（`>= 1.6x`），单次手势只切一集；
  - 严格排除进度条/控制栏（`.art-bottom`/`.art-progress`/`.video-control-bar`）、24px 系统屏幕边缘、选集抽屉（`.video-episode-panel`）与所有按钮/表单控件；
  - 长按播放区（`>= 350ms`、位移 `< 10px`）触发临时 `2x` 快进并显示浮标，松手、`pointercancel`、窗口失焦或切后台立即恢复原倍速；倍速档位扩展至 `0.5x ~ 3x`。
- **能力探测、受控预解析与无障碍**：
  - 画中画（PiP）经 `detectPipSupport` 探测（覆盖标准 `requestPictureInPicture` 与 Safari `webkitSupportsPresentationMode`），不支持时自动隐藏按钮；
  - iOS / iPadOS 等只读音量设备展示实体音量键提示；
  - 下一集预解析默认关闭（省流），开启后仅预解析元信息且在省流模式（`saveData`）、弱网（`slow-2g/2g/3g`）、页面隐藏或当前集缓冲/错误时自动停用，绝不挂载第二个播放器、不改进度、不操作书架、不触发外跳；
  - 移动端抽屉具备 `role="dialog"` / `aria-modal="true"` 与打开/关闭焦点管理，当前集带 `aria-current="true"`，页面配备 `aria-live="polite"` 无障碍播报区，CSS 支持 `prefers-reduced-motion: reduce` 且保持零硬编码颜色。

### 1.3 说明书细项补齐（§02 / §03 / §04.1 / §07）
- **单源安卓分支兼容配置暴露（§02）**：[ServerConfig.kt](../../server/src/main/kotlin/io/legado/server/ServerConfig.kt)、[ConfigFile.kt](../../server/src/main/kotlin/io/legado/server/ConfigFile.kt)、[Application.kt](../../server/src/main/kotlin/io/legado/server/Application.kt)、[WebDavSettingsPage.tsx](../../web/src/WebDavSettingsPage.tsx)
  - 支持 `LEGADO_VIDEO_ANDROID_COMPAT_SOURCES`、`config/config.yaml` 中 `video.android_compat_sources` 以及 `#webdav` 后台动态增删，默认空集，仅对命中书源在单次隔离解析上下文回退安卓分支。
- **HTTPS 混合内容显式前置拦截与获准来源页回退（§04.2 / §07）**：[videoPlayback.ts](../../web/src/videoPlayback.ts)、[VideoResolver.kt](../../server/src/main/kotlin/io/legado/server/VideoResolver.kt)、[VideoPlayerScreen.tsx](../../web/src/VideoPlayerScreen.tsx)
  - `isMixedContentBlockedUrl` 在 HTTPS 页面挂载明文 HTTP 直链前直接拦截，展示明确引导（启用受控转发 / 打开获准来源页 `fallbackPageUrl` / 换源）；直链失败同样保留获准来源网页入口。
- **可内嵌网页源隔离 `iframe` 预览（§04.1）**：[VideoMediaProxy.kt](../../server/src/main/kotlin/io/legado/server/VideoMediaProxy.kt)、[VideoResolver.kt](../../server/src/main/kotlin/io/legado/server/VideoResolver.kt)、[VideoPlayerScreen.tsx](../../web/src/VideoPlayerScreen.tsx)
  - 默认关闭；仅当书源在后台「隔离 iframe 预览白名单」启用精确 HTTPS 域名（拒绝通配符 `*` 及内网地址）时下发 `embedAllowed: true`；前端由用户主动切入，严格声明 `sandbox="allow-scripts allow-forms allow-presentation"`（**严禁 `allow-same-origin`**）+ `referrerPolicy="no-referrer"`，嵌入失败自动保留外部新标签页入口，绝不伪造播放事件或进度。
- **无 `tab` 频道窄适配、手选书架类型锁定与跨源不确定确认（§02 / §03）**：[ShelfKind.kt](../../server/src/main/kotlin/io/legado/server/ShelfKind.kt)、[BookKind.kt](../../server/src/main/kotlin/io/legado/server/BookKind.kt)、[Database.kt](../../server/src/main/kotlin/io/legado/server/Database.kt)、[videoProgress.ts](../../web/src/videoProgress.ts)、[sourceSwitch.tsx](../../web/src/sourceSwitch.tsx)、[main.tsx](../../web/src/main.tsx)
  - 无 `tab` 载荷频道（如未确证的 `毒舌影视`/`NT动漫`）默认绝不误判为视频；提供 `LEGADO_VIDEO_VERIFIED_CHANNELS` / `video.verified_channels` 与后台白名单，仅在样本人工确证后窄范围开启；
  - `book_shelf` 幂等补列 `book_kind_manual`，书架「编辑书籍信息」支持手动指定内容类型并锁定（重启回填与静默修正均不覆盖）；历史未锁定条目含视频信号时，打开前弹窗二次确认；
  - 视频跨来源换源新增 `remapVideoEpisodeAfterSourceSwitch`（支持稳定 `item_id`、标题及纯集号 `第 N 集`/`EP0N` 精确对齐），匹配不确定时在落库前弹出目标集选择器要求用户确认。

---

## 2. 自动化测试与实时 Chromium E2E 结果

| 验证项 | 结果 | 实测详情 |
| --- | --- | --- |
| `.\gradlew.bat :server:test --tests io.legado.server.Video* --tests io.legado.server.ShelfKindTest -x :server:buildWeb --offline` | **通过（14/14 视频 + 全量 ShelfKind）** | 覆盖 Stage 0 规则夹具（4 项）、Stage 1 解析/鉴权/回滚（6 项）、Stage 2 HLS 重写/加密拒绝/受控转发全链条/跨设备 409 冲突/重置防复活（3 项）及 4 处细项配置/白名单/窄适配/手选锁（1 项） |
| `npm --prefix web run check` | **通过** | `tsc -b --pretty false` 零错误 |
| `npm --prefix web test` | **通过（509/509）** | 全量前端单测通过，含 `video-player.test.ts`（含第 2 阶段自冲突序列化与 4 处细项安全/重映射/确认回归测试）、`video-stage3-gestures.test.ts`、`i18n-parity` 与 `reader-empty-chapters-guards` |
| `npm --prefix web run build` | **通过** | `VideoPlayerEntry-DFYD_kzw.js` `54.09 kB`、`artplayer` `142.04 kB`、`hls` `599.99 kB` 独立按需拆包；`dist/sw.js` 排除 `/api/books/video` 与 `/api/video/` |
| 实时 Chromium E2E（第 2/3 阶段，`Chrome 159.0.8154.107` + 嵌入式 Ktor + `ffmpeg 8.1.1` MP4/HLS） | **通过（17/17）** | 全部通过且 0 未捕获页面异常，详见下表 |
| 30 分钟连续播放与 30 次切集长稳压测（§08.2 第 2 阶段追加） | **未执行** | 需独立长时压测环境按 30 分钟采样内存/CPU/流量，本次仅完成功能与短时并发验证 |
| `docker build -f Dockerfile.server -t legado-video:review .` | **未执行** | 本机 Windows 宿主未安装 Docker / Docker Desktop |

### 第 2/3 阶段实时 Chromium E2E 17 项实测明细
- `S2-proxy-default-off`：受控转发默认关闭（`enabled=false, effectiveEnabled=false`）。
- `S2-proxy-allowlist-ui`：在现有 `#webdav` 后台设置页开启受控转发并保存书源白名单（`127.0.0.1:18181` + `Referer: https://stage2-ref.test/`）。
- `S2-proxy-mp4-playback`：防盗链 MP4 通过 `/api/video/media/{handle}` 流式实播成功（`640×360`，客户端不可见真实上游地址）。
- `S2-proxy-hls-playback`：竖屏无扩展名 HLS 清单与子分片全部经 `/api/video/media/{handle}` 重写实播成功（`360×640`）。
- `S2-expiry-auto-refresh`：播放中分片返回 HTTP `410` 触发单次自动重解析（总计 2 次解析、2 个独立句柄）并无缝恢复至 `68.1s`。
- `S2-cross-device-conflict`：模拟另一台设备推进版本后触发 `409 progress_conflict`，弹出「采用最新进度 / 保留本机进度」横幅，点击「采用最新进度」平滑切至第 3 集 `18.0s`。
- `S2-diagnostics-sanitized`：诊断接口记录 `forwardedBytes=38663027`、`totalRequests=53`、`avgTTFB=2ms`，返回内容不含任何上游 IP/路径。
- `S3-3x-speed`：`3x` 倍速生效（`playbackRate=3`）。
- `S3-pip-capability`：PiP 按钮严格按 `document.pictureInPictureEnabled` 自动显隐。
- `S3-controlled-prefetch`：预解析默认关闭；开启后静默预解析下一集（客户端解析计数 `1 -> 2`），页面始终仅 1 个 `<video>`。
- `S3-portrait-auto-detect`：`360×640` 竖屏视频在 `390×844` 移动视口自动激活竖屏滑切。
- `S3-longpress-2x`：长按触发「长按 2x 快进中」（`2x`），松手立即恢复 `1x`。
- `S3-edge-guard`：左侧 10px 系统边缘起步滑动被拦截，不误切集。
- `S3-drawer-exclusion-and-a11y`：移动端抽屉具备 `role="dialog"`、`aria-modal="true"`、`aria-live="polite"`、`aria-current="true"`，抽屉内纵向滑动不误切集。
- `S3-portrait-swipe-up` / `S3-portrait-swipe-down`：竖屏上滑超过视口 12% 单次切至第 3 集并起播，下滑单次切回第 2 集。
- `S23-no-page-errors`：全程 0 未捕获页面异常。

---

## 3. 真机与真实书源限制（如实披露）

- **设备实测矩阵**：
  - 桌面 Chromium（`Chrome 159.0.8154.107`，`1280×800`）：**已实测通过（模拟素材）**；
  - 桌面移动视口模拟（`390×844`）：**仅布局与指针手势模拟通过**（不替代真机测试）；
  - Android Chrome 真机：**未实测**（本机无连接物理设备）；
  - iPhone Safari 真机：**未实测**（本机无连接物理设备）。
- **指定 5 个真实来源（`番茄 / YY短剧 / 东梨短剧 / 星芽短剧 / 极速影视`）**：仍全部标记为 **未验证**（本地无授权测试账号/Cookie，禁止未授权抓取与伪造结果）。
- **生产部署与推送**：开发分支已推送至 `origin/feat/video-drama-playback`，**未合并 `main`**、未部署生产 VPS、未触碰生产数据库与数据卷。
