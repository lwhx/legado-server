# ACCEPT-040：视频与短剧播放第 1 阶段构建、验收与回滚演练记录

- **审查基线**：`da75834783ae53059f16d34de7c6be4519495a1a`（`main`）
- **开发分支**：`feat/video-drama-playback`
- **验证日期**：2026-12-18
- **适用范围**：第 0 阶段（核对与脱敏样本）+ 第 1 阶段（单源站内直链播放、独立视频播放器、进度与选集、回滚开关）。第 2 阶段（受控媒体转发/过期自动续签/跨设备冲突仲裁）与第 3 阶段（竖屏手势/长按倍速/画中画/智能预取）按计划延后，不在本阶段交付范围内。

---

## 1. 实现摘要与构建产物

### 1.1 前后端关键能力
- **视频分类与隔离**：`BookKind.VIDEO` 与 `ShelfKind.VIDEO` 独立于小说、漫画（`comic`）、听书（`audio`）与本地书（`local`）。识别严格以载荷 `tab`（短剧/视频）与 `bookSourceType == 2` 为准，不将聚合源 `book.type == 8/3` 误判为视频；同名小说与短剧在搜索结果中分离聚合。
- **视频解析接口（`POST /api/books/video`）**：
  - 校验会话与 CSRF、强制返回 `Cache-Control: private, no-store`、仅在当前会话与内存短时缓存内生效（会话隔离，退出后立即失效返回 `401 session_expired`）。
  - 严格归属校验与分卷拒绝（`400 invalid_episode`）、书源停用/登录拦截（`403 source_disabled / source_auth_required`，绝不返回 `401` 误踢本站登录）、上游纯文本或空内容（`422 no_playable_media`）、需私有请求头媒体（`422 unsupported_format`）、上游超时（`504 source_timeout`）。
  - 识别无扩展名 HLS（`EXTM3U` / `application/vnd.apple.mpegurl`）与 MP4；对未携带 `item_id` 的网页入口明确标注 `kind="webpage", scope="series"`（整剧网页入口），不伪造站内选集或秒级进度。
- **目录强制刷新支持**：`POST /api/books/chapters` 新增可选参数 `forceRefresh: Boolean = false`（完全向后兼容），在视频从书架打开或点击「刷新目录」时绕过 SQLite `book_toc_cache` 拉取上游最新目录，并在上游失败时平滑回退缓存目录。
- **数据兼容与旁路防护**：
  - 数据库以幂等迁移方式为 `book_progress` 新增 `episode_id`、`completed` 列，不破坏旧小说、漫画、听书毫秒进度、本地书及备份恢复；
  - 视频自动跳过正文缓存（`BookCacheService`）、小说 `bookProgress/*.json` 文件合并、替换净化与 TTS 朗读，且视频起播自动发送 `legado:stop-other-media` 停止其它音频/TTS，杜绝双声；
  - 新增 `videoEnabled` 独立功能开关（环境变量 `LEGADO_VIDEO_ENABLED` / 配置文件 `videoEnabled`，默认 `true`），通过 `GET /api/auth/session` 下发；关闭后 `POST /api/books/video` 返回 `503 video_disabled`，前端展示独立「视频播放功能已关闭」说明页，不误入小说阅读器且保留全部书架与观看记录。
- **前端播放器与按需拆包**：
  - 锁定 `artplayer@5.4.0` 与 `hls.js@1.7.5`，通过 `React.lazy(() => import('./VideoPlayerEntry'))` 惰性加载，未打开短剧时不加载播放器代码与样式；
  - `web/src/video-player.css` 严守全站主题 CSS 变量（`light / paper / dark` 自适应，零写死颜色，无 `createPortal`），播放器舞台 `isolation: isolate` 隔离 Artplayer 内部层级，移动端底部选集抽屉无遮挡；
  - 4 套语言文件（`zh-CN` / `zh-TW` / `en-US` / `ja-JP`）完整对齐；
  - PWA Service Worker（`web/dist/sw.js`）为 `/api/books/video` 与 `/api/video/` 生成 `NetworkOnly` 规则，不缓存私有解析结果与视频流。

### 1.2 生产构建分包实测（`npm --prefix web run build`）
- `dist/assets/VideoPlayerEntry-BY2GTfRi.js`：`35.31 kB`（gzip `10.61 kB`）
- `dist/assets/VideoPlayerEntry-D3Xs4hxn.css`：`7.57 kB`（gzip `1.62 kB`）
- `dist/assets/artplayer-1mIf-tpL.js`：`142.04 kB`（gzip `37.50 kB`）
- `dist/assets/hls-Bwc3XV2e.js`：`599.99 kB`（gzip `187.40 kB`）
- 主入口包 `dist/assets/index-DesM-knI.js` 未包含 Artplayer / HLS.js。

---

