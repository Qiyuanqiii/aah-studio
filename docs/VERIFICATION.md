# 编程助手实测

## 0.17.2 平板验收

- 0.17.1 在 REDMI K Pad（Android 17、arm64-v8a）上本机编译并安装了 Pocket Snake，10 项 JUnit 测试通过。界面验收使用真实模型启动游戏，按授权点击一次 `START`，并核验出现的结束提示。
- 0.17.2 在同一台平板用 ADB shell 身份运行 Shizuku 13.6.0。修复 HyperOS 上文件服务启动失败后，实机列目录、读、新建、写回及 SHA-256 校验均通过。另一个自有测试应用独立读回修改结果，文件 inode、所有者和权限保持一致。同名新建和过期写回请求被拒绝。
- Android 16 模拟器的标准 Shizuku UserService 路径通过回归。引擎 78 项单元测试通过。ARM64 APK 通过签名及 16 KiB 静态对齐检查。

[手机与平板界面](preview/workspace.png) · [平板交互录屏](preview/tablet-tabs.mp4)

## 早期验收记录

主机使用 Windows、JDK 17 和 Android SDK 36 构建调试 APK。平板报告 Android 17、API 37、arm64-v8a，型号为 25079RPDCC（REDMI K Pad）。所有编程任务均从新应用「AAH 编程助手」入口提交。独立的协议夹具另列。

| 验收 | 实际观察 |
| --- | --- |
| 单 APK 的云端修复 | 桌面打开主应用，运行折扣工程修复任务。相同包名与签名成功复用已保存的 Keystore 配置。DeepSeek 发出工具调用，第一次 JUnit 返回期望 275、实际 375。回读源码确认已把加法改成减法。第二次编译后 2/2 通过，Codex 回合为 `completed`，共 5 次真实模型请求。 |
| 新增多文件 Java 代码 | 从任务框要求新增 `Twice.twice(int)` 和两条测试。引擎列出工程并读取已有源码，随后写入 `src/main/java/lab/sample/Twice.java` 和 `src/test/java/lab/sample/TwiceTest.java`。实际源码包括乘二方法，以及对 21 和 −7 的断言。平板 ECJ 编译全部 4 个文件，D8 生成 DEX，隔离进程中的 JUnit 返回 4 项测试、0 项失败。Codex 完成，4 次真实模型请求。 |
| 应用内文件与手动复测 | 从「工程文件」列出 4 个源文件，打开 `Twice.java` 查看同一份磁盘源码。点「编译测试」后，本机再次编译全部 4 个文件，隔离进程报告 4 项测试全部通过。 |
| 读取设备状态 | DeepSeek 调用 `device_status`。原生工具返回 Xiaomi、25079RPDCC、Android 17 / SDK 37、当时电量 46% 及纵向；模型根据实际回执完成回复，2 次请求。 |
| 打开系统界面 | 提交打开显示设置的任务，App 展示确认。确认后系统 ActivityTaskManager 记录调用方为 `dev.aah`，显示小米系统的 `DisplaySettingsActivity`。任务报告移交成功，2 次请求。 |
| 平板回归与云端验收 | 最终单 APK 在 REDMI K Pad 上运行 `CodexProtocolDeviceTest` 和 `IsolatedJavaTest`，离线报告为 `OK (3 tests)`。协议测试端返回五个预编排的 Responses SSE 响应，Rust、回调、文件、编译与隔离测试均实际执行。另用已保存的真实 DeepSeek 配置运行 `LiveCodexLabTest`，在新的私有样例重现初始失败、修复及独立复测，8.067 秒，`OK (1 test)`。 |
| 隔离执行验证 | 在 Android 15 x86_64 AOSP 模拟器上，4 个 Java 文件和 2 个测试类使用 lambda、java.util 和 Hamcrest 编译运行成功。单独的应用内测试检查 `Process.isIsolated()`，核对 UID 与宿主不同，并确认隔离任务无法读取宿主可读的测试文件。 |

主应用工程的 Kotlin/Compose 源码由开发电脑构建。端侧 Java 运行使用 ECJ 4.6.1、D8 8.13.17 和 JUnit 4.13.2。首版中继以较短的上游读取时限做实验，真实模型已修好源码但最后一次响应超时，该次回合记录为失败。单包版本调整读取时限后，经桌面入口复测完成。

