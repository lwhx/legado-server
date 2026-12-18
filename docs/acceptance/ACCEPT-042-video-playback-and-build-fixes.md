# ACCEPT-042：视频播放与构建修复验收报告（基于 `cb2fc22` 任务书）

- **复审基线**：`cb2fc22db5ddaee4dd544feda33cc476dd908b6e`（`main`）
- **验证日期**：2026-12-18
- **本机环境**：Windows（NTFS）、OpenJDK Temurin `21.0.13.1+2-LTS`、Gradle `8.14.4`、Node `v26.7.0` / npm `11.19.0`、Chrome `159.0.8154.107`、FFmpeg `8.1.1`；本机未安装 Docker。
- **范围与约束核查**：
  - `compose.server.yml`、`Dockerfile.server` 均未改动，保留 `38080:8080`、`./data:/data` 与 `./books:/books:ro`；
  - 视频受控媒体转发仍默认关闭（`LEGADO_VIDEO_PROXY_ENABLED` / `video.proxy_enabled` 默认 `false`）；
  - 未删库、未重导小说库、未改动生产 VPS；**未推送远端 / 未发布镜像**（待仓库所有者另行授权）。

---

## 1. 逐项状态总览

| 编号 | 优先级 | 状态 | 说明与验证介质 |
| --- | --- | --- | --- |
| **B1** | P0 | **通过** | 修复前确定性复现 `POSTGRES 表数量 expected:<32> but was:<34>`；修复后 `MultiEngineDbTest` 16/16 通过，覆盖 34 表独立清单、SQLite 建表与旧库升级、二次启动历史保留、视频表主键与 `idx_video_episode_history_book` 索引。 |
| **B2** | P0 | **通过（已确定性复现并根治）** | 根因置信度 **高（100% 栈帧确证）**：定向 25 轮复现红测确定性触发 CI 同款 `kotlinx.coroutines.test.UncaughtExceptionsBeforeTest`，`Suppressed` 栈帧直指 `LocalLibraryService.parseWorkerLoop:1945 -> checkDiskSpaceTransition:3109 -> getSettings -> Database.connect:81 (IllegalStateException: Database is closed)`，系 `stop()` 仅异步 `scope.cancel()` 未等待协程退出即 `db.close()` 所致。结构化停机 `scopeJob.cancel() + join()` 修复后：单类连跑 **5/5 通过**（stderr 零异常），全量 `--no-daemon` 跑 **2/2 轮**均无 `UncaughtExceptionsBeforeTest`。 |
| **V1** | P1 优先 | **通过** | 模拟请求单测（`video-reliability.test.ts`）+ 后端负例测试（`VideoStage2ProxyAndHistoryTest`）+ 真实 Chromium 159 `window online` 事件与 Ktor/SQLite 联调通过。 |
| **V2** | P1 | **通过** | 后端换源事务与测试（`Database.kt` / `Routes.kt` / `VideoStage2ProxyAndHistoryTest`）+ 保存器归属隔离单测 + 真实 Chromium 159 `A(83s)→B(15s)→A(83s)` 往返换源联调通过；同时修复了 `Routes.kt` 换源漏传 `bookKind` 导致视频误判小说并入小说缓存、及 `sourceSwitch.tsx` 同会话缺少已切离旧源两处真实缺陷。 |
| **V3** | P1 | **通过** | 两阶段清空保存器单测 + 真实 Chromium 159 `DELETE 500` 失败保版本、`DELETE 204 + seeked/visibilitychange/pagehide/退出` 全空且保书架、清空前旧队列不复活、重播恢复记录联调通过。 |
| **V4** | P1 | **通过** | 真实 Chromium 159 + 自制 3 集素材联调通过：第 2 集 124s 相对分片 HLS 播至 83s；第 3 集解析 200 但媒体 500 失败后退出仍保留第 2 集 83s；第 3 集真实起播后正常更新；末集自然播完退出保留 `completed=true`。 |
| **V5** | P1 | **通过** | `readyGate` 单测 + 真实 Chromium 159 延迟 1300ms `GET /api/video/history`（返回第 1 集）同时抢点第 3 集，在 **桌面端（1280×800）** 与 **窄屏移动端抽屉（390×844）** 双视口均保持第 3 集不回跳。 |
| **V6** | P2 | **通过** | 真实 Chromium 159 联调通过：关闭连播第 1 集播完 + 重复 `ended` 停留；点「重新播放」并开启连播后第二次自然播完顺利进第 2 集（未跳集）；末集重播再次播完停在「已播完」并保留完成态。 |
| **R1（自制素材）** | 验收 | **通过（可控自制 3 集素材）** | FFmpeg 生成第 1 集 MP4（3s 蓝）、第 2 集 124s 绿 HLS（含 31 个相对路径 `.ts` 分片，实播加载 17 个分片）、第 3 集 MP4（3s 红，支持 200+媒体 500 失败与成功双模式），驱动真实 Chromium 159 + Ktor/SQLite 通过全部 V1–V6 且 0 页面未捕获异常。 |
| **R1（5 个真实来源 & 真机）** | 验收 | **未运行（无授权账号/物理真机）** | 番茄短剧 / YY短剧 / 东梨短剧 / 星芽短剧 / 极速影视及 Android Chrome / iPhone Safari 真机全部维持 **未验证**，未放宽授权或网络限制。 |
| **Docker 镜像构建** | 构建 | **未运行（本机无 Docker）** | Windows 宿主未安装 Docker / Docker Desktop（`where.exe docker` 无可执行文件），未宣称镜像已构建或发布。 |

