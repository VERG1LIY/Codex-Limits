package io.github.verg1liy.codexlimits;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

final class LimitsCache {
    record Window(int remainingPercent, long resetsAtMillis) {}
    record Snapshot(Window fiveHours, Window week, long updatedAtMillis) {}
    record State(Snapshot snapshot, String status) {}

    // Serialize all session operations, including rotating refresh credentials and logout.
    static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static final String KEY = "codex-limits-session-v1";
    private static final String CONNECTED = "connected";
    private static final String PENDING = "pending";
    private static final String SAVED = "saved";

    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("limits", Context.MODE_PRIVATE);
    }

    static boolean connected(Context context) {
        return prefs(context).getBoolean(CONNECTED, false);
    }

    static boolean pending(Context context) {
        return prefs(context).getBoolean(PENDING, false);
    }

    static State read(Context context) {
        SharedPreferences prefs = prefs(context);
        Snapshot snapshot = null;
        try {
            JSONObject data = new JSONObject(prefs.getString("snapshot", "{}"));
            Window fiveHours = readWindow(data.optJSONObject("five_hours"));
            Window week = readWindow(data.optJSONObject("week"));
            long updated = data.optLong("updated_at_millis", 0);
            if (updated > 0 && (fiveHours != null || week != null)) {
                snapshot = new Snapshot(fiveHours, week, updated);
            }
        } catch (JSONException ignored) {
            // A malformed snapshot has the same display state as a missing snapshot.
        }
        String status = prefs.getString("status", "Войдите в приложение");
        if (prefs.getLong("busy_until", 0) > System.currentTimeMillis()) status = "Обновление…";
        else if (snapshot != null && !SAVED.equals(status)) status = "Кэш · " + status;
        else if (snapshot != null) status = "Осталось";
        return new State(snapshot, status);
    }

    private static Window readWindow(JSONObject data) {
        if (data == null) return null;
        int percent = data.optInt("remaining_percent", -1);
        if (percent < 0 || percent > 100) return null;
        return new Window(percent, data.optLong("resets_at_millis", 0));
    }

    static void status(Context context, String message) {
        prefs(context).edit().putString("status", message).remove("busy_until").apply();
        LimitsWidget.updateAll(context);
    }

    static void saveSnapshot(Context context, JSONObject snapshot) throws IOException {
        if (!prefs(context).edit().putString("snapshot", snapshot.toString())
                .putString("status", SAVED).remove("busy_until").commit()) throw new IOException();
    }

    static void clear(Context context, String message) {
        prefs(context).edit().clear().putString("status", message).apply();
        LimitsWidget.updateAll(context);
    }

    static void saveAuth(Context context, JSONObject auth, boolean pending)
            throws GeneralSecurityException, IOException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key());
        byte[] ciphertext = cipher.doFinal(auth.toString().getBytes(StandardCharsets.UTF_8));
        SharedPreferences.Editor editor = prefs(context).edit()
                .putString("iv", Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP))
                .putString("auth", Base64.encodeToString(ciphertext, Base64.NO_WRAP))
                .putBoolean(CONNECTED, !pending).putBoolean(PENDING, pending);
        if (pending || !connected(context)) {
            editor.remove("snapshot").remove("busy_until")
                    .putString("status", pending ? "Подтвердите вход" : "Аккаунт подключён");
        }
        if (!editor.commit()) throw new IOException();
    }

    static JSONObject auth(Context context) throws GeneralSecurityException, IOException, JSONException {
        SharedPreferences prefs = prefs(context);
        byte[] iv = Base64.decode(prefs.getString("iv", ""), Base64.NO_WRAP);
        byte[] ciphertext = Base64.decode(prefs.getString("auth", ""), Base64.NO_WRAP);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, iv));
        return new JSONObject(new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8));
    }

    private static SecretKey key() throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        SecretKey existing = (SecretKey) store.getKey(KEY, null);
        if (existing != null) return existing;
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(KEY,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }
}
