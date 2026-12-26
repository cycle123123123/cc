# 代码结构

最近一次更新：第五阶段加固与文档同步（覆盖前四阶段可靠性/一致性改动及发版脚本加固）。

## 目录

```
app/src/main/java/com/jmreader/
├── app/                   单 Activity / Application / 容器入口
│   ├── MainActivity        注册音量键转发给阅读器
│   ├── JmApplication       Coil ImageLoader（复用仓库的 OkHttp / 磁盘缓存）
│   ├── AppContainer        单例集合；启动时绑定 ContentFilter 账号流；备份/恢复门面
│   └── CrashLogger         未捕获异常日志
├── core/                  纯 JVM，可单测
│   ├── AtomicFile          临时文件 + 原子替换写入与 `.tmp` 清理
│   ├── JmConfig            常量：内置线路、图源、UA、分条阈值
│   ├── JmCrypto            Token / Tokenparam / AES-ECB 解密
│   ├── ScrambleParams      图片分条数量与顺序
│   ├── ImageDescrambler    按分条还原位图
│   ├── HttpAwait           OkHttp Call → 可取消挂起函数
│   ├── Format              formatCount（万/億）
│   ├── SafeCall            runCatchingCancellable（不吞 CancellationException）
│   └── TtlCache            线程安全 LRU + TTL 缓存（含 `remove`）
├── data/
│   ├── JmRepository        业务入口：线路选择、会话、缓存、各接口
│   ├── FavoriteWatch       收藏更新监测
│   ├── net/                ApiClient / JmHttp / HostManager / HostBenchmark / SessionManager
│   │                       CatalogApi（AlbumCacheKey 会话隔离）/ BrowseApi / AccountApi
│   ├── page/               PageRepository / PageLoader / PageLoads / PageCache / PageStore / ImageHostManager
│   ├── local/              AuthStore、SecureStore、ContentFilter（手动与按 UID 派生分离）、
│   │                       ReadingHistory、ReaderPrefs、ReadingStats、SearchHistory、
│   │                       HomeCache、BackupManager、AlbumMeta / AlbumMetaCache / AlbumMetaScheduler
│   ├── download/           DownloadRepository、DownloadTask
│   ├── update/             UpdateChecker（GitHub release / 下载 / root 安装）
│   └── model/              Models（DTO）、JmError、SeriesParser
└── ui/
    ├── theme/              Theme（Ios* 颜色与字体）
    ├── components/         AlbumCard、AlbumGrid（含 distinctAlbumsById / visibleAlbums）、
    │                       AlbumMetaBinding、IosControls、Chips、ErrorState
    ├── common/             LocalAppContainer、PagedList、RefreshPolicy、OnBottomReached、Toaster、Format
    ├── navigation/         AppRoot（统一持有 ReaderWindowEffectsController）、Screen、
    │                       GlassBottomBar、BottomBarMetrics、BackdropBlur、UpdateDialog
    ├── home/               HomeScreen、HomeState（含 HomeCacheGuard）、HomeSections
    ├── discover/           DiscoverScreen、DiscoverState（CategoryState / TagState / WeekState / RecommendState）、
    │                       CategoryTab、TagTab、WeekTab、RecommendTab
    ├── search/             AlbumQueryState、SearchScreen、AuthorWorksScreen、SearchIds
    ├── detail/             DetailScreen、DetailState、DetailHeader、DetailChapters、
    │                       DetailComments、DetailPreview、ResumeResolver
    ├── reader/             ReaderScreen、ReaderBars、ReaderPages、ReaderPageState、ReaderSessionState、
    │                       ReaderChaptersState、ReaderSessionTimer、ReaderWindowEffects、
    │                       ReaderGeometry、ReaderSettingsDialog、ReaderKeyBus、PageSaver
    └── library/            LibraryScreen、LibraryState、LibraryContent、LibraryFolderDialogs、
                            LoginForm、SettingsGroup、LocalHistory、DownloadsScreen、
                            BlocksScreen、WatchUpdatesCard、StatsScreen、DiagnosticsScreen
```

