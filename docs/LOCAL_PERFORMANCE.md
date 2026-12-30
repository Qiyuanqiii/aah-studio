# 本地性能复测

0.1.2 Beta 的编译、请求、历史恢复及同模型对照见[本轮性能报告](STUDIO_PERFORMANCE_012.md)。以下为较早版本的离线探针结果。

本次只测本地 CPU、分配和读写。对照版本为 `f9569da`。所有样本离线生成，使用相同的源文本、输入顺序和权限。没有请求模型，也没有把 JVM 计时换算成手机帧率、模型速度或服务端缓存命中率。真实设备的存储、Android 运行时和文档提供程序都可能主导总耗时。

## 先复测一个小样本

[StudioLocalProbe.kt](benchmarks/StudioLocalProbe.kt) 是一份独立的主机 JUnit 4 探针，放在构建树外，不进入应用或日常测试。可将同一份文件分别复制进原版和修改版的临时检出目录，先按 [README](../README.md) 准备 JDK 17、SDK 36、ARM64 原生库与离线依赖。然后在两个检出目录分别运行：

```sh
# PROBE 是本次改动中 StudioLocalProbe.kt 的绝对路径。
cp "$PROBE" engine-lab/src/test/java/dev/aah/lab/StudioLocalProbe.kt
./gradlew --offline --max-workers=2 -PlabAbi=arm64-v8a \
  :engine-lab:testDebugUnitTest --tests dev.aah.lab.StudioLocalProbe --rerun
grep 'LOCAL ' engine-lab/build/test-results/testDebugUnitTest/TEST-dev.aah.lab.StudioLocalProbe.xml
```

`--rerun` 只要求这个测试任务重新执行。8 组输出覆盖目录与 ZIP 指纹、归档读写、变更记录、语法高亮、回复分块和 Git 历史。每组预热 7 次、计时 11 次，计时外核对结果。输出中位纳秒和当前执行线程的累计分配字节（不支持时为 `unknown`），不测峰值内存。请交替运行两个版本多次比较。Git 样本直接在测试临时目录写入固定对象和 HEAD，不执行暂存或提交命令，也不操作工作仓库。

小样本用于快速复现和发现回退。下列专项对照使用更大或更细的样本、独立类加载器或另行编译的同一组输入，按 AB/BA 交替运行。只在行为相同的前提下比较结果。主机采用 JDK 17；Android 入口另用 Robolectric API 35 和临时文件提供程序复核。

## 工程编辑器

`StudioCodeField` 用每 512 个 UTF-16 单元两个整数的索引定位逻辑行。超过 64 个视觉行时，先按基线二分定位可见区，再跳过软换行的延续行。无换行的文本不分配索引数组。高亮上限仍是 65,536 个 UTF-16 单元；沿用原有正则和配色，只复用当前文本的转换结果。

- 用固定种子 602021 生成 1,200 个滚动视口，核对画出的行号和位置。60,000 行样本（879,066 个 UTF-16 单元，72,004 个视觉行）读取行起点的次数从 **54,015,837 降至 27,887**；500 行样本从 465,530 降至 27,901；12 行样本两版均为 16,800 次。`StudioCodeFieldTest` 在 32,769 行滚到底部时还断言只读取 9 个可见行的行起点。
- 预热 10 批、交替测 8 对，60,000 行样本的光标行列和行数计算每次中位数从 513.4 降至 0.27 微秒。代价是首次建立行索引由 0.238 增至 0.359 ms，在文首改字由 0.259 增至 0.381 ms；文中改字由 0.500 降至 0.453 ms。前两项均多约 0.12 ms，换来后续移动和滚动不再重扫整篇。1 MiB 无换行样本首次计算由 0.333 降至 0.035 ms。
- Kotlin 和 XML 各改字 20 次。累计分配分别从 90.56 降到 9.22 MB、83.11 降到 9.13 MB。核对 7,350 个 Kotlin 样式区间及 7,200 个 XML 样式区间。另用 API 35 对比 9 种画面的实际像素，包括滚动时改宽度和字体、末尾空行、单逻辑行折行与暗色 SVG。