---

## 2. 逐项修复前后证据与涉及文件

### B1：数据库结构契约测试
- **修改文件**：[MultiEngineDbTest.kt](../../server/src/test/kotlin/io/legado/server/MultiEngineDbTest.kt)
- **修复前**：运行 `:server:test --tests io.legado.server.MultiEngineDbTest` 失败于第 142 行：`AssertionError: POSTGRES 表数量 expected:<32> but was:<34>`。
- **修复后**：
  - 独立维护 34 张表 `EXPECTED_TABLES`（末尾追加 `video_episode_history`、`video_series_revision`），移除硬编码 32 并校验无重复、数量、集合及 `idx_video_episode_history_book`；
  - 新增 SQLite 建表与旧库升级测试（先删两张视频表模拟旧库 → 首次升级自动建表并保留旧书架与小说进度 → `pragma table_info` 校验主键列 `(user_scope, source_id, book_url, episode_id)` 与 `(user_scope, source_id, book_url)` 及 `idx_video_episode_history_book` → 二次重启幂等读取历史小说与视频进度）；
  - 结果：**16/16 通过**。

### B2：本地书库测试异步未捕获异常
- **修改文件**：[LocalLibraryService.kt](../../server/src/main/kotlin/io/legado/server/LocalLibraryService.kt)、[AutoCacheScheduler.kt](../../server/src/main/kotlin/io/legado/server/AutoCacheScheduler.kt)、[BackupExportScheduler.kt](../../server/src/main/kotlin/io/legado/server/BackupExportScheduler.kt)、[SubscriptionService.kt](../../server/src/main/kotlin/io/legado/server/SubscriptionService.kt)、[BookCacheService.kt](../../server/src/main/kotlin/io/legado/server/BookCacheService.kt)、[LocalLibraryReviewRound3Test.kt](../../server/src/test/kotlin/io/legado/server/LocalLibraryReviewRound3Test.kt)
- **修复前证据**：新增 25 轮 `service.start() -> finally { service.stop(); db.close() }` 紧接 `testApplication` 的定向红测，确定性失败于 `kotlinx.coroutines.test.UncaughtExceptionsBeforeTest`（与 CI JAR 任务 #154962178279 完全一致），XML 报告 `Suppressed` 栈帧精确指向：
  `java.lang.IllegalStateException: Database is closed` at `Database.connect(Database.kt:81)` ← `LocalLibraryStore.getSettings(LocalLibraryStore.kt:66)` ← `LocalLibraryService.checkDiskSpaceTransition(LocalLibraryService.kt:3109)` ← `LocalLibraryService.parseWorkerLoop(LocalLibraryService.kt:1945)` ← `LocalLibraryService$start$3.invokeSuspend(LocalLibraryService.kt:262)`。
- **修复方式**：为上述 5 个后台协程服务引入显式 `scopeJob = SupervisorJob()`，在 `stop()` 中 `cancel()` 全部任务及 `scopeJob` 后同步 `runBlocking { withTimeoutOrNull(...) { scopeJob.join() } }`，确保所有 IO 协程退出后再返回给 `db.close()`。未使用 `sleep`、未吞异常、未改动生产书库扫描/解析逻辑。
- **修复后证据**：
  - `LocalLibraryReviewRound3Test` 单类连续跑 **5 次：5/5 全部通过**（18/18 用例，XML stderr 零 `Database is closed` / 零 `Exception in thread`）；
  - 全量 `:server:test --rerun --no-daemon` 连续跑 **2 轮：2/2 轮** `LocalLibraryReviewRound3Test` 零失败。

