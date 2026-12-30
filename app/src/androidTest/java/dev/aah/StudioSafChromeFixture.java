package dev.aah;

import androidx.lifecycle.ViewModelProvider;
import dev.aah.lab.StudioProjectAttachment;
import dev.aah.lab.ModelVault;
import dev.aah.lab.StudioSafDraft;
import dev.aah.lab.StudioSafModel;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Presentation-only fixture for the real composer on the disposable CI AVD.
 * Never opens a user project, queries a content provider or dispatches a task.
 * The separate pre-authorized-project test still exercises normal picker confirmation.
 */
final class StudioSafChromeFixture implements AutoCloseable {
    private static final String OWNER = "content://synthetic-ui.invalid/tree/fixture";
    private final MainActivity activity;
    private final StudioSafDraft<StudioProjectAttachment> draft;

    StudioSafChromeFixture(MainActivity activity) throws Exception {
        this.activity = activity;
        var settings = new ModelVault(activity).load();
        if (settings == null || !"work-record-fixture".equals(settings.getModel())
                || !"https://fixture.invalid".equals(settings.getBase())
                || !"synthetic-no-real-key".equals(settings.getKey())
                || StudioOfflinePreviewFixture.project(activity) != null) {
            throw new IllegalStateException("Expected seeded offline CI chat with no selected project");
        }
        draft = new ViewModelProvider(activity).get(StudioSafModel.class).getDraft();
        assertRemoved();
        // A test-only synthetic owner. No URI is granted or used by a tool.
        draft.bind(OWNER);
    }

    StudioProjectAttachment snapshot(String genuineName, boolean zip) throws Exception {
        byte[] source;
        if (zip) {
            var bytes = new ByteArrayOutputStream();
            try (var out = new ZipOutputStream(bytes)) {
                out.putNextEntry(new ZipEntry("fixture.txt"));
                out.write("Synthetic only".getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
            source = bytes.toByteArray();
        } else {
            source = "Synthetic text".getBytes(StandardCharsets.UTF_8);
        }
        // Kotlin's internal member is module-mangled; invoke the exact existing importer, not a parallel fake.
        Method importer = Arrays.stream(StudioProjectAttachment.Companion.getClass().getDeclaredMethods())
                .filter(m -> m.getName().startsWith("importSnapshot") && m.getParameterCount() == 5)
                .findFirst().orElseThrow();
        return (StudioProjectAttachment) importer.invoke(StudioProjectAttachment.Companion,
                OWNER, genuineName, new ByteArrayInputStream(source), activity.getCacheDir(), false);
    }

    void select(StudioProjectAttachment file) {
        assertRemoved();
        var request = draft.begin(OWNER);
        if (request == null) throw new IllegalStateException("Fixture cannot stage snapshot");
        draft.stage(request, file);
        if (!draft.accept(request, OWNER) || draft.getSelected() != file) {
            throw new IllegalStateException("Fixture cannot accept the synthetic snapshot");
        }
    }

    void restoreMissingMarker() {
        assertRemoved();
        try {
            // Use the real draft's bytes-free transition, including its presence bookkeeping.
            // This tests the restored-marker presentation, not Android process-death recovery.
            Method replace = StudioSafDraft.class.getDeclaredMethod("replace", Object.class, boolean.class, Object.class);
            replace.setAccessible(true);
            replace.invoke(draft, null, true, null);
            if (!draft.getMissing() || draft.getSelected() != null) {
                throw new IllegalStateException("Expected missing snapshot, not retained bytes");
            }
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Missing-status fixture no longer matches the draft state machine", failure);
        }
    }

    void assertRemoved() {
        if (draft.getVisible() || draft.getPending() != null) throw new IllegalStateException("Unexpected attachment state");
    }

    @Override public void close() {
        draft.clear();
        draft.bind(null);
    }
}