## 版本库和变更记录

用旧版保存、新旧版分别读回目录中的 192 个文件，共 761,132 字节。生成方式和期望指纹见探针，包括空文件、中文、补充平面字符和 CRLF。使用 JDK 17、640 MiB 固定堆、Serial GC 和 2 个可见处理器。每个 JVM 先预热 6 对，再交替执行 12 对；第二个 JVM 交换起测顺序，合计 24 对。每次对比完整源码、清单和独立 SHA-256。下表是两个版本各自的中位数。

| 操作 | 原版 → 修改版，ms | 原版 → 修改版，分配字节 |
| --- | ---: | ---: |
| 读取目录并计算清单指纹 | 24.50 → 22.91 | 17,043,200 → 9,570,080 |
| 校验并读回已归档源码 | 8.51 → 2.89 | 28,773,312 → 4,654,192 |
| 读取 24 份任务的已确认文件和变更 | 2.61 → 1.64 | 3,353,584 → 1,578,736 |
| 保存其中第 2–65 号文件，逐文件同步落盘 | 55.03 → 52.93 | 10,563,856 → 1,091,024 |

读回归档 24 对都更快。保存只有 14 对更快，时间差仍在同版对照的波动范围内，因此保存只报告分配改善。归档依旧逐文件执行 `sync`、关闭并重新打开校验；恢复时对不超过 1 MiB 的源码直接解码刚校验的同一批字节。旧大文件保留原流式校验路径。未改 SHA-256、文件名、大小限制或敏感内容过滤。

`StudioArchiveTest` 在新旧版本均通过。API 35 临时工作区还经过模板创建、快照、归档、重新打开、创建副本、恢复修改、撤销、并发冲突和 ZIP 读取。

同一批源码改用 ZIP 输入，另测 12 对：读取并计算指纹时线程分配从 16.52 降到 9.08 MB；中位用时 21.97 → 22.56 ms，仅 7 对更快，未观察到稳定的时间改善。

## 已完成任务的回复

完成后的回复首次显示时分块并生成样式。相同回复的普通重组由既有的 `remember` 复用，不逐 token 解析。六类样本（短纯文本、短混排、长叙述、列表和代码混排、CRLF 代码、单行）各预热 3 轮，交替 8 对。每轮轮换 6 段相近长度的文本；长样本每臂 160 次、短样本 10,000 次。另在 API 35 对比文字、样式、节点边界和整窗像素。

例如约 12,000 个 UTF-16 单元的混排回复，JVM 解析中位数由 409 降至 192 微秒，每条分配由 909,988 降至 190,217 字节。分块与样式在 12,149 个样本（种子 831617）上逐对象一致，覆盖混合换行、未闭合围栏、Unicode 和路径。API 35 的某轮 CRLF 代码样本解析反而从 487 增至 613 微秒，复测未稳定复现；整屏首次显示有正负波动。这里的改善限于解析和分配，不承诺每种回复的呈现时间都下降。

## 工程 Git 查看

`ProjectGitStatus` 只在单次请求内复用 8 KiB 复制缓冲并按目录建临时路径。测试工程含 1,800 个源文件、20 次提交和 3,422 个松散对象，预热 6 次后交替跑 8 对。下表为当前线程累计分配的中位数；逐对核对列目录、打开、读次数、字节数和工具文本 SHA-256。

| 操作 | 原版 → 修改版，MiB | 列目录 / 打开 / 读取 | 读取字节 |
| --- | ---: | ---: | ---: |
| 状态 | 42.96 → 15.54 | 339 / 5,234 / 10,488 | 564,268 |
| 历史 | 35.99 → 8.60 | 265 / 3,427 / 6,873 | 484,165 |

远端文档提供程序仍要执行同样次数的读操作。该优化不靠跳过对象、改变权限、缓存文件内容或取消校验。另用打包仓库测试流长度变化和取消，核对关闭输入与移除临时目录。

84 MB 打包仓库的历史查询首轮中位耗时为 48.38 → 51.88 ms，只有 1/8 更快。把预热延长至 15 次、调换起测顺序后，另测 12 对为 51.39 → 50.67 ms，8/12 更快，两次的 I/O 和结果哈希均相同。暂存区差异查询也有类似波动。这些操作只核对正确性，不据此推断普遍提速。

