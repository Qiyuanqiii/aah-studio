package dev.aah;

import android.os.Bundle;
import dev.aah.lab.GradleJobStatus;
import java.util.ArrayList;
import java.util.Arrays;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class GradleJobStatusReceiptTest {
    private static Bundle status(String op, String... tasks) {
        Bundle b = new Bundle();
        b.putString("state", "succeeded");
        b.putString("operation", op);
        b.putStringArrayList("tasks", new ArrayList<>(Arrays.asList(tasks)));
        return b;
    }

    private static JSONObject receipt(Bundle b) throws Exception {
        return new JSONObject(new GradleJobStatus(b).asToolResult("job"));
    }

    @Test public void polledSelectionsRetainIdentityAndOrder() throws Exception {
        Bundle b = status("test", ":core:test");
        b.putString("testFilter", "example.FirstTest");
        assertEquals("example.FirstTest", receipt(b).getString("test_filter"));
        b.putString("testFilter", "example.SecondTest");
        JSONObject second = receipt(b);
        assertEquals("test", second.getString("operation"));
        assertEquals(":core:test", second.getJSONArray("tasks").getString(0));
        assertEquals("example.SecondTest", second.getString("test_filter"));
        JSONObject multi = receipt(status("task", ":z:check", ":a:assemble"));
        assertEquals(":z:check", multi.getJSONArray("tasks").getString(0));
        assertEquals(":a:assemble", multi.getJSONArray("tasks").getString(1));
        assertFalse(multi.has("test_filter"));
        assertEquals(0, receipt(status("list")).getJSONArray("tasks").length());
    }

    @Test public void partialOrUnknownSelectionsDoNotChangeStatus() throws Exception {
        Bundle old = new Bundle();
        old.putString("operation", "list");
        old.putString("state", "interrupted");
        for (Bundle b : Arrays.asList(old, status("test", ":wrong"), status("other", ":test"))) {
            JSONObject row = receipt(b);
            assertEquals(b.getString("state"), row.getString("state"));
            assertFalse(row.has("operation"));
            assertFalse(row.has("tasks"));
            assertFalse(row.has("test_filter"));
        }
    }
}