## 数据流

```
MainActivity
   └─ CompositionLocalProvider(LocalAppContainer)
        └─ AppRoot（持有 ReaderWindowEffectsController + 底部 Tab 保活状态）
             │ suspend
             ▼
        AppContainer（repository / contentFilter / downloads / readingHistory /
                      readingStats / searchHistory / updateChecker / readerPrefs /
                      appPrefs / albumMetaCache）
             │
             ▼
JmRepository ──► HostManager（线路 + /setting 元信息）
   │   ├─ net/JmHttp（签名头 + AES 解密）、net/HostBenchmark（测速）
   │   ├─ net/CatalogApi（AlbumCacheKey 会话隔离 + albumVersions）/ net/BrowseApi / net/AccountApi
   │   ├─ page/PageRepository（字节下载 / 缓存 / 预取 / 解码）
   │   └─ page/ImageHostManager（图源选择与测速）
   ▼
DTO（kotlinx.serialization）∈ data/model
   ▼
屏幕状态：AlbumQueryState / HomeState / DiscoverState / LibraryState / DetailState + PagedList
（HomeState / DiscoverState / LibraryState 挂在 AppRoot 保活；切回 tab 按 RefreshPolicy 的 TTL 决定是否静默刷新）
```

阅读：
`PageStore`（内存位图）→ `PageLoader`（下载目录 → `PageCache` → 网络 → 解码 → 还原）

封面：
Coil（OkHttp 共用连接池 + 200MB 磁盘缓存）

离线：
`DownloadRepository`（协程队列，写 `files/downloads/{cid}/{page}.bin` 与原子替换 `meta.json`）

## 缓存

| 层 | 上限 | 归属 |
|---|---|---|
| OkHttp HTTP | 256 MB | `JmRepository` |
| Coil 磁盘 | 200 MB | `JmApplication` |
| 阅读页字节 | 200 MB | `PageCache` |
| 阅读位图 | 48 MB | `PageStore`（每话一个实例） |
| 作品详情 | 16 条（按 `AlbumCacheKey` 会话隔离） | `JmRepository` / `CatalogApi` |
| 章节读取 | 8 条 | `JmRepository` / `CatalogApi` |
| 首页快照 | 单文件 `home_cache.json`（原子写 + 版本号） | `HomeCache` |

## 导航与状态

`AppRoot` 维护 `mutableStateListOf<Screen>`，只渲染栈顶；`Screen.Search` / `Screen.AuthorWorks`
各自持有 `AlbumQueryState`（内部含 `PagedList` 与 `LazyGridState`），从详情返回不会丢列表和滚动位置。
首页用常驻 `HomeState`，发现页用常驻 `DiscoverState`，我的页用常驻 `LibraryState`，
详情页用 `remember(albumId, member?.uid, accountSession) { DetailState(...) }`。

没有 ViewModel：`android:configChanges` 已覆盖旋转，进程被杀后页面状态会丢失（阅读进度和历史有 prefs 兜底，受异步落盘限制，见下文）。

## 关键可靠性设计（前四阶段）