## 本地上下文摘录：先够用，再读尾部

任务归档、已保存的摘要和模型请求中超大的工具回执都调用同一个纯函数
`memoryExcerpt`。旧实现先过滤并复制整个字符串，再只保留固定的首尾。
候选实现遇到第 `limit + 1` 个可保留 UTF-16 单元时，已经能够断定需要截断；
跳过中间、从后往前收集尾部即可。若原始长度超限但过滤后仍放得下，不插入省略号。
控制字符规则、换行和制表符、75/25 分配、省略号、首尾不截断代理对的行为不变。
不改 512 KiB 请求上限、哪些历史块要淘汰、审批决定或外发请求格式。

**复现。** [探针](benchmarks/MemoryExcerptProbe.kt) 只引用生产函数和 JUnit 4，可独立运行。
示例为 Linux/macOS；`JUNIT` 指向 JUnit 4.13.2 JAR，`HAMCREST` 指向 hamcrest-core 1.3 JAR。
使用 Kotlin 2.3.21、OpenJDK 21。测量分配需要 JVM 支持线程分配计数器。

```sh
src=engine-lab/src/main/java/dev/aah/lab
test=engine-lab/src/test/java/dev/aah/lab
kotlinc "$src/StudioMemoryExcerpt.kt" "$test/MemoryExcerptTest.kt" docs/benchmarks/MemoryExcerptProbe.kt \
  -classpath "$JUNIT" -include-runtime -d /tmp/aah-excerpt-probe.jar
cp="/tmp/aah-excerpt-probe.jar:$JUNIT:$HAMCREST"
java -cp "$cp" org.junit.runner.JUnitCore dev.aah.lab.MemoryExcerptTest
for reverse in false true; do
  java -Daah.reverse="$reverse" -XX:ActiveProcessorCount=2 -Xms256m -Xmx256m -XX:+UseSerialGC \
    -cp "$cp" org.junit.runner.JUnitCore dev.aah.lab.MemoryExcerptProbe
done
```

相对于 `c7c9fed1`。每种输入使用 4 份合成样本、1024 单元的输出上限；
每个 JVM 预热 6 对、同进程交替测量 15 对，第二个 JVM 交换顺序。下表为 30 对中位数，
“大小”以 UTF-16 单元计，线程分配是单次调用的累计字节，不是设备内存峰值。

| 输入 | 原版 → 候选（微秒/调用） | 原版 → 候选（分配字节/调用） |
| --- | ---: | ---: |
| 96，无需过滤或截断 | 0.72 → 0.09 | 896 → 0 |
| 96，含控制字符 | 0.46 → 0.37 | 488 → 264 |
| 2,048，混合文本 | 16.7 → 7.9 | 23,928 → 6,784 |
| 65,536，普通源码 | 272 → 5.8 | 221,896 → 6,784 |
| 524,288，普通源码 | 2,090 → 5.9 | 1,712,888 → 6,784 |
| 524,288，中日韩字符、代理对、转义及控制字符 | 3,543 → 8.6 | 3,269,112 → 6,784 |
| 短可打印前缀 + 524,288 个控制字符 | 3,412 → 2,680 | 20,440 → 6,784 |
| 524,288，全控制字符 | 3,025 → 734 | 96 → 0 |

有大量不可打印字符时仍需扫描，不保证耗时与输入长度无关；最后两行都不是“只看两端”即可判定的常数时间。
普通超长文本在两端附近即可完成，额外空间从与原文大小有关变为受输出上限约束。
新旧算法的输出需逐字符一致；差分测试输入覆盖控制字符、合法或不完整的 UTF-16 代理对。
这是主机 JVM 摘录路径的测量，不是模型端缓存命中、整项耗时、真实手机功耗或推理质量。

### 实际请求组装对照

[AahExcerptReplayProbe.kt](benchmarks/AahExcerptReplayProbe.kt) 是额外的可选 JVM 探针，
与前面的局部函数计时分开。将同一份文件复制到基线与候选的两个临时检出目录，
使用已有 SDK 和离线 Gradle 依赖运行：

