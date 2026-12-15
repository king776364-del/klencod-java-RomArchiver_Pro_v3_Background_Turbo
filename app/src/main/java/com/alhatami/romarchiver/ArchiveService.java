package com.alhatami.romarchiver;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;

import java.io.File;
import java.util.Locale;

/** خدمة أمامية: تُكمل الضغط في الخلفية حتى لو أُغلق التطبيق أو انطفأت الشاشة. */
public class ArchiveService extends Service {

    public static final String ACTION_START = "com.alhatami.romarchiver.START";
    public static final String ACTION_STOP = "com.alhatami.romarchiver.STOP";

    public static final String EXTRA_TARGET = "target";
    public static final String EXTRA_FOLDER = "folder";
    public static final String EXTRA_OUT = "out";
    public static final String EXTRA_FORMAT = "format";
    public static final String EXTRA_MODE = "mode";
    public static final String EXTRA_SPARSE = "sparse";
    public static final String EXTRA_SKIP = "skip";

    private static final String CHANNEL_ID = "archiver_progress";
    private static final int NOTIF_PROGRESS = 7001;
    private static final int NOTIF_DONE = 7002;

    private volatile ArchiveEngine engine = null;
    private PowerManager.WakeLock wakeLock;
    private volatile long lastNotifyMs = 0L;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = (intent == null) ? null : intent.getAction();

        if (ACTION_STOP.equals(action)) {
            ArchiveEngine e = engine;
            if (e != null) e.cancel();
            else stopSelf();
            return START_NOT_STICKY;
        }

        createChannel();
        // يجب استدعاؤها فوراً بعد startForegroundService
        startForegroundCompat(buildNotification("جاري التحضير...", 0, true));

        if (!ACTION_START.equals(action) || engine != null) {
            if (engine == null) {
                ArchiveState.running = false;
                stopForegroundCompat();
                stopSelf();
            }
            return START_NOT_STICKY;
        }

