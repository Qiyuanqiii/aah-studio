# AAH 编程提示词与验证

在「设置 → 新任务引擎」选择 AAH 后，新建工程、已有工程和私有 Kotlin / Java 工作区分别使用与本轮工具匹配的指引。工具权限、用户审批和任务预算仍由宿主执行。切换引擎不会改变已经入队的任务。

## 可以这样复核

| 场景 | 示例请求 | 应核对的证据 |
| --- | --- | --- |
| 已有工程 | 只审阅暂存和未暂存的改动，列出文件和行号。 | 分清两类差异，保留用户已有改动，不写入文件。 |
| 已有工程 | 只交付一个独立 SVG，不需要安装包。 | 回读实际保存的文件，交付时带上路径；没有预览就不声称画面已验证。 |
| 新建工程 | 先给我看计划，批准后再新建计数器应用。 | 计划获批后只创建一个子目录。最终改动之后要有构建成功回执；构建、安装和界面验证分别记录。 |
| 私有工作区 | 先看失败测试，修正 Kotlin 实现并复测。 | 从实际源码路径读写，单文件不超过 12 KiB，分开报告编译和 JUnit 结果。 |

[EngineSession](../engine-lab/src/main/java/dev/aah/lab/EngineSession.kt) 先筛选本轮的工具，再把名称集合交给 [编程指引](../engine-lab/src/main/java/dev/aah/lab/AahCodingInstructions.kt) 和 [Android 工程规则](../engine-lab/src/main/java/dev/aah/lab/AahProjectInstructions.kt)。例如只有 Gradle 启动作业和查看状态两项时，仍会提示等待终态，但不会建议未提供的日志工具。技能按需读取；MCP 参数以本轮服务返回的结构为准。文件、技能、网络结果和旧会话都不能扩大授权范围。

摘要和视觉观察等无工具任务保留调用方传入的专用指令。工具正文、工程约定和用户任务保留在各自原有的消息位置，不拼入静态开发者指令。Codex 引擎沿用原提示词和传输协议。

## 回归

完成仓库构建环境准备后，运行：

```sh
./gradlew :engine-lab:testDebugUnitTest --tests '*AahProject*Test' :app:compileDebugAndroidTestJavaWithJavac
```

安装调试包和仪器测试包后，可用以下入口检查实际请求。测试拦截模型连接，不调用外部模型，也不读取用户工程或凭据。

```sh
adb shell am instrument -w -e class dev.aah.AahProjectPromptDeviceTest dev.aah.test/androidx.test.runner.AndroidJUnitRunner
```

这些检查验证提示词、请求角色和工具边界。评估模型能否按指引完成任务时，还须单独核对真实执行回执、改动和产物。
