# AGENTS.md

## 工作区与文档索引

- Android 项目位于 `jmapp/`（**git 仓库根**）。上层目录的 `comics/`、`jdapp/`、`shots/` 与本 App 无关，不要改动。
- 5 份核心维护文档：
  - `README.md` — 项目用途、技术栈、运行/构建/发版方式
  - `AGENTS.md` — AI 开发规范、禁止改动项、测试与提交要求（本文件）
  - `docs/ARCHITECTURE.md` — 模块划分、数据流、缓存层级与可靠性设计
  - `docs/PROGRESS.md` — 已完成、待处理、已知问题与最近一次验证结果
  - `CHANGELOG.md` — 各版本更新记录
- 其他参考：`docs/API.md`（协议细节）、`docs/DECISIONS.md`（设计决策）。

## 禁止改动与安全红线

- 禁止修改 `jmapp/` 仓库以外的目录与文件。
- 禁止读取、打印或提交敏感凭据：`%USERPROFILE%\.config\jmreader\token.txt`、`keystore.properties`、`keystore/`。
- 禁止使用 PowerShell 5.1 的 `Get-Content` / `Set-Content` 修改 `.kt` 文件（会把 UTF-8 当 GBK 读并写回乱码）；改源码请用编辑工具或 Python `open(..., encoding='utf-8', newline='\n')`。
- `.ps1` 脚本必须保持 **UTF-8 带单个 BOM**；改完需用 `powershell -NoProfile -File <script>.ps1` 做语法验证。
- 禁止向真机 `4cc0527b` 覆盖安装 debug 包或执行 `adb uninstall com.jmreader`（签名不同且会清空本地用户数据）。
- 禁止 `git push --force`、强制覆盖已发布 tag/Release，或为了通过构建而删除/弱化已有单元测试。

## 多 AI 协作与提交规范（Gemini / GPT 分离）

- **归属分离**：Gemini 与 GPT 的改动**严禁混在同一个 commit 中**。切换 AI 协作或完成一项独立改动后，应先单独提交各自的文件，方便按归属审查和独立回滚。
- **提交信息格式**：
  - Gemini 提交：`<type>(<scope>): <简明描述> [gemini]`
  - GPT 提交：`<type>(<scope>): <简明描述> [gpt]`
  - 例：`docs: standardize project docs and multi-AI commit workflow [gemini]`、`fix(ui): refine fullscreen viewer close transform and active tab gating [gpt]`
- **提交前检查**：
  1. `git status --short` 确认只包含本次目标文件，无临时文件/APK/截图残留。
  2. 跑通 `gradle :app:testDebugUnitTest`（若出现明显与改动无关的 `Unresolved reference`，优先执行 `gradle :app:clean :app:testDebugUnitTest` 排除陈旧 Kotlin 增量缓存）。
  3. 每次功能/修复完成后同步更新 `docs/PROGRESS.md`；每次发版前更新 `CHANGELOG.md` 与 `app/build.gradle.kts`。

## 构建与测试

```powershell
$env:JAVA_HOME='C:\Android\jdk-17'; $env:ANDROID_HOME='C:\Android\Sdk'
$env:PATH="C:\Android\jdk-17\bin;C:\Android\gradle-8.9\bin;$env:ANDROID_HOME\platform-tools;$env:PATH"
cd D:\work\javdb\jmapp

gradle :app:assembleDebug
gradle :app:testDebugUnitTest
gradle :app:testDebugUnitTest --tests "com.jmreader.ui.detail.FullscreenViewerMotionTest"
gradle :app:assembleRelease   # R8 开启；产物 app/build/outputs/apk/release/app-release.apk（~2.0 MB）
```

- 本机用系统 `gradle`（8.9）比 `gradlew.bat` 快；包名 `com.jmreader`，`minSdk 24` / `targetSdk 35`。
- 单元测试规模：53 个测试套件 / 411 个 JVM 用例（以 `app/build/test-results/testDebugUnitTest/TEST-*.xml` 为准）。

## 安装与调试

- 真机：`4cc0527b`（当前安装 release 签名包，USB 偶发断开；更新时只能 `adb -s 4cc0527b install -r app-release.apk`）。
- 模拟器：`emulator-5572`（AVD `jm-motion-qa`，用于动效与 UI 调试）。如模拟器无外网，可在宿主机执行：
  ```powershell
  adb -s emulator-5572 reverse tcp:7897 tcp:7897
  adb -s emulator-5572 shell "settings put global http_proxy 127.0.0.1:7897"
  ```
  （模拟器重启后需重新执行 `adb reverse`。）
- `uiautomator dump` 偶有坐标偏移或陈旧内容；精确定位建议结合 `screencap` 或连续两次 dump 对比。

## 发版（GitHub）

- 仓库：`cycle123123123/cc`；固定下载地址：`https://github.com/cycle123123123/cc/releases/latest/download/jmreader.apk`。
- 步骤：更新 `app/build.gradle.kts`（`versionCode` / `versionName`）与 `CHANGELOG.md` → 提交并保持工作区干净 → 运行 `tools/release.ps1 -Notes "..."`（构建 → 校验 → 推 `origin HEAD:main` → 打 tag → 建 Draft Release → 上传并核验 `jmreader.apk` → 发布）。
- 本地 `.git/config` 不要覆盖全局代理；若推送报偶发 TLS EOF 可直接重试一次。
- App 内 `UpdateChecker` 每 15 分钟检查 release；有 root 时优先 `su -c pm install -r` 静默安装，失败回退系统安装器。

## 架构与协议速查

- **分层**：`app/`（单 Activity + `AppContainer`）→ `core/`（纯 JVM + `ImageDescrambler`）→ `data/`（`JmRepository` 门面、`net/`、`page/`、`local/`、`download/`、`update/`、`model/`）→ `ui/`（每屏独立子目录）。仅导航恢复使用 Activity 级 ViewModel，无 DI 框架。
- **状态与刷新**：`HomeState` / `DiscoverState` / `LibraryState` 挂在 `AppRoot` 保活；`RootTab` 通过 `isSelected` / `isActive` 门控仅活跃 tab 触发刷新；列表切回按 `RefreshPolicy` TTL 静默刷新。
- **动效**：全局 edge-to-edge（`MainActivity` + `Theme.kt`）；阅读器用 `statusBarsIgnoringVisibility` / `navigationBarsIgnoringVisibility` 防跳动；全屏看图统一走 `FullscreenViewerMotion` 共享边界展开/收回。
- **协议（`v2.1.15`）**：集中定义在 `core/JmConfig.kt`；`Token=md5(ts+"185Hcomic3PAPP7R")`、`Tokenparam="{ts},2.1.15"`；响应 AES-ECB 解密；`IMAGE_SHARDS` 当前包含 9 个可用图源域名（`IMAGE_SHARD_AUTO = 0`、`IMAGE_SHARD_BEST = -1`）。
- **易错点**：搜索分类用 `c=<slug>`、排序用 `o=mv|tf`（`o=mp` 服务端 500）；周榜期数用 `id`；`total_views` 仅 `/album` 返回；图片分条乱序需客户端按 `md5(aid+文件名)` 还原。
