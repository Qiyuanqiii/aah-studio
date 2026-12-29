package dev.aah;

import android.content.Context;
import android.net.Uri;
import android.provider.DocumentsContract;
import dev.aah.lab.AndroidProjectTree;
import dev.aah.lab.ProjectAccessException;
import dev.aah.lab.ProjectChangeJournal;
import dev.aah.lab.RunPhase;
import dev.aah.lab.StudioAgentPendingPrompt;
import dev.aah.lab.StudioCrossProjectToolsKt;
import dev.aah.lab.StudioProjectRoot;
import dev.aah.lab.StudioQueue;
import dev.aah.lab.StudioRunKt;
import dev.aah.lab.StudioTaskProjects;
import dev.aah.lab.StudioTaskRecord;
import dev.aah.lab.StudioTaskStore;
import dev.aah.lab.StudioTestScopeResult;
import dev.aah.lab.StudioTurnAttachments;
import java.io.File;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.util.Objects;
import java.util.UUID;
import kotlin.Unit;
import kotlin.jvm.functions.Function0;
import okhttp3.OkHttpClient;
import org.json.JSONObject;
import static org.junit.Assert.*;

/** Access Kotlin-internal APIs without exposing any replay switch in production. */
final class StudioQueueProjectFixture implements AutoCloseable {
    private final StudioQueue queue;
    private final Field shared;
    private final Object previous;
    private StudioTaskProjects roster;
    private StudioTaskRecord submitted;

    StudioQueueProjectFixture(Context app, Function0<OkHttpClient.Builder> client) throws Exception {
        queue = new StudioQueue(app, client);
        assertTrue("Only run on an idle, disposable installation", queue.getStore().tasks().stream()
                .noneMatch(r -> !StudioRunKt.getPhase(r).getEnded()));
        // The unmodified activity and foreground service must resolve the same queue.
        shared = StudioQueue.class.getDeclaredField("shared");
        shared.setAccessible(true);
        previous = shared.get(null);
        shared.set(null, queue);
    }

    void requireFixtureRoots() {
        roster = Objects.requireNonNull(queue.getProject().freezeTaskProjects(queue.getProject().getUri()));
        assertEquals(1, roster.getSecondary().size());
        for (int i = 0; i < 2; i++) {
            StudioProjectRoot r = root(i);
            assertEquals("Sample", r.getName());
            assertEquals(DocumentsContract.buildTreeDocumentUri("com.android.externalstorage.documents",
                    "primary:Documents/AAH011-" + (i == 0 ? "A" : "B") + "/Sample").toString(), r.getUri());
        }
        assertNotEquals(id(0), id(1));
    }

    private StudioProjectRoot root(int i) { return i == 0 ? roster.getPrimary() : roster.getSecondary().get(0); }
    String id(int i) { return root(i).getId(); }

    private AndroidProjectTree tree(int i) {
        StudioProjectRoot r = queue.getProject().validateTaskProject(roster, id(i));
        return new AndroidProjectTree(queue.getApp(), Uri.parse(r.getUri()));
    }

    void seed(int i, String appId, String path, String source, String changed, String testPath, String test) {
        AndroidProjectTree project = tree(i);
        if (project.listFiles("").isEmpty()) {
            project.initializeProject(appId, "Sample");
            project.writeFile(path, source, false);
            project.writeFile(testPath, test, false);
        } else {
            // Repeated runs may reset only the exact two known fixture texts.
            assertEquals(test, project.readFile(testPath));
            String actual = project.readFile(path);
            if (!source.equals(actual)) {
                assertEquals(changed, actual);
                project.writeFile(path, source, false);
            }
        }
        assertEquals(source, project.readFile(path));
    }

    String read(int i, String path) { return tree(i).readFile(path); }

