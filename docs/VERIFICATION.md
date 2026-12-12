# 编程助手实测

## AAH Studio 动效回归 · 2026-12-12

[手机原速对照](../output/AAH-Motion-20261212/AAH-motion-compare.mp4) · [平板深色侧栏](../output/AAH-Motion-20261212/03-tablet-dark.mp4) · [分轮帧耗时、原片与调试包](../output/AAH-Motion-20261212/REPORT.md)

- 在同一台 Android 16、API 36、16 KiB 页的 x86_64 模拟器上，使用上次交付包和本次动效包依次回放 19 个操作。手机验证了资源面板下拉关闭、任务分类连续切换、详情返回时列表位置不变、作品历史版本选择及关闭系统动画。修复了空列表遮挡无障碍提示的问题。深色平板布局检查侧栏开关和工作台切换，宽屏检查任务、作品双栏。
- 录屏并显示触点时，系统标记的慢帧从 35/559（6.26%）变为 43/459（9.37%）。不录屏和不显示触点时，两版分别预热后各测三轮，旧版 106/503（21.07%），新版 105/1400（7.50%）。三轮 P95 帧耗时的中位数从 48 毫秒降到 34 毫秒。新版绘制了更多过渡帧，慢帧总数只减少 1 帧，录屏时的慢帧占比反而升高。
- 动效包沿用 0.17.2（19），以[文件摘要](../output/AAH-Motion-20261212/SHA256SUMS.txt)区分。3 组相关主机单测共 9 项通过。双 ABI 调试包通过 v2 签名、16 KiB ZIP 与 ELF 检查。未连接 ARM64 实机，以下三阶段记录对应此前构建。

## AAH Studio 三阶段验收 · 2026-12-12

三条主要流程已在 Android 16、API 36、16 KiB 页的 x86_64 模拟器上跑通。测试使用实际应用、Codex Rust 进程、SAF 工程、端侧 Kotlin / Compose 编译器、隔离 JUnit、系统安装器和独立 Gradle 构建器。模型响应由隔离的本地 Responses 服务按测试脚本生成。脚本能重放指定的错误、工具调用和修复，模型独立理解需求、定位故障和编写修复的质量仍需真实云端验收。

- 起点为 `main` 的 `0f7248d` 加工作区中已有的修改和未跟踪实现。调试包沿用 0.17.2（19），请用下表中的摘要识别本轮构建。没有推送或发布。
- 仅发现 `emulator-5554`。没有连接 ARM64 平板。模拟器现有端点为本地测试服务，未发现可用于本次验收的已授权 DeepSeek 云端配置。未发起真实模型请求，未外发截图。
- 本轮测试工程为 `AAH_Product_T`、`AAH_Product_T-copy`、`AAHStudioScore` 和 `AAH_Product_Gradle`。安装、无障碍、通知与工具批准由测试端在获授权的模拟器上通过实际界面操作。初期调试一次 TLS 失败后，改用独立临时信任配置。后续 HTTPS 服务启用持久连接，减少了测试服务断开后的重连。请求统计保留这些重试。
- 除特别标明，耗时取任务落盘的累计毫秒值，忽略未执行的排队时间。早期包计入实际等待弹窗的时间。后续改为扣除等待审批状态的时长。超时、取消与强停的时长可能只到最后一次保存。请求数只统计通过 AAH 的模型请求，不代表付费调用或推理用量。

### T · 长任务管理

