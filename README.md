# 夸克影音（QuarkPlay）

面向安卓的个人夸克网盘视频播放器：在应用内通过 WebView 登录夸克并抓取 Cookie，浏览网盘目录后用 ExoPlayer（Media3）播放视频直链，同时接入夸克 AI 实时字幕与本地外挂字幕，并附带针对网课/学习场景的声音工具与播放体验优化。

- 包名：`com.quarkplay.app`
- 技术栈：纯 Java 17 + AndroidX + Material3 + Media3 1.11.2（ExoPlayer / HLS / Session）+ OkHttp 4.12
- 版本要求：Android 7.0（minSdk 24）及以上，targetSdk 36
- 架构约束：不引入 Kotlin、Compose、Room、Gson 或 native 库，JSON 统一使用 `org.json`

## 界面预览

<table>
  <tr>
    <td align="center" width="50%"><img src="docs/screenshots/player.jpg" alt="播放主界面" width="100%" /><br /><sub>播放主界面（自绘控制栏 / 字幕与工具入口 / 顶部状态栏）</sub></td>
    <td align="center" width="50%"><img src="docs/screenshots/more_main.jpg" alt="更多分类菜单" width="100%" /><br /><sub>「更多」分类菜单（字幕 / 声音 / 播放 / 诊断 多层级导航）</sub></td>
  </tr>
  <tr>
    <td align="center" width="50%"><img src="docs/screenshots/more_sound.jpg" alt="声音与网课工具" width="100%" /><br /><sub>声音工具（音量统一实时增益 / 网课修音与声道 / 音效）</sub></td>
    <td align="center" width="50%"><img src="docs/screenshots/more_eq.jpg" alt="均衡器音效预设" width="100%" /><br /><sub>均衡器音效预设（6 档预设点选即听）</sub></td>
  </tr>
</table>

<div align="center">
  <img src="docs/screenshots/drive.jpg" alt="网盘目录与播放进度" width="280" /><br />
  <sub>网盘文件浏览（视频缩略图 / 文件大小 / 「已看 N%」历史进度角标）</sub>
</div>

## 功能特性

### 播放与清晰度
- 原画直链起播，支持自动降档转码流（HLS / fmp4 / mp4）与手动选择清晰度档位；直链卡顿/IO 错误可自动切换或重取链接。
- 播放地址过期自愈与断网恢复：解析 `auth_key` / OSS `Expires` 过期时间，临期主动刷新链接；无网时进入非阻塞等待，网络恢复自动续播。
- 本地字节磁盘缓存（`CacheDataSource` + `SimpleCache`，LRU 上限 512MB）：只缓存原画直链，独立缓存命名空间避免与转码流混串，往回快退命中本地缓存免去 CDN 首字节等待。
- 进度调节双通道：底部标准全片刻度进度条顺畅拖动；画面左右横滑采用减速映射防止滑满一屏跳全片。
- 双击快进/快退合并：首跳即时生效（单击零延迟），连点累计目标并在停手 450ms 后合并补一次 `seek`，避免连续打断 HTTP 下载流导致卡死在缓冲中。
- MKV 多音轨切换与跨清晰度/重取链后音轨保持；支持倍速、循环/自动连播、画中画式后台播放与 MediaSession 通知栏控制。

### 字幕
- 夸克 AI 实时字幕：对接实时转写接口（非公开接口，协议来自客户端逆向研究，含心跳、WebSocket 转写与 16k PCM 音频推送，断点 seek 自动重启任务）。
- 外挂字幕：自动匹配/手动加载 SRT、VTT 字幕文件，支持字号、颜色、描边、位置等样式设置。

### 声音与网课工具
- 音量统一（响度归一化）：基于长时语声电平估计与平滑增益，静音/底噪不参与统计，软限幅上限 0.98。
- 5 段均衡器（60Hz / 230Hz / 910Hz / 3.6kHz / 14kHz）：原声、清晰人声、流行、低音增强、高音增强、影院预设，软限幅防削波。
- 网课修音：5 级 RBJ 滤波组合（压低 90–180Hz 低频闷轰、提升人声清晰度频段），专治部分录课麦克风低频过重盖住人声。
- 声道工具：单声道合并、左右声道平衡（-100 ～ 100）调节，互斥联动自动同步。

