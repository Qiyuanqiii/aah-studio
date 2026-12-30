package dev.aah;

import android.content.Context;
import android.content.SharedPreferences;
import dev.aah.lab.ModelVault;
import dev.aah.lab.StudioDraftsKt;
import dev.aah.lab.StudioTaskRecord;
import dev.aah.lab.StudioTaskStore;
import java.io.File;
import org.json.JSONObject;

/** Test-only saved draft on the exact synthetic history already created by the isolated save runner. */
final class StudioHomeDraftFixture {
    static AutoCloseable seed(Context app) throws Exception {
        var settings = new ModelVault(app).load();
        if (settings == null || !"work-record-fixture".equals(settings.getModel())
                || !"https://fixture.invalid".equals(settings.getBase())
                || !"synthetic-no-real-key".equals(settings.getKey())) {
            throw new IllegalStateException("Expected the isolated saved-message profile");
        }
        var store = new StudioTaskStore(new File(app.getFilesDir(), "studio-task.json"));
        StudioTaskRecord latest = store.load();
        if (latest == null) throw new IllegalStateException("No seeded history");
        var matching = store.recent(latest.getScope()).stream()
                .filter(row -> row.getTask().equals(StudioPublicWorkRecordFixture.ISOLATED))
                .collect(java.util.stream.Collectors.toList());
        if (matching.size() != 1) throw new IllegalStateException("Expected one isolated synthetic conversation");
        StudioTaskRecord last = store.load(latest.getScope(), matching.get(0).getSessionId());
        if (last == null || !last.getTask().equals(StudioPublicWorkRecordFixture.ISOLATED)) {
            throw new IllegalStateException("Isolated conversation does not match");
        }
        SharedPreferences drafts = app.getSharedPreferences("studio-drafts", Context.MODE_PRIVATE);
        String key = StudioDraftsKt.draftKey(StudioDraftsKt.draftNamespace(last.getScope()), last.getSessionId());
        if (drafts.contains(key)) throw new IllegalStateException("Refusing to overwrite an existing draft");
        String seeded = new JSONObject().put("text", "这是保留原始语言的未发送内容。").toString();
        if (!drafts.edit().putString(key, seeded).commit()) throw new IllegalStateException("Draft fixture not saved");
        return () -> {
            if (!seeded.equals(drafts.getString(key, null))) throw new IllegalStateException("Unexpected draft mutation");
            if (!drafts.edit().remove(key).commit()) throw new IllegalStateException("Draft fixture not removed");
        };
    }
}
