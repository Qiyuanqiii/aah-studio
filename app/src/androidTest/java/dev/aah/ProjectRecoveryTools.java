package dev.aah;

import android.content.Context;
import android.net.Uri;

import dev.aah.lab.AndroidProjectTools;
import dev.aah.lab.AndroidProjectTree;
import dev.aah.lab.CodexProvider;
import dev.aah.lab.EngineSession;
import dev.aah.lab.ProviderSettings;
import dev.aah.lab.SampleTools;
import dev.aah.lab.TaskMode;

import java.io.File;
import java.util.function.Consumer;

import kotlin.Unit;
import okhttp3.OkHttpClient;

/** Uses the Kotlin-internal project tools through their JVM API without exposing a production hook. */
public final class ProjectRecoveryTools {
    private ProjectRecoveryTools() {}

    public static CodexProvider provider(ProviderSettings settings, TaskMode mode, OkHttpClient client) {
        return new CodexProvider(settings, EngineSession.Companion.toolNames(mode), mode, line -> Unit.INSTANCE,
            client.newBuilder());
    }

    public static Uri createFixture(Context context, Uri workspace, String directory, String applicationId) {
        AndroidProjectTree tree = new AndroidProjectTree(context, workspace);
        return tree.createChildProject(directory, applicationId, "Recovery fixture").getFirst().getUri();
    }

    public static SampleTools open(Context context, Uri uri, Consumer<String> report, Consumer<File> artifact) {
        AndroidProjectTree tree = new AndroidProjectTree(context, uri);
        tree.checkAccess();
        return new AndroidProjectTools(context, tree, line -> {
            report.accept(line);
            return Unit.INSTANCE;
        }, null, true, published -> {
            artifact.accept(published == null ? null : published.getFile());
            return Unit.INSTANCE;
        });
    }
}
