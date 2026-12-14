# 16 KiB Android Kotlin/JVM 运行时

应用使用 Termux OpenJDK 17.0.21.1 的 Android 构建。准备脚本需要 Python 3.11+ 和 Android NDK，以 r27d（27.3.13750724）验证通过。两种 ABI 共用下载缓存，输出目录须为新目录。

```powershell
$cache = Join-Path $env:TEMP 'aah-kotlin-runtime'
$ndk = $env:ANDROID_NDK_HOME
python tools/kotlin-runtime/prepare_jre.py --abi arm64-v8a --ndk $ndk --cache-dir $cache --output (Join-Path $cache 'stage/arm64-v8a')
python tools/kotlin-runtime/prepare_jre.py --abi x86_64 --ndk $ndk --cache-dir $cache --output (Join-Path $cache 'stage/x86_64')
```

- 运行时及依赖的 SHA-256 均固定在脚本内，来自通过官方发行密钥验签的 2026-11-25 Termux `InRelease` 索引。ARM64 OpenJDK 包的 SHA-256 为 `2a5d2dd9da2bca153877b664a100495262562c4a7bb6c850b00c1d6412b4c6b8`，x86_64 为 `d72dba312ac045754a313b61d7923c5e0bd79199e32da6e9f17be75d7b57d0f6`。模块许可证和 OpenJDK GPLv2、Classpath Exception 与依赖声明保留于 `jre/legal/`。[Termux OpenJDK 构建配方](https://github.com/termux/termux-packages/tree/master/packages/openjdk-17)
- Termux 主站下架固定版本后，下载脚本从 [Termux 历史包归档](https://github.com/maaaaz/some_termux_packages_history) 获取同名包。主站、归档和缓存均须匹配同一 SHA-256。归档缺少的 `ca-certificates-java` 子包随脚本保存，内容为 118 个公开的 X.509 信任证书。更新时需同步修改 `prepare_jre.py` 的版本和摘要以及 `kotlin-host/build.gradle.kts` 的输入文件。
- Termux 分发的 `libandroid-spawn.so` 采用 4 KiB 对齐。脚本校验官方 0.3 源码的 SHA-256，再以 NDK 编译并重链接该库。重链接固定使用 `-z max-page-size=16384` 和 `-z common-page-size=16384`，其他库保留分发包原始字节。[固定版本的 libandroid-spawn 源码](https://github.com/termux/termux-packages/tree/18e1ade601f424b7b2690607c50f5ca1fc6de0de/packages/libandroid-spawn)
- 输出分为 `jre/` 与 `native/`。打包脚本把 `libjvm.so` 放入私有运行时的 `jre/lib/server/`，其余共享库放入 `jre/lib/`。依赖文件名保留原 SONAME，包括 `libz.so.1`、`libjpeg.so.8`。APK 从系统安装的 `nativeLibraryDir` 启动项目编译的 JNI 调用程序，并通过标准 `JNI_CreateJavaVM` 启动 HotSpot。

## 对齐验证

ARM64 的 41 个 ELF 和 x86_64 的 42 个 ELF 均通过脚本检查。每一个 `PT_LOAD` 的对齐至少为 16,384 字节，文件偏移与虚拟地址满足 16 KiB 同余，且共享库的 SONAME 和动态依赖均与文件名匹配。

较早的 Mojo OpenJDK 17.0.18 探针曾在 Android 17 / API 37 的 REDMI K Pad 上验证 APK 内的 Kotlin 2.3.21 编译。该设备使用 4 KiB 页。默认虚拟机参数触发指针标签异常，同时采用三个 JVM 参数后运行通过：

```text
11-25 15:27:43.513  7189  7227 I AahMojoArmProbe: child: Pointer tag for 0x76abf9d2a0 was truncated, see 'https://source.android.com/devices/tech/debug/tagged-pointers'.
11-25 15:27:43.598  7189  7227 E AahMojoArmProbe: java.io.IOException: Native Java process returned 134
11-25 15:31:29.533  7902  7947 I AahMojoArmProbe: APP_COMPILE_OK bytes=2343 elapsed_ms=3863
11-25 15:31:29.599  7902  7947 I AahMojoArmProbe: child: KOTLIN_ON_ANDROID_OK total=275
```

那次验证使用的 JVM 参数为 `-Xint -XX:-UseCompressedOops -XX:-UseCompressedClassPointers`。上述日志属于 4 KiB 设备上的旧运行时验证。当前 Termux 运行时已随主 APK 通过 REDMI 平板和 Android 16 的 16 KiB x86_64 模拟器上的编译与隔离测试。见[主应用实测记录](../../docs/VERIFICATION.md)。
