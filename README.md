# JMReader

> 第三方 JM（18comic）Android 客户端。Kotlin + Jetpack Compose，单 Activity + overlay 栈，仅用 Activity 级 ViewModel 在配置变化时保留导航入口，无 DI 框架。

[![Release](https://img.shields.io/github/v/release/cycle123123123/cc?label=release)](https://github.com/cycle123123123/cc/releases/latest)
[![Platform](https://img.shields.io/badge/Android-7.0%2B-3DDC84?logo=android&logoColor=white)](#下载)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.x-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![Compose](https://img.shields.io/badge/Jetpack%20Compose-Material%203-4285F4?logo=jetpackcompose&logoColor=white)](https://developer.android.com/jetpack/compose)
[![License](https://img.shields.io/github/license/cycle123123123/cc)](LICENSE)

![JMReader 界面预览](docs/screenshots/hero.png)

## 技术栈

- **语言与 UI**：Kotlin 2.x、Jetpack Compose（BOM `2024.12.01`）、Material 3、Edge-to-Edge 沉浸布局
- **网络与图片**：OkHttp `4.12.0`、Coil Compose `2.7.0`
- **异步与序列化**：kotlinx-coroutines-android `1.9.0`、kotlinx-serialization-json `1.7.3`
- **平台**：`minSdk 24`（Android 7.0）/ `targetSdk 35`（Android 15），JDK 17，Gradle 8.9
- **测试**：JUnit 4 `4.13.2`、kotlinx-coroutines-test `1.9.0`（当前 53 个测试套件 / 411 个 JVM 用例）

## 功能

**浏览与发现**

- 首页：最新上架、分区横滑、继续阅读、协议更新提示、下拉刷新、骨架屏
- 发现：分类（三排筛选，向下滚动自动收起、回顶自动展开）、标签、每周必看、随机推荐、排行榜（支持周期切换）
- 搜索：关键词 / 分类 / 排序 / 车号直达与剪贴板识别，最近搜索 + 热门标签
- 全站统一 3 列封面网格：右上角角标、底部点击/爱心、**触底自动加载**、疑似已收藏提示

**详情与作者**

- 共享元素封面飞入/返回（带底层景深缩放与动态悬浮阴影）+ 对齐封面槽位的加载骨架屏
- 共享边界全屏看封面与内页预览（`320ms` 展开 / `260ms` 收回，预览切页后精准缩回对应槽位，支持缩放与保存到相册）
- 续读记忆（「继续第 N 话」胶囊 + 目录「續讀」标记）、单话本自动隐藏目录页签
- 疑似已收藏卡片与快捷隐藏、作者主页「作品 / 已收藏」筛选
- 收藏、点赞、评论分页 / 回复 / 删除、章节下载状态与正/倒序切换

**阅读器**

- 全局 edge-to-edge 真沉浸：显隐系统栏和顶底栏时漫画画面保持垂直静止
- 纵向滚动 / 横向翻页，双击缓动缩放与双指缩放，音量键翻页，长按保存到相册
- 底栏：页码拖动条 + 上一话 / 下一话 + 纵向·书签·图源·更多设置
- 9 个实测可用图源域名 + 一键测速选最优（`IMAGE_SHARD_BEST`）
- 进度保存、书签、亮度/方向锁定、换话自动从第 1 页开始并预取下一话前三页

**我的与系统**

- iOS 分组样式、浅/深色主题（跟随系统 / 浅色 / 深色）、隐私防窥（`FLAG_SECURE`）
- 云端收藏（收藏夹管理、长按移动）、追更提醒（底栏红点）、云端历史、本地历史
- 屏蔽管理（手动规则与按 UID 派生收藏快照分离）、阅读统计、诊断日志、下载管理（离线直读）
- 5 MiB 上限 JSON 本地备份与恢复（不含凭据）、GitHub Release 内置更新

## 截图

| 首页 | 详情 | 阅读器 | 我的 |
|:--:|:--:|:--:|:--:|
| ![首页](docs/screenshots/home.png) | ![详情](docs/screenshots/detail.png) | ![阅读器](docs/screenshots/reader.png) | ![我的](docs/screenshots/profile.png) |

> 截图为界面示意图：封面与内页以灰块替代，避免展示成人内容。

## 下载

最新版本：**[jmreader.apk](https://github.com/cycle123123123/cc/releases/latest/download/jmreader.apk)**（约 2.0 MB）

- 支持 Android 7.0（API 24）及以上
- 应用内「我的 → 檢查更新」可自动升级；有 root 时优先静默安装，否则走系统安装器

## 运行、构建与测试

```powershell
$env:JAVA_HOME='C:\Android\jdk-17'
$env:ANDROID_HOME='C:\Android\Sdk'
$env:PATH="C:\Android\jdk-17\bin;C:\Android\gradle-8.9\bin;$env:ANDROID_HOME\platform-tools;$env:PATH"

gradle ciCheck                   # 单测、Debug Lint、Debug 和 Release 构建，不发布
gradle :app:assembleDebug        # 构建调试包
gradle :app:testDebugUnitTest    # 运行全部 JVM 单测（53 个套件 / 411 个用例）
gradle :app:assembleRelease      # 构建 R8 压缩包（~2.0 MB）
```

安装到模拟器或设备（注意：debug 与 release 签名不同，覆盖安装必须同签名）：

```powershell
adb -s <serial> install -r app/build/outputs/apk/release/app-release.apk
```

发版流程（构建 → 推送 → tag → Draft Release → 上传并核验 `jmreader.apk` → 发布）：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\tools\release.ps1 -Notes "- 更新说明"
```

## 协议实现

- 当前声明适配官方协议版本 **`v2.1.15`**（集中配置在 `core/JmConfig.kt`）
- 请求头 `Token = md5(ts + secret)`、`Tokenparam = "{ts},2.1.15"`
- 响应体 AES-ECB 解密，密钥依次尝试两个内置 secret
- 图片为纵向分条乱序，条数由 `md5(aid + 文件名)` 末位决定，在客户端还原

## 文档导航

- [`AGENTS.md`](AGENTS.md) — AI 协作规范、禁止改动项、多 AI 提交分离与测试要求
- [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) — 模块划分、数据流、缓存层级与可靠性设计
- [`docs/PROGRESS.md`](docs/PROGRESS.md) — 已完成、待处理、已知问题与最近一次验证结果
- [`CHANGELOG.md`](CHANGELOG.md) — 各版本更新记录
- [`docs/API.md`](docs/API.md) — 协议与接口细节
- [`docs/DECISIONS.md`](docs/DECISIONS.md) — 关键设计决策

## 免责声明

- 本项目为**个人学习与技术交流**用途，与内容提供方无任何关联，非官方客户端。
- App 不存储、不分发任何作品内容，所有数据均来自第三方接口，版权归原作者与原站所有。
- 请勿用于商业用途；请支持正版。使用本软件产生的一切后果由使用者自行承担。

## License

[MIT](LICENSE)
