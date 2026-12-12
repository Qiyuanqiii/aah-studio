# 原生安卓编程助手架构

| 组件 | 在哪里运行 | 职责 |
| --- | --- | --- |
| `:app` / `CodingActivity` | Android 应用进程 | 使用一个 APK 提供任务输入、工程编辑、模型设置、取消与回显。 |
| `EngineSession` | Android 应用进程 | 从 `nativeLibraryDir` 启动 Codex，以标准输入输出交换 JSON-RPC，绑定线程和回合，注册本轮可用工具并核对参数及重复调用。 |
| 上游 Codex 0.172.0 | 同应用 UID 下的原生 Rust 子进程 | 负责模型对话、工具选择、工具回执与后续推理。工作目录与源码目录分离，项目通过应用工具读写。 |
| `ModelVault` / `CodexProvider` | Android 应用进程 | 用 Android Keystore 保护凭据。只向临时回环 HTTP 接口交付一次性令牌，由 Kotlin 校验工具名单再通过 HTTPS 访问用户指定的 Responses 服务。 |
| `CodingWorkspace` / `:lab-compiler` | Android 设备 | 原子保存 Kotlin 和 Java 源码。按 main、test 的顺序编译源码快照，用 ECJ 处理 Java，D8 将类文件转为 DEX，将诊断及 JUnit 结果送还引擎。 |
| `:kotlin-host` | 同应用 UID 的本地编译子进程 | 从 APK 安装目录启动 NDK 构建的程序，经 JNI 加载应用私有目录中的 OpenJDK 17，只调用随 APK 分发的 Kotlin/JVM 2.3.21 编译器。 |
| `GradleWorkerClient` / `:gradle-worker` | 主应用和另一个 Android 应用 UID | 对带 Wrapper 的已有工程，主应用核对构建器签名，并通过临时只读 URI 交付工程快照。用户确认后，构建器按工程声明运行随包的 Gradle，返回日志、JUnit 汇总和 APK。主应用核验 APK 签名并保存产物。 |
| `GradleJobs` / `ProjectGradleTools` | Gradle 构建器与主应用 | 用作业 ID 关联任务发现、选定的 Gradle 任务或定向测试。构建器持久保存状态、JUnit 汇总及分页日志。同签名的 AAH 按当前工程会话保存的 ID 查阅或停止作业。 |
| `StudioTaskStore` / `StudioConversationMemory` | 主应用私有目录 | 按工程、端点及模型保存近期问答、旧问答摘录、累积摘要、只读回执和作业引用。下一次任务通过同一配置的模型整理待处理摘录，成功后原子保存。新的 Codex 线程加载当前范围内的上下文。 |
| `StudioQueue` / `StudioTaskService` / `StudioRunner` | 主应用，应用私有目录 | 任务持有执行权、进程和预算，服务串行调度主任务，Activity 提供前台交互。 |
| `StudioLibrary` / `ProjectVersions` | 主应用，应用私有目录 | 提交不可变的交付文件及源码快照。版本保留对应构建、验收、安装和截图证据。 |
| `StudioDevelopment` | 主应用 | 记录模型声明的目标，判断工具返回的结果，按诊断和预算控制同线程续作。 |
| `StudioAgentInteractionController` | Android 应用进程 | 将模型提问和计划审阅变成会话中的用户操作。用户决定写入当前回合后再让模型继续，待办和交付记录随会话保存。 |
| `ProjectReleaseTools` | 主应用及系统安装器 | 复用当前工程的签名产物，等待 Android 安装确认并回读 APK 哈希。界面验收沿用目标窗口和节点检查，交付记录保存真实测试及验收回执。 |
| `StudioExtensionTools` | Android 应用进程 | 用用户配置连接 DeepSeek Search/Fetch 和 HTTPS MCP，提供项目本地技能读取。远程工具的参数和结果受大小及模式检查。 |
| `StudioWorkflowTools` / `ProjectToolCoordinator` | 主应用与 WebView JavaScript Sandbox | 有界 JavaScript 脚本与独立的 Codex 子回合共用主任务的工程工具校验与逐次审批。最多两个子回合同时推理，共用工程操作队列。整文件写入要求调用方重新读取本轮内由其他任务更新的文件。 |
| `ProjectChangeJournal` | 主应用私有目录 | 按工程及任务记录助手写入前后的内容。中断后继续沿用同一任务 ID，已结束任务的手动重试另建关联记录。撤销先检查整组文件，再恢复原内容，记录已完成的步骤以支持中断后继续。 |
| `ProjectGitStatus` | Android 应用进程 | 用 JGit 打开必要 Git 元数据的临时副本，通过 SAF 比较实际工作文件、暂存区和 HEAD，并读取差异及提交历史。 |
| `ProjectRepositoryContext` / `ProjectTextReader` | Android 应用进程 | 限定可读路径，从 SAF 流式读取 UTF-8。编程助手和文件浏览器用行、列续读，跨文件搜索用带有文件位置的游标续页。 |
| `TabletTools` | 前台 Android Activity | 从系统读取设备状态。打开显示设置前展示确认框，生命周期、取消和超时均可结束该请求。 |
| `DeviceAlarmTools` | 主应用和系统时钟 | 通过 Android 时钟意图创建一次性闹钟，保留唯一取消回执。通过系统调度信息或时钟界面核验，必要时按精确标签定位并停用目标闹钟。 |
| `DeviceCalendarTools` | Android Calendar Provider | 在设备本地 AAH 日历中创建事件，读回标题、地点和时间。按 AAH 事件 ID 取消并验证删除。 |
| `DeviceBrowserTools` / `DeviceSearchView` | AAH 的 Android WebView 或系统浏览器 | 展示搜索页面，核对查询和结果区域后读取可见文字。用户指定系统浏览器时，通过目标窗口的无障碍节点核验。 |
| `DeviceScreenTools` | 目标应用与无障碍服务 | 只观察已选择的活动窗口。点击需要新鲜快照和唯一控件，验证读取点击后实际出现的文字。返回 AAH 后可以继续本轮审批。 |
| `ShizukuFilesClient` | 主应用和可选的 Shizuku 文件进程 | 前台用户选择包名及外部 `files` 或 `cache` 下的具体目标。通常使用 UserService。Shizuku API 13 的 UserService 若在收到文件操作前启动超时，使用同一授权连接运行固定入口的单次文件进程。两条路径共用路径检查和写回校验，并核对 shell 身份。用户可将已读文本附到本地文件任务，模型获得该文本快照。 |
| `SelectedDocument` / `DocumentTextReader` | Android 应用进程 | 只访问用户通过系统选择器授权的单个 URI。模型通过 `read_document(page)` 读取指定页或末尾，通过 `find_document_text(query)` 在设备上搜索文本。常规文件可定位后读取，未知长度的流可顺序扫描。工具回传有限的片段及页码，每次打开文件时读取当时的内容。 |

