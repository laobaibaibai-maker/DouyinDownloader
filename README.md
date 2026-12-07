<div align="center">

# 抖音下载 · DouyinDownloader

**粘贴一条分享链接，把无水印视频落到你自己的文件夹里。**

前台服务下载 · 断点续传 · 暂停继续 · 零第三方网络库

[![Release](https://img.shields.io/github/v/release/laobaibaibai-maker/DouyinDownloader?style=flat-square&color=FE2C55)](https://github.com/laobaibaibai-maker/DouyinDownloader/releases)
[![Android](https://img.shields.io/badge/Android-7.0%20%E2%80%93%2016-3DDC84?style=flat-square&logo=android&logoColor=white)](https://developer.android.com)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.3-7F52FF?style=flat-square&logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![Size](https://img.shields.io/badge/APK-4.9%20MB-lightgrey?style=flat-square)](#构建)
[![License](https://img.shields.io/badge/License-MIT-yellow?style=flat-square)](#许可)

<img src="docs/screenshots/home.png" width="23%" alt="主界面" />&nbsp;
<img src="docs/screenshots/parsed.png" width="23%" alt="解析结果" />&nbsp;
<img src="docs/screenshots/downloading.png" width="23%" alt="下载中" />&nbsp;
<img src="docs/screenshots/about.png" width="23%" alt="关于" />

<sub>截图中的分享链接与作品信息已做模糊处理</sub>

</div>

---

## 这是什么

一个 4.9 MB 的单 Activity 安卓应用。把抖音分享文案丢进去，它把作品解析成一个直链，然后用一个带通知栏控制的前台服务把视频原样写进你指定的文件夹——**不转码、不压缩、不加水印**。

它解决的是三件小事：

- 抖音的「保存到相册」会带水印，网页端接口又被 Argus 签名挡住
- 大文件下载到一半被杀进程，得从 0 开始
- 关屏之后下载就断，回来发现啥也没了

第 1 条靠 SSR 页面绕开签名，第 2、3 条靠 Range 续传和一个不会因为关屏就死掉的前台服务。

## 特性

| | |
|---|---|
| **无水印** | 走 `aweme/v1/play` 而不是带水印的 `playwm`，拿的是原始码流 |
| **断点续传** | `Range: bytes=N-` + `Content-Range` 起点校验，错位数据不写盘 |
| **跨会话续传** | 进程被杀、断网、服务被系统停掉，重新下同一作品自动认领原文件 |
| **暂停 / 继续** | 主动 `disconnect()` 打断阻塞中的 `read()`，响应是毫秒级而不是等超时 |
| **通知栏控制** | 进度条 + 暂停/继续/取消，不用回 App 就能操作 |
| **后台稳定** | 前台服务 + `PARTIAL_WAKE_LOCK`，关屏、切后台、划掉最近任务都不停 |
| **保存位置自选** | SAF 选任意目录（含 SD 卡、网盘同步目录），持久化授权，下次自动沿用 |
| **图文作品** | 图片按原始格式（webp/jpg）批量落盘，不走视频流程 |
| **零网络依赖** | 纯 `HttpURLConnection`，没有 OkHttp / Retrofit / ExoPlayer |

## 工作原理

### 一、解析：绕开 Argus 签名

抖音网页端的数据上了 `ArgusSecurityPlugin` 签名校验，直接请求 JSON 接口会拿到 `Blocked by ArgusSecurityPlugin`。所以不走接口，走**带访客凭证的 SSR 页面**：

```mermaid
sequenceDiagram
    autonumber
    participant U as 用户
    participant A as MainActivity
    participant P as DouyinParser
    participant D as douyin.com

    U->>A: 粘贴分享文案
    A->>P: parse(text)
    P->>D: GET v.douyin.com/xxxxx（跟随 302）
    D-->>P: /share/video/{aweme_id}
    P->>D: POST ttwid/union/register（注册匿名访客）
    D-->>P: Set-Cookie: ttwid=…（效期一年，本地缓存）
    P->>D: GET m.douyin.com/share/video/{id}（Cookie: ttwid）
    D-->>P: HTML，SSR 注入 window._ROUTER_DATA
    P-->>A: VideoInfo（标题 / 作者 / 封面 / play_addr.uri）
```

拿到 `play_addr.uri` 之后拼无水印直链：

```
https://aweme.snssdk.com/aweme/v1/play/?video_id={uri}&ratio=1080p&line=0
```

`play` 是干净版，`playwm` 是带水印版，很多脚本在这两个词上翻过车。

`_ROUTER_DATA` 是一段不保证格式的内联 JSON，用括号配对而不是正则去抠，能容忍嵌套和字符串里的花括号。多候选地址会先 `Range: bytes=0-1023` 探一次，谁先能用就用谁，失败自动换下一个。

### 二、下载：把「中断」当成常态

下载状态机只有七个状态，但每个状态迁移都得考虑「进程随时会被杀掉」：

```mermaid
stateDiagram-v2
    [*] --> IDLE
    IDLE --> RUNNING: 点「下载」
    RUNNING --> PAUSING: 点「暂停」
    PAUSING --> PAUSED: read() 被 disconnect 打断
    PAUSED --> RUNNING: 点「继续」→ Range 续传
    RUNNING --> DONE: 落盘字节 == Content-Length
    RUNNING --> PAUSED: 网络断 / 服务被停（被动中断，字节保留）
    RUNNING --> CANCELLED: 点「取消」
    CANCELLED --> [*]: 删除未完成文件
    DONE --> [*]
```

几个关键设计：

**续传怎么定位写入点。** 每次尝试先问目标文件当前多大，用 `ParcelFileDescriptor` 打开后 `FileChannel.position(已有字节)`，再发 `Range: bytes=N-`。服务端回 `206` 就接着写；回 `200` 说明不认 Range，truncate 后从头覆盖；回 `416` 说明本地已经比远端大（或已完整），直接收尾。SAF 和 MediaStore 都给不出真实文件路径，所以只能用 fd + channel，不能用 `RandomAccessFile`。

**`Content-Range` 必须校验。** 服务端偶尔会忽略 Range 或返回错位的区间，如果照着写就会把两段不同的数据拼进一个文件——播放器上是「能播但花屏」，很难查。所以 206 响应必须确认返回区间起点等于本地偏移，不等就禁用 Range 重下整段。

**「用户取消」和「被动中断」是两码事。** 这是踩得最深的一个坑：协程被取消的原因可能是用户点了取消，也可能是系统要回收进程。早期版本一视同仁地清理文件，结果关屏就被提示「已取消下载，未完成的文件清理」。现在只有一个标记位决定要不要删文件——用户明确点的取消才删，其他情况一律保住字节，界面显示「已中断 · 已保存 72.51 MB · 点『继续』接着下」。

**任务代次防竞态。** 取消后立刻重下、或者服务被重建，会出现「旧任务的收尾代码覆盖新任务状态、甚至 `stopSelf()` 把新任务一起停掉」。每次任务带一个自增 `generation`，收尾时校验代次，不等于当前值就丢弃。`startJob` 里还会 `cancelAndJoin` 上一个任务，保证同一时刻只有一个写入者。

**UI 推送要节流。** 128 KB 一个回调，高速下载时每秒几十次，`StateFlow` + 进度条动画会把主线程压满，表现是按钮点了没反应。服务侧限到「百分比变化 + ≥150 ms」之后才推。

## 工程结构

```
app/src/main/java/com/laobai/douyindl/
├── MainActivity.kt        单 Activity：粘贴即解析、状态渲染、SAF 选目录
├── DownloadService.kt     前台服务：通知栏进度与动作、WakeLock、代次管理
├── Downloader.kt          下载内核：多 URL 回退、Range 续传、三种落盘方式
├── DouyinParser.kt        短链 → aweme_id、ttwid 注册、_ROUTER_DATA 抽取
├── DownloadState.kt       进程内状态总线（StateFlow），界面重建后可恢复
├── Prefs.kt               ttwid 缓存 / 下载目录 / 未完任务登记
├── model/VideoInfo.kt     作品模型（Serializable，可跨进程传递）
└── net/Http.kt            HttpURLConnection 封装：手动 gzip、302、POST、探测
```

没有 DI 框架、没有 Repository 分层、没有 NavHost——这个体量的应用加上去只会让「下载被中断」这条链路更难追。状态只有一个来源（`DownloadState`），写入只有一个入口（`Downloader`）。

## 实测

模拟器 + 真机（Pixel 6 API 37 / Galaxy S25 Ultra），415 MB 视频：

| 场景 | 结果 |
|---|---|
| 完整下载 | 落盘 435 580 829 字节，与 `Content-Length` 完全一致 |
| 下到 216 MB 被 LMK 杀进程 | 重下 `code=206 已有=216529248B`，接着走完 |
| 暂停 → 继续 | `code=206 已有=27708161B`，从暂停点续传 |
| 取消 → 1.35 秒后重下 | `code=200 已有=0B`，旧任务没有误伤新任务 |
| 关屏 25 秒 | `PARTIAL_WAKE_LOCK` 持有期间下载持续，直接下完 |
| 外部 `am stopservice` | 界面转「已中断 · 已保存 72.51 MB」，文件保留；点继续自动重建服务，`code=206 已有=76306785B` |

## 构建

```bash
git clone https://github.com/laobaibaibai-maker/DouyinDownloader.git
cd DouyinDownloader
./gradlew assembleRelease      # 复用 debug 签名，产物可直接安装
```

环境：AGP 8.10.1 / Gradle 8.14 / Kotlin 2.3.10 / compileSdk 36 / minSdk 24。
项目目录含中文时需在 `gradle.properties` 打开 `android.overridePathCheck=true`。

## 已知限制

- **解析跟着抖音改版走。** `_ROUTER_DATA` 的结构是私有约定，是本项目最脆弱的一环；改版后大概率只需调整取值路径。
- **不支持登录态内容。** 用的是匿名访客 ttwid，需要登录才能看的内容（部分私密/好友可见作品）解析不到。
- **单线程顺序写。** 没有分片并发，速度上限取决于 CDN 单连接带宽。
- **厂商省电策略仍是变数。** 部分 ROM 需要手动在「应用启动管理」里关掉自动管理；此时最坏情况是掉到「已中断」，不会丢文件。

## 免责声明

本项目仅用于个人学习与技术研究。请勿用于批量抓取、二次分发或任何侵犯著作权与平台条款的用途。下载内容的版权归原作者所有，使用者需自行承担相应责任。

## 许可

MIT License