### 1. 下载校验（`DownloadRepository` / `DownloadsScreen`）
- **惰性一次性初始化**：构造时不扫描磁盘；首次 `ensureInitialized` / `awaitReady` 或队列写操作时才在 `Dispatchers.IO` 扫描目录、清理 `.tmp` 并将遗留 `running` / `pending` 任务复位为 `paused`，完成后原子发布 `DownloadState(tasks, initialized = true)`。
- **锁与命令串行化**：`scheduleLock`（轻量）仅管理 `initJob` 和 `commandTail`；`stateLock` 保护 worker 归属、磁盘写与状态发布。已提交命令挂在仓库 `scope` 上串行执行，不随 UI 退出中断；`MAX_PARALLEL_CHAPTERS = 2`。
- **清单与页文件校验**：`validateManifest` 严格要求 `images` 非空、页码正数且无重复、`image` URL 非空且与 `totalPage` 连续匹配；单页空响应抛 `EmptyPageException` 并标记失败；正式文件经 `AtomicFile` 写入，完成前再次核验 `1..totalPages` 均存在且非空。
- **防幽灵状态**：`persistOrThrow` 先落盘 `meta.json` 再发布内存快照，写盘失败抛 `MetaWriteException`，不会发布未持久化的 `PENDING` / `RUNNING` / `DONE`。
- **按需完整性校验**：`DownloadsScreen` 点击阅读前调用 `verifyCompleted(cid)`；若 `totalPages <= 0` 或存在缺页/空文件，则保留有效文件并将任务降级为 `FAILED` 提示重试，不在冷启动做全量页扫描。

### 2. 账号会话与手动/同步屏蔽规则
- **详情缓存隔离**：`CatalogApi` 使用 `AlbumCacheKey(session, albumId)` 隔离作品详情缓存（游客为 `null`，同 UID 重登亦不共享）。收藏/点赞成功后调用 `invalidateAlbum` 删除对应缓存并推进 `albumVersions[id]`，防止在途旧读取回填旧状态。
- **页面会话校验**：`DetailScreen` 按 `(albumId, member?.uid, accountSession)` 重建 `DetailState`，在途 `load` / `toggleFavorite` / `toggleLike` 均核验起始会话与请求代数；`LibraryState.syncAccount` 按 `(uid, accountSession)` 隔离收藏/历史分页，会话切换时关闭旧弹窗/编辑目标，真实换账号清空筛选词和收藏夹选择。
- **屏蔽规则分离持久化**（`ContentFilter`）：
  - 手动规则与开关（关键词、作者、作品 ID、`hideFavoritedAlbums`、`hideFavoritedAuthors`）存于 `rules`，跨账号共享、参与备份。
  - 服务器派生收藏快照按 UID 独立存于 `fav_snapshot_v2:<uid>`。`AppContainer` 初始化时调用 `contentFilter.bindAccount(repository.auth.member)` 自动切换快照。
- **收藏同步语义**：`syncFromFavorites` 与 `recordFavorite(..., expectedUid)` 均校验活跃会话/UID；同步最多 60 页（约 1200 部），每批并发 4 页，任意页失败、异常或空增量均抛错且不覆盖旧快照与 `syncedAt`；达到 60 页上限返回 `FavoriteSyncResult(truncated = true)` 并在 `BlocksScreen` 提示未全量收录。
- **升级注意事项**：从旧版单槽位存储升级后，`rules` 中历史遗留且未标记账号归属的派生收藏字段会被自动剥离（无法安全归属给任何账号）。**升级后需登录并重新执行「同步收藏」**才能恢复按已收藏作品/作者自动屏蔽。

### 3. 分页去重与筛选绑定
- `PagedList` 在追加页时以 `HashSet` 去重并在失败时保留已有列表。
- `ui/components/AlbumGrid.kt` 提供 `distinctAlbumsById` 与 `visibleAlbums`（先屏蔽过滤再按作品 ID 稳定保留首项），统一用于 `AlbumGrid`、首页分区横滑和详情页「同作者作品」（`SameAuthorSection`），规避 Lazy 列表重复 `key` 崩溃并保持屏蔽与角标一致。
- `CategoryState` 通过 `CategoryParameters` + `CategorySubmission`（请求代数）固定请求筛选条件，防止切换分类或手动刷新时旧响应覆写最新列表。