```sh
# PROBE 指向同一份 AahExcerptReplayProbe.kt
cp "$PROBE" engine-lab/src/test/java/dev/aah/lab/AahExcerptReplayProbe.kt
./gradlew --offline --max-workers=2 -PlabAbi=arm64-v8a \
  :engine-lab:testDebugUnitTest --tests dev.aah.lab.AahExcerptReplayProbe --rerun
grep 'AAH_REPLAY' engine-lab/build/test-results/testDebugUnitTest/TEST-dev.aah.lab.AahExcerptReplayProbe.xml
```

探针从真实 AAH 的 `accept`、`record`、`measuredRequest` 入口逐轮检查请求长度、
调用与回执配对、最新回执及固定用户决定。5 种负载各经过 3 种序列化路线：
Flash/Pro 对应的普通 Responses 组装、额外经过真实命名空间转换的 ChatGPT 请求。
普通 8 KiB、40 KiB、12/24/40/72/17/60 KiB 交替及首轮固定决定后每轮 45 KiB 的 4 种负载各 24 次请求；
单个超大混合回执 8 次。旧版和候选分别准备 312 个请求，15 组按照长度（4 字节大端）+ 完整 UTF-8
请求体计算 SHA-256；按组一致。无需连接服务、凭据或执行工具。这不模拟服务端的 tokenizer、缓存块或命中。

#### 离线配对计时

使用 [run_aah_excerpt_assembly.py](benchmarks/run_aah_excerpt_assembly.py) 在两个本地 Git 提交上
重现下表的工作负载与统计方法（数值随环境波动）。Linux/macOS，Python 3、JDK 21、Kotlin 2.3.21 发行版及本项目固定的
kotlinx-serialization-json-jvm 1.10.0、kotlinx-serialization-core-jvm 1.10.0 JAR。
先准备并校验这两个依赖与官方 Kotlin 发行版的本地文件；脚本不下载依赖、不使用网络、不修改检出目录。
浅克隆或部分克隆须先在脚本之外备齐两个 revision 的本地 commit、tree、blob 对象；
仅有 commit SHA 不保证部分克隆中的内容可用。每次 Git 读取均设置 GIT_NO_LAZY_FETCH=1、
GIT_ALLOW_PROTOCOL 为空；即使旧版 Git 忽略第一项，也禁止所有 Git 传输（包括 file://）。
缺少对象会明确报错，不自动从 promisor remote 拉取，也不会修改检出目录或 Git 对象库。
Git 子进程显式以目标检出目录为 cwd 与 -C；若该目录没有 .git，拒绝向父级寻找仓库。
清除所有继承的 GIT_* 变量后仅设置受控环境（不继承仓库/index/对象库选择、
配置、外部辅助程序或身份），禁用系统/全局 Git 配置及属性配置，
命令级覆盖本地 hooks、fsmonitor、凭据助手与提交/标签签名设置。
以下命令在候选版干净检出目录执行；
默认 HEAD 就是候选，可通过 --after 指定精确提交：

```sh
python3 docs/benchmarks/run_aah_excerpt_assembly.py \
  --before c7c9fed1ed946b6e70d1aa8c022d790ba28edd43 --after HEAD \
  --kotlin-home "$KOTLIN_HOME" --json "$JSON_JAR" --core "$CORE_JAR" \
  --out /tmp/aah-excerpt-assembly-pairs
```

其中 KOTLIN_HOME 指解压的 kotlinc 目录（含 bin/kotlinc），
JSON_JAR 与 CORE_JAR 是上述两个 JVM JAR 的本地路径；输出目录须不存在。
可用不同输出目录并加 --smoke 仅校验两进程各一对。
离线 Git 保护本身可单独运行回归（仅用临时合成 file:// 完整/部分克隆与两个隔离测试仓库；
验证缺失 blob 不被自动取回、协议兜底与允许本地取回的独立正控，
以及继承的仓库/index/对象库/配置变量不能重定向读写，本地 hooks、monitor、签名助手不执行；
对比无关合成仓库的 HEAD、状态、配置与全部文件摘要，不连接真实仓库）：

