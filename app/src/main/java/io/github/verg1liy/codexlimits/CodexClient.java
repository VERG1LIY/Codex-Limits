package io.github.verg1liy.codexlimits;

import android.util.Base64;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

import javax.net.ssl.HttpsURLConnection;

/** Personal client of the device-code and usage protocols in openai/codex. */
final class CodexClient {
    static final String VERIFY = "https://auth.openai.com/codex/device";
    private static final String DEVICE = "https://auth.openai.com/api/accounts/deviceauth/";
    private static final String TOKEN = "https://auth.openai.com/oauth/token";
    private static final String USAGE = "https://chatgpt.com/backend-api/wham/usage";
    private static final String CLIENT_ID = "app_EMoamEEZ73f0CkXaXp7hrann";

    static final class HttpError extends IOException {
        final int status;
        HttpError(int status) {
            this.status = status;
        }
    }

    static JSONObject begin() throws IOException, JSONException {
        JSONObject reply = post(DEVICE + "usercode", new JSONObject().put("client_id", CLIENT_ID));
        String code = required(reply, reply.has("user_code") ? "user_code" : "usercode");
        int interval = Math.max(1, reply.optInt("interval", 5));
        return new JSONObject().put("device_auth_id", required(reply, "device_auth_id"))
                .put("user_code", code).put("interval", interval)
                .put("expires", System.currentTimeMillis() + 900_000L);
    }

    static JSONObject poll(JSONObject pending) throws IOException, JSONException {
        JSONObject grant;
        try {
            grant = post(DEVICE + "token", new JSONObject()
                    .put("device_auth_id", required(pending, "device_auth_id"))
                    .put("user_code", required(pending, "user_code")));
        } catch (HttpError error) {
            if (error.status == 403 || error.status == 404) return null;
            throw error;
        }
        String form = "grant_type=authorization_code&client_id=" + CLIENT_ID
                + "&code=" + encode(required(grant, "authorization_code"))
                + "&code_verifier=" + encode(required(grant, "code_verifier"))
                + "&redirect_uri=" + encode("https://auth.openai.com/deviceauth/callback");
        return session(request(TOKEN, form, "application/x-www-form-urlencoded", null), null);
    }

    static JSONObject renew(JSONObject previous) throws IOException, JSONException {
        JSONObject response = post(TOKEN, new JSONObject().put("client_id", CLIENT_ID)
                .put("grant_type", "refresh_token")
                .put("refresh_token", required(previous, "refresh_token")));
        return session(response, previous);
    }

    static void revoke(JSONObject session) throws IOException, JSONException {
        post("https://auth.openai.com/oauth/revoke", new JSONObject()
                .put("client_id", CLIENT_ID).put("token_type_hint", "refresh_token")
                .put("token", required(session, "refresh_token")));
    }

    private static JSONObject session(JSONObject reply, JSONObject previous) throws JSONException {
        String access = required(reply, "access_token");
        String refresh = reply.optString("refresh_token", "");
        if (refresh.isEmpty()) refresh = required(previous, "refresh_token");
        String account = accountId(reply.optString("id_token", ""));
        if (account.isEmpty()) account = accountId(access);
        if (previous != null) {
            String old = previous.optString("account", "");
            if (account.isEmpty()) account = old;
            if (!old.isEmpty() && !old.equals(account)) throw new JSONException("workspace changed");
        }
        return new JSONObject().put("access_token", access).put("refresh_token", refresh)
                .put("account", account);
    }

    // Only a workspace routing hint. Authorization is enforced by the usage service.
    private static String accountId(String token) {
        String[] parts = token.split("\\.");
        if (parts.length != 3) return "";
        try {
            byte[] payload = Base64.decode(parts[1], Base64.URL_SAFE | Base64.NO_WRAP);
            JSONObject claims = new JSONObject(new String(payload, StandardCharsets.UTF_8));
            JSONObject auth = claims.optJSONObject("https://api.openai.com/auth");
            return auth == null ? "" : auth.optString("chatgpt_account_id", "");
        } catch (JSONException | IllegalArgumentException ignored) {
            return "";
        }
    }

