package io.github.verg1liy.codexlimits;

import android.app.Activity;
import android.appwidget.AppWidgetManager;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.security.GeneralSecurityException;

public final class MainActivity extends Activity {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final SharedPreferences.OnSharedPreferenceChangeListener changes = (prefs, key) -> showState();
    private LinearLayout content;
    private TextView status;
    private TextView code;
    private Button account;
    private Button verify;
    private Button refresh;
    private boolean running;
    private boolean active;
    private final Runnable poll = () -> login(false);

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xff0c181d);
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            scroll.setOnApplyWindowInsetsListener((view, insets) -> {
                var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return insets;
            });
        }
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(20), dp(12), dp(20), dp(24));
        scroll.addView(content);
        setContentView(scroll);

        heading(getString(R.string.app_name));
        AppWidgetManager manager = AppWidgetManager.getInstance(this);
        if (manager.isRequestPinAppWidgetSupported()) {
            button(getString(R.string.pin_widget), view -> pin(LimitsWidget.class));
            button("Добавить компактный · 1×1", view -> pin(CompactWidget.class));
            label(getString(R.string.pin_manually));
        } else {
            label("Чтобы добавить виджет, удерживайте пустое место на рабочем столе → Виджеты → Лимиты Codex. Перетащите виджет рядом со значками. Удерживайте его и тяните за края для смены размера.");
        }
        heading("Аккаунт ChatGPT");
        status = label("");
        code = label("");
        code.setTextSize(26);
        code.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        code.setTextColor(0xffa6e5cb);
        code.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        code.setSaveEnabled(false);
        verify = button("Открыть auth.openai.com", view -> open(CodexClient.VERIFY));
        account = button("Войти через ChatGPT", view -> {
            if (LimitsCache.connected(this) || LimitsCache.pending(this)) disconnect();
            else login(true);
        });
        refresh = button("Обновить лимиты", view -> RefreshJob.enqueue(this));
        button(getString(R.string.open_dashboard), view -> open("https://chatgpt.com/codex/settings/usage"));
        showState();
    }

    private void pin(Class<?> provider) {
        AppWidgetManager manager = AppWidgetManager.getInstance(this);
        try {
            if (manager.requestPinAppWidget(new ComponentName(this, provider), null, null)) return;
        } catch (IllegalStateException | SecurityException ignored) {
            // Some OEM launchers expose the API but refuse programmatic pinning.
        }
        Toast.makeText(this, R.string.pin_manually, Toast.LENGTH_LONG).show();
    }

    @Override protected void onResume() {
        super.onResume();
        active = true;
        LimitsCache.prefs(this).registerOnSharedPreferenceChangeListener(changes);
        showState();
        if (!running && LimitsCache.pending(this)) login(false);
    }

    @Override protected void onPause() {
        active = false;
        handler.removeCallbacks(poll);
        LimitsCache.prefs(this).unregisterOnSharedPreferenceChangeListener(changes);
        super.onPause();
    }

    private void showState() {
        boolean connected = LimitsCache.connected(this);
        boolean pending = LimitsCache.pending(this);
        LimitsCache.State state = LimitsCache.read(this);
        String message = state.status();
        if (pending) {
            message = "Запомните код. Откройте страницу OpenAI, войдите и введите его в течение 15 минут. Затем вернитесь сюда. Если вход по коду выключен, проверьте настройки безопасности ChatGPT.";
        } else if (connected) {
            message = "Аккаунт подключён. Коснитесь виджета для обновления.";
            if (state.snapshot() == null || !"Осталось".equals(state.status())) {
                message += "\n" + state.status();
            }
        } else {
            message += "\nДля входа подтвердите одноразовый код в браузере. Это независимый виджет, использующий вход Codex.";
        }
        status.setText(message);
        account.setEnabled(!running || pending);
        account.setText(pending ? "Отменить вход" : connected ? "Выйти и очистить данные" : "Войти через ChatGPT");
        verify.setVisibility(pending ? View.VISIBLE : View.GONE);
        code.setVisibility(pending ? View.VISIBLE : View.GONE);
        if (!pending) code.setText("");
        refresh.setVisibility(connected ? View.VISIBLE : View.GONE);
    }

    private void login(boolean begin) {
        if (running) return;
        running = true;
        if (begin) {
            account.setEnabled(false);
            status.setText(R.string.requesting_code);
        }
        LimitsCache.WORKER.execute(() -> {
            String notice = null;
            long next = 0;
            try {
                if (begin && !LimitsCache.connected(this) && !LimitsCache.pending(this)) {
                    LimitsCache.saveAuth(this, CodexClient.begin(), true);
                    LimitsWidget.updateAll(this);
                }
                if (LimitsCache.pending(this)) {
                    JSONObject challenge = LimitsCache.auth(this);
                    if (System.currentTimeMillis() >= challenge.getLong("expires")) {
                        LimitsCache.clear(this, "Срок кода истёк. Войдите снова");
                    } else {
                        String value = challenge.getString("user_code");
                        handler.post(() -> {
                            if (LimitsCache.pending(this)) code.setText(value);
                        });
                        long interval = challenge.getLong("interval") * 1000;
                        long now = System.currentTimeMillis();
                        long wait = LimitsCache.prefs(this).getLong("poll_at", 0) - now;
                        if (begin || wait > 0) {
                            next = begin ? interval : wait;
                            if (begin) LimitsCache.prefs(this).edit().putLong("poll_at", now + next).apply();
                        } else {
                            LimitsCache.prefs(this).edit().putLong("poll_at", now + interval).apply();
                            JSONObject session = CodexClient.poll(challenge);
                            if (session == null) next = interval;
                            else {
                                LimitsCache.saveAuth(this, session, false);
                                handler.post(() -> RefreshJob.enqueue(getApplicationContext()));
                            }
                        }
                    }
                }
            } catch (CodexClient.HttpError error) {
                notice = RefreshJob.httpMessage(error.status);
                if (error.status == 400 || error.status == 401) {
                    LimitsCache.clear(this, "Войдите снова");
                } else if (LimitsCache.pending(this)) next = 30_000;
            } catch (IOException error) {
                notice = "Проверьте соединение с OpenAI";
                if (LimitsCache.pending(this)) next = 15_000;
            } catch (JSONException | GeneralSecurityException | IllegalArgumentException error) {
                LimitsCache.clear(this, "Не удалось завершить вход");
                notice = "Не удалось завершить вход. Запросите новый код.";
            }
            String errorText = notice;
            long delay = next;
            handler.post(() -> {
                running = false;
                if (!active) return;
                showState();
                if (errorText != null) status.setText(errorText);
                if (delay > 0 && LimitsCache.pending(this)) handler.postDelayed(poll, delay);
            });
        });
    }

    private void disconnect() {
        handler.removeCallbacks(poll);
        account.setEnabled(false);
        LimitsCache.WORKER.execute(() -> {
            JSONObject session = null;
            try {
                if (LimitsCache.connected(this)) session = LimitsCache.auth(this);
            } catch (Exception ignored) {
                // Local logout must also work if the key is unavailable.
            }
            LimitsCache.clear(this, "Войдите в приложение");
            handler.post(this::showState);
            if (session != null) {
                try {
                    CodexClient.revoke(session);
                } catch (IOException | JSONException ignored) {
                    LimitsCache.status(this, "Локальный выход. Отзыв сессии не подтверждён");
                }
            }
        });
    }

    private void open(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE));
        } catch (ActivityNotFoundException ignored) {
            Toast.makeText(this, R.string.dashboard_error, Toast.LENGTH_LONG).show();
        }
    }

    private void heading(String text) {
        TextView heading = label(text);
        heading.setTextSize(21);
        heading.setTextColor(Color.WHITE);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
    }

    private TextView label(String text) {
        TextView label = new TextView(this);
        label.setText(text);
        label.setTextSize(15);
        label.setTextColor(0xffc6d9d5);
        label.setPadding(0, dp(9), 0, dp(10));
        content.addView(label);
        return label;
    }

    private Button button(String text, View.OnClickListener action) {
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setText(text);
        button.setOnClickListener(action);
        content.addView(button);
        return button;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
