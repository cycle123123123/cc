# 代码结构

最近一次更新：同步 `v0.8.15+` 目录结构、动效体系、`FavoriteCovers` 疑似收藏、9 图源、`v2.1.15` 协议与最新单测规模。

## 目录

```
app/src/main/java/com/jmreader/
├── app/                   单 Activity / Application / 容器入口
│   ├── MainActivity        启用 edge-to-edge、音量键转发、隐私防窥 FLAG_SECURE、可见期封面索引同步
│   ├── JmApplication       Coil ImageLoader（复用仓库的 OkHttp / 磁盘缓存）
│   ├── AppContainer        单例集合；启动时绑定 ContentFilter 账号流与 FavoriteCovers；备份/恢复门面
│   └── CrashLogger         未捕获异常日志
├── core/                  纯 JVM（ImageDescrambler 除外），可单测
│   ├── AtomicFile          临时文件 + 原子替换写入与 `.tmp` 清理
│   ├── CoverSignature      封面感知哈希特征提取与相似度匹配
│   ├── FavoriteTitle       标题/作者归一化，用于疑似已收藏快速匹配
│   ├── JmConfig            常量：协议版本 v2.1.15、内置线路、9 图源、UA、分条阈值
│   ├── JmCrypto            Token / Tokenparam / AES-ECB 解密
│   ├── ScrambleParams      图片分条数量与顺序
│   ├── ImageDescrambler    按分条还原位图
│   ├── HttpAwait           OkHttp Call → 可取消挂起函数
│   ├── Format              formatCount（万/億）
│   ├── SafeCall            runCatchingCancellable（不吞 CancellationException）
│   └── TtlCache            线程安全 LRU + TTL 缓存（含 `remove`）
├── data/
│   ├── JmRepository        业务入口：线路选择、会话、缓存、各接口
│   ├── FavoriteWatch       收藏更新监测（6 小时周期，底栏红点）
│   ├── net/                ApiClient / JmHttp / HostManager / HostBenchmark / SessionManager
│   │                       CatalogApi（AlbumCacheKey 会话隔离）/ BrowseApi / AccountApi
│   ├── page/               PageRepository / PageLoader / PageLoads / PageCache / PageStore / ImageHostManager
│   ├── local/              AuthStore、SecureStore、ContentFilter（手动与按 UID 派生分离）、
│   │                       FavoriteCovers（按账号缓存收藏目录与封面特征索引）、
│   │                       ReadingHistory、ReaderPrefs、ReadingStats、SearchHistory、
│   │                       HomeCache、BackupManager、AlbumMeta / AlbumMetaCache / AlbumMetaScheduler
│   ├── download/           DownloadRepository、DownloadTask
│   ├── update/             UpdateChecker（GitHub release / 下载 / root 静默安装）
│   └── model/              Models（DTO）、JmError、SeriesParser
└── ui/
    ├── theme/              Theme（浅/深双调色板 + 透明系统栏）、AppMotion（MotionEaseOut / pressMotion）
    ├── components/         AlbumCard（按压反馈 + 疑似收藏角标）、AlbumGrid（去重/过滤）、
    │                       AlbumMetaBinding、IosControls（SegmentedControl / FilterPill / NavBar / TextField / Switch）、
    │                       Chips、TagGroupCard、ErrorState
    ├── common/             LocalAppContainer、PagedList、RefreshPolicy、OnBottomReached、Toaster、Format
    ├── navigation/         AppRoot（根 Tab 保活 + 景深缩放 + 统一持有 ReaderWindowEffectsController）、
    │                       RootTabMotion、OverlayMotion、CoverMotion、Screen、
    │                       GlassBottomBar（AGSL 液态玻璃折射 + 磨砂底膜）、BottomBarMetrics、BackdropBlur、UpdateDialog
    ├── home/               HomeScreen、HomeState（含 HomeCacheGuard）、HomeSections
    ├── discover/           DiscoverScreen（Crossfade + isActive 门控）、DiscoverState、
    │                       CategoryTab、TagTab、WeekTab、RecommendTab、RankingTab
    ├── search/             AlbumQueryState、AlbumQueryResults、SearchScreen、
    │                       AuthorWorksScreen、AuthorFavoriteWorks、SearchIds
    ├── detail/             DetailScreen（三态 Crossfade + DetailLoadingSkeleton）、DetailState、
    │                       DetailHeader（共享封面全屏看图）、DetailChapters、DetailComments、
    │                       DetailPreview / DetailPreviewState / DetailPreviewCache、
    │                       FullscreenViewerMotion（共享边界展开/收回 + 缩放关闭基准矩形）、
    │                       SuspectedFavorite、ResumeResolver
    ├── reader/             ReaderScreen、ReaderBars（ignoringVisibility 稳定沉浸）、ReaderPages（缓动双击缩放）、
    │                       ReaderPageState、ReaderSessionState、ReaderChaptersState、ReaderSessionTimer、
    │                       ReaderWindowEffects、ReaderGeometry、ReaderSettingsDialog（可滚动域名图源抽屉）、
    │                       ReaderKeyBus、PageSaver
    └── library/            LibraryScreen、LibraryState、LibraryContent、LibraryFolderDialogs、
                            LoginForm、SettingsGroup、LocalHistory、DownloadsScreen、
                            BlocksScreen、WatchUpdatesCard、StatsScreen、DiagnosticsScreen
```

