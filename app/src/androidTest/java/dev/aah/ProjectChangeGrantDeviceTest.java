package dev.aah;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.content.Context;
import android.net.Uri;
import android.provider.DocumentsContract;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import dev.aah.lab.AndroidProjectTree;
import dev.aah.lab.ProjectChangeJournal;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public class ProjectChangeGrantDeviceTest {
    @Rule public final TemporaryFolder files = new TemporaryFolder(
        InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir());

    @Test public void identifiesTheDocumentAcrossWorkspaceAndDirectTreeUris() {
        String authority = "com.android.externalstorage.documents";
        String projectId = "primary:workspace/QA #1";
        Uri workspace = DocumentsContract.buildTreeDocumentUri(authority, "primary:workspace");
        Uri nested = DocumentsContract.buildDocumentUriUsingTree(workspace, projectId);
        Uri direct = DocumentsContract.buildTreeDocumentUri(authority, projectId);

        assertNotEquals(nested, direct);
        assertEquals(direct.toString(), ProjectChangeJournal.projectKey(nested));
        assertEquals(direct.toString(), ProjectChangeJournal.projectKey(direct));
        assertNotEquals(ProjectChangeJournal.projectKey(workspace), ProjectChangeJournal.projectKey(nested));
        assertNotEquals(ProjectChangeJournal.projectKey(nested), ProjectChangeJournal.projectKey(
            DocumentsContract.buildTreeDocumentUri(authority, "primary:another-workspace/QA #1")));
        assertNotEquals(ProjectChangeJournal.projectKey(nested), ProjectChangeJournal.projectKey(
            DocumentsContract.buildTreeDocumentUri("example.documents", projectId)));
    }

    @Test public void writesWithWorkspaceGrantAndUndoesWithDirectProjectGrant() throws IOException {
        // The fixture must be a disposable Android project with its own persisted picker grant.
        String fixture = InstrumentationRegistry.getArguments().getString("projectChangesFixtureTree");
        assumeTrue("Provide the direct tree URI of the disposable QA project", fixture != null);
        Context app = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Uri directUri = Uri.parse(fixture);
        Uri workspace = Uri.parse(Objects.requireNonNull(app.getSharedPreferences("android-project", Context.MODE_PRIVATE)
            .getString("workspace_tree", null), "Select the QA project's workspace in AAH"));
        assertEquals(workspace.getAuthority(), directUri.getAuthority());
        assertWritableGrant(app, workspace);
        assertWritableGrant(app, directUri);

        String projectId = DocumentsContract.getTreeDocumentId(directUri);
        assertNotEquals(DocumentsContract.getTreeDocumentId(workspace), projectId);
        assertEquals(directUri.toString(), ProjectChangeJournal.projectKey(directUri));
        Uri nestedUri = DocumentsContract.buildDocumentUriUsingTree(workspace, projectId);
        AndroidProjectTree direct = new AndroidProjectTree(app, directUri);
        direct.checkAccess();

        ProjectChangeJournal journal = new ProjectChangeJournal(files.newFolder("history"));
        String taskId = "change-grant-regression";
        ProjectChangeJournal.Edit edit = journal.edit(ProjectChangeJournal.projectKey(nestedUri), taskId, "QA file");
        AndroidProjectTree nested = new AndroidProjectTree(app, nestedUri, edit);
        String path = "app/src/main/aah-grant-check-" + UUID.randomUUID() + ".txt";
        String text = "created with workspace authorization\r\n";
        try {
            nested.createFile(path, text);
            assertEquals(text, direct.readFile(path));
            List<ProjectChangeJournal.Task> history = journal.history(direct.getJournalKey());
            assertEquals(1, history.size());
            assertEquals(taskId, history.get(0).getId());
            List<ProjectChangeJournal.Change> changes = journal.review(direct.getJournalKey(), taskId);
            assertEquals(1, changes.size());
            assertEquals(path, changes.get(0).getPath());
            assertNull(changes.get(0).getBefore());
            assertEquals(text, changes.get(0).getAfter());

            ProjectChangeJournal.UndoResult undone = direct.undoChanges(journal, taskId);
            assertNull(undone.getFailure(), undone.getFailure());
            assertTrue(undone.getConflicts().toString(), undone.getConflicts().isEmpty());
            assertEquals(1, undone.getRestored());
            assertTrue(journal.history(nested.getJournalKey()).get(0).getUndone());
            assertThrows(IOException.class, () -> nested.readFile(path));
        } finally {
            if (journal.history(nested.getJournalKey()).stream().anyMatch(task -> !task.getUndone())) {
                nested.undoChanges(journal, taskId);
            }
        }
    }

    @Test public void scriptInputStopsAtTheUtf8LimitWithoutAffectingProjectReads() throws IOException {
        String fixture = InstrumentationRegistry.getArguments().getString("projectChangesFixtureTree");
        assumeTrue("Provide the direct tree URI of the disposable QA project", fixture != null);
        Context app = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Uri uri = Uri.parse(fixture);
        assertWritableGrant(app, uri);
        ProjectChangeJournal journal = new ProjectChangeJournal(files.newFolder("history"));
        String taskId = "script-input-limit";
        AndroidProjectTree tree = new AndroidProjectTree(app, uri,
            journal.edit(ProjectChangeJournal.projectKey(uri), taskId, "QA script input"));
        String path = "app/src/main/aah-script-" + UUID.randomUUID() + ".html";
        char[] body = new char[16_379];
        Arrays.fill(body, '中');
        String html = "<html>\n" + new String(body) + "\n</html>";
        assertEquals(48 * 1024, html.getBytes(StandardCharsets.UTF_8).length);
        try {
            tree.createFile(path, html);
            assertEquals(html, tree.readScriptInput(path));
            tree.replaceInFile(path, "</html>", "</html>\n", false);
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> tree.readScriptInput(path));
            assertTrue(failure.getMessage().contains("48 KiB"));
            assertEquals(html + "\n", tree.readFile(path));
        } finally {
            if (!journal.history(tree.getJournalKey()).isEmpty()) {
                ProjectChangeJournal.UndoResult undone = tree.undoChanges(journal, taskId);
                assertNull(undone.getFailure(), undone.getFailure());
                assertTrue(undone.getConflicts().toString(), undone.getConflicts().isEmpty());
            }
        }
    }

    private static void assertWritableGrant(Context app, Uri uri) {
        assertTrue("Persist a separate read/write grant for " + uri, app.getContentResolver().getPersistedUriPermissions()
            .stream().anyMatch(grant -> grant.getUri().equals(uri) && grant.isReadPermission() && grant.isWritePermission()));
    }
}
