package dev.aah

import dev.aah.lab.R

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.DocumentsContract
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Real Android codecs and controls; the synthetic tracks are silent and never leave the test device. */
@RunWith(AndroidJUnit4::class)
class StudioLocalMediaDeviceTest : StudioUiFixture() {
    @Test fun videoAndAudioRespectExplicitPlaybackAndResetOnReopen() {
        assumeTrue(args.getString("studioUi") == "true" && args.getString("studioPreviewMedia") == "true")
        assumeTrue(app.resources.configuration.screenWidthDp < 600)
        assumeTrue(StudioOfflinePreviewFixture.project(app) == null)
        val workspace = requireNotNull(app.getSharedPreferences("android-project", Context.MODE_PRIVATE)
            .getString("workspace_tree", null)?.let(Uri::parse)) { "Select a disposable media-test workspace." }
        val name = "AAH-media-" + UUID.randomUUID().toString().take(8)
        val project = ProjectRecoveryTools.createFixture(app, workspace, name, "dev.aah.preview.media", name)
        try {
            val video = instrumentation.context.assets.open("aah-preview-generated-h264-aac.mp4").use { it.readBytes() }
            write(project, "video/mp4", VIDEO, video)
            write(project, "audio/wav", AUDIO, silentWav())
            runBlocking {
                suspendCoroutineUninterceptedOrReturn<Unit> { StudioOfflinePreviewFixture.open(app, project, name, it) }
            }
            withStudio(phone = true) {
                click(app.getString(R.string.studio_home_projects))
                click(app.getString(R.string.studio_home_project_files))
                click(VIDEO)
                find("本地音视频")
                awaitPausedStart()
                activate("播放")
                find("暂停")
                awaitPosition { it >= 0.04f }
                activate("暂停")
                find("播放")
                val paused = position()
                SystemClock.sleep(500)
                assertTrue("Timeline moved while paused", position() - paused < 0.10f)
                seek(0.65f)
                awaitPosition { it >= 0.45f }
                back()
                click(VIDEO)
                find("本地音视频")
                awaitPausedStart()
                back()
                click(AUDIO)
                find("本地音视频")
                awaitPausedStart()
                activate("播放")
                find("暂停")
                awaitPosition { it >= 0.04f }
                back()
                find("工程文件")
                assertTrue(current().none { it.matches("本地音视频") })
            }
        } finally {
            if (StudioOfflinePreviewFixture.project(app) == project) {
                instrumentation.runOnMainSync { StudioOfflinePreviewFixture.forget(app, project) }
            }
            assertTrue(DocumentsContract.getDocumentId(project) != DocumentsContract.getTreeDocumentId(workspace))
            assertTrue(DocumentsContract.deleteDocument(app.contentResolver, project))
        }
    }

    private fun awaitPausedStart() {
        find("播放")
        assertTrue("Local playback started without a tap", current().none { it.matches("暂停") })
        assertTrue("The media reopened past its initial state", position() <= 0.05f)
    }

    private fun activate(label: String) {
        val node = find(label) { it.control()?.isClickable == true }
        assertTrue(node.control()?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
    }

    private fun sliderNode(): AccessibilityNodeInfo {
        return generateSequence(find("播放位置")) { it.parent }.firstOrNull { it.rangeInfo != null }
            ?: error("Missing accessible seek control")
    }

    private fun position(): Float {
        val range = requireNotNull(sliderNode().rangeInfo)
        assertTrue(range.max > range.min)
        return (range.current - range.min) / (range.max - range.min)
    }

    private fun awaitPosition(ready: (Float) -> Boolean) {
        repeat(30) {
            if (ready(position())) return
            SystemClock.sleep(70)
        }
        error("The timeline never reached the expected position.")
    }

    private fun seek(to: Float) {
        val slider = sliderNode()
        val range = requireNotNull(slider.rangeInfo)
        val args = Bundle().apply {
            putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, range.min + to * (range.max - range.min))
        }
        assertTrue(slider.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, args))
    }

    private fun silentWav(): ByteArray {
        val rate = 8_000
        val sampleBytes = rate * 3 * 2
        return ByteBuffer.allocate(44 + sampleBytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(sampleBytes + 36); put("WAVEfmt ".toByteArray())
            putInt(16); putShort(1); putShort(1); putInt(rate); putInt(rate * 2)
            putShort(2); putShort(16); put("data".toByteArray()); putInt(sampleBytes)
        }.array()
    }

    private fun write(parent: Uri, mime: String, name: String, bytes: ByteArray) {
        val uri = requireNotNull(DocumentsContract.createDocument(app.contentResolver, parent, mime, name))
        requireNotNull(app.contentResolver.openOutputStream(uri)).use { it.write(bytes) }
    }

    private companion object {
        const val VIDEO = "offline-fixture.mp4"
        const val AUDIO = "offline-fixture.wav"
    }
}