    private StudioTaskRecord input(String engine, String task, String target, boolean interrupted) throws Exception {
        JSONObject run = new JSONObject("""
            {"kind":"MODEL","project":"Sample","approval":"FULL","limit":24,"minutes":15,"rounds":0,
             "phase":"QUEUED","attempt":0,"elapsed":0,"requests":0,"tokens":0,"repairs":0,"reason":"","step":"",
             "log":"","pending":{},"executed":{},"child":"","evidence":{}}
            """).put("engine", engine).put("queued", System.currentTimeMillis());
        if (target == null) run.put("project", "本机").put("approval", "AUTO");
        JSONObject turn = new JSONObject().put("mode", target == null ? "CODE" : "PROJECT").put("target", target)
                .put("endpoint", "https://fixture.invalid/v1/responses").put("model", "replay")
                .put("sessionId", UUID.randomUUID().toString()).put("changeId", UUID.randomUUID().toString())
                .put("task", task).put("status", "RUNNING").put("restarted", false)
                .put("history", new org.json.JSONArray()).put("receipts", new org.json.JSONArray()).put("run", run);
        if (interrupted) {
            turn.put("projects", new JSONObject(roster.toJson().toString()));
            run.put("phase", "ACTIVE").put("attempt", 1)
                    .put("pending", new JSONObject().put("uncertain", id(1) + " · apply_project_patch"));
        }
        File file = File.createTempFile("queue-input-", ".json", queue.getApp().getCacheDir());
        try {
            Files.write(file.toPath(), turn.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return Objects.requireNonNull(new StudioTaskStore(file).load());
        } finally {
            Files.deleteIfExists(file.toPath());
        }
    }

    Runnable prepareCode(String engine, String task) throws Exception {
        StudioTaskRecord record = input(engine, task, null, false);
        assertTrue("Only prior offline runs in this private workspace are allowed",
                queue.getStore().tasks().stream().allMatch(r -> record.getScope().equals(r.getScope())));
        return () -> submitted = queue.submit(record, new StudioTurnAttachments(), false);
    }

    Runnable prepare(String engine, String task) throws Exception {
        // Only the production submit path may freeze the roster of a new turn.
        StudioTaskRecord record = input(engine, task, root(0).getUri(), false);
        return () -> {
            StudioTurnAttachments attachment = new StudioTurnAttachments(
                    Uri.parse(root(0).getUri()), "counter.txt", null, null, "", null);
            assertThrows(IllegalArgumentException.class, () -> queue.submit(record, attachment, false));
            assertNull(queue.getStore().load(record.getScope(), record.getSessionId()));
            submitted = queue.submit(record, new StudioTurnAttachments(), false);
            assertEquals(roster, submitted.getProjects());
        };
    }

    void interruptAfterWrite(String task, String path, String changed) throws Exception {
        // Persist the exact gap between an actual SAF write and the missing host completion receipt.
        submitted = queue.getStore().start(input("KOTLIN", task, root(0).getUri(), true));
        AndroidProjectTree target = tree(1);
        ProjectChangeJournal journal = new ProjectChangeJournal(new File(queue.getApp().getFilesDir(), "project-changes"));
        new AndroidProjectTree(queue.getApp(), target.getUri(),
                journal.edit(target.getJournalKey(), submitted.getChangeId(), task)).writeFile(path, changed, false);
    }

    void testsOnly() {
        int attempt = saved().getRun().getAttempt();
        assertEquals(StudioTestScopeResult.APPLIED, queue.requestTestsOnly(submitted.getChangeId(), attempt));
    }

    void assertSecondaryReserved() {
        assertTrue(queue.projectReserved(root(0).getUri()));
        assertTrue(queue.projectReserved(root(1).getUri()));
        assertThrows(ProjectAccessException.class, () -> queue.withProjectWrite(root(1).getUri(), () -> {
            fail("A manual write got past the active secondary reservation");
            return Unit.INSTANCE;
        }));
    }

    String prompt() {
        StudioAgentPendingPrompt prompt = queue.getInteractions().getPending().getValue();
        if (prompt == null) return null;
        assertEquals(submitted.getChangeId(), prompt.getChangeId());
        return prompt.getId();
    }

    boolean review(String id, boolean approve) { return queue.getInteractions().reviewPlan(id, approve); }
    boolean answer(String id, String text) { return queue.getInteractions().answerQuestion(id, null, text); }
    void resume(boolean extra) { queue.resume(submitted.getChangeId(), false, extra); }

    private StudioTaskRecord saved() {
        StudioTaskRecord record = Objects.requireNonNull(queue.getStore().load(submitted.getScope(), submitted.getSessionId()));
        assertEquals(submitted.getChangeId(), record.getChangeId());
        assertEquals(roster, record.getProjects());
        return record;
    }

    String phaseWhenIdle() {
        if (queue.getActive().getValue() != null) return null;
        RunPhase phase = StudioRunKt.getPhase(saved());
        return phase.getGroup() == 0 ? null : phase.name();
    }

    String state() { return saved().getRun().json().toString(); }
    String tests(int i) { return StudioCrossProjectToolsKt.currentCrossProjectTests(saved().getRun(), id(i)); }
    void assertReleased() { assertFalse(queue.projectReserved(root(1).getUri())); }

    @Override public void close() throws Exception {
        try {
            if (submitted != null && !StudioRunKt.getPhase(saved()).getEnded()) queue.cancel(submitted.getChangeId());
        } finally {
            shared.set(null, previous);
        }
    }
}
