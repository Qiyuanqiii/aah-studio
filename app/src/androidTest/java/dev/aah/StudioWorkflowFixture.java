package dev.aah;

import android.content.Context;

import java.util.Set;

import dev.aah.lab.AgentExtensionTool;
import dev.aah.lab.StudioWorkflowTools;
import kotlin.coroutines.Continuation;
import kotlin.jvm.functions.Function3;
import kotlinx.serialization.json.JsonObject;

/** Exposes the Kotlin-internal Studio tools to the device fixture through their JVM API. */
public final class StudioWorkflowFixture {
    private StudioWorkflowFixture() {}

    public static AgentExtensionTool research(Context context, FixtureChild child) {
        return new StudioWorkflowTools(context, Set.of(), (name, args, continuation) -> {
            throw new AssertionError("Unexpected workflow call: " + name);
        }, child::run).tools().stream().filter(tool -> tool.getName().equals("project_parallel_research"))
                .findFirst().orElseThrow();
    }

    public static AgentExtensionTool workflow(
            Context context,
            Function3<String, JsonObject, Continuation<? super String>, Object> readTool
    ) {
        return new StudioWorkflowTools(context, Set.of("list_files", "read_file"), readTool, (task, continuation) -> {
            throw new AssertionError("Unexpected research child: " + task);
        }).tools().stream().filter(tool -> tool.getName().equals("project_workflow")).findFirst().orElseThrow();
    }
}