### V1：统一离线补传，保留原始操作与失败记录
- **修改文件**：[offlineStorage.ts](../../web/src/offlineStorage.ts)、[api.ts](../../web/src/api.ts)、[main.tsx](../../web/src/main.tsx)、[VideoPlayerScreen.tsx](../../web/src/VideoPlayerScreen.tsx)、[videoProgress.ts](../../web/src/videoProgress.ts)、[Models.kt](../../server/src/main/kotlin/io/legado/server/Models.kt)、[Auth.kt](../../server/src/main/kotlin/io/legado/server/Auth.kt)、[Database.kt](../../server/src/main/kotlin/io/legado/server/Database.kt)、[Routes.kt](../../server/src/main/kotlin/io/legado/server/Routes.kt)
- **要点**：新增单次原始 PUT `api.putReadingProgressRaw`（失败必抛错、不入队、不改 `updatedAt`、不递归刷新、绝不自动 `forceOverwrite`）；队列条目带不可变 `opId` 与 `accountScope`，按 `(accountScope, sourceId, bookUrl)` 单飞串行，仅按 `expectedOpId` 删除已确认条目，5xx/429 保留原记录有限重试，409 标记 `conflictPaused` 停循环，服务端清空拒绝返回 `resetRejected=true` 丢弃旧条目并刷新真实状态，旧版无版本号视频条目补传前先查 `/api/video/history` 防静默覆盖。

### V2：换源隔离新旧作品与历史恢复
- **修改文件**：[Database.kt](../../server/src/main/kotlin/io/legado/server/Database.kt)、[Routes.kt](../../server/src/main/kotlin/io/legado/server/Routes.kt)、[sourceSwitch.tsx](../../web/src/sourceSwitch.tsx)、[videoProgress.ts](../../web/src/videoProgress.ts)、[VideoPlayerScreen.tsx](../../web/src/VideoPlayerScreen.tsx)
- **要点**：
  - 服务端 `Routes.kt` 换源时若请求未显式带 `bookKind`，回退旧书架项的 `rawBookKind`，避免视频换源被误判成 `novel` 并送入小说缓存；`Database.switchBookshelf` 对视频换源保留旧源独立的 `reading_progress` / `video_episode_history` / `video_series_revision` 并传递 `book_kind` 与 `book_kind_manual`（非视频维持既有契约）；
  - 前端 `sourceSwitch.tsx` 提交 `bookKind` 并采信服务端返回的 `alternateSources`（含刚切离的旧源）；
  - 前端 `VideoProgressSaver` 绑定 `owner: { sourceId, bookUrl }` 并支持 `dispose()` 阻断旧源延迟回调；换源前先暂停并落库 A，失败保留 A 原状，成功后为 B 新建独立保存器并拉取 B 自己的 `GET /api/video/history`，仅当 B 自身确认同一集时恢复其秒数。

### V3：清空观看记录两阶段确认与防写回
- **修改文件**：[videoProgress.ts](../../web/src/videoProgress.ts)、[VideoPlayerScreen.tsx](../../web/src/VideoPlayerScreen.tsx)
- **要点**：重复点击去重锁 `clearingInFlightRef`；清空前 `pauseForClear()` 暂停写入但不猜测 `+= 1`；`DELETE 204` 后重读 `GET /api/video/history` 采信真实版本号并进入 `clearedAwaitingPlayRef`（忽略程序性 `seekTo(0)`、`pause`、`visibilitychange`、`pagehide`、退出卸载写入）；5xx 明确失败恢复原快照与原版本；超时或取版本失败进入 `reconcileRequired` 禁止盲写。

### V4–V6：播放器事件时序（确认播放 / 意图优先 / 周期重播）
- **修改文件**：[videoPlayback.ts](../../web/src/videoPlayback.ts)、[VideoPlayerScreen.tsx](../../web/src/VideoPlayerScreen.tsx)
- **要点**：
  - **V4**：严格分离 `selectedIndex`、`activeAttemptRef`、`confirmedEpisodeRef`，仅在 `playing` + 必要初始定位完成 + 有效画面或时间推进后晋升已确认快照；区分程序性 seek 与用户拖动；退出/暂停绝不降级已播完标记；
  - **V5**：统一 `userIntentSeqRef` 贯穿首屏、桌面/移动端手动选集、换源、清空、目录刷新与退出；延迟返回的 `videoHistory` 在作品一致时仍通过 `historyMetaGateRef` 同步真实 `revision/resetRevision` 避免盲写，但绝不再切集、跳秒或弹旧续播条；
  - **V6**：两处「重新播放」入口统一收口至 `handleReplayEpisode()` 与 `VideoPlaybackController.replay()`，按 `(requestSeq, playbackCycleId)` 去重 `ended`，支持重播后再次触发连播，且末集与重复 `ended` 不越界。

---

## 3. 完整自动化回归与非视频回归核对

