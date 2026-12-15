package dev.aah;

import android.content.Context;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import dev.aah.lab.StudioQueue;
import dev.aah.lab.StudioTaskRecord;
import dev.aah.lab.StudioTaskScope;
import dev.aah.lab.StudioTaskStoreKt;
import dev.aah.lab.TaskMode;

/** Present completed rows to the UI only. Never enqueue a job or modify the task store. */
public final class StudioTaskListFixture {
    private StudioTaskListFixture() {}

    private static StudioTaskRecord completed(String title, String model) {
        StudioTaskScope scope = new StudioTaskScope(TaskMode.CODE, null, "https://example.invalid/responses", model);
        return StudioTaskStoreKt.nextStudioTurn(scope, title, null).complete("ok", scope);
    }

    public static AutoCloseable show(Context context, String first, String second) {
        StudioQueue queue = StudioQueue.Companion.get(context);
        List<StudioTaskRecord> rows = Arrays.asList(completed(first, "fixture-1"), completed(second, "fixture-2"));
        if (queue.getActive().getValue() != null || !queue.getRecords().compareAndSet(Collections.emptyList(), rows)) {
            throw new IllegalStateException("Expected an empty, idle Studio fixture");
        }
        return () -> {
            if (!queue.getRecords().compareAndSet(rows, Collections.emptyList())) {
                throw new IllegalStateException("Fixture task list changed");
            }
        };
    }
}