## 数据流

```
MainActivity（edge-to-edge）
   └─ CompositionLocalProvider(LocalAppContainer)
        └─ AppRoot（持有 ReaderWindowEffectsController + 底部 Tab 保活 + isSelected 门控）
             │ suspend
             ▼
        AppContainer（repository / contentFilter / favoriteCovers / favoriteWatch /
                      downloads / readingHistory / readingStats / searchHistory /
                      updateChecker / readerPrefs / appPrefs / albumMetaCache）
             │
             ▼
JmRepository ──► HostManager（线路 + /setting 元信息）
   │   ├─ net/JmHttp（Token/Tokenparam 2.1.15 + AES 解密）、net/HostBenchmark（测速）
   │   ├─ net/CatalogApi（AlbumCacheKey 会话隔离 + albumVersions）/ net/BrowseApi / net/AccountApi
   │   ├─ page/PageRepository（字节下载 / 缓存 / 预取 / 解码）
   │   └─ page/ImageHostManager（9 个候选图源，自动模式保留选择，手动测速最优 IMAGE_SHARD_BEST=-1）
   ▼
DTO（kotlinx.serialization）∈ data/model
   ▼
屏幕状态：AlbumQueryState / HomeState / DiscoverState / LibraryState / DetailState + PagedList
（HomeState / DiscoverState / LibraryState 挂在 AppRoot 保活；切回 tab 时按 isActive + RefreshPolicy TTL 静默刷新）
```

阅读：
`PageStore`（内存位图）→ `PageLoader`（下载目录 → `PageCache` → 网络 → 解码 → 还原）

封面：
Coil（OkHttp 共用连接池 + 200 MB 磁盘缓存）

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
| 内页预览 | 内存 LRU（按 `(albumId, chapterId, session)`） | `DetailPreviewCache` |
| 首页快照 | 单文件 `home_cache.json`（原子写 + 版本号） | `HomeCache` |
| 收藏封面索引 | 按 UID `covers_v1_<uid>` prefs | `FavoriteCovers` |

## 导航、动效与状态

- **根导航**：`RootTabMotion` 管理 3 个常驻底部 tab 的淡入淡出（`160ms`）与镜片拖拽；仅当前活跃 tab（`isSelected` / `isActive`）触发数据加载与自动刷新，避免后台页面浪费请求。
- **Overlay 栈**：`AppRoot` 维护 `mutableStateListOf<Screen>`。推入二级页时，底栏 `GlassBottomBar` 淡出并微幅下沉，背景根页面做横向视差或景深缩放（进入详情页时 `1.0 → 0.96` + 微暗遮罩）。
- **共享元素与全屏看图**：
  - 列表卡片 → 详情页：`CoverMotion` 以 `400ms` 进入 / `320ms` 返回飞入封面并叠加动态投影；加载期间由 `DetailLoadingSkeleton` 承接封面槽位避免闪烁。
  - 全屏看封面 / 内页预览：`FullscreenViewerMotion` 禁用系统 Dialog 动画并开启 edge-to-edge，`320ms` 展开 / `260ms` 收回；关闭时支持从缩放和平移后的当前矩形（`scaledViewerRect`）飞回对应缩略图。