| 场景 | 实测结果 | 证据 |
| --- | --- | --- |
| T-01 | 在计数器副本中排队构建，切到桌面、关闭再点亮屏幕、切换横竖屏，三个手动任务各执行一次，耗时 18.060、13.322、13.059 秒。通知返回原任务，点击通知暂停后可以继续。 | [队列](../output/AAH-Studio-20261212/screenshots/tablet-task-queue.png) · [通知](../output/AAH-Studio-20261212/screenshots/t-notification.png) · [返回](../output/AAH-Studio-20261212/screenshots/t-open.png) |
| T-02 | 通知未授予时仍可应用内处理。QueueJade 在写入审批时离开，超过 90 秒仍无目标文件。重新批准后只写入一次 118 字节。RefuseFlow 被拒后取消且无写入。旧任务 ID 和旧尝试号通过单测验证无法控制新执行。 | [重新确认](../output/AAH-Studio-20261212/screenshots/t-reconfirm.png) · [审批](../output/AAH-Studio-20261212/screenshots/t-approval.png) |
| T-03 | QueueJade 写入后，本地服务断开，中继报告 502，进入网络等待。修正服务后同一任务回读完成，共 3 次执行、12 次请求、26.984 秒。另测取消排队和执行中的任务，冷启动后仍为取消。PauseFlow 暂停并继续，在写入后强停主应用，重开后手动核对并回读，文件修改时间和 118 字节长度不变。丢失写入回执时的三种摘要判断另有单测。 | [等待网络](../output/AAH-Studio-20261212/screenshots/t-network.png) · [中断](../output/AAH-Studio-20261212/screenshots/t-interrupted.png) · [暂停](../output/AAH-Studio-20261212/screenshots/t-paused.png) |
| T-03 独立作业 | 在伴随应用确认一次 `:studioPauseCheck`，然后强停 AAH。构建器仍在运行。冷启动后读回原作业 `0ab10f43-78a7-43a1-90a7-b6acc97dec27`，取得 1177 字节日志，退出码 0。共 2 次执行、5 次请求、42.082 秒。 | [作业记录](../output/AAH-Studio-20261212/gradle-recovery.json) |
| T-04 | 将模型请求预算调到 1，写入后停止，明确增额后同一任务读回完成，累计 3 次请求。新任务默认预算恢复到 48。真实撤销测试目录授权时，暂停任务拒绝继续，归档仍可查看。通过 SAF 重新授予原目录后，复用已构建 APK，三次执行只编译一次。 | [预算](../output/AAH-Studio-20261212/screenshots/t-budget.png) · [撤权](../output/AAH-Studio-20261212/screenshots/t-revoked.png) · [恢复](../output/AAH-Studio-20261212/permission-test.json) |
| T-04 系统限制 | 按 [Android 前台服务超时测试方法](https://developer.android.com/develop/background-work/services/fgs/timeout)在测试模拟器暂设 3500 ms。系统触发 dataSync 超时，AAH 停止服务，保留原因和手动入口。恢复系统默认 21600000 ms 后，重启任务并在手机和平板尺寸间切换，累计 19.026 秒，JUnit 1 项通过。 | [停止](../output/AAH-Studio-20261212/system-timeout.json) · [恢复](../output/AAH-Studio-20261212/system-timeout-recovery.json) · [竖屏](../output/AAH-Studio-20261212/screenshots/phone-resume.png) |


### L · 作品库

| 场景 | 实测结果 | 证据 |
| --- | --- | --- |
| L-01 升级 | 在隔离数据目录内，用实际签名的 APK 连续执行两次旧引用迁移，只得到一版，未生成过去的源码、测试或安装记录。切换测试工程会清除旧版应用的当前 APK 关联。结束后通过 SAF 选回原工程，核对包名后在模拟器恢复原有两个引用字段。冷启动后原文件与归档 SHA-256 相同，来源未知，测试和界面证据为空。 | [设备用例](../output/AAH-Studio-20261212/instrumentation.txt) |
| L-01 连续构建 | 从 `AAH_Product_T` 先建 +1 版，再改成 +2，每次通过 1 项 JUnit。两个 APK 同为 6,106,384 字节，摘要不同。第三次故意写成 −1，1 项测试失败。耗时依次为 18.223、13.156、12.335 秒。切换工程、强停重开后仍能取出原版，失败任务未替换上一成功版。 | [版本列表](../output/AAH-Studio-20261212/screenshots/l-versions.png) · [重新授权](../output/AAH-Studio-20261212/screenshots/l-reauthorize.png) |
| L-02 恢复与清理 | 外部修改 `Counter.kt` 后就地恢复被阻止，原文件保留。测试端还原 +2 基线后，再从作品库确认恢复 +1，生成保护副本。将 +2 版本另存为 `AAH_Product_T-copy` 并回读。只删除该副本的 383 字节 SVG 归档，原文件摘要不变，另两版 APK 仍在。单测另覆盖不匹配的摘要导致归档失败、敏感内容过滤和存档损坏。 | [冲突](../output/AAH-Studio-20261212/screenshots/l-conflict.png) · [真实行差异](../output/AAH-Studio-20261212/screenshots/l-diff.png) · [移除范围](../output/AAH-Studio-20261212/screenshots/l-delete-confirm.png) |
| L-03 导出分享 | 经系统文件选择器导出第一版到 `Documents/AAH_Product_Exports/dev.aah.sample.counter-debug.apk`，回读摘要等于第一版。分享打开 Android 系统选择器，停在选接收方之前。 | [作品库](../output/AAH-Studio-20261212/screenshots/tablet-library-final.png) |
| L-03 同名 SVG | 两次写入、回读、交付 `Orbit.svg`，耗时 6.541、6.445 秒，各 7 次请求。先紫后红，选旧版可看原图。加入 XML 校验后在测试副本重跑长标题任务，1.858 秒、4 次请求。均无 APK 构建、安装或 GUI 验收。 | [旧版](../output/AAH-Studio-20261212/screenshots/l-svg-old.png) · [新版](../output/AAH-Studio-20261212/screenshots/l-svg-new.png) · [手机预览](../output/AAH-Studio-20261212/screenshots/phone-svg.png) |

[测试工程的 13 条版本记录](../output/AAH-Studio-20261212/versions.json)包含恢复前的源码备份和 12 份交付文件的元数据。已从模拟器逐一回读全部交付文件，核对大小与 SHA-256。两张计分器窗口截图的摘要也与对应的验收记录一致。以下两个计数器 APK 大小相同，导出时以摘要区分。

| 交付文件 | 第一版 | 第二版 |
| --- | --- | --- |
| 计数器 APK | `357d1975e64189543ba7fd2a6de0a5dc0c4027cf482996d5de0c082365d49ef4` | `b511bb8e597a07ffb269b56cd2bba0b2cf4ca83a011b8f703a0d6d066c163450` |
| Orbit.svg | `2114ef7be3fd147cf621880107b0a6729aa879d0d4be8944d4d754ed71cad50c` | `df58e023724a3eab2ef7aa5852f28d3dfabb021d4b336666e73e7b7567e1ee87` |

### A · 自主开发闭环

| 场景 | 实测结果 | 证据 |
| --- | --- | --- |
| A-01 断言失败 | FailureFlow 让减 1 的实现触发真实 JUnit 失败，再让测试服务结束回合。AAH 将失败信息交回原线程，按脚本读取、改成加 1 并回读，重新编译，1 项测试通过，生成 APK。56.573 秒、14 次请求、1 轮修复。 | [任务数据](../output/AAH-Studio-20261212/emulator-tasks.json) |
| A-01 编译失败 | CompileFailureFlow 两次遇到相同输入的 `missingCounter` 未解析错误，16.071 秒时停止。手动继续后修改故障行，复测 1 项通过。两次执行累计 30.118 秒、9 次请求、2 轮修复。 | [相同错误暂停](../output/AAH-Studio-20261212/screenshots/a-repeated.png) |
| A-01 离线依赖 | 在独立 Gradle 测试工程要求缓存中不存在的 `dev.aah.test:offline-missing:1.0.0`。34.755 秒、1 次请求、0 次修复，保留原始依赖诊断并等待处理。测试端随后取消了这项任务。 | [应用提示](../output/AAH-Studio-20261212/screenshots/a-dependency.png) · [诊断](../output/AAH-Studio-20261212/missing-dependency.json) |
| A-02 新建与安装 | 在工作区中新建空子目录 `AAHStudioScore`。ScoreFlow 写代码、构建，2 项 JUnit 通过，APK 6,110,405 字节。系统安装器首次取消，任务停住并保留包。继续后经系统确认，核对包名、签名与 SHA-256。无障碍关闭时不能继续点击，经系统界面启用并重新批准后，读到 0 → 1 → 0。共 3 次执行、91.950 秒、27 次请求。 | [取消安装](../output/AAH-Studio-20261212/screenshots/a-install-refused.png) · [安装确认](../output/AAH-Studio-20261212/screenshots/a-install.png) · [批准验收](../output/AAH-Studio-20261212/screenshots/a-verify-approval.png) · [目标窗口](../output/AAH-Studio-20261212/screenshots/a-score-v1.jpg) |
| A-02 旧包与错窗 | 拒绝运行与设备当前版本不一致的旧包。WindowScoreNext 在等待刻意设置的错误初始文字时切至桌面，检查停止，未点击桌面。修正断言后手动继续，依次执行 Add、Zero、Add、Minus，各步回读 1、0、1、0。两次执行累计 31.551 秒、7 次请求。独立读回安装包摘要与回执相同。 | [旧版拦截](../output/AAH-Studio-20261212/screenshots/l-old-rejected.png) · [错窗停止](../output/AAH-Studio-20261212/screenshots/a-window-stopped.png) · [逐步回执](../output/AAH-Studio-20261212/score-receipt.json) |
| A-03 续改与修复 | 同日结束进程再打开原会话，新任务增加减分和非负约束。故意把 Minus 接到加法。4 项逻辑测试均通过，实际点击却从 1 变成 2。首次观察受 UIAutomator 抓取干扰，停止抓取再试，仍读到错误分数。AAH 触发续作，脚本修正按钮绑定并重建，4 项测试再通过。经系统确认更新安装，再读到 0 → 1 → 0 → 1 → 0。另在 0 时手动减分，仍为 0。ScoreNext 共 2 次执行、128.589 秒、22 次请求、1 轮修复。纯 SVG 见 L-03。 | [错误分数](../output/AAH-Studio-20261212/screenshots/a-bad-minus.png) · [修复](../output/AAH-Studio-20261212/screenshots/a-ui-repair.png) · [复验](../output/AAH-Studio-20261212/screenshots/a-score-v2.jpg) · [零下限](../output/AAH-Studio-20261212/screenshots/a-floor.png) |

`dev.aah.studio.score` 首次验收的 APK 摘要为 `3a741999c80283dadf140b54bc9c899aadcac72b3d83f16d2fa82517db743574`，修复减分后为 `5079bbf88b26dcc3d602edd8b51cee77dd5ae90dbace0e21a74a27963c287112`。后续错窗复验重新构建，独立记录于 [score-receipt.json](../output/AAH-Studio-20261212/score-receipt.json)。本地截图是 Android 目标窗口实拍。当前服务未确认图像输入能力，遮挡与裁切没有标为通过。

### 构建、回归与交付

[随包报告](../output/AAH-Studio-20261212/REPORT.md)与本地证据位于 `output/AAH-Studio-20261212/`。自动化回归使用最后一版标准调试构建。上述交互场景按开发阶段在模拟器运行，其中需要脚本服务的场景使用临时测试构建。最终包移除了测试信任配置，未在这两个 APK 上重新执行全套人工场景。

- JDK 17.0.20、SDK 36、Build Tools 36.0.0、NDK 27.3.13750724。最后一次离线增量构建 x86_64 用时 5 秒，ARM64 用时 46 秒。APK 最低 API 30，目标 API 36。
- [149 项主机单测](../output/AAH-Studio-20261212/unit-tests.csv)全部通过，无错误、失败或跳过。在 API 36 模拟器覆盖安装最终 x86_64 调试包，回读 APK 摘要与交付件一致。[9 项设备测试](../output/AAH-Studio-20261212/instrumentation.txt)全部通过，41.82 秒，包括 4 项工程恢复与旧包升级、1 项工作流和 4 项原生协议测试。
- 两个包均通过 APK 签名方案 v2、`zipalign -c -P 16 4`、ELF 静态检查和 ZIP 完整性校验。每包 433 项，无重复文件名。单一 Android Debug 签名证书 SHA-256 为 `70b55f3c28ddbad792e20fec515c5d3b2fefdd02e0ffe7f9feb1bb058cb62e10`。未发现测试信任资源。[文件校验值](../output/AAH-Studio-20261212/SHA256SUMS.txt)
- [22 次任务记录](../output/AAH-Studio-20261212/emulator-tasks.json)含早期失败、取消及重试。另附系统超时、授权、Gradle 和界面回执。40 张截图中包含 [手机任务列表](../output/AAH-Studio-20261212/screenshots/phone-tasks.png)、[任务详情](../output/AAH-Studio-20261212/screenshots/phone-task-detail.png)、[深色模式](../output/AAH-Studio-20261212/screenshots/phone-score-dark.png)、[键盘与长标题](../output/AAH-Studio-20261212/screenshots/phone-keyboard.png)、[平板预览](../output/AAH-Studio-20261212/screenshots/tablet-svg.png)和[平板作品库](../output/AAH-Studio-20261212/screenshots/tablet-library-final.png)。

| 调试包 | 字节 | SHA-256 | APK 内 ELF / 内嵌 Kotlin 运行时 ELF | 检查输出 |
| --- | ---: | --- | --- | --- |
| [arm64-v8a](../output/AAH-Studio-20261212/AAH-Studio-arm64-v8a-debug.apk) | 398945843 | `e1763760b987fa6c24f5d7174ce1688d77ddaf5520462a73ccd5edd751cebc2d` | [6/6、41/41](../output/AAH-Studio-20261212/elf-arm64-v8a.txt) | [签名](../output/AAH-Studio-20261212/signature-arm64-v8a.txt) · [对齐](../output/AAH-Studio-20261212/align-arm64-v8a.txt) · [清单](../output/AAH-Studio-20261212/metadata-arm64-v8a.txt) |
| [x86_64](../output/AAH-Studio-20261212/AAH-Studio-x86_64-debug.apk) | 416956307 | `63751acb0332372dcd0b6b3f0150aa381792ec2dd6e163a18c2bd83acce2f000` | [6/6、42/42](../output/AAH-Studio-20261212/elf-x86_64.txt) | [签名](../output/AAH-Studio-20261212/signature-x86_64.txt) · [对齐](../output/AAH-Studio-20261212/align-x86_64.txt) · [清单](../output/AAH-Studio-20261212/metadata-x86_64.txt) |

从仓库根目录运行，切换 ABI 前须先另存上一份 APK。设备命令需要先在测试模拟器安装相应的 x86_64 主包和测试包。

```powershell
.\gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest :engine-lab:testDebugUnitTest -PlabAbi=x86_64 --offline --console=plain
adb -s emulator-5554 shell 'am instrument --user 0 -w -e class dev.aah.ProjectRecoveryDeviceTest,dev.aah.StudioWorkflowDeviceTest,dev.aah.CodexProtocolDeviceTest -e projectRecovery true -e codexFixture true -e projectWorkflowFixture true dev.aah.test/androidx.test.runner.AndroidJUnitRunner'
.\gradlew.bat :app:assembleDebug -PlabAbi=arm64-v8a --offline --console=plain
```

### 尚待验证与使用限制

- 当前只有 x86_64 模拟器。ARM64 包完成静态检查，待平板连接后安装运行。真实 DeepSeek 的自然语言规划、独立修复、模型切换和用量仍需已配置的 BYOK 端点。视觉模型分析需要兼容模型及单独的截图外发授权。
- 使用同日冷启动验证原会话续改，未实际跨日。未连续离开半小时，也未在厂商省电、严重热状态或前台服务启动被系统拒绝的情况下运行。用系统缩短超时验证了服务超时处理。
- 未物理写满磁盘或在写入瞬间断电。用错误摘要验证归档失败时旧版可读，用进程强停验证写后恢复。源码恢复限完整的可归档 UTF-8 文本快照，单文件不超过 1 MiB，合计不超过 12 MiB。有二进制、凭据或其他缺失内容时可导出产物，不能恢复完整源码。未向外部应用实际发送文件。
- 验收后已关闭模拟器临时无障碍服务，恢复通知未授权、原屏幕尺寸与密度、原系统超时和原工程选择。临时本地服务及端口转发已撤除。测试工程、计分器和历史版本保留在模拟器，便于复核。

## App 内 SVG 预览 · 2026-12-02

将新版覆盖安装到 REDMI K Pad，在原有测试工程的会话里点击 `pelican-bike.svg`，直接打开之前写入的动画。对比 AAH 预览区域的连续画面，确认动画正在播放。「查看源码」读到原 SVG，切回预览能继续播放。文件页沿 `app/src/main/assets` 也可打开相同预览。预览将 SVG 作为图片加载，使用声明式动画。 [SVG 图片处理模式](https://www.w3.org/TR/SVG/latest/conform.html#secure-animated-mode)

## DeepSeek 默认参数 · 2026-12-02

在 Android 16 的 16 KiB 模拟器上，模型设置页对官方端点显示「高」和 `256000`。旧版加密配置在加载时获得相同默认值，并保留原 API Key。自定义数值和档位可以保存，显式选择跟随模型并留空输出预算后也能正确读回。原生 Codex 通过本地 Responses 夹具验证首次请求及截断续作均使用默认值。两项设备回归及 126 项主机单元测试通过。ARM64 调试 APK 已通过签名和 16 KiB ZIP 对齐校验。

同一版 ARM64 APK 已覆盖安装到 REDMI K Pad（Android 17），并核对设备上的 APK 摘要。升级后的模型设置显示 `deepseek-flash`、「高」和 `256000`。首轮后台测试进程被系统冻结，打开 AAH 后重跑，两项回归通过。另使用平板上原有的官方 DeepSeek 配置实测鹈鹕骑车 SVG，八次请求全部返回 HTTP 200，原生引擎在约 71 秒内完成任务。引擎通过工程工具写入并读回真实文件。导出的 SVG 为 5,630 字节，包含 CSS 动画，通过 XML 结构和内部资源引用检查。

在同一台平板的浏览器打开这份 SVG 并确认可见，连续取样时前后车轮和两条腿的变换都在变化，确认动画实际播放。

另从 REDMI K Pad 的 AAH Studio 界面复测。「运行任务」在独立工程 `aah_pelican_ui_20261202` 写出 7,155 字节的 SVG。生成回合在额外的工程工具编排等待审批时超时。同一会话随后从「运行任务」读回该文件，界面记录「任务完成 · 主任务模型请求 2 次」。冷启动后复查仍显示完成，文件摘要与生成回合一致。原 `pocket_snake` 会话显示其旧的 `max_output_tokens` 失败记录。

## 模型思考强度和输出预算 · 2026-12-02

Android 16 的 16 KiB 模拟器使用本地 Responses 夹具运行原生 Codex。默认档省略思考强度和输出预算，手动档发送 `max` 和 `256000`。两档在输出截断后都沿用原会话和模型设置，保留已完成的写入，丢弃截断响应里的工具调用。手动档同时完成了超过 5 MiB 的响应和随后的实际文件写入。模拟器冷启动后，模型设置页读回「最高」和 `256000`。

126 项主机单元测试通过。ARM64 调试 APK 已通过签名及 16 KiB ZIP 对齐校验。本轮平板断开，模型请求和续作由夹具验证。

## 模型输出截断后的同会话续作

在 REDMI K Pad 上，响应夹具先让真正的 Android 工程工具写入 SVG 草稿，再返回一条带有另一笔写入的 `response.incomplete`，原因为 `max_output_tokens`。中继丢弃该响应。续作沿用同一条原生 Codex 线程，收到了草稿写入回执，并重新生成完整写入。断言确认实际写盘只有草稿和最终文件两次。续作请求使用 16,384 token 和 DeepSeek 低推理档。相同回归也在 Android 16 模拟器上通过。

在同一台平板用已配置的官方 `deepseek-flash` 复跑骑车 SVG。首条请求返回工具调用，后续请求收到 HTTP 200，但测试结束前未收到完整模型响应，未取得动画文件。测试使用独立临时工程，更新后的主应用已覆盖安装并比对 APK 摘要。

## 同一会话使用工程和设备工具 · 2026-12-01

在 Android 16 的 16 KiB 模拟器上使用正常会话入口。本地 HTTPS Responses 夹具选择调用，工具由原生 Codex 在 Android 上实际执行。窄屏的一轮任务读取了设备信息和已授权工程的 `app/build.gradle.kts`，启动计数器并读回 `Count: 0`，随后在设备上构建签名 APK 并通过 1 项 JUnit 测试。该轮还通过系统选择器读取文本附件和 SQLite 导出，核对了文本标记和 3 条记录。

切到平板布局并冷启动 AAH 后，后续指令沿用同一个会话 ID，获得前一轮回复并再次读取同一工程文件。未重新添加附件时，该轮工具清单里没有附件读取工具。主机单元测试通过。ARM64 APK 已编译并通过签名及 ZIP 对齐校验，REDMI K Pad 此轮断开，尚未安装该版本。

## 闹钟、浏览器、日程与界面操作 · 2026-12-01

在 REDMI K Pad（Android 17、arm64-v8a、4 KiB 页）使用 `deepseek-flash` 和「请求批准」模式。在同一次「设备操作」任务中完成以下步骤。测试中的批准由操作者在授权范围内处理。

1. 在系统时钟设置一次性的 12:00 闹钟，并核验启用状态。
2. 在 AAH 内置 Android 浏览器搜索香港中环午餐地点，从百度移动版实际结果读取「九记牛腩」。HyperOS 的独立系统浏览器打开了搜索页，结果回读和自动返回未稳定通过。
3. 以搜索结果为地点创建次日 12:00–12:45 的本地日历日程，并从 Android 日历提供程序回读。
4. 按各自的回执 ID 停用测试闹钟、删除测试日程。时钟确认对应开关已关，日历查询确认对应日程已删除。
5. 打开计数器示例应用并读取当前界面。界面变化时旧快照被拒绝，模型重新读取后点击一次，核验计数从 `Count: 0` 变成 `Count: 2`。

主应用 123 项主机单元测试通过。ARM64 调试 APK 和实机任务记录在 `output/device-automation-20261201/`。

## REDMI K Pad 实机与 DeepSeek · 2026-12-01

在 REDMI K Pad（Android 17、arm64-v8a、4 KiB 页）覆盖安装本次主应用，使用已配置的 `deepseek-flash` 和「请求批准」模式。用独立计数器示例工程完成以下检查。

### JavaScript 工作流

模型通过工作流写入 `WorkflowProof.kt`。首次生成的脚本重复写入同一文件，到达调用上限后结束。模型随后用另一个工作流回读文件并继续任务。平板另通过 1 项 JavaScriptSandbox 多阶段 instrumentation 测试。

随后移除每次工作流的六批调用上限。主机回归确认单个脚本能执行 12 批调用；重复提交完全相同且已成功的 `write_file` 会在再次执行前停止。

### 并行子任务

两个 Codex 子回合经分别批准写入 `FieldChildA.kt` 和 `FieldChildB.kt`，设备文件已核对。主任务通过端侧编译器生成含三个新文件的签名 APK，JUnit 实跑 1 项，0 失败。

### 跨重启会话摘要

同一会话完成七轮后，结束并重开 AAH 进程。DeepSeek 自动整理早期内容，摘要保存到本地，后续回答准确复述首轮给定的项目别名。再次冷启动后仍使用同一会话 ID，摘要和回答均包含该别名。验收结束后恢复原工程和原 APK，并核对 APK 哈希与目录可读性。

## 工程工作流、并行子任务与会话摘要 · 2026-12-01

在 Android 16、16 KiB 页的 x86_64 模拟器中，经 AAH 正常会话入口使用本地 HTTPS Responses 夹具。夹具提供模型响应，原生 Codex、JavaScript、工程文件、编译和审批在 Android 中实际运行。

### JavaScript 工作流

脚本通过工程授权写入并回读 `WorkflowProof.kt`，最终通过 `build_apk` 编译包含三处新增 Kotlin 源码的计数器工程。Android 上生成了签名 APK，JUnit 实际运行 1 项，0 失败。另通过 1 项 JavaScriptSandbox Android instrumentation 测试。

### 并行子任务

两个 Codex 子回合同时提交推理请求，经分别批准后写入不同的 Kotlin 文件。两条写入回执和实际文件都已核对。另起一轮拒绝第一个写入请求后，两个子任务和主任务均停止，目标文件均未创建。主机测试覆盖读取过期文件后的整文件写入冲突。

### 跨重启会话摘要

同一会话完成七轮问答后，首轮已移入本地摘录。结束并重开 Android 进程后，下一轮模型请求整理首轮约定并将摘要持久化。再次冷启动时，新一轮摘要请求收到先前摘要，主任务也收到恢复后的摘要，两次均保留原会话 ID。

### APK 与主机测试

主应用 112 项、Gradle Worker 4 项单元测试通过。两个 ARM64 调试 APK 同签名，通过 16 KiB ELF 与 ZIP 对齐检查。

## 同一会话完成构建、安装与验收 · 2026-12-01

在 Android 16、16 KiB 页 x86_64 模拟器中，用本地 HTTPS Responses 夹具驱动正式工程会话。夹具选择工具，AAH 在设备上运行实际 Codex、文件访问、编译、测试及系统界面操作。

- 在会话提交「One tap」回答，审阅并批准三步计划。JavaScript 工作流找到了实际的 `MainActivity.kt`。两个独立 Codex 子回合使用只读工具，分别返回点击逻辑及计数方法的源码证据。真实 JavaScriptSandbox 的多阶段调用另通过 1 项 Android instrumentation 测试。
- AAH 找到并读取工程授权目录里的 `SKILL.md`。用户在工具设置中保存本地 HTTPS MCP 地址及测试令牌。端侧分别发出 `tools/list` 和 `tools/call` 请求。DeepSeek Search/Fetch 通过主机协议测试，真实计费接口待有授权凭据时验证。
- 构建、JUnit 和签名在安卓设备上执行，1 项 JUnit 通过。通过系统安装器确认后，工具核对本次签名 APK 和已安装应用的 SHA-256。界面工具启动目标，点击 `Count: 0` 并核验 `Count: 1`。本轮结束后冷启动 AAH，「任务交付」仍可查看安装、测试、界面核验和源码链接。
- 主应用 106 项和 Worker 4 项主机单元测试通过。两个 ARM64 调试 APK 同签名，通过 16 KiB ELF 与 ZIP 对齐静态检查。ARM64 实机待验证。

## Gradle 作业与仓库工具 · 2026-12-01

在 Android 16、16 KiB 页的 x86_64 模拟器中，通过 AAH 正常会话入口打开带 Wrapper 和 Git 历史的双模块 JVM 工程。Responses 接口使用本地 HTTPS 协议夹具，Codex、Android 目录访问、Gradle 8.11.1 和 JUnit 均实际运行。

- 会话加载根目录 `AGENTS.md`，取得真实的 `tasks --all` 输出。按 `:core:test` 和测试方法 `CounterTest.advances` 过滤后，只运行 1 项，日志保留了 `CounterTest.java:5` 和断言失败。
- 首次定向测试时 Android 因低内存回收了 AAH，Gradle Worker 保存了失败结果。重开 AAH 后，界面与模型均读取同一个作业及完整日志。后续加入同签名服务绑定，复测夹具的测试 JVM 堆设置为 128 MiB，复测期间 AAH 保持运行。
- 通过正则搜索定位两个 Java 文件，读取 Git 历史，再用多文件补丁写入并回读。Git 差异和「变更审阅」均显示两个源码文件的修改。重跑同一测试方法，JUnit 返回 1 项通过、0 失败。冷启动 AAH 后仍能读取原会话中的 3 个作业及通过结果。
- 在新会话运行一个等待任务。任务实际执行后，在「Gradle 作业」点击「停止作业」，状态变为已取消。两条工程会话在历史中分开显示。
- 主应用 91 项和 Worker 4 项主机测试通过。ARM64 调试 APK 同签名，均通过 16 KiB ELF 与 ZIP 对齐静态检查。该批 ARM64 包待实体设备验证。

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
