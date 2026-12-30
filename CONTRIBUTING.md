# 参与会记开发

三端共用会议、报告和按页音频时间的概念。修改导入导出或时间字段时，请用合成 ZIP 同时检查接收端；保留旧格式读取能力，并明确记录新格式的版本。

## 开发入口

- 安卓：`android/BUILDING.md`，Java 8 源码、JDK 17 构建、Android API 35。
- 电脑端：`desktop/README.md`，Windows / Python 3.11。
- 网页：`web/README.md`，Node.js 22，浏览器标准 API。

## 测试

网页版：

```powershell
npm --prefix web test
```

电脑端：安装该端依赖后，在 `desktop` 目录运行：

```powershell
python -m unittest discover -s tests -p "test_*.py"
```

安卓主机测试在 PowerShell 中运行，按本机位置传入工具链：

```powershell
./android/tests/run-host-checks.ps1 -ToolchainRoot ./.android-toolchain
./android/tests/run-playback-host-checks.ps1 -ToolchainRoot ./.android-toolchain
```

各脚本的默认工具链位置以 `android/BUILDING.md` 为准，也可显式传入 `-JavaHome` 和 `-AndroidJar`。主机测试覆盖合成数据、几何、协议和状态；拍摄、后台录音、触摸及真实音频解码按手机验收步骤检查。

默认测试不上传音频到讯飞，不使用真实会议，不修改已保存的服务凭据。涉及凭据管理器或实际输出设备的检查需要显式启用，见电脑端说明。

## 提交问题和修改

问题请包含端和版本、操作步骤、预期与实际结果。归档问题尽量附最小合成 ZIP；音频与图片问题可使用自行生成的测试媒体。不要上传会议隐私、密钥或签名文件。

提交修改时说明解决的问题、行为变化和执行过的检查。修改原始媒体处理时，继续保留原始输入，并在副本上保存增强、裁剪和字幕结果。
