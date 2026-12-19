package dev.aah.lab

import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioLocalMediaTest {
    @Test fun routesCommonLocalContainersAndKnownPickerMimeTypes() {
        assertEquals(StudioLocalMediaKind.MP4_VIDEO, StudioLocalMediaKind.fromPath("assets/demo.MP4"))
        assertEquals(StudioLocalMediaKind.MP4_AUDIO, StudioLocalMediaKind.fromPath("demo.m4a"))
        assertEquals(StudioLocalMediaKind.WAV, StudioLocalMediaKind.fromSelection("wire", "audio/x-wav"))
        assertEquals(StudioLocalMediaKind.MP3, StudioLocalMediaKind.fromSelection("recording", "audio/mpeg"))
        assertNull(StudioLocalMediaKind.fromSelection("README", "text/plain"))
        assertFalse("site/index.html".isStudioMediaPreview())
    }

    @Test fun localSnapshotKeepsOnlyBoundedMediaWithTheChosenType() = inCache { cache ->
        val wave = wave()
        StudioLocalMedia.openProjectSnapshot("audio/测试.WAV", cache) { output ->
            output.write(wave)
            wave.size.toLong()
        }.use {
            assertEquals("测试.WAV", it.displayName)
            assertEquals(wave.size.toLong(), it.byteCount)
            assertEquals("audio/wav", it.kind.mimeType)
            assertFalse(it.kind.isVideo)
        }
        assertThrows(StudioLocalMediaException::class.java) {
            StudioLocalMedia.openSnapshot("test.mp4", StudioLocalMediaKind.MP4_VIDEO, wave.inputStream(), cache)
        }
    }

    @Test fun rejectsStaleOrOversizedSnapshotCopiesEvenIfMetadataClaimsOtherwise() = inCache { cache ->
        val wave = wave()
        assertThrows(StudioLocalMediaException::class.java) {
            StudioLocalMedia.openProjectSnapshot("clip.wav", cache) { output ->
                output.write(wave)
                wave.size.toLong() + 1
            }
        }
        val overLimit = object : InputStream() {
            var remaining = STUDIO_LOCAL_MEDIA_MAX_BYTES + 1
            override fun read(): Int = if (remaining-- > 0) 0 else -1
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                val amount = minOf(remaining, length.toLong()).toInt()
                if (amount <= 0) return -1
                bytes.fill(0, offset, offset + amount)
                remaining -= amount
                return amount
            }
        }
        assertThrows(StudioLocalMediaException::class.java) {
            StudioLocalMedia.openSnapshot("clip.wav", StudioLocalMediaKind.WAV, overLimit, cache)
        }
    }

    private fun wave(): ByteArray {
        val sampleBytes = 480
        val buffer = ByteBuffer.allocate(44 + sampleBytes).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray()).putInt(36 + sampleBytes).put("WAVEfmt ".toByteArray()).putInt(16)
        buffer.putShort(1).putShort(1).putInt(8000).putInt(16000).putShort(2).putShort(16)
        buffer.put("data".toByteArray()).putInt(sampleBytes)
        return buffer.array()
    }

    private fun inCache(run: (File) -> Unit) {
        val cache = Files.createTempDirectory("studio-local-media-test-").toFile()
        try {
            run(cache)
            assertTrue(cache.list().orEmpty().isEmpty())
        } finally {
            cache.deleteRecursively()
        }
    }
}
