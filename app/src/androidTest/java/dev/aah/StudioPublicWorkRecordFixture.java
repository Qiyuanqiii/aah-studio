package dev.aah;

import android.content.Context;
import dev.aah.lab.ModelReasoningEffort;
import dev.aah.lab.ModelVault;
import dev.aah.lab.ProviderSettings;
import dev.aah.lab.StudioPublicWorkAttempt;
import dev.aah.lab.StudioPublicWorkState;
import dev.aah.lab.StudioTaskExecution;
import dev.aah.lab.StudioTaskRecord;
import dev.aah.lab.StudioTaskStatus;
import dev.aah.lab.StudioTaskStore;
import dev.aah.lab.StudioTaskTimeline;
import dev.aah.lab.StudioTimelineReceiptKt;
import dev.aah.lab.StudioTimelineState;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;
import kotlin.Unit;
import kotlinx.serialization.json.Json;
import kotlinx.serialization.json.JsonObject;
import org.json.JSONObject;

/** Uses real host receipt interpretation, timeline, and durable store, without running a model. */
final class StudioPublicWorkRecordFixture {
    static final String FIRST = "工作记录失败夹具";
    static final String SECOND = "独立会话成功夹具";
    static final String REPLY = "第二会话的已保存答复";
    static final String SECRET = "synthetic_private_result_marker_no_real_data";
    private static final String ENDPOINT = "https://fixture.invalid";
    private static final String MODEL = "work-record-fixture";

    private StudioPublicWorkRecordFixture() {}

    static File create(Context context) throws Exception {
        File file = new File(context.getFilesDir(), "studio-task.json");
        ModelVault vault = new ModelVault(context);
        if (file.exists() || vault.load() != null) throw new IllegalStateException("Fresh isolated app data required");

        StudioTaskStore store = new StudioTaskStore(file);
        StudioTaskExecution other = start(context, store, SECOND);
        StudioTaskTimeline search = new StudioTaskTimeline();
        observed(search, "search_project", true, SECRET);
        finish(other, search, StudioTaskStatus.COMPLETED, StudioPublicWorkState.PASSED);

        StudioTaskExecution first = start(context, store, FIRST);
        StudioTaskTimeline work = new StudioTaskTimeline();
        observed(work, "read_file", true, SECRET);
        observed(work, "test_project", false,
                new JSONObject().put("status", "failed").put("tests_run", 2).put("failures", 1)
                        .put("hidden_detail", SECRET).toString());
        work.begin(StudioTimelineReceiptKt.studioToolTimelineLabel("build_apk"), StudioTimelineState.RUNNING);
        finish(first, work, StudioTaskStatus.CANCELLED, StudioPublicWorkState.CANCELLED);

        // The activity requires a matching profile to open a model conversation. Both records are terminal,
        // so the intentionally unroutable fixture profile is only used for local scope equality.
        vault.save(new ProviderSettings(ENDPOINT, MODEL, "synthetic-no-real-key", ModelReasoningEffort.DEFAULT, null));
        return file;
    }

    private static StudioTaskExecution start(Context context, StudioTaskStore store, String title) throws IOException {
        Path seed = Files.createTempFile(context.getCacheDir().toPath(), "public-work-", ".json");
        String checkpoint = String.format(Locale.ROOT, """
            {"mode":"CODE","endpoint":"%s/responses","model":"%s","task":"%s","status":"RUNNING","restarted":false,
            "history":[],"receipts":[],"run":{"kind":"MODEL","project":"fixture","approval":"REQUEST",
            "engine":"KOTLIN","limit":48,"minutes":30,"rounds":3,"queued":0,"phase":"ACTIVE","attempt":1,
            "elapsed":0,"requests":0,"tokens":0,"repairs":0,"reason":"","step":"","log":"",
            "pending":{},"executed":{},"child":"","evidence":{}}}
            """, ENDPOINT, MODEL, title);
        Files.write(seed, checkpoint.getBytes(StandardCharsets.UTF_8));
        StudioTaskRecord record = Objects.requireNonNull(new StudioTaskStore(seed.toFile()).load());
        StudioTaskExecution execution = new StudioTaskExecution(store, record, saved -> Unit.INSTANCE);
        execution.start();
        return execution;
    }

    private static void observed(StudioTaskTimeline timeline, String name, boolean ok, String receipt) throws Exception {
        long row = timeline.begin(StudioTimelineReceiptKt.studioToolTimelineLabel(name), StudioTimelineState.RUNNING);
        String wrapped = new JSONObject().put("success", ok).put("contentItems", new org.json.JSONArray()
                .put(new JSONObject().put("text", receipt))).toString();
        JsonObject result = (JsonObject) Json.Default.parseToJsonElement(wrapped);
        var evidence = StudioTimelineReceiptKt.studioToolTimelineOutcome(name, result);
        if (!timeline.finish(row, evidence.getFirst(), evidence.getSecond())) throw new IllegalStateException("Missing fixture row");
    }

    private static void finish(StudioTaskExecution execution, StudioTaskTimeline timeline,
                               StudioTaskStatus status, StudioPublicWorkState outcome) {
        StudioPublicWorkAttempt saved = StudioPublicWorkAttempt.Companion.capture(
                1, timeline.getState().getValue().getRows(), outcome, false);
        if (status == StudioTaskStatus.COMPLETED) {
            execution.complete(REPLY, execution.getRecord().getScope(), null, null, null, saved);
        } else {
            execution.finish(status, "测试夹具在构建返回前取消", saved);
        }
    }
}
