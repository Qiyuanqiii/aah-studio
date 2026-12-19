package dev.aah;

import android.content.Context;
import dev.aah.lab.AndroidProjectTools;
import dev.aah.lab.GitCommitFile;
import dev.aah.lab.GitCommitPlan;
import dev.aah.lab.GitCommitSource;
import dev.aah.lab.SampleTools;
import dev.aah.lab.StudioQueue;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import kotlin.coroutines.Continuation;
import kotlinx.serialization.json.JsonObject;

/** Uses the production plan and choice parser through the JVM API, without a production test switch. */
final class StudioGitApprovalTools {
    private final AndroidProjectTools project;
    private final GitCommitPlan plan;
    private final JsonObject args;

    StudioGitApprovalTools(SampleTools tools, JsonObject args) {
        this.project = (AndroidProjectTools) tools;
        this.args = args;
        this.plan = project.gitCommitPlan(args);
    }

    Object request(Context context, Continuation<? super String> answer) {
        return StudioQueue.Companion.get(context).foreground().requestApproval$engine_lab(
                plan.approval("Recovery fixture", args, text -> text), answer);
    }

    void confirm(String answer) {
        project.approveGitCommit(plan.select(answer));
    }

    void selectPaths(Set<String> paths) {
        Map<String, GitCommitSource> selected = new LinkedHashMap<>();
        for (GitCommitFile file : plan.getFiles()) {
            if (paths.contains(file.getPath())) selected.put(file.getPath(), file.getPreferred());
        }
        org.junit.Assert.assertEquals(paths, selected.keySet());
        confirm(plan.choice(selected));
    }
}
