package dev.aah;

import android.content.Context;

import java.io.File;
import java.util.List;

import dev.aah.lab.AgentExtensionTool;
import dev.aah.lab.StudioAgentTaskProgress;
import dev.aah.lab.StudioApprovalPrompt;
import dev.aah.lab.StudioQueue;
import dev.aah.lab.StudioTaskExecution;
import dev.aah.lab.StudioTaskScope;
import dev.aah.lab.StudioTaskStore;
import dev.aah.lab.StudioTaskStoreKt;
import dev.aah.lab.TaskMode;
import kotlin.Unit;
import kotlin.coroutines.Continuation;

/** Drive the production prompt controller with a private test store, without submitting a task. */
public final class StudioPromptFixture {
    private StudioPromptFixture() {}

    private static StudioTaskExecution execution(File file) {
        StudioTaskScope scope = new StudioTaskScope(TaskMode.CODE, null, "https://example.invalid/responses", "fixture");
        StudioTaskExecution execution = new StudioTaskExecution(new StudioTaskStore(file),
                StudioTaskStoreKt.nextStudioTurn(scope, "UI fixture", null), ignored -> Unit.INSTANCE);
        execution.start();
        return execution;
    }

    public static List<AgentExtensionTool> tools(Context context, File file) {
        return StudioQueue.Companion.get(context).getInteractions().tools(execution(file));
    }

    // Request a UI decision only. No tool or task is attached to this prompt.
    static Object requestApproval(Context context, String title, String message, Continuation<? super String> answer) {
        StudioApprovalPrompt prompt = new StudioApprovalPrompt(title, message, java.util.Collections.emptyList(),
                false, null, null, null, null, null, false);
        return StudioQueue.Companion.get(context).foreground().requestApproval$engine_lab(prompt, answer);
    }

    // Publish only to the UI state flow. Do not register a job or write to the real task store.
    public static AutoCloseable background(Context context, File file, String goal) {
        StudioQueue queue = StudioQueue.Companion.get(context);
        StudioTaskExecution task = execution(file);
        task.updateAgentProgress(ignored -> new StudioAgentTaskProgress(goal, java.util.Collections.emptyList(), null, null));
        if (!queue.getActive().compareAndSet(null, task)) throw new IllegalStateException("Busy test device");
        return () -> {
            if (!queue.getActive().compareAndSet(task, null)) throw new IllegalStateException("Test task replaced");
        };
    }
}
