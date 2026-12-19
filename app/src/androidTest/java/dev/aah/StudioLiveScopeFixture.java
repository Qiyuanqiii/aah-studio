package dev.aah;

import dev.aah.lab.AgentEngineKind;
import dev.aah.lab.AgentToolGate;
import dev.aah.lab.StudioDevelopment;
import dev.aah.lab.StudioLiveTaskScopeKt;
import dev.aah.lab.StudioTaskExecution;
import dev.aah.lab.StudioTaskRecord;
import dev.aah.lab.StudioTaskStore;
import dev.aah.lab.StudioTestScopeResult;
import dev.aah.lab.StudioToolLedger;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;
import kotlin.Unit;
import kotlinx.serialization.json.JsonObject;

/** Binds the device replay to Studio's real durable task and tool ledger. */
final class StudioLiveScopeFixture {
    private final StudioTaskExecution execution;
    private final StudioToolLedger ledger;

    StudioLiveScopeFixture(File workspace, AgentEngineKind engine) throws IOException {
        File file = new File(workspace, "test-only-task.json");
        // Use the durable checkpoint decoder, not a second task engine or a fake approval ledger.
        String checkpoint = String.format(Locale.ROOT, """
            {"mode":"PROJECT","target":"content://fixture/project","endpoint":"https://fixture.invalid/responses",
            "model":"replay","task":"Fix, build and install","status":"RUNNING","restarted":false,
            "history":[],"receipts":[],"run":{"kind":"MODEL","project":"fixture","approval":"AUTO",
            "engine":"%s","limit":48,"minutes":30,"rounds":3,"queued":0,"phase":"ACTIVE","attempt":1,
            "elapsed":0,"requests":0,"tokens":0,"repairs":0,"reason":"","step":"","log":"",
            "pending":{},"executed":{},"child":"","evidence":{}}}
            """, engine.name());
        Files.write(file.toPath(), checkpoint.getBytes(StandardCharsets.UTF_8));
        StudioTaskStore store = new StudioTaskStore(file);
        StudioTaskRecord record = java.util.Objects.requireNonNull(store.load());
        execution = new StudioTaskExecution(store, record, updated -> Unit.INSTANCE);
        ledger = new StudioToolLedger(execution, new StudioDevelopment(execution), () -> Unit.INSTANCE,
            text -> text, (jobId, continuation) -> null);
    }

    AgentToolGate gate() {
        AgentToolGate gate = ledger.coordinator().actor();
        return (name, args, approve, action, continuation) -> gate.invoke(
            name, args, approval -> ledger.before(name, args, "", null, null, null, approval), action, continuation);
    }

    void admit(String name, JsonObject args) {
        execution.enforceLiveToolScope(name, args);
    }

    String adjustment() {
        return execution.getRecord().getRun().getTestsOnly() ? StudioLiveTaskScopeKt.TEST_ONLY_MODEL_UPDATE : null;
    }

    void update(String name, JsonObject args, JsonObject result) {
        ledger.after(name, args, result);
    }

    boolean requestOnlyTests() {
        StudioTaskRecord r = execution.getRecord();
        return execution.requestTestsOnly(r.getChangeId(), r.getRun().getAttempt()) == StudioTestScopeResult.APPLIED;
    }
}