        final ArchiveEngine.Config cfg = new ArchiveEngine.Config();
        cfg.target = new File(intent.getStringExtra(EXTRA_TARGET));
        cfg.folderMode = intent.getBooleanExtra(EXTRA_FOLDER, false);
        cfg.outDir = new File(intent.getStringExtra(EXTRA_OUT));
        cfg.formatIdx = intent.getIntExtra(EXTRA_FORMAT, 0);
        cfg.modeIdx = intent.getIntExtra(EXTRA_MODE, 2);
        cfg.convertSparse = intent.getBooleanExtra(EXTRA_SPARSE, true);
        cfg.skipUserdata = intent.getBooleanExtra(EXTRA_SKIP, true);

        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "romarchiver:work");
            wakeLock.acquire(12L * 60L * 60L * 1000L);
        } catch (Throwable ignored) {
        }

        final long startMs = SystemClock.elapsedRealtime();
        ArchiveState.running = true;
        final ArchiveEngine eng = new ArchiveEngine(new ArchiveEngine.Listener() {
            @Override
            public void onLog(String msg) {
                ArchiveState.appendLog(msg);
                ArchiveState.notifyUi();
            }

            @Override
            public void onProgress(long done, long total, String status) {
                ArchiveState.onProgress(done, total, status, startMs);
                ArchiveState.notifyUi();
                long now = SystemClock.elapsedRealtime();
                if (now - lastNotifyMs >= 1000) {
                    lastNotifyMs = now;
                    updateNotification(ArchiveState.percentText + "\n" + ArchiveState.speedText, ArchiveState.permille);
                }
            }
        });
        engine = eng;

        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY);
                } catch (Throwable ignored) {
                }
                runJob(eng, cfg, startMs);
            }
        }, "archiver-worker");
        t.start();
        return START_NOT_STICKY;
    }

    private void runJob(ArchiveEngine eng, ArchiveEngine.Config cfg, long startMs) {
        String doneTitle = null;
        String doneText = null;
        try {
            ArchiveEngine.Result r = eng.run(cfg);
            long elapsed = SystemClock.elapsedRealtime() - startMs;
            long saved = Math.max(0L, r.originalBytes - r.compressedBytes);
            double ratio = (r.originalBytes > 0) ? ((double) saved / (double) r.originalBytes) * 100.0 : 0.0;
            String summary = "الحجم الأصلي: " + ArchiveEngine.formatBytes(r.originalBytes)
                    + "\nالحجم النهائي بعد الضغط: " + ArchiveEngine.formatBytes(r.compressedBytes)
                    + "\nالمساحة الموفّرة: " + ArchiveEngine.formatBytes(saved)
                    + " (نسبة التقليص: " + String.format(Locale.US, "%.2f", ratio) + "%)"
                    + "\nالوقت الإجمالي المستغرق: " + ArchiveEngine.formatDurationArabic(elapsed);

            ArchiveState.permille = 1000;
            ArchiveState.percentText = "100% — اكتمل الإنجاز بالكامل";
            ArchiveState.elapsedText = "الوقت الذي مشى: " + ArchiveEngine.formatDurationArabic(elapsed)
                    + "  |  الوقت المتبقي: 0 ثانية";
            ArchiveState.statusText = "الحالة: تم الضغط وتقليص الحجم بنجاح!";
            ArchiveState.sizeStats = summary;
            ArchiveState.appendLog("=========================================");
            ArchiveState.appendLog("تم حفظ الأرشيف في: " + r.archive.getAbsolutePath());
            ArchiveState.appendLog(summary);
            doneTitle = "اكتمل الضغط بنجاح";
            doneText = r.archive.getAbsolutePath() + "\n" + ArchiveEngine.formatBytes(r.compressedBytes);
        } catch (Throwable e) {
            String msg = (e.getMessage() != null) ? e.getMessage() : e.toString();
            ArchiveState.appendLog("خطأ: " + msg);
            ArchiveState.statusText = "الحالة: فشلت أو أُوقفت عملية الضغط";
            doneTitle = "توقفت عملية الضغط";
            doneText = msg;
        } finally {
            engine = null;
            ArchiveState.running = false;
            ArchiveState.notifyUi();
            try {
                if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
            } catch (Throwable ignored) {
            }
            stopForegroundCompat();
            postDoneNotification(doneTitle, doneText);
            stopSelf();
        }
    }

    // ==================== الإشعارات ====================
    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "تقدم الضغط", NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
        }
    }

    private Notification.Builder newBuilder() {
        return (Build.VERSION.SDK_INT >= 26) ? new Notification.Builder(this, CHANNEL_ID) : new Notification.Builder(this);
    }

    private PendingIntent openAppIntent() {
        Intent i = new Intent(this, MainActivity.class);
        i.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    @SuppressWarnings("deprecation")
    private Notification buildNotification(String text, int permille, boolean indeterminate) {
        Intent stop = new Intent(this, ArchiveService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = newBuilder();
        b.setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("ضاغط الرومات يعمل في الخلفية")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setProgress(1000, permille, indeterminate)
                .setContentIntent(openAppIntent())
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "إيقاف", stopPi);
        if (Build.VERSION.SDK_INT < 26) b.setPriority(Notification.PRIORITY_LOW);
        return b.build();
    }

    private void updateNotification(String text, int permille) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            nm.notify(NOTIF_PROGRESS, buildNotification(text, permille, false));
        } catch (Throwable ignored) {
        }
    }

    private void postDoneNotification(String title, String text) {
        if (title == null) return;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            Notification.Builder b = newBuilder();
            b.setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(new Notification.BigTextStyle().bigText(text))
                    .setAutoCancel(true)
                    .setContentIntent(openAppIntent());
            nm.notify(NOTIF_DONE, b.build());
        } catch (Throwable ignored) {
        }
    }

    private void startForegroundCompat(Notification n) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_PROGRESS, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIF_PROGRESS, n);
        }
    }

    @SuppressWarnings("deprecation")
    private void stopForegroundCompat() {
        try {
            stopForeground(true);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onDestroy() {
        ArchiveEngine e = engine;
        if (e != null) e.cancel();
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }
}
