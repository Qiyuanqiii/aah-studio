package dev.aah;

import android.content.Context;
import dev.aah.lab.ModelReasoningEffort;
import dev.aah.lab.ModelVault;
import dev.aah.lab.StudioDeviceAction;
import dev.aah.lab.StudioLiveProgress;
import dev.aah.lab.StudioQueue;
import dev.aah.lab.ProviderSettings;
import dev.aah.lab.StudioPublicWorkAttempt;
import dev.aah.lab.StudioPublicWorkState;
import dev.aah.lab.StudioTaskExecution;
import dev.aah.lab.StudioTaskRecord;
import dev.aah.lab.StudioTaskStatus;
import dev.aah.lab.StudioTaskStore;
import dev.aah.lab.StudioTaskTimeline;
import dev.aah.lab.StudioTimelineEntry;
import dev.aah.lab.StudioTimelineReceiptKt;
import dev.aah.lab.StudioTimelineState;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import kotlin.Unit;
import kotlinx.coroutines.flow.MutableStateFlow;
import kotlinx.serialization.json.Json;
import kotlinx.serialization.json.JsonObject;
import org.json.JSONObject;

/** Uses real host receipt interpretation, timeline, and durable store, without running a model. */
final class StudioPublicWorkRecordFixture {
    static final String ARCHIVED = "同对话已归档回合";
    static final String ARCHIVED_REPLY = "归档回合答复";
    static final String FIRST = "工作记录失败夹具";
    static final String SECOND = "同对话最新回合";
    static final String REPLY = "第二会话的已保存答复";
    static final String SECRET = "synthetic_private_result_marker_no_real_data";
    static final String CHRONICLE_FIRST = "历史工作会话 第一轮";
    static final String CHRONICLE_SECOND = "历史工作会话 第二轮";
    static final String CHRONICLE_THIRD = "历史工作会话 第三轮";
    static final String CHRONICLE_FOURTH = "历史工作会话 第四轮";
    static final String ISOLATED = "独立隔离会话";
    static final String LIVE = "实时长工作记录夹具";
    static final String FOURTH_REPLY = "第四轮合成答复";
    static final String ISOLATED_REPLY = "独立会话合成答复";
    static final String CLIPPED_TITLE = "Clipped quote fixture";
    static final String CLIPPED_PROMPT = CLIPPED_TITLE + "\nline two\nline three\nline four\nline five\nsix hidden";
    private static final String ENDPOINT = "https://fixture.invalid";
    private static final String MODEL = "work-record-fixture";

    private StudioPublicWorkRecordFixture() {}

    // Snapshot the actual persisted queue (including archived turns) without running any provider.
    static java.util.List<String> taskIdentitySnapshot(Context context) {
        java.util.List<String> rows = new java.util.ArrayList<>();
        for (StudioTaskRecord task : new StudioTaskStore(new File(context.getFilesDir(), "studio-task.json")).tasks()) {
            rows.add(task.getChangeId() + "|" + task.getStatus().name() + "|" + task.getTask());
        }
        java.util.Collections.sort(rows);
        return rows;
    }

