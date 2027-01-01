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
    @Test fun displayFollowsTheDragAcrossPlaybackTicksUntilReleased() {
        val duration = 120_000
        assertEquals(5_000, mediaDisplayPosition(5_000, duration, null))
        assertEquals(90_000, mediaDisplayPosition(5_000, duration, 90_000f))
        assertEquals(90_000, mediaDisplayPosition(5_250, duration, 90_000f))
        assertEquals(90_250, mediaDisplayPosition(90_250, duration, null))
        // Converting this playback tick to Float would round it into the next second.
        assertEquals(16_777_999, mediaDisplayPosition(16_777_999, 18_000_000, null))
    }

    @Test fun displayedTargetTruncatesAndClampsLikeSeek() {
        fun display(drag: Float) = mediaDisplayPosition(5_000, 120_000, drag)
        assertEquals(89_999, display(89_999.75f))
        assertEquals(0, display(0f))
        assertEquals(0, display(-1f))
        assertEquals(120_000, display(120_000f))
        assertEquals(120_000, display(120_001f))
        assertEquals(0, mediaDisplayPosition(0, 0, 90_000f))
        assertEquals(0, mediaDisplayPosition(5_000, -1, null))
    }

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

    @Test fun previewAcceptsAnMp4FileTypeBoxAfterBoundedTopLevelPadding() = inCache { cache ->
        fun box(type: String, payload: ByteArray) = ByteBuffer.allocate(8 + payload.size)
            .putInt(8 + payload.size).put(type.toByteArray(Charsets.US_ASCII)).put(payload).array()
        val fileType = box("ftyp", "isom".toByteArray() + ByteArray(4))
        val padding = box("free", ByteArray(0))
        val longFormPadding = ByteBuffer.allocate(16)
            .putInt(1).put("free".toByteArray(Charsets.US_ASCII)).putLong(16).array()
        val nearLimit = box("free", ByteArray(112))
        // Starting offsets 0, 8, 16 and 120 are within the initial probe.
        for (prefix in listOf(ByteArray(0), padding, padding + padding, longFormPadding, nearLimit)) {
            val bytes = prefix + fileType
            StudioLocalMedia.openProjectSnapshot("movies/clip.mp4", cache) { out ->
                out.write(bytes)
                bytes.size.toLong()
            }.use { assertEquals(bytes.size.toLong(), it.byteCount) }
            StudioLocalMedia.openSnapshot("sample.m4a", StudioLocalMediaKind.MP4_AUDIO, bytes.inputStream(), cache)
                .use { assertEquals(StudioLocalMediaKind.MP4_AUDIO, it.kind) }
        }
        // An ftyp inside a padding payload is not a top-level box; neither is a
        // file-type box beyond the probe window evidence for this bounded check.
        for (bytes in listOf(box("free", fileType), nearLimit + padding + fileType, box("mdat", fileType), wave())) {
            assertThrows(StudioLocalMediaException::class.java) {
                StudioLocalMedia.openSnapshot("clip.mp4", StudioLocalMediaKind.MP4_VIDEO, bytes.inputStream(), cache)
            }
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
