package dev.aah;

import android.content.Context;
import android.net.Uri;

import dev.aah.lab.AndroidProjectTools;
import dev.aah.lab.AndroidProjectTree;
import dev.aah.lab.CodexProvider;
import dev.aah.lab.EncryptedStudioSettings;
import dev.aah.lab.EngineSession;
import dev.aah.lab.ProviderSettings;
import dev.aah.lab.SampleTools;
import dev.aah.lab.TaskMode;

import java.io.File;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

import kotlin.Unit;
import okhttp3.OkHttpClient;
import org.json.JSONObject;

/** Uses the Kotlin-internal project tools through their JVM API without exposing a production hook. */
public final class ProjectRecoveryTools {
    private ProjectRecoveryTools() {}

    static void verifyLegacyArchive(Context app, Uri project, File apk, String packageName, File work) {
        String prefs = "migration-test-" + java.util.UUID.randomUUID();
        Context isolated = new android.content.ContextWrapper(app) {
            @Override public android.content.SharedPreferences getSharedPreferences(String name, int mode) {
                return super.getSharedPreferences("android-project".equals(name) ? prefs : name, mode);
            }
        };
        try {
            org.junit.Assert.assertTrue(app.getSharedPreferences(prefs, Context.MODE_PRIVATE).edit()
                    .putString("tree", project.toString()).putString("name", "Recovery")
                    .putString("apk", apk.getName()).putString("appId", packageName).commit());
            dev.aah.lab.ProjectSession legacy = new dev.aah.lab.ProjectSession(isolated, null, null);
            dev.aah.lab.StudioLibrary library = new dev.aah.lab.StudioLibrary(new File(work, "versions"));
            dev.aah.lab.ProjectVersionsKt.migrate(library, isolated, legacy);
            dev.aah.lab.ProjectVersionsKt.migrate(library, isolated, legacy);
            org.junit.Assert.assertEquals(1, library.list().size());
            dev.aah.lab.StudioVersion saved = library.list().get(0);
            org.junit.Assert.assertEquals(project.toString(), saved.getProject());
            org.junit.Assert.assertTrue(saved.getSource().isEmpty() && saved.getTests().isEmpty());
            org.junit.Assert.assertTrue(saved.getEvidence().isEmpty());
            org.junit.Assert.assertFalse(saved.getRestorable());
            org.junit.Assert.assertEquals(dev.aah.lab.ProjectReleaseToolsKt.projectApkSha256(apk),
                    dev.aah.lab.ProjectReleaseToolsKt.projectApkSha256(library.file(saved, saved.getApkPath(), false)));
            library.remove(saved);
            org.junit.Assert.assertTrue(apk.isFile() && library.list().isEmpty());
        } finally {
            app.deleteSharedPreferences(prefs);
        }
    }

    public static void saveLegacyModelSettings(Context context, JSONObject settings) {
        new EncryptedStudioSettings(context, "encrypted_model_settings", "dev.aah.model_settings.v1").save(settings);
    }

    public static CodexProvider provider(ProviderSettings settings, TaskMode mode, OkHttpClient client) {
        return provider(settings, mode, client, line -> {});
    }

    public static CodexProvider provider(ProviderSettings settings, TaskMode mode, OkHttpClient client, Consumer<String> report) {
        return new CodexProvider(settings, EngineSession.Companion.toolNames(mode), mode, line -> {
            report.accept(line);
            return Unit.INSTANCE;
        },
            client.newBuilder());
    }

    static CodexProvider scopedProvider(ProviderSettings settings, java.util.Set<String> tools, OkHttpClient client) {
        return new CodexProvider(settings, tools, TaskMode.CODE, line -> Unit.INSTANCE, client.newBuilder());
    }

    static CodexProvider measuredProvider(ProviderSettings settings, TaskMode mode, java.util.Set<String> tools,
                                            OkHttpClient client, LongConsumer usage) {
        return measuredProvider(settings, mode, tools, client, 12, usage);
    }

    static CodexProvider measuredProvider(ProviderSettings settings, TaskMode mode, java.util.Set<String> tools,
                                         OkHttpClient client, int requestLimit, LongConsumer usage) {
        return new CodexProvider(settings, tools, mode,
            line -> Unit.INSTANCE, client.newBuilder(), requestLimit, () -> true,
            tokens -> { usage.accept(tokens); return Unit.INSTANCE; });
    }

    static CodexProvider measuredProvider(ProviderSettings settings, TaskMode mode, java.util.Set<String> tools,
                                         OkHttpClient client, int requestLimit, EngineRequestSamples samples, LongConsumer usage) {
        return new CodexProvider(settings, tools, mode,
            line -> Unit.INSTANCE, client.newBuilder(), requestLimit, () -> true,
            tokens -> { usage.accept(tokens); return Unit.INSTANCE; },
            report -> {
                samples.usage(report.getInputTokens(), report.getCachedTokens(), report.getCompleted());
                return Unit.INSTANCE;
            });
    }

    static String readSource(Context context, Uri uri, String path) {
        return new AndroidProjectTree(context, uri).readFile(path);
    }

    static Uri createFixture(Context context, Uri workspace, String directory, String applicationId, String name) {
        AndroidProjectTree tree = new AndroidProjectTree(context, workspace);
        return tree.createChildProject(directory, applicationId, name).getFirst().getUri();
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
