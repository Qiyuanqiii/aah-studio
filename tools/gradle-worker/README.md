# Gradle 构建器：离线准备、双包验证与安装

本地开发配对：**AAH Studio 0.1.1 Beta（21）** + **AAH Gradle 构建 0.1.1（2）**。需要 Android 11/API 30 或更高版本。两包的证书和设备 ABI 必须相同，应用版本号各自管理。

## 已有配套调试包时

1. 解压配套 ZIP，在可信渠道核对证书指纹及两个 APK 的 SHA-256。按文件名前缀 **01 构建器 → 02 主应用** 安装。Android 提示签名冲突时，先核实既有安装来源并备份工程；不要直接卸载或清空应用数据。
2. 在「AAH Gradle 构建」中点「导入离线依赖 ZIP」，选择为当前工程准备的依赖包。此文件与配套 APK ZIP、内置工具链 ZIP 各不相同。
3. 在 AAH 选择工程，执行「构建预检」。按提示补齐构建器或依赖包，再点「重新检查」。构建时核对工程和任务，在构建器内明确确认。没有 Gradle Wrapper 的工程可走内置编译路径。

也可在 **解压后的目录** 用 adb 操作（以下以 ARM64 为例）：

```powershell
adb -s <serial> shell getprop ro.product.cpu.abilist
adb -s <serial> install -r 01-AAH-Gradle-Worker-arm64-v8a-debug.apk
adb -s <serial> install -r 02-AAH-Studio-arm64-v8a-debug.apk
adb -s <serial> shell dumpsys package dev.aah
adb -s <serial> shell dumpsys package dev.aah.gradleworker
adb -s <serial> push <dependencies.zip> /sdcard/Download/aah-gradle-dependencies.zip
```

核对主应用持有 `dev.aah.gradleworker.permission.BUILD`，构建器持有 `dev.aah.permission.BIND_GRADLE_BUILD`，均为签名级权限。两包分属不同 Android UID。主应用仅在确认任务时交付工程归档的临时只读授权。构建器使用前台服务并有网络权限，Gradle 守护进程和测试 JVM 需要本机 TCP 通信。`--offline` 限制的是 Gradle 依赖解析；工程脚本仍可访问网络、写构建器私有存储或启动进程。只运行可信工程和依赖包。

## 为目标工程准备离线依赖

在可信主机上设置 `ANDROID_HOME`，使用**目标工程自身**的 Gradle 8.11.1 Wrapper 和空的专用 Gradle 用户目录，运行实际需要的任务。下例适用于固定的 `architecture-samples` 示例；替换工程时也应替换任务与测试筛选器。第一次解析依赖需要可用的仓库。不要导出个人或混用工程的缓存。

对于 `:module:test` 这类聚合任务，构建器仅汇总所选模块本次实际执行的测试。Android 的各个 flavor 和 build type 分别统计，同时选择聚合任务及其变种也只计一次。仅列出任务、未执行的变种或其他模块的旧报告都不能证明测试通过。

构建器从每个已执行测试任务声明的 JUnit XML 输出目录读取 `TEST-*.xml`，支持工程内的自定义子目录。若目录位于工程外、经过符号链接或被多个测试任务共用，或报告缺失、损坏、计数与本次执行不一致，构建器不会提供测试通过回执。

```powershell
# 目标工程目录下
.\gradlew.bat -g <dedicated-home> --no-daemon --no-configuration-cache :app:testDebugUnitTest --tests com.example.android.architecture.blueprints.todoapp.statistics.StatisticsUtilsTest :app:assembleDebug

# 所有写缓存的进程退出后，切回 AAH 根目录
python tools/gradle-worker/package_dependencies.py --gradle-user-home <dedicated-home> --output <dependencies.zip>
python tools/gradle-worker/package_dependencies.py --check <dependencies.zip>
```

导出仅包含 `caches/modules-2` 下的 `files-2.1` 和 `metadata-2.107`，ZIP 从 `modules-2/` 开始；不包含 Gradle 属性、Wrapper 发行包、签名材料或整个用户目录。请自行检查所选依赖及元数据是否可分享。压缩包和解压后的总量各限 3 GiB、最多 90,000 项。导出和导入检查结构、Gradle 文件缓存键与 ZIP 数据一致性，失败保留上一份有效文件。SHA-1 是 Gradle 缓存文件键，不能替代来源认证。建议在另一个空目录的 `caches/` 下解压，用相同的本地 Gradle 发行版、SDK 和 `--offline` 复测同样任务。

**预检能证明什么：** 同签名 AAH 通过只读 `readiness` v1 取得构建器的 Gradle 版本、工具链和离线包的结构状态。检查 ZIP 目录、工具链标记及本机工具入口；完整工具链 SHA-256 在实际解压时核验。可选的 `dependencyHashes` v1 请求仅含最多 64 个唯一的 `SHA-256(UTF-8(group:name:version))` 小写十六进制串，保留原大小写，无工程正文、路径或坐标原文。仅当包结构有效时，返回缓存中未出现的请求哈希。哈希适合比对，不是加密。仅有 POM 也算出现；实际变体、动态版本、版本目录、传递依赖、替换规则和任务选择可能改变解析结果。状态未知或未取得返回值时不能据此断言缺失。**以实际离线构建及其测试输出为准。**

## 从源码生成构建器工具链

