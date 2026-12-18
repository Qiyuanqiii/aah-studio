package dev.aah;

import android.content.Context;
import android.content.SharedPreferences;
import dev.aah.lab.ModelReasoningEffort;
import dev.aah.lab.ModelVault;
import dev.aah.lab.ProviderSettings;
import dev.aah.lab.StudioProviderSummaryPresentation;
import dev.aah.lab.StudioTaskRecord;
import dev.aah.lab.StudioTaskStore;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import java.util.Objects;

/** Only androidTest: synthetic completed conversation and the real presentation flow, no provider or task dispatch. */
final class StudioProviderSummaryVisualFixture {
    static final String FAKE_KEY = "synthetic-ui-fixture-no-provider-key";
    static final String SUMMARY = "Synthetic recap: checked the layout and verified all tests.";
    private static final String BASE = "https://api.openai.com/v1";
    private static final String MODEL = "gpt-6.3-astra";
    private static final String TITLE = "Synthetic summary visual fixture";
    private static final String REPLY = "Synthetic final reply.";

    private StudioProviderSummaryVisualFixture() {}

    static AutoCloseable show(Context app) throws Exception {
        File task = new File(app.getFilesDir(), "studio-task.json");
        File trace = new File(app.getFilesDir(), "last-task.txt");
        SharedPreferences recent = app.getSharedPreferences("studio-last-task", Context.MODE_PRIVATE);
        StudioProviderSummaryPresentation presentation = StudioProviderSummaryPresentation.INSTANCE;
        if (task.exists() || trace.exists() || !recent.getAll().isEmpty() || presentation.getCurrent().getValue() != null) {
            throw new IllegalStateException("An empty test conversation is required");
        }

        // Seed only a completed record on disk. The RUNNING record exists temporarily in the fixture,
        // solely so the published card is tagged with a valid change ID and attempt.
        File seed = File.createTempFile("summary-visual-seed", ".json", app.getCacheDir());
        StudioTaskRecord draft;
        try {
            String checkpoint = String.format(Locale.ROOT, """
                {"mode":"CODE","endpoint":"%s/responses","model":"%s","task":"%s","status":"RUNNING","restarted":false,
                "history":[],"receipts":[],"run":{"kind":"MODEL","project":"fixture","approval":"REQUEST",
                "engine":"KOTLIN","limit":48,"minutes":30,"rounds":3,"queued":0,"phase":"ACTIVE","attempt":1,
                "elapsed":0,"requests":0,"tokens":0,"repairs":0,"reason":"","step":"","log":"",
                "pending":{},"executed":{},"child":"","evidence":{}}}
                """, BASE, MODEL, TITLE);
            Files.write(seed.toPath(), checkpoint.getBytes(StandardCharsets.UTF_8));
            draft = Objects.requireNonNull(new StudioTaskStore(seed).load());
        } finally {
            Files.deleteIfExists(seed.toPath());
        }
        AutoCloseable cleanup = () -> {
            presentation.clear();
            if (task.isFile() && Objects.equals(new StudioTaskStore(task).load().getChangeId(), draft.getChangeId())) {
                Files.delete(task.toPath());
            }
            if (trace.isFile() && TITLE.equals(new String(Files.readAllBytes(trace.toPath()), StandardCharsets.UTF_8))) {
                Files.delete(trace.toPath());
            }
            if (TITLE.equals(recent.getString("title", null)) &&
                    !recent.edit().remove("title").remove("mode").remove("reply").commit()) {
                throw new IllegalStateException("Could not restore test session preferences");
            }
        };
        try {
            new ModelVault(app).save(new ProviderSettings(BASE, MODEL, FAKE_KEY, ModelReasoningEffort.DEFAULT, null, true));
            new StudioTaskStore(task).save(draft.complete(REPLY, draft.getScope()));
            Files.write(trace.toPath(), TITLE.getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE_NEW);
            if (!recent.edit().putString("title", TITLE).putString("mode", "CODE").putString("reply", REPLY).commit()) {
                throw new IllegalStateException("Could not prepare the synthetic last conversation");
            }
            presentation.begin(draft, 1);
            presentation.publish(draft, 1, SUMMARY);
            return cleanup;
        } catch (Exception failure) {
            try { cleanup.close(); } catch (Exception cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            throw failure;
        }
    }
}
