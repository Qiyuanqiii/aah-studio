# 双引擎平板验收

跨版本测量使用[同一测试端](ENGINE_BENCHMARK.md)记录应用版本、实际输入与缓存 token、首段等待和请求覆盖。先确认当前版本允许原位升级，在基线和候选阶段分别保留日志。如设备已升级，不卸载、不清除数据、不强制降级。真实云端缓存可能受先后顺序影响，需保留预热和失败样本。

沿用[配对协议](ENGINE_BENCHMARK.md)与[双引擎契约](AAH_ENGINE_SPEC.md)。本轮只使用机主已保存的模型配置、专用合成工程与获准的设备操作。保留现有模型、目录授权、历史数据和审批策略。仅同签名原位升级。测试报告不保存凭据、真实工程路径、个人内容或模型原文。

| 阶段 | 操作 | 通过条件 |
| --- | --- | --- |
| P0 | 核对 ABI、系统、页大小、安装包签名和摘要，离线读取设置的非敏感状态 | 机内可读取指定模型。用一对只读任务确认两个引擎分别收到真实响应，核对用量后再扩大测试 |
| P1 | 同设备、同配置、相同指令和初始文件，按顺序交替读文件、Java、Kotlin、APK | 每项各预热一次并各做四次。记录失败，回读文件、测试和签名，单列缺失的用量。无可用授权目录时先完成独立三项 |
| P2 | 各自从干净工程出发，连续修改多文件、复测和迭代。对同一组错误做独立判定 | 固定验收输入，保留原断言，验收实际产物。失败计入总样本。普通任务与故障注入分开 |
| P3 | 受控中断、审批拒绝与恢复，真实设备交互检查 | 成功编辑不重复。拒绝或无法确认时停止，不能误报。仅对本轮测试应用进行系统确认和验收 |

记录设备和模型环境、每轮耗时、模型请求、用量、工具与重试，区分固定响应、真实云端和带故障注入的云端。模型用量不足以推算账户实付金额。资源采样须给出统计范围。平板运行与模拟器的结果分开。若系统交互、跨天或权限未满足，逐项标注。

## 2026-12-14 验收进度

| 阶段 | 结果 | 证据与边界 |
| --- | --- | --- |
| P0 | 通过 | Android 17 ARM64 平板，4 KiB 页。同签名原位升级并核对摘要。机内配置检查前后一致，一对只读云端试跑通过 |
| P1 | 通过 | 两路各 16/16，16 对任务输入摘要一致。另跑 16 对固定回放。详见[计时和用量](ENGINE_BENCHMARK.md) |
| P2 | 部分通过 | 三组相同输入和一组各自续作。两路各 4 份 APK 通过固定单测，均有一项未满足严格终态。保留全部失败和 3 次独立离线重建 |
| P3 | 分环境验证 | 502 注入恢复、拒绝、预算和后台回归在平板完成。新装被小米系统取消，未自动重试。用 Android 16 模拟器安装平板产物，另由 AAH 实际安装并验收两份小票。未跨自然日 |

测试日志、摘要、源码和 APK 见[本地交付目录](../output/AAH-Tablet-20261214/REPORT.md)。记录中用 `KOTLIN` 表示 AAH，用 `CODEX` 表示 Codex。授权范围外的操作直接拒绝，测试方从快照新开回合时仍沿用原权限和原测试。第二版预算从每个引擎自己的第一版开始，无法按相同输入做性能推断。

## 复测

