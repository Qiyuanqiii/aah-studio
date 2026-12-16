package dev.aah.lab

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.provider.DocumentsContract
import dev.aah.lab.compiler.DeviceCompiler
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

internal enum class FirstRunSamplePhase { CREATING_PROJECT, BUILDING, VERIFYING }

internal data class FirstRunSampleProgress(val phase: FirstRunSamplePhase, val detail: String)

internal data class FirstRunSampleResult(
    val projectUri: Uri? = null,
    val projectName: String? = null,
    val apk: ProjectApk? = null,
    val identity: ProjectArtifactIdentity? = null,
    val junit: String? = null,
    val error: String? = null,
)

internal const val FIRST_RUN_COUNTER_PACKAGE = "dev.aah.sample.counter"

private const val SAMPLE_TEST_COUNT = 2

/** Creates only a new child of the explicitly granted workspace. No model, accounts, installer or worker. */
internal suspend fun buildFirstRunSample(
    context: Context,
    workspaceUri: Uri,
    onProgress: (FirstRunSampleProgress) -> Unit = {},
): FirstRunSampleResult {
    val app = context.applicationContext
    val task = currentCoroutineContext()
    val library = StudioLibrary(File(app.filesDir, "library"))
    var archived: StudioVersion? = null
    fun checkAuthority() {
        task.ensureActive()
        if (Thread.currentThread().isInterrupted) throw CancellationException("已停止本次离线样例")
        checkFirstRunWorkspaceGrant(app, workspaceUri)
        task.ensureActive()
    }
    val name = "AAH-Counter-" + UUID.randomUUID().toString().replace("-", "").take(10)
    var projectUri: Uri? = null
    var apk: ProjectApk? = null
    var source: SourceInput? = null
    var junit: String? = null
    var completed = false

    suspend fun progress(phase: FirstRunSamplePhase, text: String) = withContext(Dispatchers.Main.immediate) {
        onProgress(FirstRunSampleProgress(phase, text))
    }

    return try {
        require(workspaceUri.scheme == ContentResolver.SCHEME_CONTENT &&
            workspaceUri.authority == "com.android.externalstorage.documents" &&
            DocumentsContract.isTreeUri(workspaceUri) && workspaceUri.pathSegments.size == 2) {
            "请选择手机本地存储中的工作区，离线样例不使用可能联网的文件提供方"
        }
        progress(FirstRunSamplePhase.CREATING_PROJECT, "正在创建独立的计数器样例工程")
        val created = runInterruptible(Dispatchers.IO) {
            checkAuthority()
            AndroidProjectTree(app, workspaceUri).copyVersion(name, FirstRunCounterSources.files)
                .also { projectUri = it.uri }
        }
        progress(FirstRunSamplePhase.BUILDING, "本机构建 APK 并运行 JUnit，无需网络或模型")
        buildNativeFirstRunCounter(app, created, ::checkAuthority, capture = { source = it },
            beforePackage = { tested ->
                junit = tested?.output?.takeIf(String::isNotBlank)
                requireFirstRunCounterTests(tested)
            }, onArtifact = { apk = it })
        progress(FirstRunSamplePhase.VERIFYING, "正在核验 APK 包名、签名和 SHA-256")
        val ready = runInterruptible(Dispatchers.IO) {
            checkAuthority()
            val output = checkNotNull(apk) { "本机没有生成 APK" }
            val identity = inspectProjectArtifact(app, output)
            check(!output.customSigning && identity.applicationId == FIRST_RUN_COUNTER_PACKAGE) { "生成的 APK 包名与本次样例不一致" }
            val input = checkNotNull(source) { "本次 APK 缺少源码快照" }
            val tests = checkNotNull(junit) { "未获得本次构建的真实 JUnit 回执" }
            library.save(
                requireNotNull(projectUri).toString(), name, null, input,
                outputs = mapOf("$FIRST_RUN_COUNTER_PACKAGE-debug.apk" to output.file),
                packageName = identity.applicationId, certificate = identity.signer, tests = tests,
                summary = "离线计数器样例 · 本机构建与 JUnit 已完成；尚未安装",
                expectedApk = identity.sha256,
                publishArchive = { version, publish ->
                    withFirstRunPublication(::checkAuthority, {
                        publish()
                        archived = version
                    }, {
                        library.remove(version)
                        archived = null
                    })
                    // The archive has passed the final authority check while still under the library lock.
                    // Cancellation after this commit point never rewinds an already archived version.
                    completed = true
                },
            )
            FirstRunSampleResult(projectUri, name, output, identity, tests)
        }
        ready
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        currentCoroutineContext().ensureActive()
        val detail = redactTaskText(failure.message.orEmpty()).take(1200).ifBlank { "本机构建未完成" }
        FirstRunSampleResult(projectUri, name.takeIf { projectUri != null }, junit = junit, error = detail)
    } finally {
        if (!completed) {
            apk?.file?.delete()
            archived?.let { version -> runCatching { library.remove(version) } }
        }
    }
}

private fun checkFirstRunWorkspaceGrant(app: Context, workspace: Uri) {
    val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    check(app.checkUriPermission(workspace, Process.myPid(), Process.myUid(), flags) == PackageManager.PERMISSION_GRANTED) {
        "样例工作区的读写授权已失效，未发布 APK；请重新选择工作区"
    }
}

