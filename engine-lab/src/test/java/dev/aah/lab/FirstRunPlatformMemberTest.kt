package dev.aah.lab

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FirstRunPlatformMemberTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun readsOnlyThePinnedMemberAndNeverTheFollowingArchiveBytes() {
        val fixture = fixture()
        val input = object : ByteArrayInputStream(fixture.bytes) { val position: Int get() = pos }
        val extracted = temp.root.resolve("android.jar")
        copyCounterPlatformMember(input, fixture.member, extracted)
        assertArrayEquals(fixture.payload, extracted.readBytes())
        assertEquals(fixture.member.offset + fixture.member.zipBytes, input.position.toLong())
        assertTrue(input.position < fixture.bytes.size)
    }

    @Test fun requiresVerifiedMemberDigestAndCompleteBytes() {
        val fixture = fixture()
        val output = temp.root.resolve("wrong-digest.jar")
        assertThrows(IllegalStateException::class.java) {
            copyCounterPlatformMember(ByteArrayInputStream(fixture.bytes), fixture.member.copy(digest = "c".repeat(64)), output)
        }
        assertFalse(output.exists())
        val truncated = temp.root.resolve("truncated.jar")
        val limit = (fixture.member.offset + fixture.member.zipBytes - 4).toInt()
        assertThrows(IOException::class.java) {
            copyCounterPlatformMember(ByteArrayInputStream(fixture.bytes.take(limit).toByteArray()), fixture.member, truncated)
        }
        assertFalse(truncated.exists())
    }

    @Test fun metadataBindsTheSignedSdkRevisionAndRejectsAbsurdRanges() {
        val fixture = fixture()
        val pinned = fixture.member
        val version = "a".repeat(64)
        val fields = "$version ${pinned.offset} ${pinned.zipBytes} ${pinned.uncompressedBytes} ${pinned.digest}"
        assertEquals(pinned, CounterPlatformMember.parse(fields, version))
        assertThrows(IllegalArgumentException::class.java) { CounterPlatformMember.parse(fields, "b".repeat(64)) }
        assertThrows(IllegalArgumentException::class.java) {
            CounterPlatformMember.parse("$version 9999999999 200 100 ${pinned.digest}", version)
        }
    }

    private data class Fixture(val bytes: ByteArray, val member: CounterPlatformMember, val payload: ByteArray)

    private fun fixture(): Fixture {
        val payload = ByteArray(8000) { ((it * 29) % 247).toByte() }
        val output = ByteArrayOutputStream()
        var start = 0L
        var length = 0L
        ZipOutputStream(output).use { zip ->
            fun member(path: String, content: ByteArray) {
                val deflated = ByteArrayOutputStream()
                val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
                try { DeflaterOutputStream(deflated, deflater).use { it.write(content) } } finally { deflater.end() }
                val entry = ZipEntry(path).apply {
                    method = ZipEntry.DEFLATED
                    size = content.size.toLong()
                    compressedSize = deflated.size().toLong()
                    crc = CRC32().apply { update(content) }.value
                }
                zip.putNextEntry(entry)
                zip.write(content)
                zip.closeEntry()
            }
            member("aar/first.aar", ByteArray(937))
            start = output.size().toLong()
            member("android.jar", payload)
            length = output.size() - start
            member("runtime/extra.txt", ByteArray(247))
        }
        return Fixture(output.toByteArray(), CounterPlatformMember(start, length, payload.size.toLong(), payload.studioDigest()), payload)
    }
}