### 4. 周榜缓存（`WeekState` / `WeekTab`）
- `WeekCacheEntry(query, albums, loadedAt)` 将查询条件（`type` + `period`）、列表与成功时间戳绑定在一起。
- `WeekSubmission(generation, query)` 防止旧条件或旧重试晚到覆盖最新状态；当切换查询条件且缓存不属于新条件时立即清空展示列表，避免失败/取消时误将旧榜数据展示为新条件结果。
- 选项加载与列表加载各自维护代数，配合 `consumeReload` 支持手动强制刷新和 `RefreshPolicy.ListTtlMs` TTL 复用。

### 5. 阅读器窗口、计时与进度
- **窗口副作用所有权**（`ReaderWindowEffectsController` / `AppRoot`）：通过 `LocalReaderWindowEffects` 集中管理 `ReaderKeyBus.active`、屏幕亮度、方向锁定和系统栏可见性。切话 `AnimatedContent` 动画重叠期间，旧章节仅调用 `detachOwner` 交还所有权，不提前复位窗口属性；真正退出阅读器时由宿主调用 `restore()` 一次性恢复。音量键事件仅由 `isActive` 的当前章节消费。
- **单调时钟阅读计时**（`ReaderSessionTimer`）：生产环境基于 `SystemClock.elapsedRealtime()`，仅在章节活跃、`ON_RESUME` 前台、窗口聚焦、未离开、无错误且已加载可读内容时累计；切后台、`ON_PAUSE`/`ON_STOP`、失焦、加载/失败、空章节及切话退出重叠期暂停，时钟回退时增量钳制为 0；退出/切话幂等结算整秒数（`>= 5` 秒或浏览 `> 1` 页写入 `ReadingStats`）。
- **进度与历史写入**（`ReaderPrefs` / `ReadingHistory`）：均采用「内存立即更新 + 默认 650ms 防抖合并 + 后台串行队列单次 `edit/apply`」策略，并通过 `revision` / `barrierRevision` 防止 `save`、`clear`、`restore` 乱序或复活旧数据；异常批次保留在队列中等待下次 `flush()` 或后续写入重试。退出、切话及 `ON_STOP` 会触发 `flush()`。
- **异步持久化限制**：`SharedPreferences.Editor.apply()` 仅表示变更已写入进程内存并排队异步落盘，**不**等同于磁盘持久化已完成。若进程在后台写盘完成前被强杀或设备断电，尚未执行的异步写入仍可能丢失（区别于正常生命周期的 `flush()`）。

### 6. 首页快照（`HomeCache` / `HomeCacheGuard`）
- `HomeCache` 的 JSON 编解码与文件读写全部在 `Dispatchers.IO` 上执行，通过 `AtomicFile` 原子替换并由 `Mutex` 串行化写入。
- 使用单调递增 `version` 拒绝晚到的旧网络响应覆盖较新磁盘快照（即使较新写入发生临时 I/O 失败也不回退 `highestVersion`）；缓存写入失败不影响已成功的网络响应。
- `HomeCacheGuard` 协调冷启动快照读取与网络刷新的竞态，防止晚到缓存覆盖已提交的新鲜结果（包括空列表）。

### 7. 5 MiB 备份与恢复（`BackupManager` / `SettingsGroup`）
- 文件大小硬上限 `MAX_BACKUP_BYTES = 5 * 1024 * 1024`（5 MiB）。
- **导出**：`SettingsGroup.exportBackup` 调用 `BackupManager.encodeForExport`，在后台先做与导入一致的字段约束校验、归一化与 UTF-8 字节上限检查，全部通过后才打开 SAF 输出流写入。
- **导入**：`readBoundedBytes` 按实际字节上限流式读取（防 OOM）；`decodeForRestore` 严格校验 UTF-8（兼容可选 BOM）、v1 必需顶层字段、字段类型及各集合数量/取值上限（历史/屏蔽词/统计/搜索/进度/书签）。
- **隐私与兼容性**：备份不包含 `AuthStore` / `SecureStore` 凭据；导入/校验会主动剥除任何旧版备份中的服务器派生收藏快照，仅恢复本地手动屏蔽规则与开关，且不清空当前账号已同步快照。
- **原子校验与异步状态**：`applyWithStatus` 先完整校验再套用，校验失败保证不改动内存状态；套用后返回 `BackupRestoreOutcome.Queued`，明确提示「背景寫入已排隊（尚未確認落盤）」。

