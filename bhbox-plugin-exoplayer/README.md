# ExoPlayer 播放器插件

> 插件 ID：`bh.box.plugin.exo` · 类型：player（视频播放引擎） · 版本：`1.2.0` · 构建 minSdk：`23`

## 简介

基于 ExoPlayer（media3）的视频播放引擎插件，支持隧道模式（tunnel）以降低播放功耗。

## 插件标识

| 字段 | 值 |
| --- | --- |
| 插件 ID | `bh.box.plugin.exo` |
| 类型 | player（视频播放引擎） |
| 入口类 (mainClass) | `bh.box.plugin.exo.ExoPlugin` |
| 版本号 | `120`（`1.2.0`） |
| 最低 Android 版本（构建） | API 23 |
| 发布下载地址 | https://h-box-release.netlify.app/release/plugins/exoplayer.apk |

## 技术栈与关键依赖

- 插件接口基类来自 `com.github.cyf783:bhbox-catvod:1.0.7`（compileOnly，与主工程 catvod 模块二进制一致）
- Android Gradle Plugin 8.5.1，compileSdk 36，targetSdk 28，仅构建 `arm64-v8a` ABI
- ExoPlayer media3 系列预编译 AAR（`app/libs/lib-*-release.aar`，含 exoplayer / datasource / decoder-ffmpeg / rtsp / dash / hls / smoothstreaming 等）
- packaging 排除 `libavfilter.so`、`libavdevice.so` 以精简体积

## 目录结构

```
.
├── app/
│   ├── build.gradle          # :app 模块构建脚本（命名空间、依赖、混淆）
│   ├── libs/                 # 预编译依赖（AAR/JAR/SO，按需）
│   ├── proguard-rules.pro
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── assets/           # plugin.json + 运行所需资源（二进制/脚本/运行时）
│       ├── java/             # 插件入口类（即 plugin.json 中的 mainClass）
│       └── jniLibs/          # 原生库（.so，按需，仅 arm64-v8a）
├── build.gradle              # 根工程：AGP 版本与 ext 配置（compileSdk/minSdk/targetSdk 等）
├── gradle.properties
├── settings.gradle           # rootProject.name = bhbox-plugin-<name>
├── gradle/                   # 共享脚本（如 proguard-dictionary.gradle）
├── gradlew / gradlew.bat
└── local.properties          # 本地 SDK 路径（不入库）
```
> 注：部分子目录（libs / jniLibs / 特定 assets）仅在有对应需求时存在。

## 构建要求

- **JDK 17**：AGP 8.5.1 需要 JDK 17（构建脚本优先选用 `~/.sdkman/candidates/java/17.0.15-zulu`，其次 Android Studio JBR）。
- **Android SDK**：Platform 36（compileSdk 36）+ 对应 Build Tools。
- **Gradle**：项目 wrapper 自带（无需单独安装），直接执行 `./gradlew` 即可。
- **ABI**：仅支持 `arm64-v8a`。

## 构建

```bash
./gradlew :app:copyApk --no-build-cache
```

构建产物（release APK）会被复制到工程内的 `apk/plugins/<name>.apk`。

> 多插件统一打包：回到仓库根目录执行 `./build-all.sh`（`build-all.sh` 会逐个调用各插件的 `:app:copyApk`，并将全部 APK 汇总到 `BHBox/apk/plugins/`）。

## 与 BHBox 集成

本插件是一个**独立 APK**，由 BHBox 主程序的 `PluginManager` 通过 `DexClassLoader` 动态加载，安装目录为 `/files/plugins/{id}/`。
插件自身元数据定义在 `app/src/main/assets/plugin.json`（含名称、类型、入口类、版本、配置参数等）。
开发接口（`Plugin` / `ServicePlugin` / `SpiderPlugin` / `PluginCache` 等）由 `com.github.cyf783:bhbox-catvod` AAR 提供。

## 配置参数

插件安装后可在 BHBox 设置中对以下参数进行调整：

- decoder（解码配置，radio）：硬解码 / 软解码
- tunnel（隧道模式，radio）
- sound_effect（音效模式，radio）：关闭 / 影院 / 重低音 / 3D环绕 / HiFi / 人声增强（audiofx 效果链，换集生效）
- effect_strength（效果强度，radio）：轻 / 标准 / 强（音效预设的缩放系数）
- night_mode（夜间模式，radio）：DynamicsProcessing 压限压低动态范围（仅 API 28+ 生效，低版本静默关闭）
- buffer（缓冲策略，radio）：省流（15/30s 低水位，弱网省内存）/ 标准（30/60s 缺省）/ 极速（50/90s 大预缓冲）

> 音效限制：输出为 bitstream 直通（AC3/EAC3 passthrough、隧道模式）时不经过 audiofx 效果链，音效自动失效；个别 OEM TV 会静默 no-op audiofx，可查 `AudioFx` 日志确认挂载结果。

## 许可

与主工程 BHBox 一致，采用 **GNU AGPL v3** 许可证。
