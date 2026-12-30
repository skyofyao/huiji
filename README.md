# 会记 · Huiji

把现场拍摄的 PPT、讲解录音、视频和笔记，整理成可以按时间回看的会议资料。

Huiji combines Android conference capture, Windows post-processing, and an offline-first web notebook. Slides stay linked to the corresponding audio time.

本仓库包含三端源码：安卓版 **0.6.0**、Windows 电脑端 **0.3.0** 和网页版。项目采用 [MIT 许可证](LICENSE)，第三方代码和依赖保留各自许可证。

安卓版安装包见 [Releases](https://github.com/skyofyao/huiji/releases)。本次开源目录的检查记录见 [验证说明](docs/VERIFICATION.md)。

## 能做什么

- **现场采集**：安卓原生相机拍摄 PPT，点按对焦、双指缩放、倍率记忆、音量键快门；独立前台服务负责锁屏和切换应用时的持续录音。
- **按讲解回看**：每页保留录音编号与音频时间点。“整理”顶部固定回放进度条，拖动时显示对应 PPT；图片支持全屏缩放。
- **报告视频**：采集画面，并按时间区间合入独立录音中的讲解。
- **会后处理**：讯飞自动字幕与逐句校对、本地音频增强、PPT 四角识别与透视裁剪。电脑端支持用手动裁剪结果辅助后续页面定位，以及同一会场场景的裁剪区域跟踪。
- **单场报告归档**：导出 ZIP，保留原图、录音、时间关联、视频、字幕和笔记。电脑端可继续处理，网页版可离线整理和回听。
- **本机保存**：会议资料在各端本机保存；云端字幕在用户选择并确认后上传音频至讯飞。Windows 凭据管理器和 AndroidKeyStore 分别保存两端的服务密钥。

## 选择入口

| 想做什么 | 入口 |
| --- | --- |
| 在安卓手机采集、回听和整理 | [安卓版说明](android/README.md) · [构建 APK](android/BUILDING.md) |
| 在 Windows 导入会议 ZIP、处理音频和 PPT | [电脑端说明](desktop/README.md) |
| 在浏览器里记录、整理或恢复 ZIP | [网页版说明](web/README.md) |
| 了解目录和资料如何流转 | [项目结构](docs/ARCHITECTURE.md) |
| 修改代码、运行测试 | [贡献指南](CONTRIBUTING.md) |

### 启动网页版

需要 Node.js 22 或更高版本。运行时不依赖第三方前端框架，也无需安装包：

```powershell
cd web
npm start
```

在浏览器打开终端显示的本机地址。摄像头与麦克风访问需要安全上下文；本机 localhost 可用于开发，手机访问需通过 HTTPS 提供页面。

### 启动电脑端

使用 Windows 和 Python 3.11。完整安装、运行和打包步骤见 [电脑端说明](desktop/README.md)。讯飞 AppID、APIKey、APISecret 由使用者在本机界面填写。

### 构建安卓版

需要 Windows PowerShell、JDK 17、Android SDK Platform 35 和 Build Tools 35。支持不依赖 Gradle 的构建脚本；也保留 Android 项目配置。工具链安装、APK 签名和测试命令见 [BUILDING.md](android/BUILDING.md)。

新克隆项目会生成自己的开发签名。覆盖已有安装需要相同签名；迁移不同签名的安装前，先在 APP 内导出报告 ZIP。

## 资料流转

1. 在手机上建立会议和报告，开始录音后拍摄 PPT、视频并记录想法。
2. 会后结束录音，在“整理”中按时间回听和查看 PPT。
3. 导出当前报告 ZIP，在电脑端导入，增强音频、识别字幕、调整 PPT 裁剪并校对。
4. 保留原始 ZIP 作为备份；处理后的资料按各端支持的导出格式继续分享与归档。

ZIP 格式和三端能力存在版本差异，见各端说明。未关联录音的照片会保留，时间匹配使用已保存的音频偏移，不按文件顺序猜测。增强音频另存副本，原音与原图保留。

## 验证范围

仓库包含音频时间轴、图片几何、归档导入导出、字幕协议、回放状态与电脑端处理逻辑的合成数据测试。Android 0.6.0 的既有验收记录见 [验证说明](android/VERIFICATION-0.6.0.md)。触摸、设备解码、后台录音和厂商省电行为需要在目标手机上测试；安卓版说明提供了小米 14 的检查步骤。

## 许可证与服务

本仓库自己的代码使用 MIT。Android 测试采用的 AOSP JSON 实现及电脑端依赖的许可证见 [第三方说明](THIRD_PARTY_NOTICES.md)。SDK、模型、运行环境和商业服务不随源码提供。讯飞字幕需要自行开通对应服务，额度与费用以服务控制台为准。

请使用合成资料提交问题和测试，勿把会议备份、录音、服务密钥或签名文件加入提交。
