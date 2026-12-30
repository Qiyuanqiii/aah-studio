package dev.aah;

import android.content.Context;
import android.content.Intent;
import android.content.ContentValues;
import android.database.sqlite.SQLiteDatabase;
import android.provider.CalendarContract.Events;
import dev.aah.lab.*;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.io.File;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Collections;
import java.util.Objects;
import org.json.JSONObject;
import kotlin.Unit;
import kotlin.coroutines.Continuation;
import kotlinx.serialization.json.Json;
import kotlinx.serialization.json.JsonObject;

/** Offline preview and durable task snapshots. No scheduler, model, real Provider or external launch. */
final class StudioCalendarConfirmationFixture {
    static final String WAITING = "Offline calendar awaiting confirmation";
    static final String REJECTED = "Offline calendar rejected title";
    private static final Clock clock = Clock.fixed(Instant.parse("2026-12-30T15:59:00Z"), ZoneId.of("Asia/Shanghai"));
    private static final List<String> known = Collections.singletonList("fixture-local-key");

    static Object request(Context context, JsonObject args, Continuation<? super String> cont) {
        StudioApprovalPrompt prompt = StudioCalendarResultsKt.calendarCreatePrompt(
            CalendarApprovalPlan.Companion.prepare(args, clock, known));
        return StudioQueue.Companion.get(context).foreground().requestApproval$engine_lab(prompt, cont);
    }

    /** Reopen real checkpoints from a temporary store, then show only their snapshots. */
    static AutoCloseable showTaskDetails(Context app, JsonObject args) throws Exception {
        StudioQueue queue = StudioQueue.Companion.get(app);
        if (queue.getActive().getValue() != null || !queue.getRecords().getValue().isEmpty()) {
            throw new IllegalStateException("Expected a fresh idle disposable fixture");
        }
        File dir = Files.createTempDirectory(app.getCacheDir().toPath(), "calendar-status-").toFile();
        StudioTaskStore store = new StudioTaskStore(new File(dir, "tasks.json"));
        StudioTaskExecution waits = start(dir, store, WAITING);
        var prompt = StudioCalendarResultsKt.calendarCreatePrompt(
            StudioCalendarRecoveryKt.proposeCalendar(waits.getRecord().getRun(), args, clock, known));
        StudioCalendarResultsKt.waitForApproval(waits, prompt);
        StudioTaskExecution refuses = start(dir, store, REJECTED);
        var badArgs = new java.util.LinkedHashMap<>(args);
        badArgs.put("title", Json.Default.parseToJsonElement("\"sk-synthetic-only\""));
        try {
            StudioCalendarRecoveryKt.proposeCalendar(refuses.getRecord().getRun(), new JsonObject(badArgs), clock, known);
            throw new AssertionError("Expected sensitive calendar rejection");
        } catch (CalendarCredentialRejected denied) {
            var observer = new StudioMainToolResults(line -> {
                StudioCalendarResultsKt.recordRunnerLine(refuses, line);
                return Unit.INSTANCE;
            }, (name, fields, result) -> {
                throw new AssertionError("Rejected input must not settle a dispatched result");
            });
            observer.calendarRejectedBeforeDispatch();
        }
        StudioTaskStore reopened = new StudioTaskStore(new File(dir, "tasks.json"));
        StudioTaskRecord waiting = Objects.requireNonNull(reopened.load(waits.getRecord().getScope(), waits.getRecord().getSessionId()));
        StudioTaskRecord rejected = Objects.requireNonNull(reopened.load(refuses.getRecord().getScope(), refuses.getRecord().getSessionId()));
        if (!waiting.getRun().getPending().isEmpty() || !rejected.getRun().getPending().isEmpty() ||
                !waiting.getRun().getExecuted().isEmpty() || !rejected.getRun().getExecuted().isEmpty() ||
                !waiting.getRun().getReason().equals(StudioCalendarResultsKt.CALENDAR_APPROVAL_WAIT) ||
                !waiting.getRun().getStep().equals(StudioCalendarResultsKt.CALENDAR_APPROVAL_TITLE) ||
                !rejected.getRun().getStep().equals(StudioCalendarResultsKt.CALENDAR_SENSITIVE_LOG) ||
                rejected.getRun().getLog().contains("sk-synthetic-only")) {
            throw new AssertionError("Unexpected durable calendar state");
        }
        List<StudioTaskRecord> rows = Arrays.asList(waiting, rejected);
        if (!queue.getRecords().compareAndSet(Collections.emptyList(), rows)) {
            throw new IllegalStateException("Fixture queue changed");
        }
        return () -> {
            if (!queue.getRecords().compareAndSet(rows, Collections.emptyList())) {
                throw new IllegalStateException("Fixture task list changed");
            }
        };
    }

    private static StudioTaskExecution start(File dir, StudioTaskStore store, String title) throws Exception {
        File seed = File.createTempFile("calendar-seed-", ".json", dir);
        String json = """
            {"mode":"CODE","endpoint":"https://example.invalid/responses","model":"offline-calendar",
             "task":%s,"status":"RUNNING","restarted":false,"history":[],"receipts":[],
             "run":{"kind":"MODEL","project":"","approval":"REQUEST","engine":"KOTLIN","deviceAssistant":true,
             "limit":48,"minutes":30,"rounds":3,"queued":0,"phase":"ACTIVE","attempt":1,
             "elapsed":0,"requests":0,"tokens":0,"repairs":0,"reason":"","step":"","log":"",
             "pending":{},"executed":{},"child":"","evidence":{}}}
            """.formatted(JSONObject.quote(title));
        Files.write(seed.toPath(), json.getBytes(StandardCharsets.UTF_8));
        StudioTaskRecord record = Objects.requireNonNull(new StudioTaskStore(seed).load());
        var run = new StudioTaskExecution(store, record, saved -> Unit.INSTANCE);
        run.start();
        return run;
    }

    /** Production selection against in-memory SQL, never the real Calendar Provider. */
    static void verifyAgendaSelection() {
        var query = DeviceCalendarToolsKt.calendarAgendaQuery(42);
        try (SQLiteDatabase db = SQLiteDatabase.create(null)) {
            db.execSQL("CREATE TABLE fixture (_id INTEGER, " + Events.CALENDAR_ID + " INTEGER, " +
                    Events.UID_2445 + " TEXT, " + Events.DELETED + " INTEGER, " + Events.STATUS + " INTEGER)");
            for (int i = 1; i <= 7; i++) {
                ContentValues row = new ContentValues();
                row.put("_id", i);
                row.put(Events.CALENDAR_ID, i == 5 ? 43 : 42);
                row.put(Events.UID_2445, i == 6 ? "other/fixture" : "aah-calendar/fixture-" + i);
                row.put(Events.DELETED, i == 4 ? 1 : 0);
                if (i != 7) row.put(Events.STATUS, i == 2 ? Events.STATUS_TENTATIVE :
                        i == 3 ? Events.STATUS_CANCELED : Events.STATUS_CONFIRMED);
                db.insertOrThrow("fixture", null, row);
            }
            try (var rows = db.query("fixture", new String[] {"_id"}, query.getSelection(), query.getArguments(),
                    null, null, "_id")) {
                if (!rows.moveToNext() || rows.getInt(0) != 1 || !rows.moveToNext() || rows.getInt(0) != 2 || rows.moveToNext()) {
                    throw new AssertionError("Agenda must include only owned, active confirmed and tentative events");
                }
            }
        }
    }

    static Intent viewIntent(long syntheticRowId) { return StudioCalendarResultsKt.calendarEventViewIntent(syntheticRowId); }
}
