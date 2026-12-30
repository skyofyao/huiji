# 第三方代码与依赖

根目录的 MIT 许可证适用于会记自己的源码。以下代码和依赖保留各自许可证。

| 位置 | 来源与许可 |
| --- | --- |
| `android/tests/third_party/android-json/` | AOSP 的 Android JSON Java 实现，Apache License 2.0；版权头、许可证和来源说明随测试源码保留。仅用于主机测试。 |
| `desktop/licenses/` 和 `desktop/THIRD_PARTY_NOTICES.txt` | NumPy、Pillow、OpenCV、PyInstaller 及打包依赖的许可证与说明。源码运行与二进制分发应按实际依赖保留相应声明。 |
| `web/` | 浏览器原生实现；可选浏览器自动化测试使用 Playwright，遵循该依赖随附许可证。 |

Android SDK、JDK、Python、Node.js 和浏览器由开发者自行安装，按各自发行许可使用，不包含在本仓库。讯飞接口是由使用者自行开通的外部服务。
