# 项目进度

最后更新：2026-12-28

## 当前基线

- 最新已发布版本：**`v0.8.15`**（`versionCode = 48`，commit `3b1e0c7`）
- 当前分支最新改动（未发版）：
  - `157f9a1` `[gpt]`：优化全屏看图缩放/平移状态下的关闭飞回矩形计算与根 Tab / 发现页活跃 tab 加载门控
  - 本次 `[gemini]`：补齐并同步 5 份标准化文档，确立 Gemini / GPT 分离提交规范

## 已完成

- **协议与图源**
  - 协议版本同步至官方 **`v2.1.15`**（`core/JmConfig.kt`），已验证核心接口可用
  - `IMAGE_SHARDS` 扩展至 **9 个可用域名**（移除实测 403 的 `18comic.vip`），「测速最优」哨兵迁至 `IMAGE_SHARD_BEST = -1`，阅读器图源抽屉支持滚动与域名副标题
- **功能特性**
  - 详情页「疑似已收藏」检测（封面特征 + 归一化标题匹配）、卡片布局重设计与快捷隐藏
  - 作者主页新增「已收藏」tab、发现页新增「排行榜」与周期切换、详情评论分页
  - 详情页内页预览固定槽位占位（消除逐张缩放跳动）+ 解码完成淡入 + 内存缓存 `DetailPreviewCache`
  - 深色模式、隐私防窥（`FLAG_SECURE`）、5 MiB JSON 备份/恢复、追更提醒（底栏红点）、离线下载完整性校验
- **动效与交互**
  - 全局 edge-to-edge 沉浸布局，阅读器改用 `ignoringVisibility` insets，显隐系统栏/顶底栏时画面零垂直跳动
  - 悬浮玻璃底栏入退场动画 + 浅色磨砂底膜对比度优化（减轻「我的」页左侧图标透出脏斑）
  - `IosSegmentedControl` 去点击灰底闪烁、收紧弹簧并同步下方 `Crossfade`
  - 漫画卡片 → 详情页景深缩放后退、动态悬浮投影、同步上浮与 `DetailLoadingSkeleton`（消除首次冷开封面闪烁）
  - 全屏看封面 / 内页预览共享边界展开（`320ms`）/ 收回（`260ms`），支持缩放平移后精准缩回原槽位
  - 阅读器双击缩放缓动（`220ms`）、沉浸迷你页码胶囊淡入淡出
- **工程规范**
  - 完成 `README.md`、`AGENTS.md`、`docs/ARCHITECTURE.md`、`docs/PROGRESS.md`、`CHANGELOG.md` 标准化维护，确立 `[gemini]` / `[gpt]` 提交分离规则

## 待处理（Backlog）

- [ ] 视真机体验情况，决定是否发布 **`v0.8.16`**（包含 `157f9a1` 缩放关闭飞回修复与活跃 tab 加载门控）
- [ ] 在真机 `4cc0527b` 上回归确认 `v0.8.15` / 后续版本长列表滑动与全屏看图手感
- [ ] 持续跟进官方 `v2.1.15+` 接口与图源可用性变化
- [ ] 评估是否补充少量 Compose UI 自动化测试覆盖关键导航与阅读器路径

## 已知问题与限制

- **异步落盘限制**：`ReaderPrefs` / `ReadingHistory` 使用 `SharedPreferences.Editor.apply()` 异步落盘，正常退出/切后台会 `flush()`，但进程被强杀或断电时未执行的异步写入仍可能丢失。
- **UI 自动化缺失**：Compose 渲染、手势与端到端网络流程暂无自动化测试，目前依赖 `emulator-5572` 录屏逐帧人工/子代理复核。
- **模拟器网络**：`emulator-5572` 重启后 `adb reverse tcp:7897 tcp:7897` 会失效，需重新执行。
- **图源地区差异**：`18comic.vip` 在当前网络下返回 403（已从图源列表移除）；其余 9 个域名底层均为 Cloudflare Anycast，前 3 个 `jmapiproxy1.cc` 共用 IP 但各自独立缓存桶。
- **编译警告**：`statusBarColor`/`navigationBarColor`、`HttpAwait.resume`、`Icons.Filled.Reply` 及 `LibraryScreen` 的 Coil 实验 API 存在非阻塞编译警告。

## 最近一次验证结果

- **JVM 单元测试**（2026-12-28，commit `157f9a1` 之前工作区）：
  - 命令：`gradle :app:clean :app:testDebugUnitTest`
  - 结果：`BUILD SUCCESSFUL in 1m 31s`
  - 统计：**`SUITES=48 TESTS=378 FAILURES=0 ERRORS=0 SKIPPED=0`**
- **模拟器动效复测**（2026-12-28，`emulator-5572` / `jm-motion-qa`，`v0.8.15` 基线）：
  - `v2_reader.mp4`（10 FPS 复核）：阅读器显隐系统栏/顶底栏时漫画 100% 垂直静止、零跳动；迷你页码胶囊平滑淡入淡出。
  - `v3_detail_and_cover.mp4` & `v3_preview_viewer.mp4`（8–10 FPS 复核）：详情景深飞入与骨架屏零闪烁通过；全屏封面与预览展开/收回（含切页缩回第 2 格）通过。
- **发版验证**：`v0.8.15`（`versionCode = 48`）已通过 `tools/release.ps1` 构建、推送、打 tag 并发布到 GitHub Releases。