### 8. 相册写入（`PageSaver`）
- **Android 10+**：`saveViaMediaStore` 写入 `Pictures/JMReader` 并设 `IS_PENDING = 1` 隔离未完成文件；仅在压缩返回 `true`、流刷新关闭且协程未取消时更新为 `IS_PENDING = 0` 并校验更新结果；失败或取消在 `finally` 删除本次创建的待发布条目。
- **Android 9 及以下**：`saveViaLegacyFile` 先写同目录唯一临时文件，通过 `reserveUniqueGalleryFile`（原子独占 `createNewFile`，冲突最多递增重试 100 次）预留目标文件名，优先同目录原子 `renameTo`（不支持覆盖占位档时保留占位档并直接覆写）后注册到 `MediaStore`；失败或取消仅清理本次创建的临时文件/占位目标，绝不覆盖或误删他人文件。

## 发版

- `tools/release.ps1`（Windows PowerShell 5.1 兼容，UTF-8 单 BOM）：
  - 支持 `-Notes` 与无副作用 `-DryRun`（不构建、不联网、不读取凭据，仅打印本地预检与执行计划）。
  - 真实发版严格按序校验：版本号（`versionName` / `versionCode`）→ 工作区干净 → 固定 `HEAD` SHA → `origin` fetch/push 仓库 URL → 本地 tag 冲突 → `:app:assembleRelease` 退出码及产物有效性（`output-metadata.json` 与 ZIP/`AndroidManifest.xml`）→ 构建后工作区与 `HEAD` 未变 → 远端 tag 与已存在 Release/Draft 冲突。
  - 任一步失败立即中止；逐项检查 git 返回码；禁用强推（`-f` / `--force` / `--force-with-lease`）、禁用强制打 tag、禁用覆盖或删除现有 Release/tag；推送目标保留 `origin HEAD:main`（本地 `master` 跟踪 `origin/main`），tag 固定创建并核验在目标提交上。
  - 先创建 Draft Release，上传 `jmreader.apk` 后复查 Release 核验附件名、`state == "uploaded"` 与字节大小完全一致再发布（`PATCH draft = false`）；上传/核验/发布任一失败均保留 Draft 并输出明确提示，全程脱敏避免泄漏凭据。
  - token 仅在真实路径的本地校验与构建通过后从 `%USERPROFILE%\.config\jmreader\token.txt` 读取，不在仓库内，退出时在 `finally` 清空。
- `tools/test-release.ps1`：完全离线的 BOM/AST 校验、`-DryRun` 检查及假 `git`/`gradle`/HTTP 成功与失败分支模拟测试，不联网、不读取真实 token。
- App 内 `UpdateChecker` 查 `releases/latest`（15 分钟缓存），下载后优先 `su` 静默安装，失败回退系统安装器。

## 测试

- Android JVM 单元测试：`app/src/test` 共 38 个测试文件（基线 348 个用例；覆盖 crypto、分条、原子文件、TTL 缓存、目录解析、屏蔽规则与账号隔离、下载仓库与清单校验、备份 5 MiB 边界、首页快照、阅读器进度/历史防抖与恢复、周榜/分类/收藏分页、去重、相册写入、阅读计时与窗口所有权等）。
- 发版脚本离线测试：`tools/test-release.ps1`（覆盖单 BOM、PS 5.1 语法、静态安全守卫、`-DryRun` 及全量隔离 mock 分支）。
- 已知未覆盖：Compose 渲染/手势交互与真实网络端到端回归目前无自动化 UI 测试。
