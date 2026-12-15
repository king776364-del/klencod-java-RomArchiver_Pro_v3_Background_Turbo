package com.alhatami.romarchiver;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.util.concurrent.atomic.AtomicBoolean;

/** حالة العملية المشتركة بين الخدمة والواجهة (تبقى حية حتى لو أُغلقت الواجهة). */
public final class ArchiveState {

    public interface UiListener {
        void onStateChanged();
    }

    public static volatile boolean running = false;
    public static volatile int permille = 0;
    public static volatile String percentText = null;
    public static volatile String elapsedText = null;
    public static volatile String speedText = null;
    public static volatile String statusText = null;
    public static volatile String sizeStats = null;
    public static volatile int logVersion = 0;
    public static volatile UiListener ui = null;

    private static final StringBuilder LOG = new StringBuilder();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AtomicBoolean PENDING = new AtomicBoolean(false);
    private static final Runnable DISPATCH = new Runnable() {
        @Override
        public void run() {
            PENDING.set(false);
            UiListener l = ui;
            if (l != null) l.onStateChanged();
        }
    };

    private ArchiveState() {}

    public static void notifyUi() {
        if (ui == null) return;
        if (PENDING.compareAndSet(false, true)) MAIN.postDelayed(DISPATCH, 150);
    }

    public static synchronized void begin() {
        running = true;
        LOG.setLength(0);
        logVersion++;
        permille = 0;
        percentText = "نسبة الإنجاز: 0%";
        elapsedText = "الوقت الذي مشى: 0 ثانية  |  الوقت المتبقي: جاري الحساب...";
        speedText = "سرعة المعالجة الحالية: جاري القياس...";
        statusText = "الحالة: جاري تحليل الملفات وحساب الحجم الكلي...";
        sizeStats = "";
    }

    public static synchronized void appendLog(String s) {
        LOG.append(s).append('\n');
        if (LOG.length() > 12000) LOG.delete(0, LOG.length() - 8000);
        logVersion++;
    }

    public static synchronized String logText() {
        return LOG.toString();
    }

    public static void onProgress(long done, long total, String status, long startMs) {
        long elapsed = Math.max(1L, SystemClock.elapsedRealtime() - startMs);
        double ratio = Math.min(1.0, (double) done / (double) Math.max(1L, total));
        permille = (int) (ratio * 1000.0);
        int percent = (int) (ratio * 100.0);
        double bps = (double) done / ((double) elapsed / 1000.0);
        long remaining = Math.max(0L, total - done);
        long eta = (bps > 1024.0) ? (long) (((double) remaining / bps) * 1000.0) : 0L;

        percentText = "نسبة الإنجاز: " + percent + "% (" + ArchiveEngine.formatBytes(done)
                + " / " + ArchiveEngine.formatBytes(total) + ")";
        elapsedText = "الوقت الذي مشى: " + ArchiveEngine.formatDurationArabic(elapsed)
                + "  |  الوقت المتبقي: "
                + (done >= total ? "0 ثانية" : (bps > 1024.0 ? ArchiveEngine.formatDurationArabic(eta) : "جاري الحساب..."));
        speedText = "سرعة المعالجة الحالية: "
                + (bps > 0 ? ArchiveEngine.formatBytes((long) bps) + "/ثانية" : "جاري القياس...");
        statusText = "الحالة: " + status;
    }
}
