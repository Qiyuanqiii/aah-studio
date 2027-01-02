package dev.aah.lab

import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element

class StudioComparisonFilePreviewTest {
    // JVM tests run from either the module or repository root. Resolve the same XML resource
    // as the UI, using the production app-language policy and a deliberately opposite host.
    private fun renderNotice(read: Result<ProjectChangeJournal.Change>, language: StudioUiLanguage, host: Locale): String {
        val notice = comparisonFilePreview(read) as StudioComparisonFilePreview.Notice
        assertEquals(R.string.studio_version_compare_read_error, notice.label)
        val folder = if (language.resolve(listOf(host)).language == "en") "values-en" else "values"
        val relative = "src/main/res/$folder/studio_version_comparison.xml"
        val xml = listOf(File(relative), File("engine-lab", relative)).first { it.isFile }
        val elements = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xml).getElementsByTagName("string")
        return (0 until elements.length).map { elements.item(it) as Element }
            .single { it.getAttribute("name") == "studio_version_compare_read_error" }.textContent
    }

    @Test fun failuresAndAbsentContentShowTheCurrentUiLanguageNotDiagnostics() {
        val reads = listOf(
            Result.failure(IllegalStateException("版本文件缺失或校验失败 · fixture.txt")),
            Result.failure(IllegalStateException("unreadable /synthetic/example.txt")),
            Result.failure(IllegalStateException()),
            Result.success(ProjectChangeJournal.Change("fixture.txt", null, null, false)),
        )
        for (read in reads) {
            assertEquals("Unable to read the source file.", renderNotice(read, StudioUiLanguage.ENGLISH, Locale.CHINESE))
            assertEquals("无法读取源码", renderNotice(read, StudioUiLanguage.CHINESE, Locale.ENGLISH))
        }
    }

    @Test fun readableAndEmptyFilesKeepTheExactSourceAndDiffInput() {
        for ((before, after) in listOf("old" to "new", null to "", "" to null, "old" to "", "only before" to null)) {
            val change = ProjectChangeJournal.Change("fixture.txt", before, after, false)
            val preview = comparisonFilePreview(Result.success(change)) as StudioComparisonFilePreview.Content
            assertEquals(change, preview.change)
            assertEquals(after ?: before, preview.text)
        }
    }
}