准备与平板上 AAH 同签名的调试包和测试包。构建环境见 [README](../README.md#在电脑上构建编程助手)。指定一台平板。先确认没有正在执行的用户任务，仪器测试会重启被测进程。只安装同签名包，签名不匹配时保留原安装和数据。不要清数据。使用测试包前应审核源码，尤其是会使用机内模型凭据和目录授权的命令。

主机默认最多等待单次插桩 4 小时；大型多轮验收可用 `--timeout-seconds` 调整。此时限从插桩开始计算（不含前置的设备查询），也限制进行中的采样与前台启动命令。即使启动脚本已退出，只要插桩输出管道尚未关闭，仍受同一时限约束。超时关闭主机的读取端，只终止仍在运行的直属 ADB 客户端，不终止其派生进程，保留已写入的日志与资源样本，不会强停应用或重新发起模型请求。请先核实设备上的任务是否仍在执行，再开始下一次测试。

```powershell
$serial = Read-Host 'ADB serial'
$dir = 'output/arm-' + (Get-Date -Format 'yyyyMMdd-HHmmss')
$common = @('--serial', $serial)
$cases = 'read,java,kotlin,apk'
.\gradlew.bat -PlabAbi=arm64-v8a :engine-lab:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest
adb -s $serial install -r -t app/build/outputs/apk/debug/app-debug.apk
adb -s $serial install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
python tools/run_tablet_benchmark.py @common --source preflight --output "$dir/preflight.txt"
python tools/run_tablet_benchmark.py @common --source fixture --pairs 4 --cases $cases --allow-project-fixture --output "$dir/replay.txt"
```

- P0 在应用内检查已保存的配置。只输出是否为官方服务、是否为默认 Flash、高思考强度、输出上限和持久目录授权状态。默认模型 ID 为 `deepseek-flash`。云端测试校验 HTTPS、主机、端口、模型、强度及上限。测试代码不重写模型、引擎偏好和工作区。
- 固定回放会实际运行两种引擎、读写合成文件、使用设备编译器并签名。云端命令会产生真实账户用量。没有工程目录授权时只跑 `read,java,kotlin`，去掉 `--allow-project-fixture`。
- Android 插桩进程启动后由主机打开 AAH，并等待前台回执。单轮计时由设备单调时钟产生。主机约每 0.7 秒读取同 UID 进程的 RSS 和数量，按设备开机时长对齐。RSS 会重复计算共享页，也可能错过瞬时峰值。宿主进程 CPU 时间不包含子进程。USB 供电下不推算续航。

### 云端与故障注入

```powershell
python tools/run_tablet_benchmark.py @common --source deepseek --pairs 4 --cases $cases --allow-project-fixture --output "$dir/flash.txt"
python tools/compare_engines.py "$dir/flash.txt" --cases $cases --pairs 4 --warmup
foreach ($engine in 'KOTLIN','CODEX') {
    $name = $engine.ToLowerInvariant()
    python tools/run_tablet_benchmark.py @common --source deepseek --project recovery --engine $engine --allow-project-fixture --output "$dir/lab14-recovery-$name.txt"
}
```

`recovery` 在首个确认成功的编辑后注入三次 502，记录实际转发请求与注入的响应。检查同一工程只修改一次、只续作一次，且通过测试并签名。它不模拟真实断网，不计入正常配对。

### 多文件任务与续作

| 场景 | 起点 | 固定验收 |
| --- | --- | --- |
| `receipt` | 损坏的中文小票应用 | 首次工具必须是失败的构建。修正类型、资源、空列表和折扣，4 项测试，启动后从 0 连加两次至 550 |
| `ledger` | 空白 Compose 工程 | 5 项测试覆盖分、月份、检索、CSV 转义。另用实际输入验证记账、重启、深色模式和导出 |
| `history` | 仓库中固定内容的 `samples/compose-counter` | 只更换包名，先验证原始样本，再加 3 条断言，共 4 项。实际点击、收藏、搜索及重启 |
| `budget` | 同一引擎通过的记账版本 | 检查上一版摘要，版本号由 1 改为 2，增加 2 项测试至 7 项。覆盖升级保留记录，收入不能抵消支出，超支后重启检查 |

测试入口为 [TabletProjectDeviceTest](../app/src/androidTest/java/dev/aah/TabletProjectDeviceTest.kt)，固定题目和测试见 [TabletScenarios](../app/src/androidTest/java/dev/aah/TabletScenarios.kt)。目录仅在已授权的工作区下创建临时工程。模型只能写入各题列出的 Kotlin 实现文件。外部验收脚本负责安装，不能用模型自述判定成功。

每个云端回合默认最多 12 次模型请求、5 次构建、3 次宿主修复提示。`--standard-project-budget` 改用生产 `TaskMode.PROJECT.modelRequests` 的限制（本轮为 24），不改变工具权限。请保留失败回合，另用新标签续作。`--source seed` 在没有同场景父记录时只准备和核对起点，在有同场景父记录时离线编译快照且不改源码。`--parent` 必须是同一台平板和引擎的测试记录。`budget` 的首次父记录必须是通过的 `ledger`。相同场景续作先核验全部源码的 SHA-256。

```powershell
$id = "lab14-" + (Get-Date -Format 'MMddHHmmss') + "-ledger-kotlin"
$task = @('--engine','KOTLIN','--project','ledger','--allow-project-fixture')
python tools/run_tablet_benchmark.py @common @task --source deepseek --output "$dir/$id.txt"
python tools/collect_tablet_project.py @common --log "$dir/$id.txt" --output "$dir/projects"
python tools/run_tablet_benchmark.py @common @task --source seed --parent $id --output "$dir/$id-check.txt"
```

每次使用唯一日志名，`lab14-` 后用 1 至 48 个小写字母、数字或短横线。用 `CODEX` 重复相同任务，保留实际初始哈希并交替执行顺序。`collect_tablet_project.py` 仅适用于可调试包，只读对应标签下的测试输入、最终源码、回执和已签名产物，先核对回执和摘要，再将快照与本次原始日志（`run.txt`）一并发布到新目录。读取或写入失败可以用同一标签重新导出，不会重跑模型。即使回合未通过也可导出已有记录。回合快照保留在应用私有的 `files/tablet-acceptance`，不加入用户作品库。测试接收器和这些入口都只存在于 androidTest。

导出不会覆盖同名路径，即使其他进程在发布瞬间创建了空目录。Windows 使用不替换目标的系统重命名；Linux 需要 libc、内核及输出文件系统支持 `renameat2(RENAME_NOREPLACE)`，macOS 需要支持 `renamex_np(RENAME_EXCL)`。无法原子发布时会报错，不回退到可能覆盖文件的操作；可换到支持的本地文件系统，再用原日志导出。

### 多组首轮复验

按[冻结的首轮方案](AAH_PROJECT_TURN_SPEC.md)运行。每题每次单独启动，不传 `--parent` 或 `--standard-project-budget`。同一次实验使用相同的新前缀，例如 `fp14`。标签结构为 `lab14-前缀-r组号-题目-引擎`。第一组依次为 receipt-kotlin、receipt-codex、ledger-codex、ledger-kotlin、history-kotlin、history-codex。第二组逐对交换引擎顺序，第三组恢复原顺序。

首个样本可沿用上文的 `$common` 和 `$dir`。真实请求会使用平板的模型账户。若插桩返回失败，先确认有完整的 `aahProjectResult`，也要导出该回合并保留失败状态。缺失回执、设备断连或服务拒绝时先检查原因，不要自动覆盖或重发。

```powershell
$id = 'lab14-fp14-r1-receipt-kotlin'
python tools/run_tablet_benchmark.py @common --source deepseek --engine KOTLIN --project receipt --allow-project-fixture --output "$dir/$id.txt"
python tools/collect_tablet_project.py @common --log "$dir/$id.txt" --output "$dir/projects"
```

完成一整组时可用 `--rounds 1`，三组到齐后用以下命令离线校验。工具按预定的全部槽位检查时间先后、输入、工具事件、允许变更、测试与签名回执、APK 摘要和终态。签名真实性与 ELF 另用 Android 工具复核。退出码 0 表示全部通过，1 表示有真实任务失败并保留统计，2 表示记录缺失或矛盾。独立复核归档时用 `--scenarios` 指向归档的 TabletScenarios.kt。

```powershell
python -B tools/compare_project_turns.py --projects "$dir/projects" --prefix fp14 --rounds 3
python -B -m unittest discover -s tools -p test_compare_project_turns.py
```

第二个调试包另用新目录和前缀 fpui，仅做与第一组顺序相同的三对。先验证每一份生成物的签名、包名、版本、权限与字节摘要。应用交互在只读模拟器进行，记录安装前状态、启动、操作对象、控件范围、实时系统栏、点击结果与重启后的可见内容。比较 240 和 440 dpi 时每次确认系统栏已稳定。工程回合得分独立于窗口交互。不能读取应用私有 CSV 时，只报告界面所显示的路径。

两个目录各用对应版本的源码验证。完整交付目录中的复核脚本不联网，无需 ADB 或机主密钥。

```powershell
python -B tools/compare_project_turns.py --projects "$dir/ui/projects" --prefix fpui --rounds 1 --scenarios "$dir/ui/source/TabletScenarios.kt"
python -I "$dir/verify.py"
```
