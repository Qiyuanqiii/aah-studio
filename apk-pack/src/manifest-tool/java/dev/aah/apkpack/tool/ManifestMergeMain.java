package dev.aah.apkpack.tool;

import com.android.manifmerger.ManifestMerger2;
import com.android.manifmerger.ManifestMerger2.Invoker.Feature;
import com.android.manifmerger.ManifestSystemProperty;
import com.android.manifmerger.MergingReport;
import com.android.utils.StdLogger;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

public final class ManifestMergeMain {
    private ManifestMergeMain() {}

    public static void main(String[] args) throws Exception {
        if (args.length < 8) throw new IllegalArgumentException("Missing manifest inputs");
        System.setProperty("javax.xml.accessExternalDTD", "");
        System.setProperty("javax.xml.accessExternalSchema", "");
        System.setProperty("javax.xml.accessExternalStylesheet", "");
        StdLogger logger = new StdLogger(StdLogger.Level.WARNING);
        ManifestMerger2.Invoker merger = ManifestMerger2.newMerger(new File(args[0]), logger,
                        ManifestMerger2.MergeType.APPLICATION)
                .setNamespace(args[2])
                .setOverride(ManifestSystemProperty.Document.PACKAGE, args[3])
                .setOverride(ManifestSystemProperty.UsesSdk.MIN_SDK_VERSION, args[4])
                .setOverride(ManifestSystemProperty.UsesSdk.TARGET_SDK_VERSION, args[5])
                .setOverride(ManifestSystemProperty.Manifest.VERSION_CODE, args[6])
                .setOverride(ManifestSystemProperty.Manifest.VERSION_NAME, args[7])
                .setOverride(ManifestSystemProperty.Application.EXTRACT_NATIVE_LIBS, "true")
                .withFeatures(Feature.REMOVE_TOOLS_DECLARATIONS, Feature.SKIP_BLAME);
        for (int index = 8; index < args.length; index++) {
            File library = new File(args[index]);
            merger.addLibraryManifest(library.getParentFile().getName(), library);
        }
        MergingReport report = merger.merge();
        if (report.getResult().isError()) {
            report.log(logger);
            throw new IllegalStateException("AndroidManifest.xml merge failed");
        }
        Files.writeString(Path.of(args[1]), report.getMergedDocument(MergingReport.MergedManifestKind.MERGED));
    }
}