```sh
PYTHONDONTWRITEBYTECODE=1 python3 docs/benchmarks/test_aah_excerpt_offline_git.py -v
```

脚本从每个 Git revision 读取真实 Kotlin 请求组装文件以及支撑类型定义，分别编译，
以 [AahExcerptAssemblyEntry.kt](benchmarks/AahExcerptAssemblyEntry.kt) 作为共同入口，
以 [AahExcerptAssemblyProbe.kt](benchmarks/AahExcerptAssemblyProbe.kt) 的隔离类加载器运行。
相同输入和相同输出全文比对在计时窗口之外；验证保留回执、是否触发截断和 512 KiB 上限。
stdout 给出各样本 30 对中位数和较快次数；输出目录的 revisions.txt 记录提交、编译器/JVM 和
依赖摘要。pairs-1.tsv、pairs-2.tsv 的 FIXTURE 行含样本名、UTF-16 长度、
输入及输出 UTF-8 SHA-256，ENTRY 行含样本名、配对序号、AB/BA、基线与候选的 ns/次
及线程分配 B/次。脚本复核反向顺序、配对数、跨进程摘要一致后才输出统计。

另外在相同 JVM 环境中以两个隔离类加载器运行完整的 **AAH Kotlin** 单回执请求组装
（不是独立 Rust/Codex 引擎；每次新建 AahResponses，
调用 accept、record、measuredRequest、chatGptRequest；同样先核对输出相同，
每个 JVM 先预热 6 对，然后两个 JVM 分别交替测量 15 对，计时与线程分配取总共 30 对中位数）。
4,096 个 ASCII 的负控不触发压缩（每臂每批 24 次），两种超大结果触发压缩（每臂每批 6 次）；
混合样本为 76,000 次重复的 `中`、地球 emoji、NUL、NEL、换行和 T。

| 回执样本 | 本地请求组装（毫秒/次） | 每次累计线程分配（字节） | 候选较快的配对 |
| --- | ---: | ---: | ---: |
| 4,096 个 ASCII | 0.101 → 0.103 | 178,009 → 178,009 | 12/30 |
| 524,288 个 ASCII | 3.138 → 1.834 | 8,688,460 → 6,982,356 | 30/30 |
| 超大混合样本 | 10.259 → 7.158 | 30,826,364 → 27,702,820 | 29/30 |

此表包括真实原版/候选 Kotlin 请求组装及最终 ChatGPT 序列化，
并非手机的整任务端到端延时；短回执未观察到改善。测试机没有 Android SDK，
本轮用 Kotlin 2.3.21、项目同版 JSON 库编译这段生产代码及从同一基线提取的
无 Android 依赖的类型声明。完整 Android/Gradle 回归仍由 CI 执行。

用本节公开 runner 在干净检出目录对 c7c9fed1 与 54f85b8f 重新编译、运行两次 JVM，先通过 smoke，
再完整测量每样本 30 对。三个样本输出全文一致；每个进程同时核对输入及最终输出摘要。
复测中位数和较快配对数如下，初测表保留用于说明波动：

| 回执样本 | 本地请求组装（毫秒/次） | 每次累计线程分配（字节） | 候选较快的配对 |
| --- | ---: | ---: | ---: |
| 4,096 个 ASCII | 0.102 → 0.107 | 178,008 → 178,008 | 14/30 |
| 524,288 个 ASCII | 3.428 → 1.691 | 8,688,456 → 6,982,352 | 29/30 |
| 超大混合样本 | 9.496 → 7.001 | 30,826,280 → 27,702,736 | 27/30 |

本轮两份原始 TSV 的 SHA-256 分别为
8f2d406fea4d252efb7b82f1e5fb256b9a5abcb43fccee7cf97b5aa19bb265cb 和
f7fa1dfafb7627d4bb8892040c8dec6af1cc31366883fbb6960860d7cdac316a。
两轮结论一致：常规短回执没有稳定提速，大回执本地组装耗时及累计分配下降；
不外推模型缓存或完整任务耗时。