## 设备上编译 Kotlin 的独立实验

Android 15 的 x86_64 模拟器通过 ADB shell 启动 Android 版 OpenJDK 17 和 Kotlin/JVM 2.3.21，真实编译 `Invoice.kt`，生成 2,343 字节的 `InvoiceKt.class`。D8 将其与 Kotlin 标准库转换成 DEX，Android Runtime 执行后输出 `KOTLIN_ON_ANDROID_OK total=275`。

初次移入普通 APK 时，HotSpot 从被放到 APK 安装目录的 `libjvm.so` 出发找不到 `lib/modules`，报告 `Failed setting boot class path`。保留标准 JRE 相对路径后，同一模拟器上的普通应用也编译出 `InvoiceKt.class` 并运行得到 275。

## 主应用 0.3 的 Kotlin 与 16 KB 修复

在 REDMI K Pad 上覆盖安装 ARM64 调试 APK。应用内的 Kotlin 验收耗时 25.266 秒，在临时工程中编译 Kotlin 函数、另一份引用它的源码及 JUnit 测试。第一版运行 1 项用例通过，改成未声明函数后返回准确的文件名和符号，修正并增加用例后 2 项通过。编译与 JUnit 分别通过应用编译子进程和 Android 隔离服务执行。

平板通过桌面主界面提交添加 Kotlin 函数和两项 JUnit 的指令。DeepSeek 经 8 次请求完成回合，Codex 通过工具写入 `Kelvin.kt` 和 `KelvinTest.kt`。回读文件确认实现为 `celsius + 273`，用例分别断言 0 得 273 和 25 得 298。端侧实际编译 4 份 Java 和 2 份 Kotlin 源文件，D8 转换成功，隔离 JUnit 返回 `Tests run: 6, Failures: 0`。同一 APK 的 Java 与本地 Codex 协议回归通过 3 项测试。

