package dev.aah;

import android.content.Context;
import android.content.SharedPreferences;
import dev.aah.lab.BuildConfig;
import dev.aah.lab.EncryptedStudioSettings;
import dev.aah.lab.ModelVault;
import org.json.JSONArray;
import org.json.JSONObject;

/** Real ModelVault persistence with deliberately invalid synthetic credentials on a fresh debug-only AVD. */
final class StudioHomePlanFixture {
    static final String MODEL = "fixture-plan-model";

    static AutoCloseable configure(Context app) throws Exception {
        if (!BuildConfig.LOCAL_CHATGPT) throw new IllegalStateException("Expected the plan-enabled test APK");
        SharedPreferences plans = app.getSharedPreferences("encrypted_chatgpt_accounts", Context.MODE_PRIVATE);
        if (!plans.getAll().isEmpty() || !app.getSharedPreferences("encrypted_model_settings", Context.MODE_PRIVATE).getAll().isEmpty()
                || new ModelVault(app).load() != null) {
            throw new IllegalStateException("Refusing to replace a real or existing profile");
        }
        String profile = "offline-home-chrome-fixture";
        JSONObject account = new JSONObject()
                .put("id", profile).put("client", "fixture-not-a-real-client").put("subject", "fixture")
                .put("access", "synthetic-no-access").put("refresh", "synthetic-no-refresh")
                .put("expires", Long.MAX_VALUE).put("scope", "chatgpt.tokens.use.direct resource.invoke").put("model", MODEL);
        JSONObject state = new JSONObject()
                .put("host", "urn:uuid:00000000-0000-4000-8000-000000000001")
                .put("source", profile).put("welcomed", true).put("profiles", new JSONArray().put(account));
        var storage = new EncryptedStudioSettings(app, "encrypted_chatgpt_accounts", "dev.aah.chatgpt.v1");
        storage.save(state);
        try {
            var loaded = new ModelVault(app).load();
            if (loaded == null || !MODEL.equals(loaded.getModel()) || !loaded.getKey().isEmpty()) {
                throw new IllegalStateException("The locally configured synthetic plan was not loaded");
            }
        } catch (Exception failure) {
            plans.edit().clear().commit();
            throw failure;
        }
        return () -> {
            // Do not sign out, revoke, refresh, or request a real model. Only this synthetic preference is removed.
            if (!plans.edit().clear().commit() || new ModelVault(app).load() != null) {
                throw new IllegalStateException("Synthetic plan cleanup failed");
            }
        };
    }
}
