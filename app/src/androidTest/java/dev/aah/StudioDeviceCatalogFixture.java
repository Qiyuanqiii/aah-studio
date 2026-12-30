package dev.aah;

import android.content.Context;
import androidx.activity.ComponentActivity;
import dev.aah.lab.AgentExtensionTool;
import dev.aah.lab.DeviceScreenTools;
import dev.aah.lab.StudioDeviceAssistantKt;
import java.util.List;
import kotlin.Unit;

/** Bind the real catalog used by StudioRunner without executing any tool or granting a permission. */
public final class StudioDeviceCatalogFixture {
    private StudioDeviceCatalogFixture() {}

    public static boolean newTaskDeviceAssistant(Context context) {
        return StudioDeviceAssistantKt.readNewTaskDeviceAssistant(context);
    }

    public static List<AgentExtensionTool> tools(ComponentActivity host, boolean deviceAssistant) {
        return StudioDeviceAssistantKt.studioMainDeviceTools(host, new DeviceScreenTools(host), deviceAssistant,
                ignored -> Unit.INSTANCE, ignored -> { throw new AssertionError("Registry requested calendar permission"); });
    }
}
