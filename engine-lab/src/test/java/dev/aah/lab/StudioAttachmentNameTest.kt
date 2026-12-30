package dev.aah.lab

import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class StudioAttachmentNameTest {
    @Test fun missingAndBlankProviderNamesRetainTheOriginalStableFallback() {
        for (raw in listOf(null, "", "  \t")) {
            for (fallback in listOf("所选文件", "所选数据库")) {
                val info = StudioAttachmentName.read(fallback) { raw }
                assertEquals("已选文件", info.stable)
                assertEquals(StudioAttachmentName.Source.UNNAMED, info.source)
                assertEquals("Selected file", info.label("Selected file", "Selected database"))
            }
        }
    }

    @Test fun pendingAndThrowingProvidersUseTheOldTypedFallbackWithoutChangingTheToolName() {
        for ((stable, label) in listOf("所选文件" to "Selected file", "所选数据库" to "Selected database")) {
            val missing = StudioAttachmentName.pending(stable)
            assertEquals(missing, StudioAttachmentName.read(stable) { throw SecurityException("fixture") })
            assertEquals(missing, StudioAttachmentName.read(stable) { throw IllegalArgumentException("fixture") })
            assertEquals(stable, missing.stable)
            assertEquals(label, missing.label("Selected file", label))
        }
    }

    @Test fun realFileNamesIncludingEveryChinesePlaceholderAreNeverTranslated() {
        for (name in listOf("已选文件", "所选文件", "所选数据库", "我的工程 notes.txt", "  preserved.md ")) {
            val info = StudioAttachmentName.read("所选文件") { name }
            assertEquals(StudioAttachmentName.Source.PROVIDER, info.source)
            assertEquals(name, info.stable)
            assertEquals(name, info.label("Selected file", "Selected database"))
        }
    }

    @Test fun coroutineCancellationDoesNotBecomeASelectedFile() {
        assertThrows(CancellationException::class.java) {
            StudioAttachmentName.read("所选文件") { throw CancellationException("fixture") }
        }
    }
}