internal inline fun withFirstRunPublication(checkAuthority: () -> Unit, publish: () -> Unit, rollback: () -> Unit) {
    checkAuthority()
    publish()
    try {
        checkAuthority()
    } catch (failure: Exception) {
        // This is the save() publication callback: no library reader can interleave with the rollback.
        try { rollback() } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
        throw failure
    }
}

/** Compare the actual private build snapshot, not merely the template passed to the SAF provider. */
internal fun firstRunCounterSnapshot(root: File): SourceInput =
    SourceInput.read(root, emptyList()).also { snapshot ->
        check(snapshot.omitted.isEmpty() && snapshot.text == FirstRunCounterSources.files) {
            "样例源码与初始模板不一致，已停止离线构建；可以打开工程单独检查"
        }
    }

internal fun requireFirstRunCounterTests(tested: DeviceCompiler.Result?) {
    check(tested != null && tested.stage == "test" && tested.passed && tested.failures == 0 &&
        tested.testsRun == SAMPLE_TEST_COUNT && tested.output.isNotBlank()) {
        tested?.output?.takeIf(String::isNotBlank) ?: "没有取得本次构建的两个 JUnit 测试结果"
    }
}

internal object FirstRunCounterSources {
    private val project = ComposeProjectTemplate(FIRST_RUN_COUNTER_PACKAGE, "AAH 计数器")
    private val path = FIRST_RUN_COUNTER_PACKAGE.replace('.', '/')
    // Keep the ordinary local Build scripts for the edited project. The first-run path never interprets them.
    val files: Map<String, String> = (project.files - project.activityPath) + mapOf(
        "app/src/main/res/values/strings.xml" to source("""
            <resources>
                <string name="app_name">AAH 计数器</string>
                <string name="counter_title">我的计数器</string>
                <string name="counter_add">加 1</string>
            </resources>
        """),
        "app/src/main/kotlin/$path/Counter.kt" to source("""
            package $FIRST_RUN_COUNTER_PACKAGE

            object Counter {
                const val START = 0

                // 编辑这里可改变按钮每次增加的数字。
                fun next(current: Int): Int = current + 1
            }
        """),
        "app/src/main/java/$path/MainActivity.java" to source("""
            package $FIRST_RUN_COUNTER_PACKAGE;

            import android.app.Activity;
            import android.content.res.ColorStateList;
            import android.os.Bundle;
            import android.view.Gravity;
            import android.view.View;
            import android.widget.Button;
            import android.widget.LinearLayout;
            import android.widget.TextView;

            public final class MainActivity extends Activity {
                private static final String STATE_COUNT = "count";
                private int count;
                private TextView value;

                @Override public void onCreate(Bundle state) {
                    super.onCreate(state);
                    count = state == null ? Counter.START : state.getInt(STATE_COUNT, Counter.START);
                    LinearLayout layout = new LinearLayout(this);
                    layout.setOrientation(LinearLayout.VERTICAL);
                    layout.setGravity(Gravity.CENTER);
                    layout.setPadding(dp(24), dp(24), dp(24), dp(24));
                    layout.setBackgroundColor(0xfff7f8fb);

                    TextView title = new TextView(this);
                    title.setText(R.string.counter_title);
                    title.setTextColor(0xff293348);
                    title.setTextSize(21);
                    layout.addView(title, row(0));

                    value = new TextView(this);
                    value.setTextColor(0xff1a2539);
                    value.setTextSize(40);
                    value.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
                    showCount();
                    layout.addView(value, row(16));

                    Button button = new Button(this);
                    button.setText(R.string.counter_add);
                    button.setTextSize(18);
                    button.setAllCaps(false);
                    button.setMinWidth(dp(112));
                    button.setMinimumHeight(dp(48));
                    button.setTextColor(0xffffffff);
                    button.setBackgroundTintList(ColorStateList.valueOf(0xff4156a4));
                    button.setOnClickListener(new View.OnClickListener() {
                        @Override public void onClick(View pressed) {
                            count = Counter.INSTANCE.next(count);
                            showCount();
                        }
                    });
                    layout.addView(button, row(16));
                    setContentView(layout);
                }

                @Override protected void onSaveInstanceState(Bundle state) {
                    state.putInt(STATE_COUNT, count);
                    super.onSaveInstanceState(state);
                }

                private void showCount() { value.setText("Count: " + count); }

                private int dp(int densityIndependent) {
                    return Math.round(densityIndependent * getResources().getDisplayMetrics().density);
                }

                private LinearLayout.LayoutParams row(int top) {
                    LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                    params.topMargin = dp(top);
                    return params;
                }
            }
        """),
        "app/src/test/java/$path/CounterTest.java" to source("""
            package $FIRST_RUN_COUNTER_PACKAGE;

            import org.junit.Test;
            import static org.junit.Assert.assertArrayEquals;
            import static org.junit.Assert.assertEquals;

            public final class CounterTest {
                @Test public void firstTwoClicksGoFromZeroToOneToTwo() {
                    int first = Counter.INSTANCE.next(Counter.START);
                    int second = Counter.INSTANCE.next(first);
                    assertArrayEquals(new int[]{0, 1, 2}, new int[]{Counter.START, first, second});
                }

                @Test public void oneClickIncrementsTheCurrentValue() {
                    assertEquals(42, Counter.INSTANCE.next(41));
                }
            }
        """),
    )

    private fun source(value: String) = value.trimIndent() + "\n"
}
