# AAH Studio

A native Android coding agent that edits code, runs tests, and builds APKs on-device.

AAH Studio 在 Android 设备上提供可切换的 **AAH 原生 Kotlin 引擎**和 **Codex Rust 引擎**。Kotlin 和 Jetpack Compose 提供工程工作区、会话与执行记录。云端模型负责推理，源码修改、编译、JUnit、APK 签名与应用验收在设备上执行。模型使用自带 API Key，可配置兼容 Responses API 的 HTTPS 地址和模型，默认配置为 DeepSeek V4.1 Flash。

<img alt="AAH Studio 手机对话" src="docs/preview/studio-chat.png" width="22%"> <img alt="平板上的工程构建与任务记录" src="docs/preview/studio-build.png" width="76%">

[双引擎规格与对比](docs/AAH_ENGINE_SPEC.md) · [内置技能](docs/BUILTIN_SKILLS.md) · [ARM64 与 DeepSeek 实测](docs/ENGINE_BENCHMARK.md) · [工程首轮复测](docs/AAH_PROJECT_TURN_SPEC.md) · [交互设计与验收](docs/STUDIO_INTERACTION_SPEC.md) · [早期工作台记录](docs/STUDIO_WORKBENCH_SPEC.md) · [实机验证](docs/VERIFICATION.md) · [架构](docs/ARCHITECTURE.md)

## 快速开始

