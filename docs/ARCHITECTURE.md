# 原生安卓编程助手架构

![AAH 与 Codex 的调度、模型连接和工具执行路径](preview/dual-engine.svg)

[双引擎开发规格与实测](AAH_ENGINE_SPEC.md)记录了路线选择、源码依据和逐项验收方法。[平板对照](TABLET_ENGINE_ACCEPTANCE.md)在 `androidTest` 中复用 `EngineSession`、模型转发、SAF 工程工具、JUnit 和签名链路。主机用 ADB 启动测试、采样及核对回执，模型凭据留在设备。测试快照独立于作品库与用户的任务队列，模型终态、产物、安装和 UI 验收分别判定。

## Kotlin 工程回合

[首轮规格](AAH_PROJECT_TURN_SPEC.md)适用于开放工具的 `PROJECT` 和 `NEW_PROJECT`。每次请求按顺序放入开发者规则、原始历史与本轮输入、已完成的调用和结果，最后放入一份当前进度。`AahProjectInstructions` 根据实际工具集生成规则，文件写入提示与执行器使用同一大小限制。项目 AGENTS.md 仍作为引用数据随用户请求传递。进度只包含计数与已知状态，下一次请求重新生成，不写入会话或检查点。

`ProjectProgress` 只消费本轮调度后返回的回执。成功构建之后的写入尝试会令该构建过期，失败的写入可能部分生效。委派任务执行后须重新核查工程。模型可以一次提出独立调用，宿主仍整批校验并逐项审批、串行执行。拒绝、暂停或取消直接中断派发。

`StudioRunner` 提供包含子任务消耗的共享剩余额度。`EngineSession` 将它与模型连接剩余额度、模式上限取最小值。提示包含本次准备发起的请求，无法为并发任务预留额度。`CodexProvider` 仍在发起调用前检查并扣减实际预算。最后一次请求鼓励如实总结，进度提示没有授权、计费或判定任务成功的权限。

工程可编辑时，指引建议新界面使用窗口实时边衬，避免已经处理过边衬的容器重复留白。当工程同时开放列目录和读取工具时，未知路径须等清单返回再读。明确的首步、已知路径的独立批量读取和只读工具集保持原有行为。以上指引影响模型选择。准确路径、授权和执行结果仍由宿主独立校验。

## 组件职责

