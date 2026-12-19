package dev.aah;

import dev.aah.lab.AndroidProjectTools;
import dev.aah.lab.SampleTools;
import java.util.function.BiConsumer;
import kotlin.Unit;

/** Loaded only by cache-enabled test cases. Keep the baseline's instrumentation ABI unchanged. */
final class EnginePerformanceTools {
    private EnginePerformanceTools() {}

    static void observe(SampleTools tools, String grant, BiConsumer<String, Boolean> observer) {
        AndroidProjectTools project = (AndroidProjectTools) tools;
        project.setCacheGrantGeneration(grant);
        project.setCacheObserver((stage, hit) -> {
            observer.accept(stage, hit);
            return Unit.INSTANCE;
        });
    }
}