内置编译器运行 JUnit 时，经 Binder 将有界的 DEX 和测试类名交给独立的 Android `isolatedProcess` 服务实例。测试代码在该实例中加载，宿主校验回执的发送 UID。独立 Gradle 构建器则在自己的 UID 下运行工程配置的 JVM 测试任务，读取该次构建生成的 JUnit XML。

Gradle 作业提交前，AAH 在会话中记录作业 ID。伴随构建器确认后用前台服务运行，并直接将日志写入本机文件。AAH 从同签名构建器按字节偏移取回 UTF-8 日志。重新打开会话后可以继续查询。构建器进程被系统结束后，未收尾的作业显示为中断，等待用户决定是否重跑。

会话同时提供当前工作区的工程工具与设备工具。Android 工程通过 Storage Access Framework 保存用户授权的目录。文本与 SQLite 工具只读取本轮用户选定的附件。会话历史仍按工作区、模型和服务端点保存，旧设备会话归入私有工作区。重启后，带附件的未完成任务需要重新选取附件。

新建工程时，`create_project` 在授权工作区里创建一个同名保护的直接子目录，写入通用 Compose 工程文件。随后所有读写和构建都绑定到该子目录。对于已经选定的空目录，`initialize_project` 可以原地初始化。模型通过结构化工具创建源码目录、列出、读取、搜索和编辑项目文件。构建使用本次私有快照。源码编辑写回授权目录，界面记录实际修改的行。构建器解析受支持的 Gradle Kotlin 声明，按项目依赖顺序分别编译 Java 库与 Android 应用。库的 implementation 依赖仅加入该库的编译类路径。Maven Central 解析器按模块区分编译、运行时范围，校验下载并缓存固定版本的 JAR。preBuild 中声明的 Copy 在私有快照内生成资源。D8 将可达库的类和外部 JAR 一起转为应用 DEX。

