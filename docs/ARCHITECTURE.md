# 原生安卓编程助手架构

| 组件 | 在哪里运行 | 职责 |
| --- | --- | --- |
| `:app` / `CodingActivity` | Android 应用进程 | 使用一个 APK 提供任务输入、工程编辑、模型设置、取消与回显。 |
| `EngineSession` | Android 应用进程 | 从 `nativeLibraryDir` 启动 Codex，以标准输入输出交换 JSON-RPC，绑定线程和回合，按当前模式注册工具，核对参数及重复调用。 |
| 上游 Codex 0.172.0 | 同应用 UID 下的原生 Rust 子进程 | 负责模型对话、工具选择、工具回执与后续推理。工作目录与源码目录分离，项目通过应用工具读写。 |
| `ModelVault` / `CodexProvider` | Android 应用进程 | 用 Android Keystore 保护凭据。只向临时回环 HTTP 接口交付一次性令牌，由 Kotlin 校验工具名单再通过 HTTPS 访问用户指定的 Responses 服务。 |
| `CodingWorkspace` / `:lab-compiler` | Android 设备 | 原子保存 Kotlin 和 Java 源码。按 main、test 的顺序编译源码快照，用 ECJ 处理 Java，D8 将类文件转为 DEX，将诊断及 JUnit 结果送还引擎。 |
| `:kotlin-host` | 同应用 UID 的本地编译子进程 | 从 APK 安装目录启动 NDK 构建的程序，经 JNI 加载应用私有目录中的 OpenJDK 17，只调用随 APK 分发的 Kotlin/JVM 2.3.21 编译器。 |
| `GradleWorkerClient` / `:gradle-worker` | 主应用和另一个 Android 应用 UID | 对带 Wrapper 的已有工程，主应用核对构建器签名，并通过临时只读 URI 交付工程快照。用户确认后，构建器按工程声明运行随包的 Gradle，返回日志、JUnit 汇总和 APK。主应用核验 APK 签名并保存产物。 |
| `StudioTaskStore` | 主应用私有目录 | 保存任务状态、同工程最近问答和只读工具回执。重新创建进程后，按工程授权、服务端点和模型核对上下文，再向新的 Codex 线程注入已保存的内容。 |
| `ProjectChangeJournal` | 主应用私有目录 | 按工程及任务记录助手写入前后的内容。重试沿用同一任务 ID。撤销先检查整组文件，再恢复原内容，记录已完成的步骤以支持中断后继续。 |
| `ProjectGitStatus` | Android 应用进程 | 用 JGit 打开必要 Git 元数据的临时副本，通过 SAF 比较实际工作文件、暂存区和 HEAD。模型与界面共享状态实现。 |
| `ProjectRepositoryContext` / `ProjectTextReader` | Android 应用进程 | 限定可读路径，从 SAF 流式读取 UTF-8。编程助手和文件浏览器用行、列续读，跨文件搜索用带有文件位置的游标续页。 |
| `TabletTools` | 前台 Android Activity | 从系统读取设备状态。打开显示设置前展示确认框，生命周期、取消和超时均可结束该请求。 |
| `ShizukuFilesClient` | 主应用和可选的 Shizuku 文件进程 | 前台用户选择包名及外部 `files` 或 `cache` 下的具体目标。通常使用 UserService。Shizuku API 13 的 UserService 若在收到文件操作前启动超时，使用同一授权连接运行固定入口的单次文件进程。两条路径共用路径检查和写回校验，并核对 shell 身份。用户可将已读文本附到本地文件任务，模型获得该文本快照。 |
| `SelectedDocument` / `DocumentTextReader` | Android 应用进程 | 只访问用户通过系统选择器授权的单个 URI。模型通过 `read_document(page)` 读取指定页或末尾，通过 `find_document_text(query)` 在设备上搜索文本。常规文件可定位后读取，未知长度的流可顺序扫描。工具回传有限的片段及页码，每次打开文件时读取当时的内容。 |

