package dev.aah;

import android.content.Context;
import android.content.res.Resources;
import android.os.LocaleList;
import dev.aah.lab.StudioUiLanguage;
import dev.aah.lab.StudioUiLanguageHostKt;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Exercise the production policy against the APK's real compiled resource table. */
final class StudioUiLocaleFixture {
    static Resources follow(Context host, String deviceLanguageTags) {
        LocaleList locales = LocaleList.forLanguageTags(deviceLanguageTags);
        List<Locale> preferred = new ArrayList<>();
        for (int i = 0; i < locales.size(); i++) preferred.add(locales.get(i));
        return StudioUiLanguageHostKt.studioUiResources(host, StudioUiLanguage.SYSTEM.resolve(preferred));
    }
    private StudioUiLocaleFixture() { }
}
