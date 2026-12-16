package dev.aah;

import android.content.Context;
import android.net.Uri;
import java.util.List;
import java.util.Map;
import dev.aah.lab.StudioLibrary;
import dev.aah.lab.StudioQueue;
import dev.aah.lab.StudioVersion;
import kotlin.Unit;
import kotlin.coroutines.Continuation;

/** Real project selection and archive storage, without a model, APK, or production test hook. */
final class StudioOfflinePreviewFixture {
    private StudioOfflinePreviewFixture() {}

    static Uri project(Context context) {
        return StudioQueue.Companion.get(context).getProject().getUri();
    }

    static Object open(Context context, Uri uri, String name, Continuation<? super Unit> ready) {
        return StudioQueue.Companion.get(context).getProject().reopen(uri, name, ready);
    }

    static void forget(Context context, Uri expected) {
        var project = StudioQueue.Companion.get(context).getProject();
        if (!expected.equals(project.getUri())) throw new IllegalStateException("Unexpected project's selection");
        project.forget();
    }

    static AutoCloseable versions(Context context, Uri project, String name, String path, String old, String current) {
        return versionsWithFiles(context, project, name, Map.of(path, old), Map.of(path, current));
    }

    static AutoCloseable versionsWithFiles(Context context, Uri project, String name,
            Map<String, String> old, Map<String, String> current) {
        StudioLibrary library = StudioQueue.Companion.get(context).getLibrary();
        StudioVersion first = library.save(project.toString(), name, null, null, Map.of(),
                old, "", "", "", "Original private fixture", null, List.of(), null);
        StudioVersion second;
        try {
            // StudioLibrary indexes by wall-clock milliseconds.
            android.os.SystemClock.sleep(30);
            second = library.save(project.toString(), name, null, null, Map.of(),
                    current, "", "", "", "Current private fixture", null, List.of(), null);
        } catch (RuntimeException | Error e) {
            library.remove(first);
            throw e;
        }
        return () -> {
            try { library.remove(second); }
            finally { library.remove(first); }
        };
    }
}