    static File create(Context context) throws Exception {
        File file = new File(context.getFilesDir(), "studio-task.json");
        ModelVault vault = new ModelVault(context);
        if (file.exists() || new File(context.getFilesDir(), "task-history").exists()
                || new File(context.getFilesDir(), "studio-conversation-display-v1").exists()
                || !context.getSharedPreferences("encrypted_model_settings", Context.MODE_PRIVATE).getAll().isEmpty()
                || !context.getSharedPreferences("encrypted_chatgpt_accounts", Context.MODE_PRIVATE).getAll().isEmpty()
                || vault.load() != null) {
            throw new IllegalStateException("Fresh isolated app data required; the fixture will not overwrite it");
        }

        StudioTaskStore store = new StudioTaskStore(file);
        StudioTaskExecution archived = start(context, store, ARCHIVED);
        var fixtureRun = archived.getRecord().getRun();
        StudioTaskTimeline old = new StudioTaskTimeline();
        observed(old, "prepare_archived_fixture", true, SECRET);
        observed(old, "build_apk", true, SECRET);
        finish(archived, old, StudioTaskStatus.COMPLETED, StudioPublicWorkState.PASSED, ARCHIVED_REPLY);
        StudioTaskRecord previous = archived.getRecord();
        StudioTaskRecord next = previous.forNext(SECOND, previous.getScope(), false);
        // Keep production forNext's session/parent IDs; seed only a run for the synthetic continuation.
        StudioTaskRecord continuing = next.copy(
                next.getScope(), next.getTask(), next.getStatus(), next.getRestarted(), next.getSideEffect(),
                next.getHistory(), next.getReceipts(), next.getChangeId(), next.getSessionId(), next.getUpdatedAtMillis(),
                next.getGradleJobs(), next.getSessionTitle(), next.getPreviousChangeId(), next.getAgentProgress(),
                next.getDelivery(), next.getMemory(), next.getHasTurnAttachments(), next.getEndNote(),
                fixtureRun, next.getPublicWork(), next.getProjects());
        StudioTaskExecution other = new StudioTaskExecution(store, continuing, saved -> Unit.INSTANCE);
        other.start();
        StudioTaskTimeline search = new StudioTaskTimeline();
        observed(search, "search_project", true, SECRET);
        finish(other, search, StudioTaskStatus.COMPLETED, StudioPublicWorkState.PASSED, REPLY);

        StudioTaskExecution first = start(context, store, FIRST);
        StudioTaskTimeline work = new StudioTaskTimeline(entry -> {
            store.recordDisplayWork(first.getRecord(), 1, entry);
            return Unit.INSTANCE;
        });
        // The legacy preview saves 24 rows, while the conversation can page to all 26 retained ones.
        observed(work, "list_project_files", true, SECRET);
        observed(work, "search_project", true, SECRET);
        observed(work, "read_project_lines", true, SECRET);
        for (int step = 0; step < 20; step++) observed(work, "git_status", true, SECRET);
        observed(work, "read_current_screen", true, SECRET);
        observed(work, "test_project", false,
                new JSONObject().put("status", "failed").put("tests_run", 2).put("failures", 1)
                        .put("hidden_detail", SECRET).toString());
        work.begin(StudioTimelineReceiptKt.studioToolTimelineLabel("build_apk"), StudioTimelineState.RUNNING);
        finish(first, work, StudioTaskStatus.CANCELLED, StudioPublicWorkState.CANCELLED, "");

        // The activity requires a matching profile to open a model conversation. Both records are terminal,
        // so the intentionally unroutable fixture profile is only used for local scope equality.
        vault.save(new ProviderSettings(ENDPOINT, MODEL, "synthetic-no-real-key", ModelReasoningEffort.DEFAULT, null));
        return file;
    }

    static File createChronicle(Context context) throws Exception {
        return createChronicle(context, ISOLATED_REPLY);
    }

    static File createChronicle(Context context, String isolatedReply) throws Exception {
        return createChronicle(context, isolatedReply, false);
    }

    static File createMessageSelectionFixture(Context context) throws Exception {
        return createChronicle(context, ISOLATED_REPLY, true);
    }

