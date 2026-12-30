package dev.aah;

import android.content.Context;
import android.content.Intent;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import dev.aah.lab.CalendarApprovalPlan;
import dev.aah.lab.R;
import java.util.Collections;
import dev.aah.lab.StudioApprovalPrompt;
import dev.aah.lab.StudioCalendarResultsKt;
import dev.aah.lab.StudioQueue;
import kotlin.coroutines.Continuation;
import kotlinx.serialization.json.JsonObject;

/** Same absolute preview builder as the runner. No model, Calendar Provider, permission or external launch. */
final class StudioCalendarConfirmationFixture {
    static Object request(Context context, JsonObject args, Continuation<? super String> cont) {
        Clock clock = Clock.fixed(Instant.parse("2026-12-30T15:59:00Z"), ZoneId.of("Asia/Shanghai"));
        StudioApprovalPrompt prompt = StudioCalendarResultsKt.calendarCreatePrompt(context,
            CalendarApprovalPlan.Companion.prepare(args, clock, Collections.singletonList("fixture-local-key"),
                context.getString(R.string.studio_calendar_sensitive_text)));
        return StudioQueue.Companion.get(context).foreground().requestApproval$engine_lab(prompt, cont);
    }

    static Intent viewIntent(long syntheticRowId) { return StudioCalendarResultsKt.calendarEventViewIntent(syntheticRowId); }
}
