# ACCEPT-039：视频与短剧播放第 0 阶段能力核对与脱敏样本说明

- **审查基线**：`da75834783ae53059f16d34de7c6be4519495a1a`（`main`）
- **开发分支**：`feat/video-drama-playback`
- **核对日期**：2026-12-18

---

## 1. 书源行为静态核对与沙箱差异（脱敏）

基于本地参考书源（名称：`🍅大灰狼聚合5.11.14(vip完全版)`，标识：`大灰狼融合VIP5.0`；完整文件、上游域名、密钥与登录态均不入库）静态与沙箱核对结果：

| 规则段 | 核对行为 | 服务端兼容结论 |
| --- | --- | --- |
| `searchUrl` | 识别 `d:` / `d：` 切换 `tab="短剧"`，保留 `x:`/`t:`/`m:` 与 `@来源` | 搜索输入框与流式搜索透传原始关键词，禁止提前剥离前缀；前端仅在相关性打分/高亮展示时剥离前缀 |
| `exploreUrl` | 按源变量 `find_tab` / `find_source` 动态生成发现分类，短剧候选为 5 个来源 | 沿用现有发现规则执行器，不硬编码固定频道 |
| `ruleSearch` / `ruleExplore` | `bookUrl` 为 `data:;base64,<JSON>,{"type":"qingtian"}`，JSON 含 `book_id`/`sources`/`tab`/`url` | 原样保留 `bookUrl`，通过 `ShelfKind.decodeTab` 识别 `tab="短剧"/"视频"` → `video` |
| `ruleBookInfo.tocUrl` | 编码 `{"book_id","sources","tab","url"}` 为 `data:;base64,...,{"type":"qingtian2"}` | 复用 `RuleRunner.dataUrlPayload` 与 `POST /api/books/details` |
| `ruleToc.chapterList` | 安卓分支置 `book.type = 8`（与小说一致），苹果分支置 `book.type = 3` | 严禁将 `book.type == 8` 或 `3` 映射为视频；仍以 `tab` 为主判据 |
| `ruleToc.chapterUrl` | `sources == '卷'` 时直接返回 `item_id`（分卷标题）；其余返回 `data:;base64,<JSON>,{"type":"qingtian3"}`（含 `item_id`/`title`/`book_id`/`sources`/`tab`/`url`） | 分卷标记为 `isVolume=true` 不可播放；单集保留稳定 `item_id` 与原始 `chapterUrl` |
| `ruleContent.content` | 先 `try { java.deviceID(); device_type="苹果" } catch { java.androidId(); device_type="安卓" }`；向 `/content` 取 `data.content`；仅 `device_type == "安卓"` 分支组装 `播放直链：\n<content>` 并在 `book.durChapterIndex === chapter.index` 时调用 `java.startBrowser` | 默认沙箱同时存在 `deviceID` 与 `androidId`，因此实测默认命中 `"苹果"` 分支并直接返回 `data.content` 原值；提供请求级隔离的 `startBrowser` 捕获与可选单源安卓兼容上下文，不全局修改设备桥 |

### 必须先解决的三个差异核实

1. **环境探测**：`JsSandbox.kt` 默认同时提供 `java.deviceID()` 与 `java.androidId()`，导致规则进入 `"苹果"` 分支，直接吐出上游 `data.content`（直链或业务提示文案），跳过安卓专属的 `java.startBrowser("/online_video?...")`。因此解析器优先消费规则直接返回的合法媒体地址；仅当需要兼容特定书源安卓分支时，在单次视频解析上下文内支持可测试、可关闭的 `simulateAndroidDevice` 适配，绝不全局删除 `deviceID`。
2. **剧集身份**：安卓分支构造的 `/online_video?book_id=...&source=...&tab=...` 未携带 `item_id`，无法证明可定位到单集，因此统一判为 `kind="webpage", scope="series"`（前端文案「打开整剧播放页」），不伪造站内选集、自动连播或秒级续播。只有确认携带单集标识或经验证可定位单集时才返回 `scope="episode"`。
3. **浏览器桥**：`java.startBrowser` / `startBrowserAwait` / `openWeb` 仅在单次 `JsExecutionContext` 内记录候选地址，请求结束即销毁；同时为 `book.durChapterIndex` 与 `chapter.index` 注入本次用户选中的真实下标（不依赖 0），并对登录/验证类 URL 返回 `403 source_auth_required` 而非视频或播放页。

---

## 2. 第 0 阶段来源能力取样表

> **真实取样限制说明**：本机验证环境未配置该聚合书源的授权测试账号、Cookie 或付费会员凭据，遵循开发说明书「禁止未授权抓取、禁止绕过登录/付费、禁止伪造结果」原则，以下 5 个真实来源在本阶段标记为 **未验证（待验证）**，待用户在拥有授权账号的隔离环境实测后补填真实结果。

| 来源 | 搜索 / 发现 | 集数与选集核对 | 返回类别 | 电脑 / Android / iOS | 结论 |
| --- | --- | --- | --- | --- | --- |
| 番茄 | 待测（缺授权测试账号） | 待测 | 未知 | 待测 | 未验证 |
| YY短剧 | 待测（缺授权测试账号） | 待测 | 未知 | 待测 | 未验证 |
| 东梨短剧 | 待测（缺授权测试账号） | 待测 | 未知 | 待测 | 未验证 |
| 星芽短剧 | 待测（缺授权测试账号） | 待测 | 未知 | 待测 | 未验证 |
| 极速影视 | 待测（缺授权测试账号） | 待测 | 未知 | 待测 | 未验证 |

---

## 3. 可重复脱敏模拟书源与测试矩阵

已在 `server/src/test/kotlin/io/legado/server/VideoStage0FixtureTest.kt` 建立脱敏模拟书源与测试载荷（严格经过真实 `RuleRunner` + `JsSandbox`）：

- **载荷格式**：`data:;base64,<UTF-8 JSON>,{"type":"qingtian" | "qingtian2" | "qingtian3"}`
- **模拟单集覆盖**：
  - `item_id="101"`：45 秒横屏 MP4（直链，`.mp4`）
  - `item_id="102"`：120 秒竖屏 HLS（无扩展名入口 + 相对路径子清单 + TS 分片，支持拖动至 83 秒）
  - `item_id="103"`：30 秒竖屏 MP4（直链，`.mp4`）
  - 分卷项：`sources="卷"` → 标记为分卷不可播放
- **异常与边界响应覆盖**：
  - 整剧网页（`startBrowser` 产生 `/online_video?book_id=42&source=fixture&tab=短剧`，无 `item_id` → `scope="series"`）
  - 来源登录页（HTML 登录页 / 上游 401 / 登录提示文案 → `403 source_auth_required`，不触发本站退出登录）
  - 普通文本 / 空结果 → `422 no_playable_media`
  - 损坏媒体 → 前端媒体错误可恢复、不污染上次成功进度
  - 超时 → `504 source_timeout`（`retryable=true`）
  - 直链 + 网页双候选 → 优先已验证的单集媒体，直链失效时降级到获准网页入口
  - 单书源混合返回小说 / 漫画 / 听书 / 短剧 → 按各自载荷 `tab` 精确分类互不干扰
