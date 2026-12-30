package dev.aah;

import dev.aah.lab.EngineSession;
import dev.aah.lab.ProjectToolCoordinator;
import dev.aah.lab.SampleTools;
import dev.aah.lab.StudioTaskScopeChanged;
import dev.aah.lab.TaskMode;
import java.util.List;
import java.util.Set;
import kotlin.Unit;
import kotlin.coroutines.Continuation;
import kotlin.jvm.functions.Function3;
import kotlinx.serialization.json.JsonObject;

/** Test-only access to the existing module-internal authorization/dispatch boundary. */
final class StudioCrossProjectDeviceBridge {
    private StudioCrossProjectDeviceBridge() {}

    static Function3<String, JsonObject, Continuation<? super JsonObject>, Object> dispatcher(
            SampleTools tools, Set<String> allowed, boolean expired,
            Function3<String, JsonObject, Continuation<? super Unit>, Object> approve) {
        return EngineSession.Companion.projectWorkflowDispatch$engine_lab(TaskMode.PROJECT, tools,
                false, false, List.of(), new ProjectToolCoordinator().actor(),
                line -> Unit.INSTANCE, (name, args, result) -> Unit.INSTANCE,
                (name, args) -> {
                    if (expired) throw new StudioTaskScopeChanged();
                    return Unit.INSTANCE;
                }, allowed, null, () -> {
                    throw new AssertionError("Cross-project fixture must not dispatch calendar tools");
                }, approve);
    }
}
