package dev.aah;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.content.Intent;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import dev.aah.lab.PickStudioLocalPreview;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public class StudioLocalPreviewPickerDeviceTest {
    @Test public void previewPickerRequestsOpenableLocalDocumentsAndKeepsMimeFilters() {
        assertLocalCapture(new String[] {"application/zip", "application/x-zip-compressed"});
        assertLocalCapture(new String[] {"audio/*", "video/*"});
    }

    private static void assertLocalCapture(String[] mimeTypes) {
        Intent request = new PickStudioLocalPreview().createIntent(
                InstrumentationRegistry.getInstrumentation().getTargetContext(), mimeTypes);
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, request.getAction());
        assertTrue(request.hasCategory(Intent.CATEGORY_OPENABLE));
        assertTrue(request.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, false));
        assertArrayEquals(mimeTypes, request.getStringArrayExtra(Intent.EXTRA_MIME_TYPES));
    }
}
