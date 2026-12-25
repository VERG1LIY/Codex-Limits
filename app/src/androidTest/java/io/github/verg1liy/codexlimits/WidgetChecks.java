package io.github.verg1liy.codexlimits;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.security.cert.Certificate;
import java.util.function.BooleanSupplier;
import javax.net.ssl.HttpsURLConnection;

/** Run only on an isolated test device with both widgets pinned in the launcher. */
public final class WidgetChecks extends Instrumentation {
    private static volatile int reads;
    private static volatile int renewals;
    private static volatile int polls;
    private static volatile boolean offline;
    private Context context;

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        context = getTargetContext();
        try {
            URL.setURLStreamHandlerFactory(protocol -> !"https".equals(protocol) ? null : new URLStreamHandler() {
                @Override protected URLConnection openConnection(URL url) {
                    return new Reply(url);
                }
            });
            LimitsCache.clear(context, "Проверка");
            Activity activity = startActivitySync(new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
            runOnMainSync(() -> {
                ScrollView scroll = (ScrollView) ((android.view.ViewGroup) activity
                        .findViewById(android.R.id.content)).getChildAt(0);
                LinearLayout layout = (LinearLayout) scroll.getChildAt(0);
                for (int i = 0; i < layout.getChildCount(); i++) {
                    if (layout.getChildAt(i) instanceof Button b && b.getText().toString().startsWith("Войти")) {
                        b.performClick();
                        return;
                    }
                }
                throw new AssertionError("missing sign-in");
            });
            await(() -> LimitsCache.read(context).snapshot() != null, "sign in and initial job");
            check(polls >= 2 && renewals == 1, "pending, 401 and rotation");
            check(LimitsCache.auth(context).getString("refresh_token").equals("rotated"), "rotation");
            check(!LimitsCache.prefs(context).getAll().toString().contains("rotated"), "encrypted storage");
            runOnMainSync(activity::finishAndRemoveTask);
            getUiAutomation().performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME);
            await(() -> findWidget(getUiAutomation().getRootInActiveWindow()) != null, "home widget");
            int before = reads;
            AccessibilityNodeInfo widget = findWidget(getUiAutomation().getRootInActiveWindow());
            check(widget.performAction(AccessibilityNodeInfo.ACTION_CLICK), "launcher tap");
            await(() -> reads > before && LimitsCache.read(context).snapshot().fiveHours().remainingPercent() == 73,
                    "launcher background refresh");
            LimitsCache.Snapshot saved = LimitsCache.read(context).snapshot();
            check(saved.week().remainingPercent() == 42, "swapped windows");
            offline = true;
            RefreshJob.refresh(context);
            check(saved.equals(LimitsCache.read(context).snapshot())
                    && LimitsCache.read(context).status().startsWith("Кэш"), "offline");
            offline = false;
            JSONObject one = new JSONObject("{rate_limit:{primary_window:{limit_window_seconds:604800,used_percent:100}}}");
            JSONObject parsed = CodexClient.parseUsage(one, 1000);
            check(!parsed.has("five_hours") && parsed.getJSONObject("week").getInt("remaining_percent") == 0,
                    "weekly only");
            RefreshJob.refresh(context);
            runOnMainSync(this::renderSheet);
            result.putString("result", "PASS: login, pending, token exchange, renewal, launcher tap, cache, weekly, sizes");
            finish(Activity.RESULT_OK, result);
        } catch (Throwable failure) {
            result.putString("failure", failure.getClass().getName() + " at " + failure.getStackTrace()[0]
                    + (failure instanceof AssertionError ? " " + failure.getMessage() : ""));
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    private static AccessibilityNodeInfo findWidget(AccessibilityNodeInfo node) {
        if (node == null) return null;
        if (node.isClickable() && String.valueOf(node.getContentDescription()).contains("Нажмите, чтобы обновить")) {
            return node;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo match = findWidget(node.getChild(i));
            if (match != null) return match;
        }
        return null;
    }

    private void renderSheet() {
        Bitmap sheet = Bitmap.createBitmap(760, 920, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(sheet);
        canvas.drawColor(0xff091419);
        Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        text.setColor(0xffd0e7e5);
        text.setTextSize(22);
        canvas.drawText("Лимиты Codex  /  Тестовые данные", 36, 44, text);
        int[][] boxes = {{1,1,36,116},{2,1,204,116},{3,1,36,262},{4,1,364,262},
                {2,2,36,410},{3,2,364,410},{4,2,36,652},{4,3,364,652}};
        for (int[] box : boxes) {
            int w = box[0] * 78 - 12;
            int h = box[1] * 78 - 12;
            canvas.drawText(box[0] + " × " + box[1], box[2], box[3] - 14, text);
            View view = LimitsWidget.render(context, w, h).apply(context, new LinearLayout(context));
            view.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
            view.layout(0, 0, w, h);
            canvas.save();
            canvas.translate(box[2], box[3]);
            view.draw(canvas);
            canvas.restore();
        }
        try (FileOutputStream stream = new FileOutputStream(new File(context.getFilesDir(), "sizes.png"))) {
            sheet.compress(Bitmap.CompressFormat.PNG, 100, stream);
        } catch (IOException error) {
            throw new AssertionError("screenshot");
        }
    }

    private static void check(boolean ok, String phase) {
        if (!ok) throw new AssertionError(phase);
    }

    private static void await(BooleanSupplier condition, String phase) {
        long end = SystemClock.elapsedRealtime() + 20000;
        while (!condition.getAsBoolean() && SystemClock.elapsedRealtime() < end) SystemClock.sleep(120);
        check(condition.getAsBoolean(), phase);
    }

    private static final class Reply extends HttpsURLConnection {
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        String response;
        Reply(URL url) { super(url); }
        @Override public void connect() {}
        @Override public void disconnect() {}
        @Override public boolean usingProxy() { return false; }
        @Override public String getCipherSuite() { return null; }
        @Override public Certificate[] getLocalCertificates() { return null; }
        @Override public Certificate[] getServerCertificates() { return null; }
        @Override public ByteArrayOutputStream getOutputStream() { return body; }
        @Override public int getResponseCode() throws IOException {
            String sent = body.toString("UTF-8");
            switch (url.getPath()) {
                case "/api/accounts/deviceauth/usercode":
                    response = "{device_auth_id:'test',user_code:'TEST',interval:'1'}";
                    break;
                case "/api/accounts/deviceauth/token":
                    if (polls++ == 0) return 403;
                    response = "{authorization_code:'grant',code_verifier:'verifier'}";
                    break;
                case "/oauth/token":
                    if (sent.contains("authorization_code") && sent.contains("code_verifier=verifier")) {
                        response = "{access_token:'expired',refresh_token:'first'}";
                    } else if (sent.contains("first")) {
                        renewals++;
                        response = "{access_token:'valid',refresh_token:'rotated'}";
                    } else return 400;
                    break;
                case "/backend-api/wham/usage":
                    if (offline) throw new IOException();
                    reads++;
                    if (!"Bearer valid".equals(getRequestProperty("Authorization"))) return 401;
                    long now = System.currentTimeMillis() / 1000;
                    response = "{rate_limit:{secondary_window:{used_percent:" + (reads == 2 ? 80 : 27)
                            + ",limit_window_seconds:18000,reset_at:" + (now + 7200)
                            + "},primary_window:{used_percent:58,limit_window_seconds:604800,reset_at:"
                            + (now + 259200) + "}}}";
                    break;
                default: return 404;
            }
            return 200;
        }
        @Override public ByteArrayInputStream getInputStream() {
            return new ByteArrayInputStream(response.getBytes(StandardCharsets.UTF_8));
        }
    }
}
