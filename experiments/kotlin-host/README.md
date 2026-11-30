# 在 Android 上运行 Kotlin/JVM 编译器的预检

本实验在 Android 15 x86_64 AOSP 模拟器上使用 OpenJDK 17.0.21.1 的 Termux Android 构建和 JetBrains Kotlin/JVM 2.3.21。调试签名 APK `dev.aah.kotlincprobe` 以 UID 10151、targetSdk 35 和 `untrusted_app` 域运行，SELinux 处于 Enforcing 模式。

## APK 内验证

`ProbeActivity.java` 将已签名 APK 安装的 `libjvm.so` 复制到应用私有的 `jre/lib/server/libjvm.so`。它独占打开写入文件描述符，将文件设为只读，然后从安装目录写入内容。`jre/lib` 中其他共享库的符号链接指向包管理器安装的原生库，`lib/modules` 来自 APK 资产。Activity 从 `nativeLibraryDir` 启动 `libinvoke_kotlin.so`，原生库搜索顺序为 `jre/lib/server`、`nativeLibraryDir` 和 `jre/lib`。

通过 `-no-jdk -no-stdlib -no-reflect` 关闭编译器的自动类路径发现，将 `lab-compiler` 生成的 `java-api.jar` 和 `kotlin-stdlib-2.3.21.jar` 显式传给 `-classpath`。`K2JVMCompiler` 在设备上将 `Invoice.kt` 编译为 JVM 1.8 class 文件，随后第二个子 JVM 执行 `probe.InvoiceKt`。测试资产将 `java-api.jar`、Kotlin 编译器及其运行依赖置于 `tool/`，将 JRE 模块和配置置于 `jre/`。

```text
LAYOUT copied installed libjvm to lib/server; bytes=12269296 mode=400
APP_COMPILE_OK bytes=2343 elapsed_ms=2809
KOTLIN_ON_ANDROID_OK total=275
```

## 诊断历史

扁平原生库布局启动失败，报告 `Failed setting boot class path`。恢复 `jre/lib/server` 结构后，JVM 启动成功，Kotlin 编译器的默认 JDK 发现随后报告 `no class roots are found in the JDK path`。同版本 JRE 的 `jrt-fs.jar` 能补齐默认发现所需的资源。最终使用显式编译类路径的复验使用原始 JRE 资产。可选的 Jansi Linux 库因缺少 `libc.so.6` 无法加载，编译器仍完成任务。

早期的 ADB shell 实验还把这份 Kotlin class 文件和标准库转换成了 DEX，并由 ART 执行得到 `KOTLIN_ON_ANDROID_OK total=275`。上面的普通 APK 复验使用子 JVM 执行产物，范围覆盖 Android x86_64 模拟器。此目录保留实验输入和 Activity 源码，工具链、调试 APK 和签名材料保存在本地实验缓存。