    private static File createChronicle(Context context, String isolatedReply, boolean withClippedPrompt) throws Exception {
        File file = new File(context.getFilesDir(), "studio-task.json");
        ModelVault vault = new ModelVault(context);
        if (file.exists() || new File(context.getFilesDir(), "task-history").exists()
                || new File(context.getFilesDir(), "studio-conversation-display-v1").exists()
                || !context.getSharedPreferences("encrypted_model_settings", Context.MODE_PRIVATE).getAll().isEmpty()
                || !context.getSharedPreferences("encrypted_chatgpt_accounts", Context.MODE_PRIVATE).getAll().isEmpty()
                || vault.load() != null) {
            throw new IllegalStateException("Fresh isolated app data required; the fixture will not overwrite it");
        }
        StudioTaskStore store = new StudioTaskStore(file);
        StudioTaskExecution first = start(context, store, CHRONICLE_FIRST);
        var template = first.getRecord().getRun();
        StudioTaskTimeline firstSteps = new StudioTaskTimeline();
        for (int index = 1; index <= 26; index++) {
            String name = index == 1 ? "list_project_files" : index == 26 ? "build_apk" : "git_status";
            String label = StudioTimelineReceiptKt.studioToolTimelineLabel(name);
            store.recordDisplayWork(first.getRecord(), 1,
                    new StudioTimelineEntry(index, label, StudioTimelineState.PASSED, SECRET, null, null));
            observed(firstSteps, name, true, SECRET);
        }
        finish(first, firstSteps, StudioTaskStatus.COMPLETED, StudioPublicWorkState.PASSED, "第一轮合成答复");
        StudioTaskRecord previous = first.getRecord();
        String[] prompts = {CHRONICLE_SECOND, CHRONICLE_THIRD, CHRONICLE_FOURTH};
        String[] answers = {"第二轮合成答复", "第三轮合成答复", FOURTH_REPLY};
        String[] tools = {"read_project_lines", "search_project", "build_apk"};
        for (int round = 0; round < prompts.length; round++) {
            StudioTaskRecord next = previous.forNext(prompts[round], previous.getScope(), false);
            StudioTaskRecord continuing = next.copy(
                    next.getScope(), next.getTask(), next.getStatus(), next.getRestarted(), next.getSideEffect(),
                    next.getHistory(), next.getReceipts(), next.getChangeId(), next.getSessionId(), next.getUpdatedAtMillis(),
                    next.getGradleJobs(), next.getSessionTitle(), next.getPreviousChangeId(), next.getAgentProgress(),
                    next.getDelivery(), next.getMemory(), next.getHasTurnAttachments(), next.getEndNote(),
                    template, next.getPublicWork(), next.getProjects());
            StudioTaskExecution execution = new StudioTaskExecution(store, continuing, saved -> Unit.INSTANCE);
            execution.start();
            StudioTaskTimeline work = new StudioTaskTimeline();
            String label = StudioTimelineReceiptKt.studioToolTimelineLabel(tools[round]);
            store.recordDisplayWork(execution.getRecord(), 1,
                    new StudioTimelineEntry(1L, label, StudioTimelineState.PASSED, SECRET, null, null));
            observed(work, tools[round], true, SECRET);
            finish(execution, work, StudioTaskStatus.COMPLETED, StudioPublicWorkState.PASSED, answers[round]);
            previous = execution.getRecord();
        }
        if (withClippedPrompt) {
            StudioTaskExecution clipped = start(context, store, CLIPPED_PROMPT);
            StudioTaskTimeline clippedSteps = new StudioTaskTimeline();
            observed(clippedSteps, "read_skill", true, SECRET);
            finish(clipped, clippedSteps, StudioTaskStatus.COMPLETED, StudioPublicWorkState.PASSED, "Offline fixture reply");
        }
        StudioTaskExecution isolated = start(context, store, ISOLATED);
        StudioTaskTimeline isolatedSteps = new StudioTaskTimeline();
        observed(isolatedSteps, "read_skill", true, SECRET);
        finish(isolated, isolatedSteps, StudioTaskStatus.COMPLETED, StudioPublicWorkState.PASSED, isolatedReply);
        vault.save(new ProviderSettings(ENDPOINT, MODEL, "synthetic-no-real-key", ModelReasoningEffort.DEFAULT, null));
        return file;
    }

    static final String DEVICE_RECEIPT_TITLE = "设备回执离线示例";