- **导航恢复**：旋转和主题变化由 Activity 直接处理。其余同进程配置重建时，仅用 Activity 级 `NavigationMemory` ViewModel 保留根标签、页面栈和入口参数。避免保存位图、旧转场坐标和网络请求，搜索词及阅读标题不写入系统 Bundle。页面业务状态仍由 `Screen` 和 `AppRoot` 持有。

## 关键可靠性设计

### 1. 下载校验（`DownloadRepository` / `DownloadsScreen`）
- **惰性一次性初始化**：构造时不扫描磁盘；首次 `ensureInitialized` / `awaitReady` 或队列写操作时才在 `Dispatchers.IO` 扫描目录、清理 `.tmp` 并将遗留 `running` / `pending` 任务复位为 `paused`，完成后原子发布 `DownloadState(tasks, initialized = true)`。
- **锁与命令串行化**：`scheduleLock`（轻量）仅管理 `initJob` 和 `commandTail`；`stateLock` 保护 worker 归属、磁盘写与状态发布。已提交命令挂在仓库 `scope` 上串行执行，不随 UI 退出中断；`MAX_PARALLEL_CHAPTERS = 2`。
- **清单与页文件校验**：`validateManifest` 严格要求 `images` 非空、页码正数且无重复、`image` URL 非空且与 `totalPage` 连续匹配；单页空响应抛 `EmptyPageException` 并标记失败；正式文件经 `AtomicFile` 写入，完成前再次核验 `1..totalPages` 均存在且非空。
- **防幽灵状态**：`persistOrThrow` 先落盘 `meta.json` 再发布内存快照，写盘失败抛 `MetaWriteException`。
- **按需完整性校验**：`DownloadsScreen` 点击阅读前调用 `verifyCompleted(cid)`；若 `totalPages <= 0` 或存在缺页/空文件，则保留有效文件并将任务降级为 `FAILED` 提示重试。

### 2. 账号会话与手动/同步屏蔽规则
- **详情缓存隔离**：`CatalogApi` 使用 `AlbumCacheKey(session, albumId)` 隔离作品详情缓存（游客为 `null`，同 UID 重登亦不共享）。收藏/点赞成功后调用 `invalidateAlbum` 并推进 `albumVersions[id]`。
- **页面会话校验**：`DetailScreen` 按 `(albumId, member?.uid, accountSession)` 重建 `DetailState`；`LibraryState.syncAccount` 按 `(uid, accountSession)` 隔离收藏/历史分页。
- **屏蔽规则分离持久化**（`ContentFilter`）：手动规则与开关存于 `rules`（跨账号共享、参与备份）；服务器派生收藏快照按 UID 独立存于 `fav_snapshot_v2:<uid>`。
- **收藏同步语义**：最多 60 页（约 1200 部），每批并发 4 页，任意页失败均不覆盖旧快照与 `syncedAt`；达到上限返回 `FavoriteSyncResult(truncated = true)`。

### 3. 分页去重与筛选绑定
- `PagedList` 在追加页时以 `HashSet` 去重并在失败时保留已有列表。
- `AlbumGrid` 提供 `distinctAlbumsById` 与 `visibleAlbums`（先屏蔽过滤再按作品 ID 稳定保留首项）。
- `CategoryState` 通过 `CategoryParameters` + `CategorySubmission` 固定请求筛选条件。

### 4. 周榜缓存（`WeekState` / `WeekTab`）
- `WeekCacheEntry(query, albums, loadedAt)` 绑定查询条件、列表与时间戳；`WeekSubmission(generation, query)` 防止旧条件或旧重试覆盖最新状态。