主机：Python 3.11+、JDK 17、Android SDK 平台 36 及 Build Tools 36.0.0、NDK r27d（27.3.13750724）。设置 `JAVA_HOME`、`ANDROID_HOME`、`ANDROID_NDK_HOME`，将 JDK 的 `bin` 和 SDK 的 `build-tools/36.0.0` 加入 PATH。设备支持 `arm64-v8a` 或 `x86_64`；前者对应 Termux `aarch64`，后者对应 `x86_64`。下列步骤保持同一 ABI。

```powershell
python engine-lab/tools/prepare_codex.py --abi arm64-v8a
.\gradlew.bat -PlabAbi=arm64-v8a :kotlin-host:bundleKotlinHost :apk-pack:bundleAapt2
```

首次准备会下载锁定输入。使用 Kotlin 运行时准备步骤缓存的同一份 Termux OpenJDK 17.0.21.1 包，以及 [Gradle 8.11.1](https://services.gradle.org/distributions/gradle-8.11.1-bin.zip)、[SDK 35 revision 2](https://dl.google.com/android/repository/platform-35_r02.zip)、[Build Tools 34.0.0 Linux](https://dl.google.com/android/repository/build-tools_r34-linux.zip)、[sqlite-jdbc 源码](https://codeload.github.com/xerial/sqlite-jdbc/zip/refs/tags/3.41.2.2)、[SQLite amalgamation](https://www.sqlite.org/2023/sqlite-amalgamation-3410200.zip)。脚本使用仓库锁定的 SHA-256 检查本地输入。

```powershell
python tools/gradle-worker/package_toolchain.py `
  --abi arm64-v8a `
  --kotlin-runtime kotlin-host/build/bundle/arm64-v8a `
  --aapt2-bundle apk-pack/build/toolchain/arm64-v8a `
  --openjdk-deb <openjdk-17_17.0.21.1_aarch64.deb> `
  --gradle-zip <gradle-8.11.1-bin.zip> `
  --platform-zip <platform-35_r02.zip> `
  --build-tools-zip <build-tools_r34-linux.zip> `
  --sqlite-jdbc-source <sqlite-jdbc-3.41.2.2.zip> `
  --sqlite-amalgamation <sqlite-amalgamation-3410200.zip> `
  --ndk <android-ndk> --javac <host-jdk17-javac> --output <new-toolchain-directory>
```

工具链包含 `jre/`、`gradle-8.11.1/`、`sdk/` 和 `aapt2/`。Android Worker 使用 APK 安装的 java、javac、jlink、jmod、jspawnhelper、AAPT2 与 16 KiB 对齐的 sqlite-jdbc，供独立 Kotlin 编译和 Room SQL 验证。SDK 保留桌面工具文件与分发元数据；需要其他独立可执行程序时仍须相应的 Android 原生版本。每次任务使用全新的工程副本及 Gradle 用户目录，运行后清理。工程产物的调试签名由构建器在自己的私有目录保存，与这两个 APK 的配套签名分开。

## 同签调试包和独立复核

主机 Gradle 依赖及上述准备输入就绪后，在同一工作树、同一隔离调试环境中执行：

```powershell
python tools/gradle-worker/package_pair.py --abi arm64-v8a --toolchain <new-toolchain-directory> --output AAH-arm64-debug.zip
```

该命令先核验构建器工具链，再用一次 Gradle 调用执行 `:app:assembleDebug :gradle-worker:assembleDebug`。两模块共享当前 Android 用户目录的调试证书。默认调用仓库 Wrapper；可指定 `--gradle <本机匹配的 Gradle 可执行文件>`。Gradle 使用 `--offline`，但启动 Wrapper 及原有 Python 预备任务仍需本地缓存或下载。完全离线时应先准备齐全，或者对已装配的本地输出改用 `--existing` 代替 `--toolchain <目录>`（不执行 Gradle）。输出为新建的单层 ZIP，或指定不带 .zip 后缀的新目录；仅包含两只 APK、安装说明、`pair.json` 与 `SHA256SUMS`。

只核对已有的两个 APK，无需安装：

```powershell
python tools/gradle-worker/verify_pair.py --variant debug --abi arm64-v8a --app <app.apk> --worker <worker.apk>
```

校验 SDK 签名及唯一签名人指纹、包名、各自版本、SDK 范围、编译后的权限与入口、ABI、原生 ELF 的 16 KiB 对齐、APK ZIP 对齐、内置运行时清单和摘要，以及两边的 JRE/AAPT2 配套关系。结果是静态证据，设备安装、任务审批、实际构建及测试需另行验收。调试包只用于受控测试，不要公开发行。

## 正式签名交接

1. 独立更新两个应用各自的版本号及 `verify_pair.py` 中对应预期值，复核兼容性和工具链锁定版本。从同一经批准的修订、相同 ABI 构建 `:app:assembleRelease :gradle-worker:assembleRelease`，沿用 `-PlabAbi` 和 `-PgradleWorkerToolchain`。
2. 将未签名 APK 交由授权签名服务处理：先对齐，再用**相同的正式应用签名身份**签两包，保留各应用升级兼容性。若渠道重新签名，核验实际交付设备的最终证书，不用上传证书代替。私钥、口令、密钥库均不得放进代码、命令行历史、日志或交付目录。
3. 用独立可信记录中的正式**公开证书** SHA-256 核验最终 APK。验证命令只读，不需要密钥或签名服务权限。

```powershell
python tools/gradle-worker/verify_pair.py --variant release --abi arm64-v8a --cert-sha256 <trusted-public-certificate-sha256> --app <signed-app.apk> --worker <signed-worker.apk>
```

4. 验收全新安装与保留数据升级、两项签名权限、依赖导入、任务确认与取消、离线构建、JUnit 结果和 APK 回传后，才进入独立发布审批。工具不会自动发布。