工程的界面验收使用内置 AccessibilityService。用户在系统开启服务，并在任务中指定目标与预期变化。启动前核对授权产物与安装 APK 的 SHA-256。点击要求同一窗口、有效观察记录和唯一控件，回读新文本成功后才记为已验证。工程任务使用 `verify_project_ui` 串联观察、点击、等待和复核。

设备上的 OpenJDK 运行官方清单合并器，原生 AAPT2 编译项目资源并链接依赖资源，生成本次构建的 R 类。Kotlin 编译器加载 Compose 插件编译项目源码，D8 生成项目 DEX。存在测试时先通过隔离 JUnit，然后使用 Android Keystore 和 apksig 签名、复验、发布 APK。安装入口由前台用户触发，系统安装器接收只读的 FileProvider URI。

首次编译 Kotlin 时，宿主从已签名 APK 中解包编译器和 JRE 到私有代码缓存，校验 SHA-256 后原子切换到该版本。JVM 动态库位于 `jre/lib/server/libjvm.so`，启动模块位于同一棵目录树的 `jre/lib/modules`。仅 Java 的工程直接使用 ECJ。

每个云端任务单独启动原生进程、临时回环服务和引擎会话，保留用户项目文件与最近一次任务日志。用户重启后可以重新检查和测试之前保存的文件。会话的单轮任务最多进行 24 次云端请求和 48 次工具调用，可持续 12 分钟。超时、拒绝与取消会反馈至界面。旧生活事务代码位于 `legacy/life-prototype`，不在 Gradle 构建图内。

模型设置与 API Key 一起加密保存。DeepSeek 官方端点的默认请求参数为 `reasoning.effort=high` 和 `max_output_tokens=256000`。沿用旧版默认参数的配置在加载时采用新默认值，手动保存的设置优先。中继按任务开始时的设置发送这两个字段，跟随模型时省略对应字段。

Android 工程使用 Codex 的 `request_max_retries = 2`。中继逐帧校验响应并写入匿名临时文件，收到完成事件后再交给引擎。连接中断及上游 502、503、504 可重试。若回合因此失败且仍有请求预算，AAH 在原线程上再调用一次 `turn/start`。两个回合共享授权目录、工具调用回执和整项任务的预算。原生进程退出时临时线程结束。

上游返回 `response.incomplete` 且原因为 `max_output_tokens` 时，中继保留截断原因并丢弃该响应中的所有输出项。引擎在同一条线程上续作一次，沿用本轮模型设置，保留之前完整响应里的工具结果。内容过滤和其他响应校验失败按原原因终止。