    /** Add only to the exact disposable profile already seeded by the dedicated message fixture. */
    static void addDeviceReceiptExample(Context context, boolean seed) throws Exception {
        var profile = new ModelVault(context).load();
        var file = new File(context.getFilesDir(), "studio-task.json");
        if (profile == null || !ENDPOINT.equals(profile.getBase()) || !MODEL.equals(profile.getModel())
                || !"synthetic-no-real-key".equals(profile.getKey()) || !file.isFile()) {
            throw new IllegalStateException("Existing isolated offline fixture required");
        }
        String before = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        if (!before.contains(ISOLATED) || before.contains(DEVICE_RECEIPT_TITLE) == seed) {
            throw new IllegalStateException("Not the isolated device-receipt fixture for this pass");
        }
        if (!seed) return; // read the existing isolated record, never dispatch or create it again
        var store = new StudioTaskStore(file);
        var execution = start(context, store, DEVICE_RECEIPT_TITLE);
        var timeline = new StudioTaskTimeline(entry -> {
            store.recordDisplayWork(execution.getRecord(), 1, entry);
            return Unit.INSTANCE;
        });
        String pkg = "org.example.syntheticprivate";
        for (String status : new String[] {"OPENED", "OPEN_NOT_VERIFIED", "HANDED_OFF"}) {
            var action = StudioDeviceAction.OPEN;
            long row = timeline.begin(action.getKind().getTitle(), StudioTimelineState.RUNNING);
            String payload = new JSONObject().put("status", status).put("app", pkg)
                    .put("returned_to_aah", false).toString();
            String wire = new JSONObject().put("success", true).put("contentItems", new org.json.JSONArray()
                    .put(new JSONObject().put("type", "inputText").put("text", payload))).toString();
            var state = action.hostOutcome((JsonObject) Json.Default.parseToJsonElement(wire));
            if (!timeline.finish(row, state)) throw new IllegalStateException("Missing device receipt");
        }
        finish(execution, timeline, StudioTaskStatus.COMPLETED, StudioPublicWorkState.PASSED, "离线示例已保存。");
        if (new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).contains(pkg)) throw new IllegalStateException("Private target leaked");
    }

    static LiveChronicle workWhileOpen(Context context) throws Exception {
        var settings = new ModelVault(context).load();
        if (settings == null || !settings.getModel().equals(MODEL) || !settings.getBase().equals(ENDPOINT)
                || !settings.getKey().equals("synthetic-no-real-key")) {
            throw new IllegalStateException("Expected the existing isolated synthetic profile");
        }
        return new LiveChronicle(context);
    }

    /** Real chronology API and real UI state flow; never registers or starts a model job/service. */
    static final class LiveChronicle implements AutoCloseable {
        final StudioQueue queue;
        final StudioTaskExecution execution;
        final StudioTaskTimeline timeline;
        final List<StudioTaskRecord> previousRecords;
        final MutableStateFlow<StudioLiveProgress> live;

        @SuppressWarnings("unchecked")
        LiveChronicle(Context context) throws Exception {
            queue = StudioQueue.Companion.get(context);
            if (queue.getActive().getValue() != null) throw new IllegalStateException("Expected idle QA");
            var field = StudioQueue.class.getDeclaredField("_liveProgress");
            field.setAccessible(true);
            live = (MutableStateFlow<StudioLiveProgress>) field.get(queue);
            if (live.getValue() != null) throw new IllegalStateException("Expected an empty live UI channel");
            previousRecords = queue.getRecords().getValue();
            execution = start(context, queue.getStore(), LIVE);
            if (!queue.getActive().compareAndSet(null, execution)) throw new IllegalStateException("Unexpected active job");
            List<StudioTaskRecord> view = new ArrayList<>(previousRecords);
            view.add(execution.getRecord());
            queue.getRecords().setValue(view);
            timeline = new StudioTaskTimeline(entry -> {
                queue.getStore().recordDisplayWork(execution.getRecord(), 1, entry);
                return Unit.INSTANCE;
            });
            observed(timeline, "list_project_files", true, SECRET);
            for (int i = 0; i < 3; i++) observed(timeline, "git_status", true, SECRET);
            publish();
        }

        void appendWithoutClosing() throws Exception {
            // Put one distinguishable host operation between the original open page and the rolling preview.
            observed(timeline, "verify_project_ui", true, "{}");
            for (int i = 0; i < 25; i++) {
                int row = 6 + i;
                if (row == 15 || row == 16) {
                    observed(timeline, "test_project", true, new JSONObject().put("status", "passed")
                            .put("tests_run", 100 + row).put("failures", 0).toString());
                } else {
                    observed(timeline, "git_status", true, SECRET);
                }
            }
            observed(timeline, "build_apk", true, SECRET);
            publish();
        }

        private void publish() {
            live.setValue(new StudioLiveProgress(execution.getRecord().getChangeId(), 1, timeline.getState().getValue()));
        }

        @Override public void close() {
            live.setValue(null);
            queue.getActive().compareAndSet(execution, null);
            execution.finish(StudioTaskStatus.CANCELLED, "合成验收结束", null);
            queue.getRecords().setValue(previousRecords);
        }
    }

    private static StudioTaskExecution start(Context context, StudioTaskStore store, String title) throws IOException {
        Path seed = Files.createTempFile(context.getCacheDir().toPath(), "public-work-", ".json");
        String checkpoint = String.format(Locale.ROOT, """
            {"mode":"CODE","endpoint":"%s/responses","model":"%s","task":%s,"status":"RUNNING","restarted":false,
            "history":[],"receipts":[],"run":{"kind":"MODEL","project":"fixture","approval":"REQUEST",
            "engine":"KOTLIN","limit":48,"minutes":30,"rounds":3,"queued":0,"phase":"ACTIVE","attempt":1,
            "elapsed":0,"requests":0,"tokens":0,"repairs":0,"reason":"","step":"","log":"",
            "pending":{},"executed":{},"child":"","evidence":{}}}
            """, ENDPOINT, MODEL, JSONObject.quote(title));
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
        if (!timeline.finish(row, evidence.getState(), evidence.getDetail(), evidence.getJunit())) throw new IllegalStateException("Missing fixture row");
    }

    private static void finish(StudioTaskExecution execution, StudioTaskTimeline timeline,
                               StudioTaskStatus status, StudioPublicWorkState outcome, String reply) {
        StudioPublicWorkAttempt saved = StudioPublicWorkAttempt.Companion.capture(
                1, timeline.getState().getValue().getRows(), outcome, false);
        if (status == StudioTaskStatus.COMPLETED) {
            execution.complete(reply, execution.getRecord().getScope(), null, null, null, saved);
        } else {
            execution.finish(status, "测试夹具在构建返回前取消", saved);
        }
    }
}