内置编译器运行 JUnit 时，经 Binder 将有界的 DEX 和测试类名交给独立的 Android `isolatedProcess` 服务实例。测试代码在该实例中加载，宿主校验回执的发送 UID。独立 Gradle 构建器则在自己的 UID 下运行工程配置的 JVM 测试任务，读取该次构建生成的 JUnit XML。

Android 工程模式通过 Storage Access Framework 保存用户授权的目录。新建工程时，`create_project` 在授权工作区里创建一个同名保护的直接子目录，写入通用 Compose 工程文件。随后所有读写和构建都绑定到该子目录。对于已经选定的空目录，`initialize_project` 可以原地初始化。模型通过结构化工具创建源码目录、列出、读取、搜索和编辑项目文件。构建使用本次私有快照。源码编辑写回授权目录，界面记录实际修改的行。构建器解析受支持的 Gradle Kotlin 声明，按项目依赖顺序分别编译 Java 库与 Android 应用。库的 implementation 依赖仅加入该库的编译类路径。Maven Central 解析器按模块区分编译、运行时范围，校验下载并缓存固定版本的 JAR。preBuild 中声明的 Copy 在私有快照内生成资源。D8 将可达库的类和外部 JAR 一起转为应用 DEX。

工程的界面验收使用内置 AccessibilityService。用户在系统开启服务，并在任务中指定目标与预期变化。启动前核对授权产物与安装 APK 的 SHA-256。点击要求同一窗口、有效观察记录和唯一控件，回读新文本成功后才记为已验证。模型调用的工具为 `launch_target`、`observe_ui`、`click_ui` 和 `wait_ui_text`。

设备上的 OpenJDK 运行官方清单合并器，原生 AAPT2 编译项目资源并链接依赖资源，生成本次构建的 R 类。Kotlin 编译器加载 Compose 插件编译项目源码，D8 生成项目 DEX。存在测试时先通过隔离 JUnit，然后使用 Android Keystore 和 apksig 签名、复验、发布 APK。安装入口由前台用户触发，系统安装器接收只读的 FileProvider URI。

首次编译 Kotlin 时，宿主从已签名 APK 中解包编译器和 JRE 到私有代码缓存，校验 SHA-256 后原子切换到该版本。JVM 动态库位于 `jre/lib/server/libjvm.so`，启动模块位于同一棵目录树的 `jre/lib/modules`。仅 Java 的工程直接使用 ECJ。

每个云端任务单独启动原生进程、临时回环服务和引擎会话，保留用户项目文件与最近一次任务日志。用户重启后可以重新检查和测试之前保存的文件。Android 工程会话最多进行 24 次云端请求和 48 次工具调用，可持续 12 分钟，每次响应最多 8192 个输出 token。其他模式保留 10 次云端请求、16 次工具调用和 4 分钟时限。超时、拒绝与取消会反馈至界面。协议夹具只存在于 Android 测试源码。旧生活事务代码位于 `legacy/life-prototype`，不在 Gradle 构建图内。

Android 工程使用 Codex 的 `request_max_retries = 2`。中继完整校验上游响应后才交给引擎，连接中断及上游 502、503、504 可重试。若回合因此失败且仍有请求预算，AAH 在原线程上再调用一次 `turn/start`。两个回合共享授权目录、工具调用回执和整项任务的预算。原生进程退出时临时线程结束。

引擎协议见 [Codex App Server](https://developers.openai.com/codex/app-server)，Android 二进制构建来源见 [Termux Codex 配方](https://github.com/termux/termux-packages/blob/master/packages/codex/build.sh)。默认端点和模型依据 [DeepSeek 的 Codex 配置](https://api-docs.deepseek.com/quick_start/agent_integrations/codex/) 和 [模型表](https://api-docs.deepseek.com/quick_start/pricing/)。