## 2. 自动化命令与测试结果

| 命令 | 结果 | 说明 |
| --- | --- | --- |
| `npm --prefix web run check` | **通过** | `tsc -b --pretty false` 零错误 |
| `npm --prefix web test` | **通过（504/504）** | 全量前端单测通过，含 `video-player.test.ts`、`shelf-kind-tag.test.ts`、`i18n-parity.test.ts`、`manga-reader.test.ts`、`reader-empty-chapters-guards.test.ts` |
| `npm --prefix web run build` | **通过** | 生成完整生产包与 `dist/sw.js`（已核对 `NetworkOnly` 规则） |
| `.\gradlew.bat :server:test --tests io.legado.server.VideoStage0FixtureTest --tests io.legado.server.VideoResolverAndRoutesTest -x :server:buildWeb --offline` | **通过（10/10）** | Stage 0 规则夹具 4 项 + Stage 1 后端分类/解析/权限/进度/回滚开关 6 项全绿 |
| `.\gradlew.bat :server:test -x :server:buildWeb --offline --continue`（对比干净 `da75834` 基线 worktree） | **0 回归** | 分支 855 用例（新增 10 项全过）；失败集合与干净基线 845 用例中的 58 个 Windows SQLite 文件锁/POSIX chmod 既有失败一致（1 例并发抖动 `LocalLibraryReviewRound3Test` 单独复跑通过） |
| 真实 Chromium 实时端到端测试（`ffmpeg 8.1.1` 自制 MP4/HLS + 嵌入式 Ktor 服务加载 `web/dist` + Chrome `159.0.8154.107`） | **通过（31/31）** | 覆盖 A01–A12 与关闭开关独立实例同库回滚演练，全程 0 未捕获页面异常 |
| `docker build -f Dockerfile.server -t legado-video:review .` | **未执行** | 本机 Windows 环境未安装 Docker / Docker Desktop |
| `npm --prefix web ci` | **未直接运行** | Windows 环境 `esbuild` postinstall 受限，按仓库 `AGENTS.md` 规范锁定锁文件并在既有环境完成 `check` / `test` / `build` |

---

## 3. A01–A12 首版验收清单实测记录（模拟素材）

> 模拟素材使用 `ffmpeg 8.1.1` 生成真实 H.264/AAC 视频：`ep1.mp4`（45s 640×360 横屏）、`ep2`（120s 360×640 竖屏无扩展名入口 HLS，含相对路径子清单与 30 个 TS 分片）、`ep3.mp4`（30s 360×640 竖屏），均经过真实 `RuleRunner`、`JsSandbox`、`/api/books/chapters` 与 `/api/books/video`。

