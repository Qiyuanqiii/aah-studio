# 离线计数器首跑

从工程页选择本机存储的暂时读写授权位置，AAH 会创建全新的计数器子目录，不改原工程，也不会自己安装应用。首跑编译的代码固定：系统 Activity、TextView 和 Button；按键的 `+1` 逻辑在 `Counter.kt`，Java JUnit 执行两个测试（0→1→2 和任意初值加一）。APK 只有在这两个真实测试通过、且本次授权未失效时才打包并归档。随后可以在 AAH 选择安装，由 Android 系统另行询问；打开样例，从 `Count: 0` 点两次「加 1」，依次看到 `Count: 1` 和 `Count: 2`。

第一次构建不解析 Gradle、不建 Compose 缓存、不用外部依赖仓库或模型。它只从同一已签名 AAH 安装包读取固定版本、长度及 SHA-256 的 `android.jar` 成员，使用应用内 Kotlin 编译器、原生资源链接、ECJ、D8、隔离 JUnit 与调试签名。共享的 Android Kotlin/JRE 工具链仍需首次本机准备；原有 65 秒非 Compose Kotlin、隔离 JUnit 等限时不变。大 ZIP 中该成员之前的压缩字节可能被 Android 直接跨过或在 APK 层读取，但其他 AndroidX/Compose ZIP 成员不会被解包或加载进首跑 APK。

要改成每次加二，可在工程里编辑 `Counter.kt` 和相关测试预期，随后使用 AAH 已有的普通本机构建。为兼容此编辑流程，样例保留正常工程的构建描述；只有在你选择普通构建时，该路径才使用原有 Compose SDK 流程，首跑的专用路径不会解释这些描述。没有完成构建、测试、安装和点击的运行会如实停在相应阶段。