引擎协议见 [Codex App Server](https://developers.openai.com/codex/app-server)，Android 二进制构建来源见 [Termux Codex 配方](https://github.com/termux/termux-packages/blob/master/packages/codex/build.sh)。默认端点和模型依据 [DeepSeek 的 Codex 配置](https://api-docs.deepseek.com/quick_start/agent_integrations/codex/) 和 [模型表](https://api-docs.deepseek.com/quick_start/pricing/)。

## Studio 主任务与恢复

`StudioTaskRecord.changeId` 标识一次任务，`sessionId` 串起会话。原有私有 JSON 会话存储保留旧字段，新增可选的 `StudioRun`。替换回合或移出最近列表前，先写入 `task-history/`。启动后读取记录，经过同一把存储锁检查排队状态并领取任务。每次领取增加尝试号，通知操作同时校验任务和尝试号。任务绑定原 SAF URI、工作区中新建的子目录、模型、端点和审批上限。切换侧栏不重定向正在执行的工具。

用户从可见页面提交推理或文件处理任务。主应用用 [dataSync 前台服务](https://developer.android.com/develop/background-work/services/fgs/service-types)承载云端数据传输及本地文件处理，应用内推理仍经 [Codex app-server](https://developers.openai.com/codex/app-server) 和本地中继。服务按 [后台启动限制](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start)从前台启动，拒绝或[系统超时](https://developer.android.com/develop/background-work/services/fgs/timeout)时记录阻塞原因并停止。前台服务通知只提供返回、暂停与取消。[通知权限](https://developer.android.com/develop/ui/compose/notifications/notification-permission)被拒后仍可在任务中心操作。主任务直接由服务执行，未增加依赖 [JobScheduler 配额](https://developer.android.com/develop/background-work/background-tasks/persistent/how-to/long-running)的长期 Worker。

模型请求、有效执行时长、修复轮次随尝试保留。运行计时采用单调时钟，排队和任务处于等待审批状态的时间不计入有效时长。并行子回合和摘要也占用模型请求预算。原有单回合上限独立生效。通知和模型不持有批准权。申请失焦或超时会释放旧请求。恢复时再次校验授权、文件与安装状态，带附件的任务在进程退出后需要重新选择。

执行前登记操作摘要，结束时写入结果。单文件写入和唯一替换在失去回执后比对落盘摘要、目标内容和修改前基线。无法判定时保留待核对状态。独立 Gradle 作业按原 ID 查询。已取消记录拒绝迟到回执。终态失败的手动重试使用新 ID、关联前次记录，并收紧为请求审批。

## 作品与交付

构建输入来自内置编译器的工程快照或实际交给 Gradle 构建器的归档。只纳入允许访问、可往返 UTF-8 且未检出凭据的文本，单文件最多 1 MiB，合计最多 12 MiB。明确交付的文本经 SAF 回读，SVG 在提交前检查 XML 根元素和命名空间。预览在禁用脚本、文件访问和网络的 WebView 中按图片加载。

`library/<版本 ID>/` 下的产物、源码和 `version.json` 先在同一私有目录内暂存，校验 SHA-256 后原子移动。版本按原 URI 分组，引用任务、会话和前一版。旧引用只迁移能解析且归属吻合的 APK，源码、测试和安装历史留空。APK 失效与删除归档分别处理。导出用系统文档选择器，可读时复核摘要。分享经 [FileProvider 临时只读 URI](https://developer.android.com/training/secure-file-sharing/share-file) 交付所选文件。就地恢复先核对冲突、保存当前备份，再通过变更日志写回。需要删除文件或快照不完整时不执行破坏性回退。

`plan_development` 提交目标、验收条件和计划，工具审批仍独立执行。构建、测试或界面失败时，将实际诊断作为不可信数据送回原线程。相同输入上的同一错误再次出现即暂停。安装工具只接受当前任务已归档的构建，系统确认后校验包名、签名和完整 APK 摘要。新构建清空前版的通过标记。目标窗口、焦点、唯一匹配、快照新鲜度和文字变化按步检查。Android 14 起，明确批准后可以 [takeScreenshotOfWindow](https://developer.android.com/reference/android/accessibilityservice/AccessibilityService#takeScreenshotOfWindow(int,%20java.util.concurrent.Executor,%20android.accessibilityservice.AccessibilityService.TakeScreenshotCallback)) 取本次窗口。视觉输入限已识别的模型和端点，外发再单独请求许可。没有图像能力时只记录节点与本地截图。用户手选截图仅用于展示。
