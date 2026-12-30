# BHBox 插件（bhbox-plugin）

BHBox（宝盒）全部插件的**聚合 Gradle 工程**。21 个插件平铺在本目录（`bhbox-plugin-<名称>/`），由根 [settings.gradle](settings.gradle) 统一聚合构建，共享一份 Gradle Wrapper、仓库配置与混淆字典脚本。

插件接口体系由 [bhbox-catvod](https://github.com/cyf783/bhbox-catvod) 定义：`com.github.catvod.plugin` 下的 `IPlugin` / `IServicePlugin` / `ISpiderPlugin` / `IPlayerPlugin` / `IExtractorPlugin` / `IRuntimePlugin` 五类接口与 `Spider` 基类，插件按需实现并以 `compileOnly` 引入（详见下文）。

## 目录结构

```
bhbox-plugin/
├── settings.gradle          # 自动扫描聚合 bhbox-plugin-*/app（新增插件零配置）
├── build.gradle             # 统一声明 AGP 8.7.3 / Kotlin 2.3.20 / Chaquopy 15.0.1 + 共享 ext
├── gradle.properties        # 统一构建属性
├── gradle/wrapper/          # 共享 Gradle Wrapper（8.10.1）
├── gradle/proguard-dictionary.gradle   # 共享混淆字典生成脚本（各 app 模块 apply）
├── gradlew / gradlew.bat / local.properties / .gitignore
├── build.sh / build.bat     # 插件专用构建入口（菜单：打包收集 APK）
└── bhbox-plugin-<名称>/     # 各插件，仅保留 app/、README.md、.gitignore
    └── app/
        ├── build.gradle     # 插件自身的依赖与打包配置
        └── src/main/
            ├── AndroidManifest.xml
            ├── assets/plugin.json      # 插件清单（版本号唯一真源）
            ├── java/                   # 插件实现（bh.box.plugin.<名称> 包）
            └── python/ ...             # 仅 pyspider（Chaquopy 内嵌 Python）
```

## 构建

从本目录（聚合根）执行：

```bash
# 单个插件
./gradlew :bhbox-plugin-exoplayer:app:assembleRelease

# 全部插件
./gradlew assembleRelease

# Debug
./gradlew :bhbox-plugin-mpvplayer:app:assembleDebug
```

产物在各插件 `app/build/outputs/apk/release/`（未签名 APK，插件为动态加载形态，无需签名）。

也可用交互式入口（构建 + 重命名收集到 `BHBox/apk/plugins/<名>.apk`，仅打包不含推送）：

- macOS / Linux：`bhbox-plugin/build.sh`
- Windows：`bhbox-plugin/build.bat`

## 版本号管理

**唯一真源是各插件的 `app/src/main/assets/plugin.json`**：`version`（数字 versionCode）与 `versionName`。对应插件的 `app/build.gradle` 启动时自动反读（`JsonSlurper`，兼容 UTF-8 BOM），build.gradle 中不再手写版本号。

发版流程：**只改 plugin.json 一处**，然后重新构建即可，APK 元数据自动同步。

## 插件接口依赖（bhbox-catvod）

各插件统一以 `compileOnly` 引入 JitPack 上的 catvod 库（当前 1.0.7）：

```gradle
dependencies {
    compileOnly 'com.github.cyf783:bhbox-catvod:1.0.7'
}
```

- 插件严禁把 catvod 类打进 APK，仅编译期依赖
- 本地调试 catvod 时：`cd ../bhbox-catvod && ./gradlew publishToMavenLocal`，聚合根 settings.gradle 已包含 `mavenLocal()` 仓库
- 特例：legado 用 `compileOnly(...) { transitive = false }` 只取接口类，避开 catvod api 透传的旧版 logger 依赖

插件接口、生命周期、plugin.json 全字段说明与开发示例见 catvod 仓库文档：[docs/plugin-guide.md](https://github.com/cyf783/bhbox-catvod/blob/master/docs/plugin-guide.md)。

## 新增插件

1. 新建 `bhbox-plugin-<名称>/app/` 目录：`AndroidManifest.xml`、`assets/plugin.json`（含 `version`/`versionName`）、`java/` 实现
2. `app/build.gradle` 声明 `namespace`/`applicationId`（`bh.box.plugin.<名称>`）并 `compileOnly` 引入 catvod；sdk 版本用 `rootProject.ext.*`（compileSdk 36 / minSdk 23 / targetSdk 28）
3. 完成——settings.gradle 按目录名自动扫描挂载（`bhbox-plugin-*` 前缀 + 存在 `app/build.gradle`），无需修改任何配置

## 特殊插件备忘

| 插件 | 说明 |
|---|---|
| legado | minSdk 26（独有，已固化在其 app/build.gradle）；vendored legado Kotlin 解析层，要求 Kotlin 2.3.20 |
| pyspider | Chaquopy 内嵌 Python，构建机需 Python ≤ 3.11（内置 pip 依赖 cgi/distutils）；CI 已配置 setup-python 3.11 |
| aliplayer | plugin.json 带 UTF-8 BOM，版本号读取已兼容 |
| 播放器类（exo/ijk/mpv/mdk/red/ali/thunder/jianpian 等） | 打包各自内核 so，仅 arm64-v8a |
| 运行时类（node/php/python） | 纯运行时插件，不注册 spider 类型 |
