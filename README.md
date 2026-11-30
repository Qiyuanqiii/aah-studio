# AAH Studio

A native Android coding agent that edits code, runs tests, and builds APKs on-device.

AAH Studio 在 Android 设备上运行 Codex Rust 引擎。Kotlin 和 Jetpack Compose 提供工程工作区、会话与执行记录。云端模型负责推理，源码修改、编译、JUnit、APK 签名与应用验收在设备上执行。模型使用自带 API Key，可配置兼容 Responses API 的 HTTPS 地址和模型，默认配置为 DeepSeek V4.1 Flash。

![AAH Studio 的手机首页与平板工作区](docs/preview/workspace.png)

[平板交互录屏](docs/preview/tablet-tabs.mp4) · [实机验证](docs/VERIFICATION.md) · [架构](docs/ARCHITECTURE.md)

## 快速开始

当前版本为 **0.17.2 源码预览**。按[构建步骤](#在电脑上构建编程助手)生成调试 APK，安装到 ARM64 手机或平板。打开「AAH 编程助手」，在「模型设置」保存自己的 API Key。可以先打开 [Pocket Snake 示例](samples/pocket-snake)，从「工程」界面构建、安装并测试。

界面使用 **OPPO Sans 4.0**，原始授权可在[随包许可](docs/ui-demo/fonts/OPPO%20Sans%204.0%20License%20Notice.txt)及应用设置中查看。

手机首页可以直接输入指令或继续当前工程。「＋」可切换到本地文件、设备操作、界面验收或私有 Kotlin / Java 工作区。「工程」管理目录授权、源码、构建、安装和导出。宽度达到 720 dp 后，平板使用左侧工程栏。右侧「会话」显示回复、执行记录和实际构建产物，点源码文件名可直接编辑。「文件」浏览已授权的源码和配置，「构建」可编译测试、安装和导出 APK。

- **Kotlin / Java 工程**支持查看、编辑和创建私有工作区中的 Kotlin、Java 源码和 JUnit 4 测试。点「编译测试」可离线运行，也可输入任务让 Codex 调用同一工具。空工作区的默认任务会让模型写一个 Kotlin 乘二函数和两项测试。
- **设备操作**支持读取机型、Android 版本、电量和方向，以及按当前审批档位打开系统显示设置。工具记录将显示具体执行结果。
- **本地文件**通过 Android 系统选择器打开单个 UTF-8 文本。选好后可以问「最后一条记录是什么」或「查找包含某个错误码的记录」。工具在设备上读指定页、读末尾或搜索关键词，将相关片段发给模型。可用「更换文件」或「移除」更改选择。
- 最近一次任务日志及工作区保存在应用私有目录。联网运行时会把任务和所调用工具的回执发送至所配置的模型服务。

### 看仓库、审阅改动和撤销任务

在「Android 工程」中选择仓库根目录。可以让助手在整个仓库或指定子目录中搜索 UTF-8 文本，并按行、列续读大型文件或很长的单行。手机和平板的「工程文件」都可以逐层浏览目录和翻页查看文本。普通源码仓库也可打开。读取会跳过常见凭据、版本库元数据和构建产物目录。编辑仍限于支持的工程源码及配置。

选中的根目录包含完整的 `.git` 时，可以直接问「哪些改动已暂存，哪些还没暂存？」或打开「会话 → 变更审阅 → Git 状态」。左列表示暂存区相对 HEAD 的变化，右列表示工作文件相对暂存区的变化，`??` 表示未跟踪。模型可以分批读取很长的状态结果。「运行工程脚本」也识别独立的 `git status --short` 和 `git status --porcelain`。

从 0.15 开始，助手在授权工程里写入的文件会按任务保存在「变更审阅 → 任务改动」。选择一次任务即可逐文件查看新增、删除的行，或点「撤销这次任务的改动」。撤销会保留任务前已有的未提交修改，移除本次新建的文件，并保持 Git 暂存区原样。如果某个文件在任务结束后又被修改，界面会列出冲突路径，供核对后重试。普通目录也支持任务审阅和撤销，记录保存在本机应用私有目录。

### 导入数据库与运行工程脚本

**通过 Shizuku 查看 Android/data。** 在设备上单独安装官方 Shizuku，通过无线调试或 ADB 启动。打开 AAH 的「设备操作 → Android/data (Shizuku)」，点「授权 Shizuku」。输入目标应用包名，选择外部 `files/` 或 `cache/`，可以列目录、读取 UTF-8 文本、新建文本，或在确认后写回刚读过的文件。文本上限为 32 KiB；二进制文件可用「校验 SHA-256」在本机计算摘要。要让模型处理某段文本，读取后点「用于本地文件任务」，再提交任务。模型使用当时的文本快照。权限取决于设备实际授予 shell 的访问能力。[Shizuku 官方使用指南](https://shizuku.rikka.app/zh-hans/guide/setup/)

在任务模式中选择「SQLite 数据库」，用系统选择器打开来源应用导出的独立 SQLite 文件（最多 64 MiB）。点「查看数据表」可以离线查看普通表、行数和首页记录。提交给模型的任务可分批查询记录，只有工具返回的结果会随任务发送。导入使用只读临时副本。使用 WAL 的应用需要先导出完整独立快照。

在「完全权限」档位，打开已有 Android 工程或 Kotlin / Java 工作区的会话，点「运行工程脚本」，也可让模型调用同一工具。输入 Bash 脚本，并按需指定一个相对工程路径（文本上限 48 KiB）。例如对一个源文件运行 `wc -l < /workspace/input`。脚本使用独立内存工作区和随包的 just-bash 文本命令，写入仅在本次运行有效。脚本返回退出码、标准输出与标准错误。设备需具备支持 Jetpack JavaScriptSandbox 的 Android WebView。

### 工具审批

在「模型设置 → 工具审批」选择档位。设置保存在设备上，任务开始时锁定本次使用的档位。

| 档位 | 模型执行任务时的行为 |
| --- | --- |
| 请求审批（默认） | 发起云端任务前先确认模型与服务。读取已选文件、修改源码、编译构建等操作分别询问。 |
| 自动审批 | 已授权的常规读取、创建工程等自动执行。写文件、运行工程测试、构建 APK 和打开系统设置仍需批准。 |
| 完全权限 | 在当前任务已提供的工具与系统授权范围内直接执行，风险最高。 |

前两档会在落盘前拦截清空已有非空白源码，并拦截已识别的危险界面操作。界面验收会先显示目标包名，允许指定一个准确的可点击标签。留空时只观察。助手拒绝操作或用户点「拒绝」都会终止本次任务。三档均使用同一套工具，Android 文件授权、APK 安装、无障碍授权仍由系统管理。

## 构建

**运行工程自己的 Gradle 配置。** 按[构建器备包说明](tools/gradle-worker/README.md)构建独立 Gradle 构建器，并使用与主应用相同的证书签名后安装到设备。首次打开构建器，导入该工程的离线 Maven 依赖 ZIP。返回 AAH，选中已授权的工程并点「构建 APK」。有 `gradle/wrapper/gradle-wrapper.properties` 的工程会进入构建器确认页，可以填写单个测试类，也可以运行默认测试任务。确认后 Gradle 在单独应用的 UID 下运行，返回诊断和构建产物。项目脚本具备联网能力，Gradle 的依赖解析使用离线缓存。

这个版本的构建器包含 Gradle 8.11.1、JDK 17、Android SDK 35 和 Build Tools 34.0.0。工程需要的插件及 Maven 依赖必须已导入。支持范围和备包方式见[工具链说明](tools/gradle-worker/README.md)。

**使用助手内置编译器。**

平板上的 **Android 工程** 模式支持系统授权的 Compose 应用工程和它直接或间接依赖的顶层 Java 库模块。开发已有工程时，选包含 `settings.gradle.kts` 和 `app/` 的目录。要从头制作应用，点「新建工程」，第一次通过系统选择器授权一个工作区，例如 Documents/AAH-Projects。描述要做的应用后，助手会为它创建一个新的子目录，写源码和测试，再在设备上构建。之后可在同一工作区创建其他应用。输入修改指令后，Codex 可以列目录、搜索和修改工程文件并构建。也可以手动点「构建 APK」在本机编译、测试和签名，再点「安装 APK」交给系统确认，或点「导出 APK」保存文件。

可用 [Compose 计数器工程](samples/compose-counter) 复测。当前构建器识别样例所示的 Gradle Kotlin 声明，使用内置 API 36、Kotlin/Compose 2.3.21、Activity Compose 1.13.0、Compose BOM 2026.03.00 及 JUnit 4.13.2。资源、清单、用户源码和项目测试均在设备上处理。[多模块工程](samples/modular-counter) 增加了 Java 库、固定版本的 Maven Central JAR 和挂在 preBuild 的 Copy 任务。AAH 在授权工程的私有快照上执行声明。首次下载外部依赖需要网络，缓存后可以复用。默认使用 Maven Central；多模块示例在 settings.gradle.kts 中显式选择了阿里云 Central 镜像。支持的任务形式是 `tasks.register<Copy>` 的单个字面量 `from` 和 `into`，路径位于模块的 `src/main/` 下。库模块接收 `implementation` 依赖和 Java 主源码。带 Wrapper 的工程也可以选用独立的 Gradle 构建器。

[Pocket Snake 贪吃蛇](samples/pocket-snake) 是由平板助手在授权工作区内新建并实现的游戏，包含方向控制、计分、暂停、重新开始以及 10 项 JUnit 测试。

构建并安装后，在同一工程点「测试应用界面」，填写要点击的控件及预期变化。首次使用需在系统设置中启用「AAH 界面验收」。工具核对当前构建与已安装 APK，启动目标应用、读取控件，并在任务结束时回读目标窗口。填写「预期最终文字」后才允许点击，留空只观察。在完全权限下可以按新快照连续点击，其他模式沿用对单个标签的一次授权。运行时会将目标的可见控件信息交给所配置的模型。

Android 工程任务遇到临时 502、503、504 或连接中断时，会在原工程自动重试。如果当前回合仍因连接失败而结束，助手会在同一条 Codex 线程上再续作一次。已写入的文件保留在原目录，续作期间可以点「取消」。工程会话在原授权和模型配置下保留最近问答及只读工具回执。任务在读取阶段被系统结束时，重新打开助手可从检查点续作一次。已开始写入、构建或其他有副作用操作时，会保留中断状态供核对。明确取消的任务不会自动恢复。

### 在电脑上构建编程助手

主机使用 JDK 17、Android SDK Platform 36、Build Tools 36.0.0、NDK 27.3.13750724 和 Python 3.11 或更新版本。目标为 Android 11 / API 30 以上、64 位 ARM 平板或手机。NDK 安装在 SDK 外时设置 `ANDROID_NDK_HOME` 或 Gradle 参数 `-PkotlinNdkDir=<NDK 目录>`。首次构建联网获取固定版本的 Android OpenJDK 和 Kotlin 编译器，随 APK 分发。

```powershell
python engine-lab/tools/prepare_codex.py
.\gradlew.bat :app:assembleDebug
adb -s <设备序列号> install -r app/build/outputs/apk/debug/app-debug.apk
```

x86_64 AVD 先执行 `python engine-lab/tools/prepare_codex.py --abi x86_64`，再用 Gradle 参数 `-PlabAbi=x86_64` 构建。Python 脚本固定 Termux 的 Codex 0.172.0 与 OpenSSL 3.6.5 包哈希，并将 Android ELF 与版权文件打包入 APK。主机从本地 Android SDK 取编译期 API 文件。终端与 ADB 用于开发安装和自动验收，用户从桌面运行任务。

开发实验也可经 ADB 把整个 JDK 目录复制到设备测试目录，由 shell 用户启动，单独验证编译器。日常使用由普通应用启动随 APK 分发的工具，安装后可拔线。

[架构](docs/ARCHITECTURE.md) · [实测与重跑方法](docs/VERIFICATION.md) · [后续开发](docs/ROADMAP.md)


## 第三方组件

[Codex 与 OpenSSL 声明](engine-lab/src/main/assets/native-third-party) · [Shizuku API 许可](engine-lab/src/main/assets/shizuku-api-LICENSE.txt) · [Phosphor 图标许可](engine-lab/src/main/assets/licenses/phosphor-icons-MIT.txt) · [工程脚本依赖](engine-lab/src/main/assets/project-shell) · [JGit 依赖](engine-lab/src/main/assets/git-third-party)

AAH 原创代码的开源许可证尚未指定。
