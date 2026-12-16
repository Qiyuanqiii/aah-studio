package dev.aah.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioCoreUiLanguageTest {
    @Test fun persistedLocaleUsesExactStableTagsAndKeepsChineseAsTheDefault() {
        assertEquals(StudioUiLanguage.CHINESE, StudioUiLanguage.forTag(null))
        assertEquals(StudioUiLanguage.CHINESE, StudioUiLanguage.forTag("fr-FR"))
        assertEquals(StudioUiLanguage.CHINESE, StudioUiLanguage.forTag("zh-CN"))
        assertEquals(StudioUiLanguage.ENGLISH, StudioUiLanguage.forTag("en-US"))
    }

    @Test fun overlappingArchiveAndPickerReservationsCannotUnlockTheUiEarly() {
        val operations = StudioUiLocaleOperations()
        val export = StudioUiLocalePicker(operations)
        assertFalse(operations.active)
        assertTrue(export.begin())
        assertFalse(export.begin())
        val install = operations.hold()
        export.finish()
        export.finish()
        assertTrue(operations.active)
        install()
        install()
        assertFalse(operations.active)
    }

    @Test fun translatedLabelsNeverAssociateAnArtifactWithAnotherTask() {
        val legacyTitle = "本机构建 APK · Counter"
        val legacyReceipt = "已生成调试 APK · Counter.apk"
        val record = StudioTaskRecord(StudioTaskScope(TaskMode.PROJECT, "Counter", "", ""), legacyTitle,
            run = StudioRun(RunKind.BUILD, "Counter", ApprovalMode.REQUEST))

        assertTrue(studioIsCurrentArtifact(record.changeId, record, "Local APK build · Counter", ""))
        assertFalse(studioIsCurrentArtifact("previous-build", record, legacyTitle, legacyReceipt))
        assertFalse(studioIsCurrentArtifact(null, record, legacyTitle, legacyReceipt))
        assertTrue(studioIsCurrentArtifact(null, null, legacyTitle, legacyReceipt))
        assertFalse(studioIsCurrentArtifact(null, null, "Local APK build · Counter", "Debug APK generated"))
    }
}
