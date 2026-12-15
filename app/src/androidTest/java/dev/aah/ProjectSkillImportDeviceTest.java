package dev.aah;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.content.Context;
import android.net.Uri;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

import dev.aah.lab.AndroidProjectTree;
import dev.aah.lab.ProjectChangeJournal;
import dev.aah.lab.ProjectTextPosition;
import dev.aah.lab.StudioSkillImport;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public class ProjectSkillImportDeviceTest {
    @Rule public final TemporaryFolder files = new TemporaryFolder(
        InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir());

    @Test public void emptyRootRejectsPreviewAndStaleConfirmationWithoutBlockingInitialization() throws IOException {
        String fixture = InstrumentationRegistry.getArguments().getString("emptySkillImportFixtureTree");
        assumeTrue("Provide the tree URI of a disposable empty QA directory", fixture != null);
        Context app = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Uri uri = Uri.parse(fixture);
        StudioSkillImport skill = StudioSkillImport.Companion.read(new ByteArrayInputStream(
            "---\nname: qa-empty\ndescription: local note\n---\n示例".getBytes(StandardCharsets.UTF_8)), files.getRoot());
        ProjectChangeJournal journal = new ProjectChangeJournal(files.newFolder("history"));
        AndroidProjectTree reader = new AndroidProjectTree(app, uri);
        String key = reader.getJournalKey();
        AndroidProjectTree writer = new AndroidProjectTree(app, uri, journal.edit(key, "import", "QA"));
        assertTrue(assertThrows(IOException.class, () -> reader.checkSkillImport(skill))
            .getMessage().contains("先初始化工程"));
        assertTrue(journal.history(key).isEmpty());
        AndroidProjectTree creator = new AndroidProjectTree(app, uri, journal.edit(key, "init", "QA"));
        try {
            creator.initializeProject("dev.aah.empty", "QA");
            reader.checkSkillImport(skill);
        } finally {
            if (!journal.history(key).isEmpty()) {
                ProjectChangeJournal.UndoResult result = reader.undoChanges(journal, "init");
                assertNull(result.getFailure());
                assertTrue(result.getConflicts().isEmpty());
            }
        }
        // The directory became empty again after a valid preview.
        assertTrue(assertThrows(IOException.class, () -> writer.importStudioSkill(skill))
            .getMessage().contains("先初始化工程"));
        assertEquals(1, journal.history(key).size());
        assertTrue(journal.history(key).get(0).getUndone());
    }

    @Test public void previewImportDiscoverAndUndoInGrantedFixture() throws IOException {
        String fixture = InstrumentationRegistry.getArguments().getString("skillImportFixtureTree");
        assumeTrue("Provide the tree URI of a disposable writable QA project", fixture != null);
        Context app = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Uri uri = Uri.parse(fixture);
        String name = "qa-" + UUID.randomUUID();
        String content = "---\r\nname: " + name + "\r\ndescription: local note\r\n---\r\n示例";
        StudioSkillImport skill = StudioSkillImport.Companion.read(
            new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)), files.getRoot());
        ProjectChangeJournal journal = new ProjectChangeJournal(files.newFolder("history"));
        AndroidProjectTree reader = new AndroidProjectTree(app, uri);
        AndroidProjectTree writer = new AndroidProjectTree(app, uri, journal.edit(reader.getJournalKey(), name, "QA"));
        reader.checkSkillImport(skill);
        assertThrows(IOException.class, () -> reader.readStudioSkill(name, new ProjectTextPosition()));
        assertThrows(IllegalArgumentException.class, () -> reader.createFile(skill.getPath(), content));
        assertTrue(journal.history(reader.getJournalKey()).isEmpty());
        try {
            writer.importStudioSkill(skill);
            assertEquals(content, reader.readStudioSkill(name, new ProjectTextPosition()).getSecond().getContent());
            assertThrows(IOException.class, () -> writer.importStudioSkill(skill));
            assertEquals(2, journal.review(reader.getJournalKey(), name).size());
        } finally {
            if (!journal.history(reader.getJournalKey()).isEmpty()) {
                ProjectChangeJournal.UndoResult result = reader.undoChanges(journal, name);
                assertNull(result.getFailure());
                assertTrue(result.getConflicts().isEmpty());
            }
        }
        assertThrows(IOException.class, () -> reader.readStudioSkill(name, new ProjectTextPosition()));
    }
}