| 编号 | 验收场景 | 状态 | 实测证据 |
| --- | --- | --- | --- |
| A01 | `d:` 与 `d：` 搜索、发现页进入、书架角标、混合类型隔离 | **通过（模拟源）** | `d:测试短剧` / `d：测试短剧` 均命中并显示「短剧」徽标；`x:测试小说` 不误标；搜索返回保留关键词；发现页短剧分类与书架均展示「短剧」角标 |
| A02 | 分卷不可播放、200+ 集分段、加书架与 MP4 实播/拖动/倍速 | **通过（模拟源）** | 详情页与选集栏分卷置灰不可点击；MP4 实播推进 `3.36s`（640×360），`+10s` 拖动至 `13.8s`，`1.5x` 倍速生效；200+ 集分段与重启持久化由单测及重启同库测试覆盖 |
| A03 | 第 1 集→第 2 集无后缀 HLS 实播与 390×844 移动布局 | **通过（模拟源）** | 无后缀 `/stream/ep2` 走 `hls.js` 实播推进 `3.40s`（360×640，时长 `120.0s`）；390×844 视口零横向溢出，移动端底部选集抽屉层级无遮挡 |
| A04 | 延迟第 1 集 1400ms，快速连切 1→2→3 并发隔离 | **通过（模拟源）** | 慢请求返回后未抢回播放，稳定停留在第 3 集（`30.0s`），无旧错误弹窗 |
| A05 | 第 2 集暂停 01:23 保存、不写小说进度文件、刷新续播与从头播放 | **通过（模拟源）** | `bookProgress/*.json` 文件数为 `0`；F5 刷新后自动展示「继续观看 01:23 / 从头播放」提示条；点击「从头播放」回零至 `0.53s` |
| A06 | 乱序旧保存拦截、清空观看记录保留书架 | **通过（模拟源）** | 迟到的第 1 集旧时间戳保存被拒绝，保留 `episodeId=102, positionMs=83000`；点击「清空观看记录」后书架仍保留该短剧 |
| A07 | 自动连播跳过分卷、末集不循环、自动播放拦截兜底 | **通过（模拟源）** | 第 1 集播完自动跳过「第二季（分卷）」进入第 2 集；第 3 集末集自然播完展示「已播完」且不循环回第 1 集；自动播放拦截降级按钮与重复 `ended` 守卫已由单测覆盖 |
| A08 | 整剧网页、HTML 登录页、纯文本与直链混合剧目 | **通过（模拟源）** | 整剧网页渲染「打开整剧播放页」（`rel="noopener noreferrer"`）；HTML 登录页返回 `403` 提示且不退出本站会话；纯文本展示明确失败卡与重试/换源；切回直链单集立即恢复播放 |
| A09 | 音视频互斥、离线不虚报已同步、恢复在线自动补传 | **通过（模拟源）** | 视频起播自动暂停外部 `<audio>`；离线态状态徽标显示「离线待同步」（绝不虚报「进度已同步」），恢复在线后自动重试并变为「进度已同步」 |
| A10 | 目录重排按稳定 `episodeId` 命中、单集下架不误套旧秒数 | **通过（模拟源）** | 目录重排后自动提示「剧集目录顺序已更新」并准确命中第 2 集且保留 `01:23` 断点；第 2 集下架后提示「上次观看的剧集已变更或下架」，播放位置保持 `0.1s` 未套用 `83s` |
| A11 | 旧库升级、小说/漫画/听书/本地书/备份兼容与旁路隔离 | **通过（单测+双实例）** | `VideoResolverAndRoutesTest` 实测升级前后音频毫秒进度、书架、备份兼容无损，且视频不会触发正文缓存（`BookCacheService` 与 `/bookshelf/cache` 均跳过） |
| A12 | 多会话隔离、`Cache-Control: private, no-store`、退出失效 | **通过（模拟源）** | 全部 19 次 `/api/books/video` 响应均携带 `private, no-store`；会话 B 未复用会话 A 缓存（上游抓取计数递增），退出后旧会话立刻返回 `401 session_expired` |
| 回滚演练 | 同库独立实例关闭 `videoEnabled=false` | **通过（模拟源）** | 关闭开关的独立实例（端口 `18082`）共享同库：`session.videoEnabled=false`，书架条目保留，点击播放进入「视频播放功能当前已关闭」提示页，绝不误入小说阅读器 |

---

## 4. 浏览器与真机验证矩阵

| 端别 | 环境 | 状态 | 说明 |
| --- | --- | --- | --- |
| 桌面 Chromium | Chrome `159.0.8154.107`（Windows，1280×800） | **已实测通过** | 模拟素材 MP4 + 无后缀 HLS + A01–A12 全绿 |
| 桌面移动视口模拟 | Chrome `159.0.8154.107`（390×844，`isMobile: true`） | **布局模拟通过** | 仅验证响应式布局与底部选集抽屉，不替代真机测试 |
| Android Chrome 真机 | — | **未实测** | 本机无物理 Android 设备 |
| iPhone Safari 真机 | — | **未实测** | 本机无物理 iOS 设备（`videoPlayback.ts` 已按原生 HLS / `playsInline` 分支实现，待真机实测验证） |

---

## 5. 指定书源 5 个真实来源核对结论

> 受限于本地环境无该聚合书源的授权测试账号、Cookie 或会员凭据，严格遵守「禁止未授权抓取、禁止绕过登录/付费、禁止伪造结果」原则，以下 5 个真实来源全部保持 **未验证**。

| 来源 | 搜索 / 发现 | 集数与选集核对 | 返回类别 | 电脑 / Android / iOS | 结论 |
| --- | --- | --- | --- | --- | --- |
| 番茄 | 未执行（缺授权测试账号） | 未执行 | 未知 | 未实测 | 未验证 |
| YY短剧 | 未执行（缺授权测试账号） | 未执行 | 未知 | 未实测 | 未验证 |
| 东梨短剧 | 未执行（缺授权测试账号） | 未执行 | 未知 | 未实测 | 未验证 |
| 星芽短剧 | 未执行（缺授权测试账号） | 未执行 | 未知 | 未实测 | 未验证 |
| 极速影视 | 未执行（缺授权测试账号） | 未执行 | 未知 | 未实测 | 未验证 |

---

## 6. 回滚步骤

1. **软回滚（零停库、保留数据）**：在部署配置中设置环境变量 `LEGADO_VIDEO_ENABLED=false`（或在 `config.json` 中设置 `"videoEnabled": false`）并重启容器。重启后 `POST /api/books/video` 返回 `503 video_disabled`，用户打开已收藏短剧仅见关闭提示，原有书架条目与观看进度完整保留，不会误入小说阅读器。
2. **镜像回滚**：切回基线 `da75834` 对应镜像。新增的 `book_progress.episode_id` 与 `book_progress.completed` 列均为可空追加列，旧版本查询只读取既有列，不会报错或破坏小说/漫画/听书数据。