**AAH Studio v0.1.0 Beta** · [下载 ARM64 APK](https://github.com/Qiyuanqiii/aah-studio/releases/download/v0.1.0-beta.1/AAH-Studio-v0.1.0-beta.1-arm64-v8a.apk) · [更新说明与校验文件](https://github.com/Qiyuanqiii/aah-studio/releases/tag/v0.1.0-beta.1)

支持 Android 11 及以上的 ARM64 手机和平板。安装后打开「AAH 编程助手」，点「连接模型」，输入自己的 API Key 并保存。也可以直接打开 [Compose 计数器](samples/compose-counter)或 [Pocket Snake 示例](samples/pocket-snake)，离线构建并安装调试 APK。

本地调试可单独启用 [ChatGPT 方案连接实验](docs/CHATGPT_LOCAL.md)，与 API Key 分开保存、手动切换。默认关闭，尚未完成真实账户和设备验收。

这是首个提供安装包的公开 Beta，版本号从 0.1.0 开始。此前自行编译或从 Actions 下载的调试包与 Beta 签名不同，无法直接覆盖安装。卸载会清除应用私有数据，请先导出所需工程和文件。

在「设置 → 新任务引擎」选择 **AAH** 或 **Codex**。选择立即保存，切换引擎无需重新填写 API Key。默认使用 Codex。已排队、暂停和重试的任务沿用提交时的引擎，可以在任务详情中核对。两个引擎使用同一套模型设置、工具审批和端侧编译器。

**主题（当前源码）**　在「设置 → 主题」中选择 **原生、浅色、深色、雾透、速写本**。点选后立即生效并自动保存在本机，无需保存模型。原生保留原来的紫色并跟随系统明暗；其他四款固定显示所选外观。雾透使用应用内渐变与半透明控件，速写本使用白底、墨线与手绘阴影。详见[主题与验收](docs/STUDIO_THEMES.md)。

正文使用 **OPPO Sans 4.0**，原始授权可在[随包许可](docs/ui-demo/fonts/OPPO%20Sans%204.0%20License%20Notice.txt)及应用设置中查看。

**手机**打开后直接进入「对话」。左上角切换工作区，创建 Android 应用可点「新建工程」并授权存放目录。已有项目可点「打开工程」。在私有工作区可编辑 Kotlin 或 Java、编译测试。「＋」添加本轮要用的文件、工程附件、SQLite 数据库或 Shizuku 文件，「工具」随工程类型变化。底栏切换「对话」「工程」「任务」「作品」，保留未发送的输入。无障碍授权入口在「设置」。

**平板**侧栏提供最近对话、任务、作品和设置。空间较窄时从左上角打开导航。工程内用「对话」「文件」「构建」切换工作面。「构建」可以查看最近的构建、打开对应任务、安装或导出 APK。对话中的 SVG 可在右侧预览。点击「变更审阅」核对改动。选择的运行截图供本地预览，切换构建后清除选择。

**任务**从手机底栏或平板侧栏打开。主任务按提交顺序执行，切换工程后仍指向原目录。在这里可暂停、继续或取消，查看待审批的操作、日志和消耗。默认预算为 48 次模型请求、30 分钟有效运行、3 轮修复。通知被拒绝时仍可在应用内查看。审批页面失去前台或超过 90 秒，回来后需重新确认。

**作品**按工程保存成功的 APK 和交付文件。先显示最近有交付文件的版本，「历史版本」保留源码快照。点开版本可预览 SVG、安装、导出、分享或回到来源任务。已核验为当前安装包后可点「运行」。可恢复的版本提供源码对比和创建副本。就地恢复会检查外部修改并先备份，涉及移除文件时请创建副本。删除归档只移除所选本地版本。当前源码、最近成功构建和已安装的包分别检查。

本轮实现及实测范围见[交互规格](docs/STUDIO_INTERACTION_SPEC.md)、[产品规格](docs/STUDIO_PRODUCT_SPEC.md)和[验证记录](docs/VERIFICATION.md)。

- **Kotlin / Java 工程**支持查看、编辑和创建私有工作区中的 Kotlin、Java 源码和 JUnit 4 测试。点「工具 → 编译测试」可离线运行，也可输入任务让当前引擎调用同一工具。
- **设备操作**支持设置一次性系统闹钟、在可见的 Android 浏览器搜索、创建本地日历日程，以及停用闹钟和取消日程。取消操作按回执定位 AAH 创建的条目。日程首次使用时需要授予日历权限。
- **应用操作**可以按应用名称或包名打开已安装应用。启用「AAH 界面验收」服务后，能够读取指定窗口可供无障碍服务读取的文字、点击唯一匹配的控件，并核对点击后出现的文字。用户指定在系统默认浏览器搜索时，也可用同一服务读取实际可见的搜索结果。
- **离线预览**：在工程文件、平板会话或作品中切换 HTML / SVG 的「源码」与「预览」。支持单文件 CSS 和 SVG 动画，不联网、不运行 JavaScript。[支持范围与验收](docs/OFFLINE_FILE_PREVIEW.md)
- **工程附件**：已打开工程时，用「＋ → 添加文本或 ZIP」导入长文本、HTML、SVG 源码或 ZIP。模型先得到临时引用，需要时才按页读取。参见[使用方式与边界](docs/PROJECT_ATTACHMENTS.md)。
- **本地文件**通过「＋ → 添加文件」选择一个 UTF-8 文本。可在同一条任务里搜索其中的关键词并检查当前工程。工具在设备上读指定页、读末尾或搜索关键词，将相关片段发给模型。发送前可以移除附件，下一轮需要时可以再次添加。
- 最近一次任务日志及工作区保存在应用私有目录。联网运行时会把任务和所调用工具的回执发送至所配置的模型服务。

### 看仓库、审阅改动和撤销任务

在「Android 工程」中选择仓库根目录。可以让助手在整个仓库或指定子目录中搜索 UTF-8 文本，并按行、列续读大型文件或很长的单行。手机和平板的「工程文件」都可以逐层浏览目录和翻页查看文本。普通源码仓库也可打开。读取会跳过常见凭据、版本库元数据和构建产物目录。编辑仍限于支持的工程源码及配置。

选中的根目录包含完整的 `.git` 时，可以直接问「哪些改动已暂存，哪些还没暂存？」或打开「会话 → 变更审阅 → Git 状态」。左列表示暂存区相对 HEAD 的变化，右列表示工作文件相对暂存区的变化，`??` 表示未跟踪。模型可以分批读取很长的状态结果。「运行工程脚本」也识别独立的 `git status --short` 和 `git status --porcelain`。

在单工程会话中，可以要求助手按指定的作者姓名、邮箱和提交信息创建本地 Git 提交。提交范围包括允许写入的暂存、未暂存和未跟踪文件，先用「变更审阅」核对范围。需要推送时，在「设置 → Git 推送」中填写与远端一致的 HTTPS 仓库地址、用户名和访问令牌。凭证加密保存在本机，只用于绑定的仓库。已有凭证若缺少绑定地址，需重新保存。

Git 提交和推送在三档审批模式下均需逐次确认。推送仅支持当前分支配置的唯一上游，审批会显示仓库、账号、本地与目标分支及提交 ID。仓库或提交变更时须重新确认。若写入中断或远端结果不明，任务暂停，先用 Git 客户端核对本地仓库和远端分支。多工程任务只能读取 Git 状态、差异和历史。

从 0.15 开始，助手在授权工程里写入的文件会按任务保存在「变更审阅 → 任务改动」。选择一次任务即可逐文件查看新增、删除的行，或点「撤销这次任务的改动」。撤销会保留任务前已有的未提交修改，移除本次新建的文件，并保持 Git 暂存区原样。如果某个文件在任务结束后又被修改，界面会列出冲突路径，供核对后重试。普通目录也支持任务审阅和撤销，记录保存在本机应用私有目录。

工程会话可以按文件名 `*`、`?` 筛选文件，使用 RE2/J 正则跨文件搜索，并读取暂存和未暂存的 Git 差异、查看提交历史。打开已有工程开始任务时，会加载根目录 `AGENTS.md` 的适用约定。已有的顶层模块可通过 `build.gradle` 或 `build.gradle.kts` 识别。助手可以在一次工具调用中提交多文件补丁。AAH 先比较各文件的预期内容，再分别写入、回读并记录改动。存储提供方中途失败时，回执会指出可能受影响的文件，已记录的改动可在变更审阅中核对和撤销。

配置模型后，从手机顶栏的历史图标或平板的「最近对话」切换当前工作区和模型下的对话。新对话独立保存。

多步任务可在会话中显示目标和待办。助手可以就缺失信息提问，用户可选一项或输入回答，再从当前回合继续。助手提交计划审阅后，会等待用户决定再执行后续步骤。回答、计划决定和进度跟随工程会话保存。

运行中的 Android 工程模型任务可点「更改任务要求 → 只跑测试，不安装」。AAH 保留已写好的文件，停止后续的改文件、打包和安装；已交给系统的操作不会撤回。支持内置 JUnit 的工程可直接测试；带 Wrapper 的工程只回读已经提交的作业，不启动新作业。[使用方式和结果判定](docs/LIVE_TASK_ADJUSTMENT.md)

编程会话可以直接调用读写、构建和测试工具，也支持用 JavaScript 根据回执串联多步工程工具。每段脚本最多 12 次工具调用，连续请求上一次已成功执行的相同写入会停止脚本并报告原因。两个使用主任务引擎的独立子任务也可以并行处理同一工程。文件操作按顺序执行，其他子任务改过的文件需要重新读过才能整文件写入。

同一编程会话最多保留最近六轮问答原文。继续提交任务时，较早的问答由当前配置的模型自动整理，本地保存摘要。应用重启后继续该会话会带入摘要和近期问答。摘要请求失败时，本次使用本地已保存的摘录。

### 导入工程技能

打开工程后，点「导入技能」，从系统文件选择器打开本地 SKILL.md 或 ZIP 文件。核对目标工程和原文后确认，助手即可按需读取。每次只导入一份说明文件，支持从「变更审阅」单独撤销。[格式、限制与示例](docs/SKILL_IMPORT.md)

### 导入数据库与运行工程脚本

**通过 Shizuku 查看 Android/data。** 在设备上单独安装官方 Shizuku，通过无线调试或 ADB 启动。打开 AAH 的「＋ → Shizuku 文件」，点「授权 Shizuku」。输入目标应用包名，选择外部 `files/` 或 `cache/`，可以列目录、读取 UTF-8 文本、新建文本，或在确认后写回刚读过的文件。文本上限为 32 KiB。二进制文件可用「校验 SHA-256」在本机计算摘要。要让模型处理某段文本，读取后点「添加到会话」，再提交任务。模型使用当时的文本快照。权限取决于设备实际授予 shell 的访问能力。[Shizuku 官方使用指南](https://shizuku.rikka.app/zh-hans/guide/setup/)

通过「＋ → 添加 SQLite 数据库」，用系统选择器打开来源应用导出的独立 SQLite 文件（最多 64 MiB）。发送前点附件名称可以离线查看普通表、行数和首页记录。提交给模型的任务可分批查询记录，只有工具返回的结果会随任务发送。导入使用只读临时副本。使用 WAL 的应用需要先导出完整独立快照。

在「完全权限」档位，打开已有 Android 工程或 Kotlin / Java 工作区的会话，点「运行工程脚本」，也可让模型调用同一工具。输入 Bash 脚本，并按需指定一个相对工程路径（文本上限 48 KiB）。例如对一个源文件运行 `wc -l < /workspace/input`。脚本使用独立内存工作区和随包的 just-bash 文本命令，写入仅在本次运行有效。脚本返回退出码、标准输出与标准错误。设备需具备支持 Jetpack JavaScriptSandbox 的 Android WebView。

生成较大的 HTML/SVG 时，可以先建一个带独立标记的骨架，再逐段替换标记。核对时优先搜索元素 ID，再读取命中行附近的片段；不必把整个文件传给脚本，也不必让工作流返回整个文件。

### 工具审批

在「设置 → 工具审批」选择档位。设置保存在设备上，任务开始时锁定本次使用的档位。

| 档位 | 模型执行任务时的行为 |
| --- | --- |
| 请求审批（默认） | 发起云端任务前先确认模型与服务。读取已选文件、修改源码、编译构建等操作分别询问。 |
| 自动审批 | 已授权的常规读取、创建工程等自动执行。列出工程附件、读取其正文，以及写文件、运行工程测试、构建 APK 和打开系统设置仍需批准。 |
| 完全权限 | 在当前任务已提供的工具与系统授权范围内直接执行，风险最高。调用远程 MCP 工具仍需逐次确认。 |

前两档会在落盘前拦截清空已有非空白源码，并拦截已识别的危险界面操作。界面验收审批列出目标包名，并逐条列出每一步的动作类型（点击、长按、向前或向后滚动、输入）、控件标签、将输入的文字与预期文字。没有操作步骤时只观察。助手拒绝操作或用户点「拒绝」都会终止本次任务。三档均使用同一套工具，Android 文件授权、APK 安装、无障碍授权仍由系统管理。

## 构建

**先检查，再运行。** 当前源码提供[配套安装与构建预检](docs/BUILD_PREFLIGHT.md)。打开已有工程，在「工具 → 构建预检」核对构建器、签名、Wrapper 版本与离线依赖。要求构建或测试时，已确认的阻塞项会在调用模型前提示。只读代码或修改源码仍可继续。公开 Beta 下载链接仍指向旧版本。

**运行工程自己的 Gradle 配置。** 按[构建器备包说明](tools/gradle-worker/README.md)构建独立 Gradle 构建器，并使用与主应用相同的证书签名后安装到设备。首次打开构建器，导入该工程的离线 Maven 依赖 ZIP。返回 AAH，选中已授权的工程并点「构建 APK」。有 `gradle/wrapper/gradle-wrapper.properties` 的工程会进入构建器确认页，可以填写单个测试类，也可以运行默认测试任务。确认后 Gradle 在单独应用的 UID 下运行，返回诊断和构建产物。项目脚本具备联网能力，Gradle 的依赖解析使用离线缓存。

这个版本的构建器包含 Gradle 8.11.1、JDK 17、Android SDK 35 和 Build Tools 34.0.0。工程需要的插件及 Maven 依赖必须已导入。支持范围和备包方式见[工具链说明](tools/gradle-worker/README.md)。

带 Wrapper 的已有工程可以在会话里让助手列出 Gradle 任务，或只运行指定任务和测试类。比如输入「仅运行 `:core:test` 中的 `CounterTest`，失败时查看日志」。在伴随构建器确认后，作业可在后台执行。打开工程对话的「工具 → Gradle 作业」，可以查看状态、测试统计和分页日志，或停止还在运行的作业。重新打开 AAH 后，选择原工程会话即可查到已保存的作业。有安装包需求时使用「构建 APK」。

**使用助手内置编译器。**

平板上的 **Android 工程** 模式支持系统授权的 Compose 应用工程和它直接或间接依赖的顶层 Java 库模块。开发已有工程时，选包含 `settings.gradle.kts` 和 `app/` 的目录。要从头制作应用，点「新建工程」，第一次通过系统选择器授权一个工作区，例如 Documents/AAH-Projects。描述要做的应用后，助手会为它创建一个新的子目录，写源码和测试，再在设备上构建。之后可在同一工作区创建其他应用。输入修改指令后，Codex 可以列目录、搜索和修改工程文件并构建。也可以手动点「构建 APK」在本机编译、测试和签名，再点「安装 APK」交给系统确认，或点「导出 APK」保存文件。

可用 [Compose 计数器工程](samples/compose-counter) 复测。当前构建器识别样例所示的 Gradle Kotlin 声明，使用内置 API 36、Kotlin/Compose 2.3.21、Activity Compose 1.13.0、Compose BOM 2026.03.00 及 JUnit 4.13.2。资源、清单、用户源码和项目测试均在设备上处理。[多模块工程](samples/modular-counter) 增加了 Java 库、固定版本的 Maven Central JAR 和挂在 preBuild 的 Copy 任务。AAH 在授权工程的私有快照上执行声明。首次下载外部依赖需要网络，缓存后可以复用。默认使用 Maven Central；多模块示例在 settings.gradle.kts 中显式选择了阿里云 Central 镜像。支持的任务形式是 `tasks.register<Copy>` 的单个字面量 `from` 和 `into`，路径位于模块的 `src/main/` 下。库模块接收 `implementation` 依赖和 Java 主源码。带 Wrapper 的已有工程走独立 Gradle 构建器，不会自动改用内置编译器。

[Pocket Snake 贪吃蛇](samples/pocket-snake) 是由平板助手在授权工作区内新建并实现的游戏，包含方向控制、计分、暂停、重新开始以及 10 项 JUnit 测试。

构建并安装后，可直接在工程会话里要求助手验收应用界面。需要验证点击时，在指令中说明控件和预期出现的文字。「测试应用界面」会在当前会话中填入一条只观察控件的指令。首次使用需在系统设置中启用「AAH 界面验收」。工具核对当前构建与已安装 APK，启动目标应用并读取控件。点击前核对目标，点击后读回预期变化。运行时会将相关的可见控件信息交给所配置的模型。

也可以直接在工程会话要求助手构建、安装和验收。模型可记录交付目标和验收条件。失败时读取编译或测试诊断，在修复预算内继续修改并复测。相同输入再次发生相同错误会暂停。安装由系统确认，AAH 核对包名、签名和 APK 的 SHA-256。界面验收可指定初始文字和最多十六步操作及预期变化，每步可选点击、长按、滚动或输入文字。Android 14 及以上可单独批准保存目标窗口截图。模型支持图像时，发送截图前仍需再次确认。助手提交「任务交付」后，会话可查看测试统计、APK、已验证的界面结果、改动及相关源码。

Android 工程任务遇到临时 502、503、504 或连接中断时，会在原工程自动重试。如果当前回合仍因连接失败而结束，助手会在当前引擎的同一会话内再续作一次。已写入的文件保留在原目录，续作期间可以点「取消」。工程会话在原授权和模型配置下保留最近问答及只读工具回执。任务在读取阶段被系统结束时，重新打开助手可从检查点续作一次。已开始写入、构建或其他有副作用操作时，会保留中断状态供核对。明确取消的任务不会自动恢复。

DeepSeek 官方端点默认使用「高」思考强度和 256,000 个单次输出 token。在「设置 → 模型与连接」可调整两项参数。思考强度支持跟随模型、关闭、低、高、最高。输出预算留空时使用服务端默认值。DeepSeek 的输出预算包含思考和可见输出。

模型单次输出被截断时，助手在原线程上尝试分段续作一次，使用此前已经成功的工具结果，并沿用所选的思考强度和输出预算。中继丢弃截断响应中的工具调用。

## 联网与技能

- 「设置 → 联网与 MCP」可以启用 DeepSeek 网页搜索与读取。使用官方 DeepSeek 模型地址及用户的 API Key，Search 与 Fetch 按对应服务的用量计费。 [DeepSeek Search 与 Fetch](https://api-docs.deepseek.com/zh-cn/guides/search/)
- 同一入口点「粘贴 MCP 配置」，导入单个 HTTPS 地址或 JSON，核对目标后点「验证并预览」→「保存并启用 MCP」。验证只发现工具，不执行工具。可选 Bearer 令牌单独填写，由 Android Keystore 保护。[支持的格式、审批和排错](docs/MCP_SETUP.md)
- 工程技能可放在 `.dsh/skills/<名称>/SKILL.md` 或 `.agents/skills/<名称>/SKILL.md`。助手在授权工程内查找并按需读取。

### 下载 ARM64 调试包

下面的常规 CI 产物只提供主应用。要同时运行工程的 Gradle Wrapper，请使用[同批配套包](docs/BUILD_PREFLIGHT.md)，避免与另一次 CI 的调试签名混用。

每次推送都会触发 [Android CI](https://github.com/Qiyuanqiii/aah-studio/actions/workflows/android.yml)。在成功运行的 **Artifacts** 中下载 `AAH-Studio-arm64-v8a-debug`，解压可得 APK 和 SHA-256 校验文件。产物保留 7 天。每台临时构建机生成独立的调试签名，签名不同的 APK 无法覆盖安装。需要保留设备数据时，请用原签名构建。

CI 运行 Python 和各模块的 JVM 单元测试，编译主应用及仪器测试 APK，检查 ARM64 架构、APK 签名、16 KiB ZIP 和 ELF 对齐。设备交互与真实模型验收另行执行。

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

[Codex 与 OpenSSL 声明](engine-lab/src/main/assets/native-third-party) · [Shizuku API 许可](engine-lab/src/main/assets/shizuku-api-LICENSE.txt) · [Phosphor 图标许可](engine-lab/src/main/assets/licenses/phosphor-icons-MIT.txt) · [工程脚本依赖](engine-lab/src/main/assets/project-shell) · [JGit 依赖](engine-lab/src/main/assets/git-third-party) · [RE2/J 许可](engine-lab/src/main/assets/licenses/re2j-LICENSE.txt) · [Bouncy Castle 许可](engine-lab/src/main/assets/licenses/bouncycastle-LICENSE.txt)

AAH Studio 的原创代码采用 [MIT 许可](LICENSE)。第三方代码、素材（包括字体和图标）及依赖继续适用各自的许可与声明，不受本仓库 MIT 许可覆盖。