| 组件 | 在哪里运行 | 职责 |
| --- | --- | --- |
| `:app` / `CodingActivity` | Android 应用进程 | 使用一个 APK 提供任务输入、工程编辑、模型设置、取消与回显。 |
| `EngineSession` / `AgentTurn` | Android 应用进程 | 按模式和授权范围生成工具、规则与本轮输入。根据任务固定的 `AgentEngineKind` 分派，统一执行工具和交回操作记录。 |
| `AahEngine` / `AahResponses` | Kotlin 协程 | 直接调用宿主模型连接。保留配对的工具回执，先校验整批调用，再串行执行。独立控制重试、修复和结束。 |
| Codex 适配器 | Android 应用进程 | 从 `nativeLibraryDir` 启动 Codex，以标准输入输出交换 JSON-RPC，绑定线程和回合，注册本轮可用工具并核对参数及重复调用。 |
| 上游 Codex 0.172.0 | 同应用 UID 下的原生 Rust 子进程 | 负责模型对话、工具选择、工具回执与后续推理。工作目录与源码目录分离，项目通过应用工具读写。 |
| `ModelVault` / `CodexProvider` | Android 应用进程 | Android Keystore 保护凭据。两路都先筛选工具，再由宿主通过 HTTPS 访问指定的 Responses 服务。只有 Codex 使用随机端口的回环中继和临时令牌。 |
| `CodingWorkspace` / `:lab-compiler` | Android 设备 | 原子保存 Kotlin 和 Java 源码。按 main、test 的顺序编译源码快照，用 ECJ 处理 Java，D8 将类文件转为 DEX，将诊断及 JUnit 结果送还引擎。 |
| `:kotlin-host` | 同应用 UID 的本地编译子进程 | 从 APK 安装目录启动 NDK 构建的程序，经 JNI 加载应用私有目录中的 OpenJDK 17，只调用随 APK 分发的 Kotlin/JVM 2.3.21 编译器。 |
| `GradleWorkerClient` / `:gradle-worker` | 主应用和另一个 Android 应用 UID | 对带 Wrapper 的已有工程，主应用核对构建器签名，并通过临时只读 URI 交付工程快照。用户确认后，构建器按工程声明运行随包的 Gradle，返回日志、JUnit 汇总和 APK。主应用核验 APK 签名并保存产物。 |
| `GradleJobs` / `ProjectGradleTools` | Gradle 构建器与主应用 | 用作业 ID 关联任务发现、选定的 Gradle 任务或定向测试。构建器持久保存状态、JUnit 汇总及分页日志。同签名的 AAH 按当前工程会话保存的 ID 查阅或停止作业。 |
| `StudioTaskStore` / `StudioConversationMemory` | 主应用私有目录 | 按工程、端点及模型保存近期问答、旧问答摘录、累积摘要、只读回执和作业引用。下一次任务通过同一配置的模型整理待处理摘录，成功后原子保存。新任务在相同范围内复用历史。Codex 通过 `thread/inject_items` 注入，AAH 直接填入 Responses 的 `input`。 |
| `StudioQueue` / `StudioTaskService` / `StudioRunner` | 主应用，应用私有目录 | 任务持有执行权、进程和预算，服务串行调度主任务，Activity 提供前台交互。 |
| `StudioLibrary` / `ProjectVersions` | 主应用，应用私有目录 | 提交不可变的交付文件及源码快照。版本保留对应构建、验收、安装和截图证据。 |
| `StudioDevelopment` | 主应用 | 记录模型声明的目标，判断工具返回的结果，按诊断和预算控制同一会话内的续作。 |
| `StudioAgentInteractionController` | Android 应用进程 | 将模型提问和计划审阅变成会话中的用户操作。用户决定写入当前回合后再让模型继续，待办和交付记录随会话保存。 |
| `ProjectReleaseTools` | 主应用及系统安装器 | 复用当前工程的签名产物，等待 Android 安装确认并回读 APK 哈希。界面验收沿用目标窗口和节点检查，交付记录保存真实测试及验收回执。 |
| `StudioExtensionTools` | Android 应用进程 | 用用户配置连接 DeepSeek Search/Fetch 和 HTTPS MCP，提供项目本地技能读取。远程工具的参数和结果受大小及模式检查。 |
| `StudioWorkflowTools` / `ProjectToolCoordinator` | 主应用与 WebView JavaScript Sandbox | 有界 JavaScript 脚本与沿用主任务引擎的独立子回合共用主任务的工程工具校验与逐次审批。最多两个子回合同时推理，共用工程操作队列。整文件写入要求调用方重新读取本轮内由其他任务更新的文件。 |
| `ProjectChangeJournal` | 主应用私有目录 | 按工程及任务记录助手写入前后的内容。中断后继续沿用同一任务 ID，已结束任务的手动重试另建关联记录。撤销先检查整组文件，再恢复原内容，记录已完成的步骤以支持中断后继续。 |
| `ProjectGitStatus` | Android 应用进程 | 用 JGit 打开必要 Git 元数据的临时副本，通过 SAF 比较实际工作文件、暂存区和 HEAD，并读取差异及提交历史。 |
| `ProjectRepositoryContext` / `ProjectTextReader` | Android 应用进程 | 限定可读路径，从 SAF 流式读取 UTF-8。编程助手和文件浏览器用行、列续读，跨文件搜索用带有文件位置的游标续页。 |
| `TabletTools` | 前台 Android Activity | 从系统读取设备状态。打开显示设置前展示确认框，生命周期、取消和超时均可结束该请求。 |
| `DeviceAlarmTools` | 主应用和系统时钟 | 通过 Android 时钟意图创建一次性闹钟，保留唯一取消回执。通过系统调度信息或时钟界面核验，必要时按精确标签定位并停用目标闹钟。 |
| `DeviceCalendarTools` | Android Calendar Provider | 创建前按当前时区将相对日期解析为具体起止时间并逐次确认（含完全权限）。先将操作与 AAH 事件 UUID 和字段摘要绑定，再写入本机日历。中断后只回读同一事件；若无法核实则保留待核对，不重建。原会话中的「查看本次日程」由用户点击，只读，外部日历接手不等于显示成功或云端同步。普通列表含未删除的确认和暂定 AAH 日程，核对仍要求唯一确认事件；取消仍按 AAH 事件 ID 核实。日历确认和敏感字段拦截状态按当前 AAH 语言展示，模型错误说明不随界面语言改变。 |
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

每个模型任务创建独立的引擎会话。主任务、并行子任务、会话摘要和经授权的图像观察均使用该任务的引擎。选择 AAH 时不启动 Codex 或回环服务。手动构建、手动测试可独立运行。用户重启后可以重新检查和测试之前保存的文件。编程、工程和设备模式单轮最多 24 次模型请求、48 次工具调用和 12 分钟，其他模式最多 10 次请求、16 次工具调用和 4 分钟。超时、拒绝与取消会反馈至界面。旧生活事务代码位于 `legacy/life-prototype`，不在 Gradle 构建图内。