### 5. 阅读器窗口、计时与进度
- **窗口副作用所有权**（`ReaderWindowEffectsController` / `AppRoot`）：集中管理 `ReaderKeyBus.active`、亮度、方向锁定和系统栏可见性（`BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE`）；切话期间旧章节仅 `detachOwner`，真正退出才 `restore()`。
- **单调时钟阅读计时**（`ReaderSessionTimer`）：仅在章节活跃、前台聚焦、未离开且内容可读时累计。
- **进度与历史写入**（`ReaderPrefs` / `ReadingHistory`）：内存立即更新 + 默认 650ms 防抖合并 + 后台串行队列 `edit/apply`，通过 `revision` / `barrierRevision` 防乱序。
- **异步持久化限制**：`SharedPreferences.Editor.apply()` 排队异步落盘，若进程在落盘前被强杀或断电，尚未执行的写入仍可能丢失。

### 6. 首页快照（`HomeCache` / `HomeCacheGuard`）
- 在 `Dispatchers.IO` 上通过 `AtomicFile` + `Mutex` 串行写入 `home_cache.json`，以单调递增 `version` 拒绝旧网络响应覆盖新快照。

### 7. 5 MiB 备份与恢复（`BackupManager` / `SettingsGroup`）
- 文件大小硬上限 `5 MiB`。导出与导入共用严格字段校验与归一化，流式有界读取防 OOM；不包含 `AuthStore` / `SecureStore` 凭据，并主动剥除旧版派生收藏快照。

### 8. 相册写入（`PageSaver`）
- Android 10+ 经 `MediaStore` `IS_PENDING = 1` 隔离写入完成后原子转 `0`；Android 9 及以下通过独占 `createNewFile` + 同目录原子 `renameTo` 写入。

## 发版

- `tools/release.ps1`（Windows PowerShell 5.1，UTF-8 单 BOM）：
  - 支持 `-Notes` 与无副作用 `-DryRun`。
  - 真实发版严格校验版本号、干净工作区、`HEAD` SHA、`origin` URL、本地/远端 tag 与 Release 冲突、单测、Lint、R8、APK 内部包名及版本、生产证书和 mapping 归档。
  - 禁止强推与覆盖已有 tag/Release；先建 Draft Release，上传 `jmreader.apk` 并核验状态与字节大小后发布；token 仅从 `%USERPROFILE%\.config\jmreader\token.txt` 按需加载并在 `finally` 清空。
- App 内 `UpdateChecker` 查 `releases/latest`（15 分钟缓存），有 root 时优先静默安装，失败回退系统安装器。

## 测试

- `gradle ciCheck` 运行单测、Debug Lint、Debug 和 Release 构建。拉取请求及手动 CI 不使用生产签名，也不发布。发布脚本独立执行必要门禁。
- 全屏封面和内页预览共用 `FullscreenImageDialog`。调用方提供当前图片、起点与圆角，持有各自的加载、缩放和分页状态。阅读器在同文件内拆分图源预取、音量键订阅，生命周期仍由阅读页管理。
- `AppPrefs.kt` 存主题、防窥和协议提醒，`ReaderPrefs.kt` 保留阅读偏好及旧进度兼容，两者的 SharedPreferences 键保持不变。

- JVM 单元测试：`app/src/test` 共 **53 个测试套件 / 411 个用例**，覆盖加密与签名、分条算法、封面相似度/标题归一化、原子文件、TTL 缓存、目录解析、屏蔽规则与账号隔离、下载仓库与清单校验、5 MiB 备份边界、首页快照、阅读器进度/历史防抖、周榜/分类/排行榜/收藏分页、评论分页、内页预览状态、相册写入、动效纯函数（`CoverMotionTest` / `RootTabMotionTest` / `AppMotionTest` / `FullscreenViewerMotionTest`）、阅读计时与窗口所有权等。
- 已知未覆盖：Compose 渲染/手势交互与真实网络端到端回归目前无自动化 UI 测试，靠模拟器 `emulator-5572` 实测。
