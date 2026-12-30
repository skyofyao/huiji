# 会记电脑端 · 0.3.0

导入安卓版或网页版导出的会议 ZIP，在 Windows 电脑上整理 PPT、音频和字幕。也可以直接新建报告，粘贴或选择现场 PPT 照片。

- **PPT 处理**：四角透视校正、手动调整；利用同场报告已确认页面和会场背景迁移裁剪区域。
- **音频处理**：本机降噪与音量调整，另存同采样帧数的增强 WAV；拖动进度回听。
- **字幕与校对**：选定音频后通过讯飞生成逐句字幕，回放时显示对应 PPT，导出 SRT / VTT / TXT。
- **资料往返**：原始媒体保留，导出单报告 ZIP，可导回安卓端和网页版继续整理。

[完整使用说明](docs/USAGE.md) · [离线 HTML 说明](docs/使用说明.html)

## 从源码运行

需要 Windows 10/11 x64、Python 3.11 x64（带 Tcl/Tk）。在本目录执行 PowerShell 命令：

```powershell
py -3.11 -m venv .venv
$env:PIP_CACHE_DIR = Join-Path $PWD 'cache\pip'
.\.venv\Scripts\python.exe -m pip install -r requirements.txt
.\.venv\Scripts\python.exe main.py
```

运行依赖为 NumPy、Pillow 和 opencv-python-headless，版本锁定在 `requirements.txt`。录音回放使用 Windows 原生输出接口；凭据保存使用 Windows 凭据管理器。无需 OpenAI API。

默认资料目录为本工具目录下的 `meeting-records`。可在界面左侧更改，或在启动前指定：

```powershell
$env:HUIJI_WORKSPACE = 'E:\meeting-records'
.\.venv\Scripts\python.exe main.py
```

工作项目包含原始媒体、处理副本和 `project.json`。重新打开已有工作项目可保留裁剪、校对和已受理订单，无需再次导入 ZIP。目录与 ZIP 均由用户管理，不写入源码仓库。

## 讯飞配置

1. 在[讯飞控制台](https://console.xfyun.cn/services/new_lfasr)开通 **录音文件转写大模型**，从同一应用取得 AppID、APIKey、APISecret。
2. 打开工具右上角“讯飞配置”，在本机填写。凭据存入当前 Windows 用户的通用凭据 `HuijiDesktop/XfyunFileTranscription/v1`。
3. 在报告中选定已结束的录音，点“生成这段录音的字幕”，确认后上传。出现订单号后可离开，稍后回来继续查询。

凭据不进入配置文件、日志或导出的会议 ZIP。仅在确认生成字幕时上传所选音频；PPT 裁剪和音频增强在本机执行。服务额度、计费及文件限制以讯飞控制台为准。字幕应回听校对，会场混响和多人叠说会影响识别效果。

## 测试

在 `desktop` 目录运行：

```powershell
.\.venv\Scripts\python.exe -m unittest discover -s tests -p 'test_*.py'
```

默认测试使用合成媒体、模拟凭据 API 和离线讯飞响应，覆盖归档、照片导入、采样时钟、字幕时间线、增强、裁剪和回放状态。真实凭据存储及音频设备集成默认跳过；有需要时显式启用：

```powershell
$env:HUIJI_TEST_WINCRED = '1' # 使用唯一合成凭据目标，结束后删除
$env:HUIJI_TEST_AUDIO = '1'   # 使用静音 WAV 验证 Windows 原生播放
.\.venv\Scripts\python.exe -m unittest discover -s tests -p 'test_*.py'
```

Windows 窗口集成测试：`python tests/gui_smoke_v020.py`、`python tests/gui_project_switch_v021.py`、`python tests/gui_photos_v030.py`。这些脚本创建自己的测试窗口，隔离真实凭据和云接口，结果写入 `build-tmp`。真实云识别需另用自己的账号和短录音验收。

## 构建 Windows 便携包

```powershell
.\.venv\Scripts\python.exe -m pip install -r requirements-build.txt
.\build.ps1
```

产物在 `build-output/HuijiDesktop/`，分发时保留整个文件夹，包括 `_internal`、许可证和使用说明。构建脚本使用本地缓存目录，并尊重已有的 `PIP_CACHE_DIR`、`PYINSTALLER_CONFIG_DIR`。也可传入 `-Python` 指定解释器。

可选打包自检（使用合成资料、静音音频和自有窗口）：

```powershell
.\build-output\HuijiDesktop\HuijiDesktop.exe --self-test .\build-tmp\selftest
```

`resources/demo.zip` 是可公开的合成示例，包含几何图形和测试音。运行 `python tools/make_demo.py` 可以重新生成。测试产物、用户工作目录及构建目录均已忽略。

## 许可证

会记原创源码使用仓库根目录的 [MIT 许可证](../LICENSE)。第三方依赖保留各自许可证，见 [THIRD_PARTY_NOTICES.txt](THIRD_PARTY_NOTICES.txt) 和 `licenses/`。更换依赖或 Python 发行版时，应同步更新分发所用的许可证文本。
