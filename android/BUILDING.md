# 构建与测试

## Windows PowerShell 构建

需要 Windows x64 与 PowerShell 7。在仓库的 `android` 目录执行：

```powershell
./setup-toolchain.ps1
./build.ps1
```

准备脚本下载校验固定版本的 Microsoft OpenJDK 17 与 Google Android SDK，默认保存在仓库根目录 `.android-toolchain/`。工具来源、版本与校验值可在脚本中查看；不修改系统安装、注册表或系统环境变量。

已有对应的便携工具链时，两个脚本均接受 `-ToolchainRoot` 指定目录，布局为 `jdk/<JDK目录>/bin` 和 `sdk/`。构建不需要下载 AndroidX 或其它应用运行时库。

```powershell
./build.ps1 -ToolchainRoot /path/to/portable-toolchain -OutputPath ./dist/huiji-debug.apk
```

输出 APK 与 `.sha256` 文件。默认包名 `com.skyofyao.huiji`，版本 `0.6.0`（versionCode 8），最低 API 26，编译和目标 API 35。脚本执行 `aapt2 → javac → d8 → zipalign → apksigner`，随后检查清单组件、DEX、APK 对齐、签名和版本信息。

项目同时包含 Android Gradle 配置，可用 Android Studio 同步；仓库不包含 Gradle Wrapper，构建工具版本由本地 Android Studio / Gradle 环境提供。

## 签名与升级

首次执行便携构建会在 `.private/debug.keystore` 生成本机开发密钥，该目录由根目录 `.gitignore` 排除。保留自己的密钥，后续构建才能覆盖升级同一份安装。公开仓库不包含历史安装包的私钥。

新签名无法直接覆盖不同签名的已安装版本。更换签名前先在旧版导出资料，再按需要卸载并安装。正式发布可使用自己管理的发布密钥。标准 Gradle 调试签名与便携脚本的签名也可能不同。

## 主机逻辑回归

固定版本的 AOSP JSON 测试实现已随源码提供，无需从原开发机器取缓存。

```powershell
./tests/run-host-checks.ps1
./tests/run-playback-host-checks.ps1
```

默认复用仓库根目录 `.android-toolchain/`。已有 JDK 和 SDK 时也可直接指定：

```powershell
./tests/run-host-checks.ps1 -JavaHome $env:JAVA_HOME -AndroidJar /path/to/android-35/android.jar
./tests/run-playback-host-checks.ps1 -JavaHome $env:JAVA_HOME
```

主机脚本支持 `-ToolchainRoot` 与 `-OutputPath`。`run-host-checks.ps1` 另支持 `-JavaHome` 和 `-AndroidJar`；`run-playback-host-checks.ps1` 支持 `-JavaHome`，不需要 Android SDK。JDK 路径优先使用显式参数或 `JAVA_HOME`，未配置时使用便携工具链。测试不自动下载依赖。

主机脚本也支持 Linux 上的 PowerShell 7、JDK 17 和 Android API 35 JAR。Linux CI 传入 `-RequireSymlinkChecks`，要求导出文件与导出目录两种符号链接越界检查实际执行。部分 Windows JDK 的 `File.getCanonicalFile()` 保留符号链接的字面路径，脚本会明确标记对应断言跳过；文件名、路径与 ZIP 校验继续执行。

测试每轮在 `qa-output/` 下创建独立目录，保存合成照片、音频、ZIP、编译输出和 `result.json`。不打开真实会议，不读取用户凭据，不上传识别，也不连接手机。覆盖采样与视频时间轴、相机几何、照片匹配、增强、PPT 检测、ZIP 互通、清理、缩放与按音频选页；回放组件使用显式 Android 替身验证异步回调与生命周期。Windows 无法创建符号链接时会标记跳过。

Android 替身位于 `tests/archive-stubs`、`tests/playback-stubs` 和 `tests/json-annotations`；仅主机测试编译这些目录，APK 构建只收集 `app/src/main/java`。

## 与网页版的归档互通

`tests/*-web-interop.mjs` 从相邻 `../../web/dist/` 导入真实网页版模块，可用 Node.js 20 或更高版本运行。先由相应 Java 测试生成合成归档，再把包含 ZIP 的目录作为参数，例如：

```powershell
node ./tests/postprocess-web-interop.mjs ./qa-output/host-v060/<run>/postprocess-archive
```

可选浏览器烟测使用标准 `playwright` 包，或通过 `HUIJI_PLAYWRIGHT` 指向已有安装；浏览器环境由使用者另行准备。普通主机回归不需要浏览器。

## 手机验收范围

主机逻辑与模拟回调检查不运行真实相机、MediaPlayer、触摸或后台录音。手机验收步骤见 [README](README.md#手机验收)。构建脚本不会自动向手机安装应用。
