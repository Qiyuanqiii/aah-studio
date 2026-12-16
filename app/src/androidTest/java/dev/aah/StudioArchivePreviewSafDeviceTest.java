package dev.aah;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.content.Context;
import android.net.Uri;
import android.provider.DocumentsContract;
import androidx.core.content.FileProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import dev.aah.lab.AndroidProjectTree;
import dev.aah.lab.StudioArchivePreview;
import dev.aah.lab.StudioArchiveText;
import java.io.File;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Objects;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public class StudioArchivePreviewSafDeviceTest {
    @Test public void selectedContentUriUsesPrivateSnapshotAndShowsPagedTextSource() throws Exception {
        Context app = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File fixtureParent = new File(app.getCacheDir(), "gradle-inputs");
        assertTrue(fixtureParent.isDirectory() || fixtureParent.mkdirs());
        File fixture = Files.createTempDirectory(fixtureParent.toPath(), "zip-preview-device-").toFile();
        File source = new File(fixture, "sample.zip");
        StringBuilder fixtureBody = new StringBuilder();
        for (int line = 0; line < 340; line++) {
            fixtureBody.append("中文／日本語／🐾\r\n");
        }
        String body = fixtureBody.toString();
        try {
            try (ZipOutputStream stream = new ZipOutputStream(Files.newOutputStream(source.toPath()))) {
                stream.putNextEntry(new ZipEntry("docs/sample.html"));
                stream.write(body.getBytes(StandardCharsets.UTF_8));
                stream.closeEntry();
                stream.putNextEntry(new ZipEntry("images/"));
                stream.closeEntry();
            }
            // Exercise a real content:// reader without depending on a device-specific picker.
            Uri uri = FileProvider.getUriForFile(app, app.getPackageName() + ".project-apks", source);
            try (StudioArchivePreview archive = StudioArchivePreview.Companion.openSelected(app, uri)) {
                assertEquals("sample.zip", archive.getDisplayName());
                assertEquals("docs", archive.list("", 0).getEntries().get(0).getName());
                assertTrue(archive.list("images", 0).getEntries().isEmpty());
                Files.delete(source.toPath());
                StudioArchiveText text = archive.readText("docs/sample.html");
                assertTrue(text.getPageCount() > 1);
                StringBuilder rebuilt = new StringBuilder();
                for (int page = 1; page <= text.getPageCount(); page++) {
                    rebuilt.append(text.page(page));
                }
                assertEquals(body, rebuilt.toString());
            }
        } finally {
            Files.deleteIfExists(source.toPath());
            Files.deleteIfExists(fixture.toPath());
        }
    }

    @Test public void explicitProjectArchiveIsVisibleOnlyInTheInteractiveFileList() throws Exception {
        assumeTrue("true".equals(InstrumentationRegistry.getArguments().getString("archiveProjectFixture")));
        Context app = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String saved = app.getSharedPreferences("android-project", Context.MODE_PRIVATE).getString("workspace_tree", null);
        Uri workspace = Uri.parse(Objects.requireNonNull(saved, "Select a writable test workspace in AAH"));
        Uri fixture = ProjectRecoveryTools.createFixture(app, workspace, "aah-zip-preview-" + UUID.randomUUID(),
                "dev.aah.preview.archive", "Archive fixture");
        try {
            Uri projectZip = Objects.requireNonNull(DocumentsContract.createDocument(
                    app.getContentResolver(), fixture, "application/zip", "example.zip"));
            try (OutputStream stream = Objects.requireNonNull(app.getContentResolver().openOutputStream(projectZip, "wt"));
                 ZipOutputStream zip = new ZipOutputStream(stream)) {
                zip.putNextEntry(new ZipEntry("notes/readme.txt"));
                zip.write("多语言工程附件预览".getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
            AndroidProjectTree tree = new AndroidProjectTree(app, fixture);
            assertTrue(tree.browseRepository("", "", true).getFiles().stream()
                    .anyMatch(item -> item.getPath().equals("example.zip")));
            assertFalse(tree.browseRepository("", "").getFiles().stream()
                    .anyMatch(item -> item.getPath().equals("example.zip")));
            assertFalse(tree.listRepositoryFiles("", "", "").getFiles().stream()
                    .anyMatch(item -> item.getPath().equals("example.zip")));
            try (StudioArchivePreview archive = tree.openProjectArchive("example.zip")) {
                assertEquals("notes", archive.list("", 0).getEntries().get(0).getName());
                assertEquals("多语言工程附件预览", archive.readText("notes/readme.txt").page(1));
            }
        } finally {
            assertFalse(DocumentsContract.getDocumentId(fixture).equals(DocumentsContract.getTreeDocumentId(workspace)));
            assertTrue(DocumentsContract.deleteDocument(app.getContentResolver(), fixture));
        }
    }
}
