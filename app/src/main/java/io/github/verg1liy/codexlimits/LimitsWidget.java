package io.github.verg1liy.codexlimits;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.util.SizeF;
import android.widget.RemoteViews;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

public class LimitsWidget extends AppWidgetProvider {
    @Override
    public void onUpdate(Context context, AppWidgetManager manager, int[] ids) {
        for (int id : ids) {
            onAppWidgetOptionsChanged(context, manager, id, manager.getAppWidgetOptions(id));
        }
    }

    @Override
    public void onAppWidgetOptionsChanged(Context context, AppWidgetManager manager,
                                          int id, Bundle options) {
        manager.updateAppWidget(id, sizedViews(context, options, this instanceof CompactWidget));
    }

    static void updateAll(Context context) {
        AppWidgetManager manager = AppWidgetManager.getInstance(context);
        for (LimitsWidget provider : new LimitsWidget[]{new LimitsWidget(), new CompactWidget()}) {
            ComponentName name = new ComponentName(context, provider.getClass());
            provider.onUpdate(context, manager, manager.getAppWidgetIds(name));
        }
    }

    private static RemoteViews sizedViews(Context context, Bundle options, boolean compact) {
        if (Build.VERSION.SDK_INT >= 31) {
            ArrayList<SizeF> sizes = options.getParcelableArrayList(AppWidgetManager.OPTION_APPWIDGET_SIZES);
            if (sizes != null && !sizes.isEmpty() && sizes.size() <= 16) {
                Map<SizeF, RemoteViews> variants = new LinkedHashMap<>();
                for (SizeF size : sizes) {
                    if (size.getWidth() > 0 && size.getHeight() > 0) {
                        variants.put(size, render(context, Math.round(size.getWidth()),
                                Math.round(size.getHeight()), sizes.size()));
                    }
                }
                if (!variants.isEmpty()) return new RemoteViews(variants);
            }
        }
        int width = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH);
        int height = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT);
        if (width <= 0 || height <= 0) return render(context, compact ? 64 : 300, compact ? 64 : 144);
        int wide = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH);
        int shortHeight = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT);
        if (wide <= 0 || shortHeight <= 0 || (wide == width && height == shortHeight)) {
            return render(context, width, height);
        }
        return new RemoteViews(render(context, wide, shortHeight, 2), render(context, width, height, 2));
    }

    static RemoteViews render(Context context, int widthDp, int heightDp) {
        return render(context, widthDp, heightDp, 1);
    }

    private static RemoteViews render(Context context, int widthDp, int heightDp, int variants) {
        Card card = new Card(context, Math.max(32, widthDp), Math.max(32, heightDp), variants);
        RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.widget_surface);
        views.setImageViewBitmap(R.id.refresh, card.draw());
        views.setContentDescription(R.id.refresh, card.description());
        Intent refresh = new Intent(context, RefreshReceiver.class);
        views.setOnClickPendingIntent(R.id.refresh, PendingIntent.getBroadcast(
                context, 0, refresh, PendingIntent.FLAG_IMMUTABLE));
        return views;
    }

    /** A single fitCenter image keeps rings and labels aligned in different launcher grids. */
    private static final class Card {
        private static final int PANEL = 0xff14262c;
        private static final int TEXT = 0xfff1f8f6;
        private static final int MUTED = 0xffbcced2;
        private static final int TRACK = 0xff34494e;
        private static final int ALERT = 0xffffc57b;
        private final Bitmap image;
        private final Canvas canvas;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float width;
        private final float height;
        private final String status;
        private final String updated;
        private final boolean warning;
        private final Metric hours;
        private final Metric week;
        private final Context context;

        private record Metric(String title, String shortTitle, String value, String reset,
                              int percent, int color) {}

        Card(Context context, int width, int height, int variants) {
            this.context = context;
            this.width = width;
            this.height = height;
            var display = context.getResources().getDisplayMetrics();
            // All orientation variants count toward the launcher's per-widget bitmap budget.
            double budget = Math.min(850_000, display.widthPixels * (double) display.heightPixels);
            float scale = (float) Math.min(display.density, Math.sqrt(budget / variants / width / height));
            image = Bitmap.createBitmap(Math.max(1, Math.round(width * scale)),
                    Math.max(1, Math.round(height * scale)), Bitmap.Config.ARGB_8888);
            canvas = new Canvas(image);
            canvas.scale(scale, scale);
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setStrokeCap(Paint.Cap.ROUND);
            LimitsCache.State state = LimitsCache.read(context);
            LimitsCache.Snapshot data = state.snapshot();
            status = state.status();
            warning = status.startsWith("Кэш");
            updated = data == null ? context.getString(R.string.updated_never)
                    : context.getString(R.string.updated_at, date(data.updatedAtMillis()));
            hours = metric(R.string.five_hours, R.string.widget_hour_short,
                    data == null ? null : data.fiveHours(), 0xff92f1c3);
            week = metric(R.string.week, R.string.widget_week_short,
                    data == null ? null : data.week(), 0xff97ccff);
        }

        private String date(long millis) {
            return new SimpleDateFormat("dd.MM HH:mm", Locale.ROOT).format(new Date(millis));
        }

        private Metric metric(int label, int shortLabel, LimitsCache.Window data, int color) {
            String value = data == null ? "—" : data.remainingPercent() + "%";
            String reset = data == null || data.resetsAtMillis() <= 0 ? "—" : date(data.resetsAtMillis());
            return new Metric(context.getString(label), context.getString(shortLabel), value, reset,
                    data == null ? -1 : data.remainingPercent(), color);
        }

        String description() {
            return context.getString(R.string.app_name) + ". " + status + ". "
                    + hours.title + " " + hours.value + ". " + context.getString(R.string.reset_at, hours.reset)
                    + ". " + week.title + " " + week.value + ". " + context.getString(R.string.reset_at, week.reset)
                    + ". " + updated + ". " + context.getString(R.string.widget_refresh_hint);
        }

        Bitmap draw() {
            fill(PANEL);
            if (width < 102) {
                compact();
            } else {
                float radius = Math.min(23, height * .32f);
                canvas.drawRoundRect(0, 0, width, height, radius, radius, paint);
                if (height < 110) {
                    strip(hours, width * .25f);
                    strip(week, width * .75f);
                    marker(width / 2, height / 2);
                } else {
                    dashboard();
                }
            }
            return image;
        }

        private void compact() {
            float side = Math.min(width, height);
            float x = width / 2;
            float y = height / 2;
            canvas.drawCircle(x, y, side * .5f, paint);
            ring(hours, x, y, side * .435f, side * .058f);
            ring(week, x, y, side * .345f, side * .058f);
            compactValue(hours, x, y - side * .095f, side);
            compactValue(week, x, y + side * .095f, side);
            marker(x + side * .29f, y - side * .29f);
        }

        private void compactValue(Metric metric, float x, float y, float side) {
            String text = side >= 60 ? metric.shortTitle + " " + metric.value : metric.value;
            label(text, x, y, side * .156f, side * .55f, metric.color, true);
        }

        private void strip(Metric metric, float x) {
            float half = width / 2;
            if (width < 180) {
                label(metric.title, x, height * .31f, Math.min(13, height * .24f), half - 10, MUTED, false);
                label(metric.value, x, height * .66f, Math.min(25, height * .41f), half - 10, metric.color, true);
            } else if (width < 255) {
                label(metric.title, x, height * .22f, Math.min(13, height * .21f), half - 16, MUTED, false);
                label(metric.value, x, height * .54f, Math.min(26, height * .36f), half - 16, metric.color, true);
                bar(metric, x, height * .82f, half - 22, Math.min(5, height * .075f));
            } else {
                float side = Math.min(height * .77f, half * .44f);
                float center = x - half * .22f;
                ring(metric, center, height / 2, side * .45f, side * .085f);
                label(metric.value, center, height / 2, side * .27f, side * .73f, metric.color, true);
                label(metric.title, x + half * .21f, height * .35f, 13, half * .5f, TEXT, true);
                label(metric.reset, x + half * .21f, height * .65f, 11, half * .49f, MUTED, false);
            }
        }

        private void dashboard() {
            float margin = Math.min(width * .066f, 18);
            float top = Math.min(24, height * .14f);
            String title = context.getString(width < 180 ? R.string.widget_title_short : R.string.app_name);
            label(title, margin + measure(title, 15, true) / 2, top, 15, width - 2 * margin - 24, TEXT, true);
            canvas.save();
            canvas.translate(width - margin - 9, top - 9);
            var icon = context.getDrawable(R.drawable.ic_refresh);
            icon.setBounds(0, 0, 18, 18);
            icon.draw(canvas);
            canvas.restore();

            float bottom = height - Math.min(16, height * .105f);
            boolean stackedFooter = width < 255 || warning;
            float footerSize = Math.min(12, height * .095f);
            float statusY = stackedFooter ? bottom - footerSize * 1.3f : bottom;
            if (stackedFooter) {
                label(status, width / 2, statusY, footerSize, width - margin * 2, warning ? ALERT : TEXT, false);
                label(updated, width / 2, bottom, footerSize, width - margin * 2, MUTED, false);
            } else {
                float right = measure(updated, footerSize, false);
                label(updated, width - margin - right / 2, bottom, footerSize, right, MUTED, false);
                float max = width - 2 * margin - right - 10;
                float left = Math.min(max, measure(status, footerSize, false));
                label(status, margin + left / 2, bottom, footerSize, left, MUTED, false);
            }
            float start = top + Math.min(20, height * .13f);
            float space = statusY - start - footerSize;
            if (width < 180) {
                stacked(hours, start, space * .48f, margin);
                stacked(week, start + space * .52f, space * .48f, margin);
            } else {
                column(hours, width * .25f, start, space);
                column(week, width * .75f, start, space);
            }
        }

        private void stacked(Metric metric, float top, float space, float margin) {
            float available = width - margin * 2;
            float size = Math.min(14, space * .35f);
            label(metric.title, margin + available * .25f, top + space * .2f,
                    size, available * .48f, TEXT, false);
            label(metric.value, margin + available * .75f, top + space * .2f,
                    size * 1.16f, available * .48f, metric.color, true);
            bar(metric, width / 2, top + space * .51f, available, Math.min(5, space * .095f));
            label(context.getString(R.string.reset_at, metric.reset), width / 2, top + space * .77f,
                    Math.min(11, space * .265f), available, MUTED, false);
        }

        private void column(Metric metric, float x, float top, float space) {
            float available = width * .42f;
            label(metric.title, x, top + space * .12f, Math.min(15, space * .22f), available, TEXT, true);
            if (height >= 180 || (width >= 255 && space > 65)) {
                float radius = Math.min(available * .43f, space * .275f);
                ring(metric, x, top + space * .51f, radius, radius * .15f);
                label(metric.value, x, top + space * .51f, radius * .64f, radius * 1.6f, metric.color, true);
            } else {
                label(metric.value, x, top + space * .44f, Math.min(28, space * .32f), available, metric.color, true);
                bar(metric, x, top + space * .68f, available, Math.min(6, space * .07f));
            }
            String reset = width >= 255 ? context.getString(R.string.reset_at, metric.reset) : metric.reset;
            label(reset, x, top + space * .91f, Math.min(12, space * .18f), available, MUTED, false);
        }

        private void ring(Metric metric, float x, float y, float radius, float stroke) {
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(stroke);
            paint.setColor(TRACK);
            canvas.drawCircle(x, y, radius, paint);
            if (metric.percent <= 0) return;
            paint.setColor(metric.color);
            canvas.drawArc(x - radius, y - radius, x + radius, y + radius,
                    -90, 3.6f * metric.percent, false, paint);
        }

        private void bar(Metric metric, float x, float y, float length, float thickness) {
            paint.setStrokeWidth(thickness);
            paint.setColor(TRACK);
            float start = x - length / 2;
            canvas.drawLine(start, y, start + length, y, paint);
            if (metric.percent <= 0) return;
            paint.setColor(metric.color);
            canvas.drawLine(start, y, start + length * metric.percent / 100, y, paint);
        }

        private void marker(float x, float y) {
            boolean busy = status.equals("Обновление…");
            if (!busy && !warning && (hours.percent >= 0 || week.percent >= 0)) return;
            fill(busy ? TEXT : ALERT);
            canvas.drawCircle(x, y, 6, paint);
            label(busy ? "…" : "!", x, y, 9, 10, PANEL, true);
        }

        private void fill(int color) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(color);
        }

        private float measure(String text, float size, boolean bold) {
            paint.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            paint.setTextSize(size);
            return paint.measureText(text);
        }

        private void label(String text, float x, float y, float size, float maxWidth,
                           int color, boolean bold) {
            fill(color);
            float measured = measure(text, size, bold);
            if (measured > maxWidth) paint.setTextSize(size * maxWidth / measured);
            canvas.drawText(text, x, y - (paint.ascent() + paint.descent()) / 2, paint);
        }
    }
}
