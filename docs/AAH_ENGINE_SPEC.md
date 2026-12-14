# AAH Studio 双引擎开发规格

2026-12-13 · 基线 `5bceed1` · 端侧 Kotlin 引擎与 Codex 0.172.0

2026-12-14 的[工程首轮改进规格](AAH_PROJECT_TURN_SPEC.md)补充 Kotlin 工程模式的指令、预算提示、工具进度与同题复测条件。Codex 原生库和三题的测试入口延续首次平板验收。三组主测和追加的界面、路径指引复测按宿主 APK 摘要分开，结果见[实机记录](ENGINE_BENCHMARK.md)。

## 1. 路线与边界

先确定宿主契约，用相同任务打通两个引擎，再逐项扩展。单独写完所有模块后组装，会把请求格式、权限、回执不一致的问题留到最后。直接按整个 Codex 源码树重写，会重复实现 AAH 已有的任务队列、审批、工作区、编译和设备能力。此次只新增一套模型与工具的执行循环，保留原生 Rust 适配器作参照。上层仍使用 Kotlin 与 Compose。沿用[产品规格](STUDIO_PRODUCT_SPEC.md)对授权、预算、中断和如实交付的要求。

[查看架构图](preview/dual-engine.svg)

```mermaid
flowchart TB
  UI["手机与平板 · 设置默认引擎"] --> Q["StudioQueue · 新模型任务固定引擎"]
  Q --> R["StudioRunner · 历史、预算、恢复与修复"]
  R --> S{"EngineSession · AgentTurn"}
  S -->|KOTLIN| K["AAH · Kotlin 协程循环"]
  S -->|CODEX| C["Codex · 本机 Rust app-server"]
  K <-->|进程内调用| P["统一模型中继 · 密钥与工具白名单、计量、完整事件校验"]
  C <-->|Responses| P
  P <-->|HTTPS| M["用户配置的同一模型"]
  K <-->|工具与回执| G["共用工具执行器 · 参数、审批、操作记录"]
  C <-->|JSON-RPC| G
  G --> D["项目读写、MCP、设备操作与系统确认"]
  G --> B["端侧编译、JUnit、APK、安装验收"]
  Q -->|手动构建或测试| B
  B --> L["任务回执与作品库"]
  D --> L
```

### 上游源码依据