### 文件浏览与使用体验
- 网盘目录浏览、排序、最近播放横向卡片、本地 SQLite 播放进度历史。
- 预设文件夹模式（如「学习」「助眠」），一键切换根目录分区。
- 睡眠定时（倒计时不走暂停，支持播完当前集关闭与到期前提醒）。
- 横屏沉浸式播放、自绘控制栏（3 秒自动隐藏）、亮度和音量竖滑手势、顶部时钟/电量显示、暂停中央图标自动渐隐。
- 浅色/深色主题、网盘页与播放页分离的后台播放服务架构。

## 下载安装

前往本仓库的 [**Releases**](../../releases) 页面下载最新版本 APK（如 `QuarkPlay-1.0.31.apk`）直接安装。

> 提示：当前 Release APK 使用项目构建配置的 debug keystore 签名（与直接 `assembleRelease` 产物一致，便于版本间直接覆盖安装）。若与你设备上已安装的其他来源版本签名不同，需先卸载旧版（会清除本地登录 Cookie 和播放历史）。

## 从源码构建

本项目未附带 Gradle wrapper，使用标准 `gradle` 命令构建。已验证构建环境为 **JDK 17 + Gradle 9.6.1 + AGP 9.3.1**（注意 PATH 上的 Java 版本需为 17，使用更高版本 JDK 会构建失败）。

1. 安装 JDK 17 与 Android SDK（`compileSdk 36`，`platform-tools`、`build-tools`），设置 `ANDROID_HOME` 环境变量。
2. 执行构建：

```bash
# Windows (Git Bash / CMD / PowerShell) 与 macOS/Linux 通用（JDK 17 在 PATH 前时）
gradle assembleDebug
gradle assembleRelease
```

产物位置：
- `app/build/outputs/apk/debug/app-debug.apk`
- `app/build/outputs/apk/release/app-release.apk`（默认使用 debug keystore 签名，个人二次分发可自行配置签名 keystore）

## 运行单元测试

`_test/` 下有一套**不依赖 Gradle** 的纯 JVM 单测（13 个测试套件统一入口 `AllTests`），覆盖字幕解析与样式、睡眠定时、音量统一（真实处理器）、EQ 与声道平衡/修音处理器、链接过期解析、横滑映射与双击合并状态机、选流逻辑、排序等。

使用 `javac` / `java`（JDK 17）编译时需要类路径包含：
- `android.jar`（SDK platforms 目录）
- `media3-common-1.11.2-runtime.jar`（Gradle 缓存中）
- `guava-33.4.0-jre.jar`
- `json-20180813.jar`

将上述处理器与字幕纯逻辑源文件连同 `_test/src/*.java` 编译到同一输出目录后运行主类 `AllTests` 即可，全部通过时输出 `ALL TESTS OK (all suites)`。更详细的项目架构约定见 [`AGENTS.md`](./AGENTS.md)。

## 目录结构

```text
app/src/main/java/com/quarkplay/app/
  ui/                  登录、网盘浏览、播放器与设置页面（纯 Java View/自绘控制层）
  net/                 夸克网盘 HTTP API、直链与转码目录解析（QuarkClient / PlaySource）
  subtitle/            夸克 AI 实时字幕客户端、SRT/VTT 解析与字幕样式
  player/              PlaybackService（后台播放+通知栏）、音量统一/EQ/修音/声道处理器、定时器、缓存
  HistoryStore.java    SQLite 播放历史
  SettingsStore.java   SharedPreferences 配置与预设
_test/                 独立 javac 单元测试源码（含假 Cookie 测试样例）
```

## 隐私与安全说明

- Cookie 与配置仅保存在应用私有目录（`MODE_PRIVATE`），历史记录保存在私有 SQLite 数据库；Manifest 已关闭 `allowBackup` 和明文 HTTP。
- 仓库已忽略 `_research/`（本地逆向参考证据）、`_shots/`（截图）和 `_test/prefs*.xml` 等含敏感信息的本地文件；请勿将自己的 Cookie、抓包文件或含账号信息的配置上传到仓库。
- 发布快照中的模拟器测试预设文件（`_test/prefs.xml` 等）仅包含 `fake123` 等占位假 Cookie。

## 免责声明

本项目为个人学习与交流项目，与夸克（UC / 阿里巴巴）官方无任何关联或背书。夸克登录 Cookie、直链/转码地址策略以及 AI 实时字幕均依赖非公开接口，可能因官方接口调整、风控策略或会员限速而发生变化甚至失效，使用风险自负。请仅用于播放你自己账号网盘内合法拥有观看权的视频内容，并尊重内容版权。

## 许可证

本项目基于 [MIT License](./LICENSE) 开源。
