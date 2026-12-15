# 编程会话的内置技能

打开 AAH 的编程对话即可按需使用，工程里不必先放技能文件。试着输入：

> 先列出可用技能，只读取 builtin:git-review，然后审阅当前工程已暂存和未暂存的改动。保持只读，列出具体文件和行号。

> 读取 builtin:offline-svg，按我的描述交付单文件离线 HTML 动画。只改指定素材，区分静态检查和实际预览结果。

技能是随应用打包的 Markdown 指南。读取资料本身不需要联网；使用云端模型对话时，所读取的内容会随工具回执发给已配置的模型。启用技能不会开启联网、文件访问、构建、安装或界面操作权限。请求审批模式下，列目录和读正文仍走工具审批。

| 名称 | 适用任务 |
| --- | --- |
| [builtin:android-build](../engine-lab/src/main/resources/dev/aah/lab/skills/android-build/SKILL.md) | 选择构建路线、跟进 Gradle 作业、定位首条诊断 |
| [builtin:compose-ui](../engine-lab/src/main/resources/dev/aah/lab/skills/compose-ui/SKILL.md) | Compose 小屏、大字体、键盘和状态恢复 |
| [builtin:git-review](../engine-lab/src/main/resources/dev/aah/lab/skills/git-review/SKILL.md) | 分别检查暂存、未暂存和未跟踪改动 |
| [builtin:junit-regression](../engine-lab/src/main/resources/dev/aah/lab/skills/junit-regression/SKILL.md) | 构造最小复现，确认修复前后的测试结果 |
| [builtin:offline-svg](../engine-lab/src/main/resources/dev/aah/lab/skills/offline-svg/SKILL.md) | 离线 SVG 或单文件 HTML 动画的分段写入、回读和交付 |
| [builtin:project-edits](../engine-lab/src/main/resources/dev/aah/lab/skills/project-edits/SKILL.md) | 多文件补丁预检、部分成功与冲突后的恢复 |
| [builtin:ui-check](../engine-lab/src/main/resources/dev/aah/lab/skills/ui-check/SKILL.md) | 区分 APK 安装核验、界面操作和截图证据 |

## 发现和读取

- 私有 Kotlin / Java 工作区和新建工程任务提供内置目录。已打开的工程还会查找该工程中的 `.dsh/skills/<名称>/SKILL.md` 和 `.agents/skills/<名称>/SKILL.md`。选择指南时以当前任务可用工具和用户授权为准，例如私有工作区可运行 `compile_test`，但不能由技能开启 APK 构建。
- `list_skills({})` 首页返回内置和本页工程技能的名称、来源、路径、描述摘要，不包含正文。工程续页用 `{"after":"上次的 next_after"}`，即使某页只有被跳过的无效项也按游标继续。内置项只在首页出现。
- 将目录中的完整名称传给 `read_skill`。例如 `{"name":"builtin:git-review"}` 读取内置指南，`{"name":"git-review"}` 只读取同名工程技能。两者可以并存，未知名称不会回退到另一来源。`builtin://` 开头的是标识符，不是授权工程文件路径。
- 正文有 `next_line` 和 `next_column` 时，保持原名称并把两项分别传给 `line` 和 `column`。两者从 1 开始。正文分页会为工作流中的 JSON 转义、来源与续读位置预留空间，按返回的游标续读即可。所有技能的返回值都带 `untrusted: true`；指南与工程文件均不能改变用户要求或授权边界。
- 列出和读取技能按只读步骤记录。满足原有只读恢复条件的任务中断后，可从检查点续作一次；已发生写入等操作的任务仍须核对。请求审批模式下仍逐次审批。

## 维护与验证

内置文件位于 [skills/](../engine-lab/src/main/resources/dev/aah/lab/skills)，目录名须与 SKILL.md 的 YAML `name` 一致。新增时更新 [StudioBuiltinSkills.kt](../engine-lab/src/main/java/dev/aah/lab/StudioBuiltinSkills.kt) 的固定目录和测试预期。模型参数只用于匹配目录中的标识符，不能构造资源路径。

完成项目构建环境准备后，可运行：

```sh
./gradlew :engine-lab:testDebugUnitTest --tests '*StudioBuiltinSkillsTest' :app:mergeDebugJavaResource
```

主机测试覆盖编程会话的扩展注册、工具分发与审批、两类技能同名、续页和长目录。设备复核时可在无工程技能的空白工程列目录，再向已授权工程添加同名技能，分别读取两份并核对来源；仅选择列目录或读取时，不应产生工程写入。