    static JSONObject usage(JSONObject session) throws IOException, JSONException {
        JSONObject reply = request(USAGE, null, null, session);
        String account = session.optString("account", "");
        if (!account.isEmpty() && !reply.isNull("account_id")
                && !account.equals(reply.getString("account_id"))) {
            throw new JSONException("workspace mismatch");
        }
        return parseUsage(reply, System.currentTimeMillis());
    }

    static JSONObject parseUsage(JSONObject reply, long now) throws JSONException {
        JSONObject limits = reply.getJSONObject("rate_limit");
        JSONObject snapshot = new JSONObject();
        for (String field : new String[]{"primary_window", "secondary_window"}) {
            JSONObject window = limits.optJSONObject(field);
            if (window == null) continue;
            int seconds = window.getInt("limit_window_seconds");
            if (seconds != 18_000 && seconds != 604_800) continue;
            double used = window.getDouble("used_percent");
            if (!Double.isFinite(used) || used < 0 || used > 100) throw new JSONException("percent");
            long reset = window.optLong("reset_at", 0);
            if (reset <= 0 && window.optInt("reset_after_seconds", -1) >= 0) {
                reset = now / 1000 + window.getInt("reset_after_seconds");
            }
            if (reset < 0 || reset > 253402300799L) throw new JSONException("reset");
            String key = seconds == 18_000 ? "five_hours" : "week";
            snapshot.put(key, new JSONObject().put("remaining_percent", Math.round(100 - used))
                    .put("resets_at_millis", reset * 1000));
        }
        if (snapshot.length() == 0) throw new JSONException("windows");
        return snapshot.put("updated_at_millis", now);
    }

    private static String required(JSONObject object, String key) throws JSONException {
        if (object == null || !(object.opt(key) instanceof String value) || value.isEmpty()) {
            throw new JSONException("missing field");
        }
        return value;
    }

    private static String encode(String value) throws IOException {
        return URLEncoder.encode(value, "UTF-8");
    }

    private static JSONObject post(String url, JSONObject data) throws IOException, JSONException {
        return request(url, data.toString(), "application/json", null);
    }

    private static JSONObject request(String url, String body, String type, JSONObject session)
            throws IOException, JSONException {
        HttpsURLConnection http = (HttpsURLConnection) new URL(url).openConnection();
        try {
            http.setInstanceFollowRedirects(false);
            http.setUseCaches(false);
            http.setConnectTimeout(10_000);
            http.setReadTimeout(15_000);
            http.setRequestProperty("Accept", "application/json");
            http.setRequestProperty("User-Agent", "CodexLimitsAndroid/0.2.0");
            if (session != null) {
                http.setRequestProperty("Authorization", "Bearer " + required(session, "access_token"));
                String account = session.optString("account", "");
                if (!account.isEmpty()) http.setRequestProperty("ChatGPT-Account-Id", account);
            }
            if (body != null) {
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                http.setRequestMethod("POST");
                http.setDoOutput(true);
                http.setFixedLengthStreamingMode(bytes.length);
                http.setRequestProperty("Content-Type", type);
                try (OutputStream out = http.getOutputStream()) {
                    out.write(bytes);
                }
            }
            int status = http.getResponseCode();
            if (status < 200 || status >= 300) throw new HttpError(status);
            if (url.endsWith("/revoke")) return new JSONObject();
            try (InputStream in = http.getInputStream()) {
                ByteArrayOutputStream result = new ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                int size;
                while ((size = in.read(buffer)) != -1) {
                    if (result.size() + size > 1024 * 1024) throw new IOException();
                    result.write(buffer, 0, size);
                }
                return new JSONObject(result.toString("UTF-8"));
            }
        } finally {
            http.disconnect();
        }
    }
}