同一台平板实际使用 4096 字节页。更新前 Android 显示兼容性对话框，包管理器记录 `pageSizeCompat=4`。升级至 0.3 后为 `0`。旧包的顶层启动器和内嵌 JRE 的 30 个 ELF 均未达到 16 KiB 要求。新包的 ARM64 顶层 5 个及内嵌 41 个 ELF、x86_64 顶层 5 个及内嵌 42 个 ELF 均通过程序头检查。两份 APK 均通过 Build Tools 36 的 `zipalign -c -P 16 4`。布局规则见 [Android 16 KB 页面大小指南](https://developer.android.com/guide/practices/page-sizes)。

另在全新 Android 16、API 36、x86_64 的 Google APIs 16 KB 模拟器安装对应 ABI 的同版本 APK。`getconf PAGE_SIZE` 实读 16384，SELinux 为 Enforcing，冷启动进入编程助手主界面，包管理器记录 `pageSizeCompat=0`。运行同一个 Kotlin 编译、诊断及恢复测试通过（19.648 秒），真实 Codex Rust 搭配本地模型协议夹具的回归也通过（2.2 秒）。本次使用的 16 KB 环境是模拟器，物理平板是 4 KB。

## 主应用 0.4 读取本地文件

在 REDMI K Pad 的下载目录创建一份 UTF-8 文本，写入随机验收码。通过「本地文件」打开小米系统文件选择器，选中文本并确认。向 DeepSeek 提交的任务只要求读取验收码。Codex 调用 `read_document`，工具回执显示成功读取第 1/1 页，模型经两次请求返回文件内的完整验收码。另在 JVM 上验证了 UTF-8/BOM、分页时的代理对、空文件、96 KiB 边界、二进制拒绝及本模式的工具名单。

随后将同一文件更新为 14,154 字节，仅在末尾写入新的随机验收码。使用最终 APK 重新选择该文件，执行记录显示依次读取第 1/2、2/2 页。模型经 3 次请求返回新的验收码，与原文件逐字一致。

## 主应用 0.5 按需读取大文件

在 REDMI K Pad 的「下载」目录放入一份 32 MiB（33,554,432 字节）的 UTF-8 日志，在开头、中间和末尾分别写入随机编号。通过系统选择器授权该文件，给模型的任务仅包含要查找的字段名。设备上的 Codex 调用了三次只读工具。本地搜索找到第 1366 页的中段记录，另两次调用读取第 1 页和文件末尾。DeepSeek 返回的三个值均与原始文件一致，任务完成时记录了 2 次模型请求。该测试验证了定点读取和关键词搜索。

## 0.6 从外部工程构建并运行 Compose 应用

计数器基线已用桌面 Gradle 的 `:app:assembleDebug :app:testDebugUnitTest` 验证。REDMI 平板的 Documents 目录只接收基线工程源码和 Gradle 配置，初始 `nextCount` 加 1。通过系统目录选择器授权后，真实 DeepSeek 会话读取并修改 `Counter.kt` 和 `CounterTest.kt`，保留已有测试，添加 `assertEquals(2, nextCount(0))`。端侧隔离 JUnit 返回 `Tests run: 2, Failures: 0`。工具回执确认产出包名 `dev.aah.sample.counter`，6,106,312 字节，回合共 5 次模型请求。

从 AAH 的安装按钮进入小米系统安装器。用户允许安装来源后，安装成功，冷启动目标应用并点按得到 `Count: 0 → Count: 2`。从应用私有目录取回的 APK 与平板已安装 base.apk 的 SHA-256 一致，独立 apksigner 验证 V2/V3 成功，zipalign 检查通过。

在 API 36、x86_64、16 KiB 页的模拟器上另行关闭网络，通过 AAH 工程编辑器手动完成相同的修改。系统授予的目录权限跨 AAH 升级仍然可用。离线运行 2 项 JUnit 均通过，生成 6,106,309 字节的 APK。系统安装器安装并打开后连续点按显示 `0 → 2 → 4`。这项离线验收使用手动源码修改，平板验收使用真实云端模型。

最终 ARM64 宿主在 REDMI 上另行运行本地 Codex 协议、Java 和 Kotlin 隔离测试，结果为 `OK (4 tests)`。主机 JVM 的项目配置、文件操作及文档读取测试共 15 项通过。

## 0.7 平板通过原生工具核验界面，并构建双模块 APK

在 REDMI K Pad（Android API 37）上，用户启用 AAH 的无障碍服务，并在小米跨应用启动提示中授权。第一次运行识别出当前生成的 APK 与已装 APK 字节不同，工具终止。用 AAH 安装当前产物后，真实模型先调用 `launch_target` 和 `observe_ui`，再调用一次 `click_ui`。最后的 `wait_ui_text` 回执为 `{"status":"VERIFIED","clicked":"Count: 0","observed":"Count: 2"}`。本回合 5 次模型请求。目标按钮由 AAH 的 Android 无障碍服务点击。

双模块样例向平板传入 Gradle 声明和源码。应用通过系统目录选择器获得授权。`:core` 依赖 Commons Codec 1.18.0，`:app` 依赖 `:core`。计数步长来自 `prepareCounterAssets` 在快照中复制的文件。平板直连 Maven Central 两个官方入口时遭遇连接重置，样例设置显式选择阿里云 Central 镜像后成功获取依赖。工具回执记录复制 1 个文件、运行 2 项 JUnit 且失败 0 项，生成 6,341,980 字节的调试 APK。独立检查确认 V3 签名有效、ZIP 对齐通过、APK 中有 assets/step.hex，DEX 含 CounterMath 与 Commons Codec Hex。桌面 Gradle 也能构建同一份项目并通过两项测试。

用户在平板上完成了小米系统安装器的身份验证。安装后的 base.apk 与本次 AAH 私有目录中的 APK 的 SHA-256 相同。新应用 `dev.aah.sample.modularcounter` 在 REDMI K Pad 上冷启动成功。在该工程点「测试应用界面」，真实模型经 5 次请求完成启动、观察、点击和回读，结果为 `Count: 0 → Count: 2`。

## 0.8 从父工作区制作 Pocket Snake

在 REDMI K Pad 上选择 Documents/AAH-Projects 父工作区，向真实云端模型描述贪吃蛇的玩法、触控按钮、计分、碰撞规则和测试要求。设备日志记录 create_project 新建 pocket_snake 子目录，包名为 com.aah.pocketsnake。通用模板只提供 Compose 入口及构建配置。模型在设备上编写了棋盘、方向键、控制按钮、配色、游戏规则和 JUnit 测试。源码见 [Pocket Snake](../samples/pocket-snake)。

首次创建工程后云端回合以 HTTP 502 结束。原目录及授权仍在，重新运行任务后，模型根据端侧 Kotlin 编译器诊断修改了棋盘尺寸函数和测试，并成功构建。原有 9 项测试通过。随后针对同一移动周期快速转向的情况，通过平板助手增加了回归测试并修复。最终端侧隔离 JUnit 为 10 项、0 失败。取回的实机 APK 为 6,139,080 字节，V3 签名及 zipalign 均通过。取回的相同源码也通过了桌面 Gradle 构建及全部 10 项测试。

通过 AAH 打开系统安装器，由用户在平板完成小米身份验证后，已安装 APK 的 SHA-256 与取回的产物一致。实机试玩确认开始后蛇移动，按上键后蛇头向上转，暂停后位置保持，恢复后撞墙进入 GAME OVER，重新开始回到 READY 且分数归零。试玩使用 ADB 模拟玩家点击。另在 1080 × 2340 的 Android 手机模拟器上，使用相同源码的桌面构建复验同一组交互。

## 0.9 工程遇到 502 后自动续作 · 2026-11-26

REDMI K Pad 已覆盖安装 0.9。测试在已授权的工作区里为每个用例新建临时工程。模型协议测试使用脚本指定响应，Rust 引擎、文件读写、构建、签名和 JUnit 在平板上实际执行。

| 源码写入后的模型故障 | 实际结果 |
| --- | --- |
| 一次 502 | 原回合重试后完成，源码只修改一次。 |
| 连续三次 502 后恢复 | 首回合的请求重试耗尽，同一线程上的第二个回合保有之前的编辑回执，构建通过 1 项 JUnit。APK 包名、签名证书和工程 DEX 类均通过检查。 |
| 持续 502 | 第二个回合重试耗尽后报告失败。共 6 次 502，源码保留，没有生成 APK。 |

使用设备已保存的 DeepSeek 配置另跑了一次真实模型验收。模型修改计数函数后，测试程序回读源码确认写入成功，再在生产中继的上游 HTTP 客户端连续注入三次 502。三次失败均计入任务预算。恢复后模型在原工程补写了独立测试文件，原有编辑只执行一次。平板运行两项 JUnit，全部通过，并验证了签名 APK。实机用时 45.76 秒。

## 0.10.0 原生工作区

ARM64 Release 的包名为 `dev.aah`，versionCode 为 10。已使用 0.9 的本机开发证书签名，V3 签名校验通过，应用未开启调试。最终 APK 的 ZIP 对齐、6 个原生 ELF 和随包 JRE 的 41 个 ELF 均通过 16 KB 检查。包内 OPPO Sans 4.0 和授权文本与官方原件逐字节一致。

在 API 36、16 KB 页的 x86_64 模拟器上运行同架构的 Debug 包，通过系统选择器授权 `Documents/StudioCounter`，在工程页点击「构建 APK」。应用在设备上编译 Compose 计数器，隔离 JUnit 运行 1 项测试，0 项失败，生成包名为 `dev.aah.sample.counter` 的 APK。

从工程页安装生成的计数器，系统安装器成功打开应用，连续点击两次得到 0、1、2。手机首页输入指令后可进入模型配置，取消后会话保留该指令。设置可打开 OPPO 原始授权。手机竖屏、平板竖屏和横屏均已截图。

同一模拟器上换装 0.10.0 原生 x86_64 Release，从工程页再次构建计数器。隔离 JUnit 通过 1 项测试，构建器完成签名校验，生成 6,106,309 字节的 APK。`run-as` 确认宿主应用未启用调试。

用交付的 ARM64 Release 覆盖安装后，在 x86_64 模拟器的 ARM 转译环境中冷启动，原工程、源码和构建产物仍可访问。在同一环境中重新构建时，清单合并器加载 JVM 报找不到 `libandroid-shmem.so`。曾在 REDMI K Pad 编译成功的 0.6 ARM64 包在该模拟器上也出现相同错误，检查时依赖文件已解压到 JRE 的 `lib` 目录。两版 ARM64 包的 JRE 归档摘要和 JVM 启动器一致。0.10.0 的 ARM64 实机构建仍待复测。

## 0.11.0 平板工作区

在 Android 16、16 KB 页的 x86_64 模拟器运行非调试 Release。通过系统目录选择器打开 `Pocket Snake` 的 12 份源码与构建文件，进入「构建」执行本机构建。JUnit 报告 10 项通过，生成 `com.aah.pocketsnake`，APK 大小为 6,139,077 字节。从系统安装器安装后启动游戏，点击 START 进入 HUNTING 状态。本次从工程页手动构建已有源码。

覆盖安装同版本界面更新后，工程授权、执行记录和 APK 保留。「会话」根据实际回执显示 10 项测试通过，源码按钮直接打开 `SnakeGame.kt` 和 `SnakeGameTest.kt`。「文件」列出已授权的 12 个文件。「构建」展示同一 APK 的安装和导出入口。

桌面 JVM 测试 37 项通过。ARM64 Release 使用原开发证书并通过签名、ZIP 与 ELF 的 16 KB 对齐检查。0.11.0 此轮未连接 ARM64 实机，也未发起付费模型请求。

## 0.12.0 工具审批

主机单元测试共 45 项通过。审批测试检查已注册工具在三个档位的决策、未知工具、危险控件标签、源码中的命令字符串，以及清空文件前后的内容。

在 Android 16、16 KB 页的 x86_64 模拟器运行 `CodexProtocolDeviceTest`，3 项通过。模型端由本地协议夹具驱动，设备上的 Codex Rust 进程、工具回调和文件使用真实实现。正向任务完成编译、修改和复测。另两项分别在审批回调拒绝 `patch_source` 与 `write_file`，工具后端调用次数为零，原文件字节保持一致，每项仅发起一次模型请求，未启动自动续作。

界面验收依次切换三个档位，冷启动确认完全权限设置已保存，然后恢复默认。使用仅指向回环地址的模型配置，在任务发出前点击「拒绝」，应用保留任务草稿并报告未获批准，Codex 进程没有启动。

## 0.13.0 导入 SQLite 与工程脚本

在 Android 16、16 KB 页的 x86_64 模拟器，自有样例和 AAH 运行在不同 UID。Android 拒绝 AAH 直接打开样例私有目录中的 SQLite 文件。随后样例在系统文件选择器中主动导出 20,480 字节的独立文件；AAH 通过自己的系统选择器取得此文件的读取权限。「查看数据表」读取了 inventory 的 3 条记录与 locations 的 1 条记录，实际第一条库存为 Copper wire、数量 7。读取前后源文件哈希一致。关闭预览后释放对应临时副本。短的非数据库文件返回格式错误。

在同一模拟器的隔离 JUnit 进程中通过固定命令验证系统 `/system/bin/sh` 可接收标准输入。交付的工程脚本工具使用 just-bash 和 AndroidX JavaScriptSandbox。使用一段自有输入验证了 Bash 循环、管道、虚拟文件读取、宿主私有文件隔离与无限循环限制。主机 JVM 测试 46 项通过。

在预览仍打开时替换安装包，确认遗留的 SQLite 临时副本在重新启动 AAH 后被清理。最终版 `ProjectShellDeviceTest` 的两项设备用例通过，另外核对了 `exit 23` 和取消后立即开始下一次执行。ARM64 安装包通过签名、ZIP 和 ELF 的 16 KB 对齐检查；本轮行为验证使用 x86_64 模拟器。

## 0.14.0 工程会话和界面验收

本轮使用 Android 16 x86_64、16 KiB 页模拟器。强制停止并重启 AAH 后，同一工程的下一条模型请求带有上一轮问答。任务停在读取后，新的 Codex 进程收到已经完成的读文件回执并接着执行。停在写入后，AAH 保留中断记录供核对；用户已取消的任务在冷启动后保持取消。模型由本地 HTTPS 服务返回预设响应，设备实际执行 Codex、文件操作和恢复逻辑。

验收目标为计数器最后显示 `Count: 4`。AAH 执行两次点击后在目标窗口读到 4，判定通过。另一次模型只点击一次就结束，计数器停在 2，AAH 判定失败。工程工具也通过 Android 系统目录授权读取了 Google 示例中的 README、Gradle Wrapper 配置和隐藏的 CI 工作流。主机 JVM 测试 55 项通过。

### Google 待办清单工程

从正式「构建 APK」入口选择带 Gradle Wrapper 的工程，AAH 将只读源码快照交给独立构建器。4 GiB 模拟器以普通应用 UID 运行 Gradle 8.11.1，使用交付的离线依赖包，5 分钟执行 67 个任务。5 项统计测试通过，其中一项验证 4 个任务完成 1 个时完成率为 25%。AAH 收到并保存该次构建的签名 APK，共 24,681,556 字节。同一模拟器的系统可见总内存为约 2.4 GiB 时，5 项测试能通过，Android 在合并 DEX 时因内存耗尽终止了 Gradle。

在同一工程给第 84 行加上重复的 `@Test` 后，通过 AAH 任务框发起构建。实际 Codex 进程调用 `build_apk`，Kotlin 编译器报告 `StatisticsUtilsTest.kt:84:5: error: this annotation is not repeatable.`。本地 HTTPS 模型服务在下一次请求中收到了该诊断，AAH 将任务标为失败。

在后续回合中，Codex 通过 AAH 删除重复注解并回读源码。开发电脑中断后，从新回合重建了同一份修好的工程。构建成功的 JUnit 结果、APK 包名和大小返回模型，模拟器成功覆盖安装新 APK。

## 重跑定向测试

按 README 准备对应 ABI 的原生程序与主 APK。可在桌面发起上述任务，也可运行定向测试。Kotlin 测试及 Codex 协议夹具均可离线运行。最后一项使用已保存的 DeepSeek 配置，创建新的临时样例，产生真实模型费用。

```powershell
.\gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest
.\gradlew.bat :engine-lab:testDebugUnitTest
adb -s <序列号> install -r app/build/outputs/apk/debug/app-debug.apk
adb -s <序列号> install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
python tools/verify_android_elf.py app/build/outputs/apk/debug/app-debug.apk
adb -s <序列号> shell am instrument -w -e class dev.aah.IsolatedKotlinTest dev.aah.test/androidx.test.runner.AndroidJUnitRunner
adb -s <序列号> shell am instrument -w -e class dev.aah.CodexProtocolDeviceTest,dev.aah.IsolatedJavaTest -e codexFixture true dev.aah.test/androidx.test.runner.AndroidJUnitRunner
adb -s <序列号> shell am instrument -w -e class dev.aah.LiveCodexLabTest -e liveCodex true dev.aah.test/androidx.test.runner.AndroidJUnitRunner
```

工程续作测试需先在 AAH 中选择一个可读写的工作区。第二条使用设备已保存的 DeepSeek 配置并产生真实模型调用。测试结束时清理本次创建的临时工程和 APK。

```powershell
adb -s <序列号> shell am instrument -w -e class dev.aah.ProjectRecoveryDeviceTest -e projectRecovery true dev.aah.test/androidx.test.runner.AndroidJUnitRunner
adb -s <序列号> shell am instrument -w -e class dev.aah.LiveProjectRecoveryTest -e aahLiveProjectRecovery true dev.aah.test/androidx.test.runner.AndroidJUnitRunner
```

工程上下文测试检查 README、Gradle Wrapper 文本和 CI 工作流的读取、列表与搜索。新增读取范围排除二进制文件及常用的本机凭据路径，例如 `.env`、`local.properties` 和 CI 目录内的 `credentials.yml`。设备用例使用 `android/architecture-samples` 的 `ee66e1526b84c026615df032c705842b7d2a521f` 提交。将完整副本（含 `.github`）放在 AAH 已授权工作区的 `aah-field-ee66e152-context` 子目录，安装上面的主 APK 和测试 APK。设备用例读取文件，无需模型配置。

```powershell
.\gradlew.bat :engine-lab:testDebugUnitTest --tests dev.aah.lab.ProjectRepositoryContextTest
adb -s <序列号> shell am instrument -w -e class 'dev.aah.UpstreamAndroidProjectFieldTest#readsRepositoryContextThroughProjectTools' -e fieldProject aah-field-ee66e152-context dev.aah.test/androidx.test.runner.AndroidJUnitRunner
```
