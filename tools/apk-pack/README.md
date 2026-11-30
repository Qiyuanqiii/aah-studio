# 端侧 APK 打包工具

`apk-pack` 使用 Termux 的 Android 原生 AAPT2 `16.0.0.4-4`（上游 `android-16.0.0_r4`）。AndroidIDE 的 `34.0.4` 同样发布了两个 ABI 的端侧构建工具。本项目使用 Termux 的更新版本链接 SDK 36，Gradle 构建仅打包 `aapt2` 与它实际链接的共享库。端侧无须安装 Termux 或 AndroidIDE。[Termux Android Build Tools](https://github.com/termux/android-build-tools) · [AndroidIDE Build Tools 34.0.4](https://github.com/AndroidIDEOfficial/androidide-tools/releases/tag/v34.0.4)

`termux-packages.json` 固定了 2026-11-25 Termux `InRelease` 对应索引中的包名、字节数和 SHA-256。已有的 Termux 仓库签名校验使用发布密钥 `CC72CF8BA7DBFA0182877D045A897D96E57CF20C`。`prepare_aapt2.py` 校验归档，沿 ELF `DT_NEEDED` 找到所需库，并检查两个 ABI 的 ELF 架构和 16 KiB 页面兼容性。许可文件随宿主 APK 打包。默认缓存为 `~/.cache/aah-aapt2`，也可使用 `-Paapt2PackageCache=<目录>` 提供已经下载的归档。

构建时，宿主将原生程序作为 `libaah_aapt2.so` 安装在 Android 的原生库目录中，并把工具依赖解压到应用私有缓存。端侧使用 APK 内置的 OpenJDK 运行 Google `manifest-merger:32.1.1`，合并所选工程和 SDK AAR 的清单。AAPT2 编译真实 `res` 并链接资源包，按链接结果为项目和 AndroidX 各命名空间生成 R 类。打包加入新编译的项目 DEX、SDK DEX 和运行时文件，使用 AOSP `apksig:9.1.1` 处理对齐并签名。私钥由宿主的 Android Keystore 生成和保管，宿主同一签名密钥可用于后续版本更新。输出原子发布前校验 V2/V3 签名和包名、版本、SDK 信息。[AAPT2](https://developer.android.com/tools/aapt2) · [Android Manifest Merger](https://developer.android.com/build/manage-manifests) · [APK 签名](https://source.android.com/docs/security/features/apksigning)
