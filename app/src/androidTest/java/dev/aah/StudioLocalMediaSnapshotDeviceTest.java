package dev.aah;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.content.Context;
import android.media.MediaPlayer;
import android.net.Uri;
import androidx.core.content.FileProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import dev.aah.lab.StudioLocalMedia;
import dev.aah.lab.StudioLocalMediaException;
import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public class StudioLocalMediaSnapshotDeviceTest {
    @Test public void localVideoAndAudioUseTheSelectedSnapshotAndPlatformDecoder() throws Exception {
        prepareSelectedMedia("sample.mp4", true, false);
        prepareSelectedMedia("sample.wav", false, true);
    }

    private void prepareSelectedMedia(String filename, boolean video, boolean playMuted) throws Exception {
        Instrumentation test = InstrumentationRegistry.getInstrumentation();
        Context app = test.getTargetContext();
        File shareable = new File(app.getCacheDir(), "gradle-inputs");
        assertTrue(shareable.isDirectory() || shareable.mkdirs());
        File fixture = Files.createTempDirectory(shareable.toPath(), "media-preview-device-").toFile();
        File selected = new File(fixture, filename);
        try {
            try (InputStream asset = test.getContext().getAssets().open(video ? "aah-preview-generated-h264-aac.mp4" : "studio-preview/" + filename)) {
                Files.copy(asset, selected.toPath());
            }
            // A raw filesystem URI is not a picker authorization.
            assertThrows(StudioLocalMediaException.class,
                    () -> StudioLocalMedia.Companion.openSelected(app, Uri.fromFile(selected)));
            Uri source = FileProvider.getUriForFile(app, app.getPackageName() + ".project-apks", selected);
            try (StudioLocalMedia snapshot = StudioLocalMedia.Companion.openSelected(app, source)) {
                assertEquals(video, snapshot.getKind().isVideo());
                assertTrue(snapshot.getByteCount() > 0);
                Files.delete(selected.toPath());
                CountDownLatch prepared = new CountDownLatch(1);
                CountDownLatch played = new CountDownLatch(1);
                AtomicReference<MediaPlayer> owner = new AtomicReference<>();
                AtomicReference<Throwable> error = new AtomicReference<>();
                test.runOnMainSync(() -> {
                    MediaPlayer player = new MediaPlayer();
                    owner.set(player);
                    player.setOnErrorListener((target, what, extra) -> {
                        error.compareAndSet(null, new IllegalStateException("MediaPlayer: " + what + " / " + extra));
                        prepared.countDown();
                        played.countDown();
                        return true;
                    });
                    player.setOnPreparedListener(target -> {
                        try {
                            assertTrue(target.getDuration() > 0);
                            if (video) assertEquals(96, target.getVideoWidth());
                            if (playMuted) {
                                target.setVolume(0f, 0f);
                                target.start();
                            }
                        } catch (Throwable failure) {
                            error.compareAndSet(null, failure);
                            played.countDown();
                        } finally {
                            prepared.countDown();
                        }
                    });
                    player.setOnCompletionListener(target -> played.countDown());
                    try {
                        snapshot.setDataSource(player);
                        player.prepareAsync();
                    } catch (Exception failure) {
                        error.compareAndSet(null, failure);
                        prepared.countDown();
                        played.countDown();
                    }
                });
                try {
                    assertTrue("Local decoder did not prepare " + filename, prepared.await(10, TimeUnit.SECONDS));
                    assertNull(error.get());
                    if (playMuted) {
                        assertTrue("Local WAV did not finish playback", played.await(10, TimeUnit.SECONDS));
                        assertNull(error.get());
                    }
                } finally {
                    assertNotNull(owner.get());
                    test.runOnMainSync(() -> owner.get().release());
                }
            }
        } finally {
            Files.deleteIfExists(selected.toPath());
            Files.deleteIfExists(fixture.toPath());
        }
    }
}