- [Codex 0.172.0 的回合调度](https://github.com/openai/codex/blob/rust-v0.172.0/codex-rs/core/src/session/turn.rs#L688-L852)把一次模型响应和是否继续分开。[动态工具回执](https://github.com/openai/codex/blob/rust-v0.172.0/codex-rs/app-server/src/dynamic_tools.rs#L18-L101)由客户端交回。保留线程与回合协议在 Codex 适配器内部，AAH 自行组织 HTTP 历史、工具结果和结束条件。
- [Pi 的循环与工具批次](https://github.com/earendil-works/pi/blob/e32e5aba9715a287ea01781abbf691ea38abce0b/packages/agent/src/agent-loop.ts#L270-L292)在截断时拦下工具调用。AAH 等待终态校验后按顺序派发，同批后项不合法时，前项也不执行。
- [OpenAI Agents SDK 的回合处理](https://github.com/openai/openai-agents-python/blob/f997fdc44f9a99b6c41d5b75ea59620100144c58/src/agents/run_internal/turn_resolution.py#L978-L1025)分别处理工具执行、去重和最终答复。AAH 复用现有审批、检查点和操作回读，调用 ID 只承担本次会话内的去重。
- [Responses 函数调用](https://developers.openai.com/api/docs/guides/function-calling/)给出调用与结果配对方式。[Codex 客户端](https://github.com/openai/codex/blob/rust-v0.172.0/codex-rs/core/src/client.rs#L1318-L1385)提供无服务端存储的请求参考。兼容现有 HTTPS 端点，保留默认模型、思考强度与单次输出设置。

## 2. 契约

1. 新任务默认 Codex，用户可在模型设置独立选择 AAH。保存到应用私有偏好，切换不需要重新输入密钥。创建模型任务时把引擎写入 `StudioRun`，旧记录缺失时按 Codex 读取。恢复、重试、子任务、摘要和已授权的视觉分析均沿用该任务的引擎，新的对话轮次可以改选。禁止失败后静默换引擎、重做写入或绕过审批。手动构建、手动测试保持独立。
2. `EngineSession` 作为统一入口，构造一次 `AgentTurn`。两个引擎接收同一模式、工具清单、工作区规则、任务和历史。Codex 使用原来的 stdio 子进程。AAH 不启动 Codex，不调系统 shell，直接调用宿主模型连接。应用清单禁止明文流量，无需为 Kotlin 新增本机 HTTP 例外。Codex 使用短期令牌访问回环中继。真实密钥只交给宿主 HTTPS 层。
3. 回环只接受本机随机端口和短期令牌。共用原有 `CodexProvider` 的工具筛选、请求预算、用量计数、响应大小、超时和流检查。每次重试也占预算。只接受完整的 `response.completed`。无工具时必须获得有效答复。失败、截断、取消和权限拒绝不能记作成功。未完成的工具批次不能产生副作用。
4. AAH 请求使用 `store=false`，携带历史、当前输入、可选已授权图像和工具模式。函数调用按 `call_id` 对应输出。保留后续推理所需的合法上下文，杜绝把隐藏推理或密钥写入任务日志。先验整批再串行执行。相同 ID 和参数只能执行一次，冲突 ID 拒绝执行。预算耗尽、用户拒绝、任务暂停或取消时停止。临时失败只允许有界重试。错误诊断继续使用宿主的修复预算和真实工具证据。

## 3. 开发与验收顺序

| 编号 | 验收动作 | 判定 |
| --- | --- | --- |
| E1 | 准备相同测试工作区，读源码、修改、编译、JUnit、返回结果 | 两路都执行真实工具，检查文件和测试结果。Kotlin 路径没有 Rust 启动事件，Codex 路径有真实进程。 |
| E2 | 设置切换、重启、任务详情、排队、恢复、重试和旧记录 | 默认值可持久化，历史任务不漂移。手动构建不引入模型依赖。 |
| E3 | 伪造非法工具、截断、多调用、重复 ID、拒绝、取消、预算与修复 | 不提前派发，不重复执行。失败原因可核对。 |
| E4 | 历史、子任务、摘要、经授权的图像输入和同一工具契约 | 检查实际接入路径，区分代码检查、协议测试和真实调用。 |
| E5 | 相同模型与工程的交错对比 | 记录模型版本、设备、任务内容、轮次、请求、令牌来源、耗时与成功条件。预热单列，失败保留。 |
| E6 | 回归、双 ABI 调试包和独立验收 | 主机与模拟器测试；签名、16 KiB ZIP 和 ELF 检查；无实机或真实云端时列明边界。 |

## 4. 比较方法

详细的[配对结果、任务定义与复测命令](ENGINE_BENCHMARK.md)随规格维护。

同一个安装包、同一设备状态，分开运行两个引擎。使用隔离的临时工程，每次从相同输入开始。交错先后顺序，优先至少三轮配对，独立检查最终回答和工具产物。对比模型往返、工具耗时、整项耗时和模型报告的 Token，缺失时标注未提供。两路引擎生成的系统提示与上下文会有差异，属于端到端对比的一部分。协议夹具只用于稳定重放、测引擎开销与故障，不能证明模型推理质量。没有获授权的云端模型时，采用同一真实开源模型在本机运行对比，测试服务仅作实验设备，产品不引入常驻电脑依赖。

## 5. 验收记录 · 2026-12-13 至 12-14

| 项目 | 已核对的证据 | 范围 |
| --- | --- | --- |
| E1 | `DualEngineDeviceTest` 使用相同的 `EngineSession` 入口。读源码、Java 计价补丁、Kotlin 两文件修复和 Android 计数器签名构建均有独立回读。 | 真模型与固定回放分开。已在 Android 16 模拟器和 Android 17 ARM64 平板运行。 |
| E2 | 手机和平板宽度下切换，强制停止后读回偏好。写入后断线，切到 Codex，更新应用并恢复旧任务，旧任务仍由 AAH 完成。新一轮使用 Codex 读取原文件。 | 正常界面验收使用独立 `dev.aah.pairtest`，只为本机实验域名提供临时公钥。历史记录、重试和旧版本兼容另由 `StudioRunTest` 覆盖。 |
| E3 | `AahEngineTest`、`AahResponsesTest` 和 `ResponsesStreamTest` 覆盖重复调用、畸形批次、预算与终态。设备检查拒绝、暂停所用的取消机制、输出截断、502 重试和已保存编辑不重放。 | 故障注入使用夹具。真实模型的长审批断线还验证了修复后的继续执行，文件 SHA-256、长度和修改时间不变。 |
| E4 | `DualEngineBoundaryDeviceTest` 同时挂起两个子任务请求，核对各自历史、引擎路径和返回顺序。另测无工具图像与历史、动态工具、再次修复和取消。 | 合成图像和子任务使用测试响应。主任务、摘要、视觉和子任务共用 `StudioRunner` 中绑定引擎的入口。未用真实多模态服务评价识别效果。 |
| E5 | [对比方法与结果](ENGINE_BENCHMARK.md)与 `tools/compare_engines.py`，同模型与协议回放均在测试工作区执行。 | 保留模拟器本机 Qwen 结果。补测平板直连 DeepSeek，正式 16 对均完成，固定回放和多文件任务分别计分。 |
| E6 | [验证记录](VERIFICATION.md)列出单元测试、设备回归、包校验与独立审核结果。 | [ARM64 平板和 DeepSeek](TABLET_ENGINE_ACCEPTANCE.md) 已完成模型、编译、修复、版本与回归检查。小米系统取消首次新装。8 份原包的交互与系统安装器检查在只读模拟器完成。 |

### 实现索引

- 入口与调度见 [AgentEngine](../engine-lab/src/main/java/dev/aah/lab/AgentEngine.kt)、[EngineSession](../engine-lab/src/main/java/dev/aah/lab/EngineSession.kt) 和 [StudioRunner](../engine-lab/src/main/java/dev/aah/lab/StudioRunner.kt)。
- 原生回合见 [AahEngine](../engine-lab/src/main/java/dev/aah/lab/AahEngine.kt)、[AahResponses](../engine-lab/src/main/java/dev/aah/lab/AahResponses.kt)。模型设置与连接仍由 [CodexProvider](../engine-lab/src/main/java/dev/aah/lab/CodexProvider.kt) 承担。
- 引擎选择见 [StudioSettings](../engine-lab/src/main/java/dev/aah/lab/StudioSettings.kt)，任务持久化见 [StudioRun](../engine-lab/src/main/java/dev/aah/lab/StudioRun.kt)，审批与回读测试见 [DualEngineBoundaryDeviceTest](../app/src/androidTest/java/dev/aah/DualEngineBoundaryDeviceTest.kt)。