| 测试命令 | 结果 | 实测总数 / 失败 / 跳过 / 说明 |
| --- | --- | --- |
| `npm --prefix web run check` | **通过** | `tsc -b --pretty false` 0 错误 |
| `npm --prefix web test`（`tsx test/run-all.ts`） | **通过** | **514/514 通过**，0 失败，0 跳过（含新增 `video-reliability.test.ts` 5 组、非视频的小说/漫画/有声书/朗读/书签/书架/本地书库/i18n 全部通过） |
| `npx tsx --test web/test/local-library.test.ts` | **通过** | **5/5 通过** |
| `npm --prefix web run build` | **通过** | `VideoPlayerEntry-DZOgtrTR.js` 65.27 kB 独立拆包，`dist/sw.js` 排除 `/api/books/video` 与 `/api/video/` |
| `.\gradlew.bat :server:test --rerun --no-daemon -x :server:buildWeb --offline`（第 1 轮） | **Windows 既有环境限制** | **862 总计**，**801 通过**，**3 跳过**（opt-in 真实备份/直播漫画测试），**58 失败**（**57** 项为 Windows SQLite 临时文件占用 `FileSystemException`，**1** 项为 `LocalLibraryReviewRound2Test P0-6` 在 Windows NTFS 调用 `setPosixFilePermissions` 抛 `UnsupportedOperationException`）；**0 业务回归**，`MultiEngineDbTest` 16/16、`LocalLibraryReviewRound3Test` 18/18、`Video*` 15/15 及全部小说/漫画/有声/朗读/WebDAV/备份核心测试均通过 |
| `.\gradlew.bat :server:test --rerun --no-daemon -x :server:buildWeb --offline`（第 2 轮） | **Windows 既有环境限制** | **862 总计**，**800 通过**，**3 跳过**，**59 失败**（57 项 Windows SQLite 文件锁 + 1 项 Round2 `P0-6` NTFS POSIX 权限 + 1 项高负载下 `LocalLibraryReviewRound5P1Test p1-3a` 时序抖动——第 1 轮已通过且单独复跑 `Round5P1Test + Round5P2Test` `BUILD SUCCESSFUL`）；**B1 `MultiEngineDbTest` 16/16、B2 `LocalLibraryReviewRound3Test` 18/18（0 `UncaughtExceptionsBeforeTest`）、`Video*` 15/15 全部 2/2 轮通过** |
| 真实 Chromium 159 + Ktor/SQLite + 自制 3 集 FFmpeg 素材 E2E | **通过（6/6，0 页面异常）** | 覆盖 V1–V6 全部 UI 与事件时序（含桌面 1280×800 与移动抽屉 390×844） |
| `docker build -f Dockerfile.server -t legado-server:video-fix-review .` | **未运行** | 本机 Windows 无 Docker 环境 |

---

## 4. 真实来源与真机验收表（R1）

| 来源 | 搜索与发现 | 第 1 → 2 → 1 集画面核对 | 续播与连播 | 电脑 / 安卓 / 苹果 | 最终结论 |
| --- | --- | --- | --- | --- | --- |
| 番茄短剧 | 待测 | 待测 | 待测 | 待测 | **未验证** |
| YY短剧 | 待测 | 待测 | 待测 | 待测 | **未验证** |
| 东梨短剧 | 待测 | 待测 | 待测 | 待测 | **未验证** |
| 星芽短剧 | 待测 | 待测 | 待测 | 待测 | **未验证** |
| 极速影视 | 待测 | 待测 | 待测 | 待测 | **未验证** |

---

## 5. 剩余风险与回滚方案

- **剩余风险**：
  1. Windows 本机无法执行 Linux 容器内 `docker build` 与非 NTFS 的全量 `:server:test`（57 项旧测试临时库清理锁 + 1 项 POSIX 权限测试），需在推送授权后通过 GitHub Actions Ubuntu Runner 的 CI / JAR / Docker 流水线最终确认 862/862（除 3 项既定 skip）全绿并产出镜像摘要；
  2. 5 个真实视频来源与 Android Chrome / iPhone Safari 真机尚未实测，上线前不应宣称已兼容真实来源和手机真机。
- **回滚方案**：
  - 本次改动未做任何破坏性删表/删列操作（`reading_progress`、`book_shelf`、`video_episode_history`、`video_series_revision` 均与旧版完全兼容；`resetRejected` / `accountScope` 为可选 JSON 字段且 `explicitNulls = false`）；
  - 如需停用视频能力，只需设置 `LEGADO_VIDEO_ENABLED=false`（或 `config/config.yaml` 中 `video.enabled: false`）重启，书架与小说/漫画/有声数据零损失；
  - 代码层可直接 `git revert <commit>` 回退，不需删库或重导数据。
