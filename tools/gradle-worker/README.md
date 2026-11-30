# Gradle worker toolchain

The worker toolchain packages Gradle 8.11.1, OpenJDK 17.0.21.1 for Android, SDK platform 35 revision 2, and Build Tools 34.0.0 for the pinned `architecture-samples` project. Use an Android NDK with 16 KiB page support. The dependency cache is a separate offline input.

Generate the matching ABI `:kotlin-host:bundleKotlinHost` and `:apk-pack:bundleAapt2` outputs before assembling the toolchain. Use the same pinned Termux OpenJDK `.deb` from the Kotlin runtime preparation. Supply the [Gradle binary distribution](https://services.gradle.org/distributions/gradle-8.11.1-bin.zip), [SDK platform](https://dl.google.com/android/repository/platform-35_r02.zip), [Linux Build Tools](https://dl.google.com/android/repository/build-tools_r34-linux.zip), [sqlite-jdbc source](https://codeload.github.com/xerial/sqlite-jdbc/zip/refs/tags/3.41.2.2), and [SQLite amalgamation](https://www.sqlite.org/2023/sqlite-amalgamation-3410200.zip) as local archives. The script verifies the digests before use.

```powershell
python tools/gradle-worker/package_toolchain.py `
  --abi x86_64 `
  --kotlin-runtime kotlin-host/build/bundle/x86_64 `
  --aapt2-bundle apk-pack/build/toolchain/x86_64 `
  --openjdk-deb <openjdk-17_17.0.21.1_x86_64.deb> `
  --gradle-zip <gradle-8.11.1-bin.zip> `
  --platform-zip <platform-35_r02.zip> `
  --build-tools-zip <build-tools_r34-linux.zip> `
  --sqlite-jdbc-source <sqlite-jdbc-3.41.2.2.zip> `
  --sqlite-amalgamation <sqlite-amalgamation-3410200.zip> `
  --ndk <android-ndk> --javac <host-jdk17-javac> --output <new-toolchain-directory>
```

Run the upstream project’s `:app:testDebugUnitTest` and `:app:assembleDebug` with an empty, dedicated Gradle user home on the host to resolve public dependencies. Supply the required host Android SDK through `ANDROID_HOME`. Export the resulting stopped cache, and provide the ZIP to the build worker separately.

```powershell
./gradlew.bat -g <dedicated-gradle-user-home> --no-daemon --no-configuration-cache :app:testDebugUnitTest --tests com.example.android.architecture.blueprints.todoapp.statistics.StatisticsUtilsTest :app:assembleDebug
python tools/gradle-worker/package_dependencies.py --gradle-user-home <dedicated-gradle-user-home> --output <dependencies.zip>
```

The toolchain ZIP supplies `jre/`, `gradle-8.11.1/`, `sdk/`, and `aapt2/`. It preserves the Build Tools distribution metadata, Java tooling, and unused Linux host executables. The Android worker uses the Android-native AAPT2 executable from the APK. Workflows that require additional standalone SDK executables need Android-native builds of those executables.

Install the executable ABI libraries through the worker APK. The worker points `jre/bin/java`, `jre/bin/javac`, `jre/bin/jlink`, `jre/bin/jmod`, and `jre/lib/jspawnhelper` at their installed executables. AGP validates `sdk/build-tools/34.0.0/aapt2` and uses the APK’s AAPT2 for resources. The worker starts Kotlin compilation out of process and passes `org.sqlite.lib.path` and `org.sqlite.lib.name` to each child. This allows each Room compiler process to load the 16 KiB-aligned Android sqlite-jdbc library for SQL verification.

## Install and run

Build both APKs for the device ABI and sign them with the same key. Debug builds use the same local debug key automatically.

```powershell
.\gradlew.bat :app:assembleDebug :gradle-worker:assembleDebug `
  -PlabAbi=x86_64 -PgradleWorkerToolchain=<prepared-toolchain-directory>
adb -s <serial> install -r gradle-worker/build/outputs/apk/debug/gradle-worker-debug.apk
adb -s <serial> install -r app/build/outputs/apk/debug/app-debug.apk
adb -s <serial> push <dependencies.zip> /sdcard/Download/aah-gradle-dependencies.zip
```

Open **AAH Gradle 构建** and import the dependency ZIP through the file picker. Select the project in AAH and use its Gradle build action. Review the project name and confirm in the companion. To test the pinned upstream repair, enter `com.example.android.architecture.blueprints.todoapp.statistics.StatisticsUtilsTest` in the optional test-class field. AAH receives the Gradle output, JUnit totals when emitted, and the signed debug APK when produced.

The worker requires the project’s wrapper properties to declare Gradle 8.11.1. It uses SDK platform 35 and Build Tools 34.0.0. Each build uses a fresh copy of the project and a fresh writable Gradle home. The worker clears its job directory after the run and before the next attempt. It keeps the default Android SDK debug signing key in its private storage so successive debug builds can use the same certificate.

The worker has its own Android UID and receives a temporary read grant for the project archive. It has network permission because Gradle uses TCP loopback to communicate with its daemon and test JVMs. `--offline` restricts Gradle dependency resolution. Project scripts can still make network requests, write to storage owned by the worker, and launch processes outside its build process group. Authorize projects and dependency bundles you trust.
