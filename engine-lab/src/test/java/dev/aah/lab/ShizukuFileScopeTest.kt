package dev.aah.lab

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ShizukuFileScopeTest {
    @Test
    fun acceptsExplicitPackageAndUnicodeChild() {
        assertEquals(
            listOf("Android", "data", "dev.example.qa", "files", "logs", "记录.txt"),
            ShizukuFileScope.path("dev.example.qa", "files/logs/记录.txt", file = true),
        )
        assertEquals(
            listOf("Android", "data", "dev.example.qa", "cache"),
            ShizukuFileScope.path("dev.example.qa", "cache", file = false),
        )
    }

    @Test
    fun rejectsPathsOutsideTheSelectedFilesOrCacheDirectory() {
        val rejected = listOf(
            "/files/report.txt", "files/../report.txt", "files//report.txt",
            "files/./report.txt", "files/nested\\report.txt", "../files/report.txt",
            "obb/report.txt", "files/report.txt/", "files/report\u0000.txt", "cache",
        )
        for (path in rejected) {
            assertThrows(path, IllegalArgumentException::class.java) {
                ShizukuFileScope.path("dev.example.qa", path, file = true)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            ShizukuFileScope.path("../dev.example.qa", "files/report.txt", file = true)
        }
    }

    @Test
    fun limitsTextByEncodedBytesAndRejectsInvalidUtf8() {
        val exactLimit = "é".repeat(SHIZUKU_TEXT_BYTES / 2)
        val encoded = ShizukuFileScope.encodeText(exactLimit)
        assertEquals(SHIZUKU_TEXT_BYTES, encoded.size)
        assertEquals(exactLimit, ShizukuFileScope.decodeText(ByteBuffer.wrap(encoded)))
        assertThrows(IllegalArgumentException::class.java) {
            ShizukuFileScope.encodeText(exactLimit + "x")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ShizukuFileScope.encodeText("\uD800")
        }
        assertThrows(IOException::class.java) {
            ShizukuFileScope.decodeText(ByteBuffer.wrap(byteArrayOf(0xC0.toByte(), 0xAF.toByte())))
        }
    }

    @Test
    fun compatibilityTransportPreservesReplacementIdentityAndUtf8Content() {
        val replacement = "𠮷".repeat(SHIZUKU_TEXT_BYTES / 4)
        assertEquals(SHIZUKU_TEXT_BYTES, ShizukuFileScope.encodeText(replacement).size)
        val request = ShizukuFileRequest(
            ShizukuFileAction.REPLACE, "dev.example.qa", "files/记录.txt",
            device = 156L, inode = 1L shl 34, previous = "原内容\n", content = replacement,
        )
        val packet = ByteArrayOutputStream()
        DataOutputStream(packet).use(request::send)
        val decoded = DataInputStream(ByteArrayInputStream(packet.toByteArray())).use { ShizukuFileRequest.receive(it) }
        assertEquals(request, decoded)
    }
}