模型请求使用一次性 POST 请求体，关闭 OkHttp 的隐式重试。服务器声明 `Keep-Alive: timeout` 时，宿主在下一次请求前检查保活期限，预留一秒传输时间，超期只回收空闲连接。这样手动审批和长时间编译结束后可以新建连接。未声明有效期限的连接仍由 OkHttp 管理。测试参考了 [OkHttp 4.12 的连接池实现](https://github.com/square/okhttp/blob/parent-4.12.0/okhttp/src/main/kotlin/okhttp3/ConnectionPool.kt#L27-L53)和 [llama.cpp b13171 所用 HTTP 服务的默认保活时间](https://github.com/ggml-org/llama.cpp/blob/b13171/vendor/cpp-httplib/httplib.h#L32-L34)。

模型设置与 API Key 一起加密保存。DeepSeek 官方端点的默认请求参数为 `reasoning.effort=high` 和 `max_output_tokens=256000`。沿用旧版默认参数的配置在加载时采用新默认值，手动保存的设置优先。中继按任务开始时的设置发送这两个字段，跟随模型时省略对应字段。

两个引擎都通过 `readResponsesEvents` 校验 SSE 的工具、大小、终态与用量。Codex 路径先写入匿名临时文件，确认完成后交给 Rust。AAH 路径只将完整终态的 `output` 交给 Kotlin，取消时同时中止 OkHttp 请求。工具参数和调用标识由各自协议校验，执行时统一经过 `ToolExecutor` 的模式与参数检查、宿主审批和操作记录。用户拒绝或任务暂停时停止，不能隐式切换引擎。

Android 工程遇到临时断线和上游 502、503、504 时，在剩余预算内可重试两次。Codex 由 `request_max_retries = 2` 控制，AAH 在协程里重发尚未得到完整响应的模型请求。自动续作最多一次。Codex 在原线程调用 `turn/start`，AAH 在内存历史上追加续作请求。已完成的工具结果、审批与总预算继续生效。进程退出后按任务检查点和操作回读恢复，不持久化模型隐藏推理。

上游返回 `response.incomplete` 且原因为 `max_output_tokens` 时，中继保留截断原因并丢弃该响应中的所有输出项。引擎在同一会话内最多续作一次，沿用本轮模型设置，保留之前完整响应里的工具结果。内容过滤和其他响应校验失败按原原因终止。

Codex 适配器协议见 [Codex App Server](https://developers.openai.com/codex/app-server)，Android 二进制构建来源见 [Termux Codex 配方](https://github.com/termux/termux-packages/blob/master/packages/codex/build.sh)。默认端点和模型依据 [DeepSeek 的 Codex 配置](https://api-docs.deepseek.com/quick_start/agent_integrations/codex/) 和 [模型表](https://api-docs.deepseek.com/quick_start/pricing/)。

## 界面与对话边界

[交互规格](STUDIO_INTERACTION_SPEC.md)覆盖手机、分屏和大窗口。Compose 根节点由 `CodingActivity` 持有输入、附件引用、当前对话、任务详情和作品版本 ID。手机工程页映射到平板的文件或构建标签，跨窗口尺寸保留返回位置与所选版本。手机的 `StudioDestinations` 把「任务」「作品」与「对话」「工程」并列，键盘显示时收回底栏。平板从 600 dp 开始使用文件和构建标签页，内容区域达到 820 dp 时常驻侧栏。由常驻侧栏转回抽屉时重新建立关闭位置，避免沿用零宽度的滑动锚点。

`StudioWorkspaceLayer` 让详情覆盖工作区，侧栏与底栏仍可切换。底层保留滚动状态，完全被遮挡后不再绘制或接收交互。页面转场只允许目标页响应点击、返回和辅助功能。提问及计划审阅使用独立窗口，避免被设置或文件窗口遮挡。敏感工具仍走原审批链。对话进度只接受同一 `changeId` 的执行，Gradle 作业还要匹配当前工程范围。后台任务仍在执行时，模型、审批和联网配置保持只读，新任务引擎独立保存。任务详情只在尚未结束时展示当前步骤。已完成、未完成和已取消的任务保留结束原因及执行日志，避免把旧的审批问题显示为仍待处理。对话和任务详情共用本地 JUnit 结果摘要。可识别的失败显示总数和首个失败用例，原始诊断在日志中保留。只在显示时合并末尾完全相同的本地报错，持久化记录保持原样。重试后统计本次执行的结果。

`nextStudioTurn` 只从当前显示的同范围对话构造后续回合。空白页、构建回执、编译测试以及未结束的任务不向新请求注入历史。文件保存先核对打开时的原文，成功后只更新本次已写入的文本基准，保留光标和写入期间用户继续输入的内容。通过旧任务回到对话时，按范围和对话 ID 找到最新回合，先核验模型和服务地址，再切换工程。已提交任务保留原引擎。工程快照恢复预检与最终文件写入共用 `restoreRemovals`，目标缺少当前文件时改用副本，写入前仍重新校验外部修改和授权。

## Studio 主任务与恢复

`StudioTaskRecord.changeId` 标识一次任务，`sessionId` 串起会话。原有私有 JSON 会话存储保留旧字段，新增可选的 `StudioRun`。替换回合或移出最近列表前，先写入 `task-history/`。启动后读取记录，经过同一把存储锁检查排队状态并领取任务。每次领取增加尝试号，通知操作同时校验任务和尝试号。任务绑定原 SAF URI、工作区中新建的子目录、模型、端点、引擎和审批上限。引擎偏好只用于新任务，旧记录未保存引擎时按 Codex 恢复，未知值拒绝执行。切换侧栏不重定向正在执行的工具。

用户从可见页面提交推理或文件处理任务。主应用用 [dataSync 前台服务](https://developer.android.com/develop/background-work/services/fgs/service-types)承载云端数据传输及本地文件处理，模型请求由所选引擎经统一宿主连接发出。服务按 [后台启动限制](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start)从前台启动，拒绝或[系统超时](https://developer.android.com/develop/background-work/services/fgs/timeout)时记录阻塞原因并停止。前台服务通知只提供返回、暂停与取消。[通知权限](https://developer.android.com/develop/ui/compose/notifications/notification-permission)被拒后仍可在任务中心操作。主任务直接由服务执行，未增加依赖 [JobScheduler 配额](https://developer.android.com/develop/background-work/background-tasks/persistent/how-to/long-running)的长期 Worker。

模型请求、有效执行时长、修复轮次随尝试保留。运行计时采用单调时钟，排队和任务处于等待审批状态的时间不计入有效时长。并行子回合和摘要也占用模型请求预算。原有单回合上限独立生效。通知和模型不持有批准权。申请失焦或超时会释放旧请求。恢复时再次校验授权、文件与安装状态，带附件的任务在进程退出后需要重新选择。

执行前登记操作摘要，结束时写入结果。单文件写入和唯一替换在失去回执后比对落盘摘要、目标内容和修改前基线。无法判定时保留待核对状态。独立 Gradle 作业按原 ID 查询。已取消记录拒绝迟到回执。终态失败的手动重试使用新 ID、关联前次记录，并收紧为请求审批。

### 0.1.2 端侧复用与模型用量

内置构建仍从当前授权树读取一次快照，并先执行预构建复制。两个引擎共用相同的工程工具。Gradle Wrapper 保持独立。

* `DeviceApkBuilder` 按内置 AAR 的顺序与内容、工具、平台和选项定位一份只读资源目录。命中时跳过库资源编译和清单工具解包。工程资源、清单合并、资源链接、资产、符号及签名仍逐次处理。发布前验证完整目录，活跃读者释放后再淘汰旧目录。上限为 128 MiB、4,096 项。
* `AndroidProjectTree` 用项目文档 URI、持久授权时间及可用的多工程授权代际隔离代码缓存。无法核实范围时跳过复用。编译输入包括快照源码和配置、生成的 R 源码、库拓扑、有序类路径、ABI、工具链和编译选项。资源值和资产单独打包，改变符号或复制到源码目录仍改变编译键。测试键另含主键、测试源码与 JUnit 依赖。
* `ProjectCompilationCache` 将主类与 DEX、测试类与 DEX 分开发布。只向私有工作目录还原完整性校验通过的内容，按最近使用时间限制在 128 MiB、24 条内。每次运行隔离测试，任何失败、跳过或缺失都走原判定。两处缓存均位于 `codeCacheDir`，系统回收后可重建。
* 首批会话摘要仍及时生成，后续短对话按最多 4 轮或转义后的 2 KiB 触发。仅原生引擎的官方 Flash 工程模式在 4 KiB 上限处冻结已接受的历史检查点，每次刷新尾部事实和预算。在接近 480 KiB、精简或重打包时，优先保留工具回执和用户决定。不可变请求分段计长，提供商过滤后的实际字节仍独立执行 512 KiB 检查。
* `StudioRunner` 在已有的预算和用量保存点累计主对话、摘要、子任务和视觉四类请求。只对有效的 `input_tokens_details.cached_tokens` 与对应 `input_tokens` 求和，缺少报告时显示覆盖数。首段等待从发起请求到首次非空文本、推理或工具参数增量，仅完成的响应可计入。日志和模型上下文不携带这些计数。
* 主任务的入队序号随任务一起在存储锁内写盘：新提交和用户确认继续排到队尾，检查点与只读恢复保留原位置。前台服务在旧任务登记完成后按序取任务，不依赖系统对时或哈希表遍历顺序。没有序号的旧版待处理任务仍按原排队时间优先，同一毫秒无法追溯时按任务标识稳定排序。
* `StudioQueueRestore` 在 IO 线程准备历史顺序，保留当前进程拥有的记录并批量发布。运行中记录由 `StudioTaskStore.restore` 在写锁中比对持久快照，已接管、取消或更新的版本优先。审批和副作用检查点仍按原顺序落盘。

### 0.1.1 多工程与 Git 提交

1. `StudioQueue.submit` 在写入任务存储前冻结主次工程清单。附件与应用验收可以显式限定本轮主工程，保留下一轮的清单。排队和执行中的每个工程均由同一个队列占用，直接选择的目录和工作区中的同一文档共享写入标识。`StudioProjectWriters` 在短锁内检查占用、登记手动写入。执行器发布活动任务后，挂起等待已经开始的写入完成。SAF 访问在锁外执行。
2. `ProjectSession` 区分移除一条次工程关系、忘记工程、释放工作区。按文档身份解除关联后，按剩余引用和实际取得的读写位释放权限。每轮通过冻结的授权代际复核，目录名称和新授权都不能代替原授权。
3. `StudioCrossProjectRecovery` 根据主机补丁结果判断是否写入。只有空变更集、明确失败类型和未发生写入的标志同时满足，才允许清除失败补丁的待核对记录。未确认的写入由任务中心展示实际文件核对结果，不再提供直接续跑。每次重新执行先处理保存在任务上的问题或计划，重新分配请求 ID，再申请调用模型。
4. `StudioDevelopment` 为每个工程保存检查类型、输入指纹、未解决诊断和修复进度，`StudioRun.repairs` 是全任务共用计数。旧作业、旧尝试和其他工程的成功不能证明当前检查通过。单回合上限和任务总预算分别处理。
5. 单工程 `git_commit` 通过 `GitCommitPlan` 生成带仓库、HEAD、索引、文件和提交参数的审批范围。选择的暂存版或工作区版生成一次性批准。JGit 以 HEAD 为基础构造新提交树，独立维护要写回的索引，未选与受保护路径保留原暂存状态。审批后变化、部分写回和推送结果不明均需人工核对。多工程 Git 保持只读。

## 作品与交付

构建输入来自内置编译器的工程快照或实际交给 Gradle 构建器的归档。只纳入允许访问、可往返 UTF-8 且未检出凭据的文本，单文件最多 1 MiB，合计最多 12 MiB。明确交付的文本经 SAF 回读，SVG 在提交前检查 XML 根元素和命名空间。预览在禁用脚本、文件访问和网络的 WebView 中按图片加载。

`library/<版本 ID>/` 下的产物、源码和 `version.json` 先在同一私有目录内暂存，校验 SHA-256 后原子移动。版本按原 URI 分组，引用任务、会话和前一版。旧引用只迁移能解析且归属吻合的 APK，源码、测试和安装历史留空。APK 失效与删除归档分别处理。导出用系统文档选择器，可读时复核摘要。分享经 [FileProvider 临时只读 URI](https://developer.android.com/training/secure-file-sharing/share-file) 交付所选文件。就地恢复先核对冲突、保存当前备份，再通过变更日志写回。需要删除文件或快照不完整时不执行破坏性回退。

`plan_development` 提交目标、验收条件和计划，工具审批仍独立执行。构建、测试或界面失败时，将实际诊断作为不可信数据送回原会话。相同输入上的同一错误再次出现即暂停。安装工具只接受当前任务已归档的构建，系统确认后校验包名、签名和完整 APK 摘要。新构建清空前版的通过标记。目标窗口、焦点、唯一匹配、快照新鲜度和文字变化按步检查。Android 14 起，明确批准后可以 [takeScreenshotOfWindow](https://developer.android.com/reference/android/accessibilityservice/AccessibilityService#takeScreenshotOfWindow(int,%20java.util.concurrent.Executor,%20android.accessibilityservice.AccessibilityService.TakeScreenshotCallback)) 取本次窗口。视觉输入限已识别的模型和端点，外发再单独请求许可。没有图像能力时只记录节点与本地截图。用户手选截图仅用于展示。
