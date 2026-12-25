package io.github.verg1liy.codexlimits;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.os.Build;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.security.GeneralSecurityException;

public final class RefreshJob extends JobService {
    private static final int ID = 52;

    static void enqueue(Context context) {
        if (!LimitsCache.connected(context)) {
            LimitsCache.status(context, LimitsCache.pending(context) ? "Подтвердите вход" : "Откройте приложение");
            return;
        }
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (scheduler.getPendingJob(ID) != null) return;
        ComponentName service = new ComponentName(context, RefreshJob.class);
        LimitsCache.prefs(context).edit().putLong("busy_until", System.currentTimeMillis() + 90_000).apply();
        LimitsWidget.updateAll(context);
        try {
            if (Build.VERSION.SDK_INT >= 31 && scheduler.schedule(
                    new JobInfo.Builder(ID, service).setExpedited(true).build()) == JobScheduler.RESULT_SUCCESS) return;
            if (scheduler.schedule(new JobInfo.Builder(ID, service).setOverrideDeadline(0).build())
                    == JobScheduler.RESULT_SUCCESS) return;
        } catch (IllegalStateException ignored) {
            // Android may throttle an app that has exhausted its job quota.
        }
        LimitsCache.status(context, "Повторите позже");
    }

    @Override public boolean onStartJob(JobParameters params) {
        LimitsCache.WORKER.execute(() -> {
            try {
                refresh(this);
            } finally {
                jobFinished(params, false);
            }
        });
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        return true;
    }

    static void refresh(Context context) {
        if (!LimitsCache.connected(context)) return;
        try {
            JSONObject session = LimitsCache.auth(context);
            JSONObject snapshot;
            try {
                snapshot = CodexClient.usage(session);
            } catch (CodexClient.HttpError error) {
                if (error.status != 401) throw error;
                try {
                    session = CodexClient.renew(session);
                } catch (CodexClient.HttpError renewal) {
                    if (renewal.status == 400 || renewal.status == 401) {
                        requireLogin(context);
                        return;
                    }
                    throw renewal;
                }
                // Persist a rotated refresh token before doing any further I/O.
                LimitsCache.saveAuth(context, session, false);
                snapshot = CodexClient.usage(session);
            }
            LimitsCache.saveSnapshot(context, snapshot);
            LimitsWidget.updateAll(context);
        } catch (CodexClient.HttpError error) {
            if (error.status == 401) requireLogin(context);
            else LimitsCache.status(context, httpMessage(error.status));
        } catch (IOException error) {
            LimitsCache.status(context, "Ошибка сети");
        } catch (JSONException error) {
            LimitsCache.status(context, "Нет данных о лимитах");
        } catch (GeneralSecurityException | IllegalArgumentException error) {
            requireLogin(context);
        }
    }

    private static void requireLogin(Context context) {
        LimitsCache.prefs(context).edit().remove("auth").remove("iv").remove("connected")
                .remove("pending").apply();
        LimitsCache.status(context, "Войдите снова");
    }

    static String httpMessage(int status) {
        return switch (status) {
            case 403 -> "Нет доступа (403)";
            case 429 -> "Повторите позже (429)";
            default -> "Ошибка HTTP " + status;
        };
    }
}
