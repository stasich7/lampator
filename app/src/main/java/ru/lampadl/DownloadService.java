package ru.lampadl;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

/** Фоновая служба: держит торрент-движок и HTTP-сервер. */
public class DownloadService extends Service {

    private static final String TAG = "LampaDL";
    private static final String CHANNEL = "lampadl";

    public static volatile boolean running;
    public static volatile String lastError;

    public static volatile TorrentEngine engine;
    private TorrentEngine engineRef;
    private HttpServer http;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private Thread resumeSaver;

    public static void start(Context ctx) {
        ctx.startForegroundService(new Intent(ctx, DownloadService.class));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        AppLog.init(this);
        AppLog.warn(TAG, "service create");
        startForeground(1, buildNotification("Запуск…"));

        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LampaDL:download");
        wakeLock.acquire();
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        if (wm != null) {
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "LampaDL:wifi");
            wifiLock.acquire();
        }

        new Thread(() -> {
            try {
                TorrentEngine en = new TorrentEngine(this);
                en.start();
                engineRef = en;
                engine = en;
                http = new HttpServer(this, en);
                http.start();
                running = true;
                lastError = null;
                startResumeSaver();
            } catch (Throwable e) {
                AppLog.error(TAG, "start", e);
                lastError = e.toString();
            }
        }, "lampadl-start").start();
    }

    private void startResumeSaver() {
        resumeSaver = new Thread(() -> {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            long tick = 0;
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(5000);
                    tick++;
                    TorrentEngine e = engine;
                    if (e == null) continue;
                    nm.notify(1, buildNotification(e.summary()));
                    if (tick % 24 == 0) e.saveAllResume();
                } catch (InterruptedException e) {
                    return;
                } catch (Throwable e) {
                    AppLog.error(TAG, "resume saver", e);
                }
            }
        }, "lampadl-resume");
        resumeSaver.setDaemon(true);
        resumeSaver.start();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        AppLog.warn(TAG, "service destroy");
        running = false;
        engine = null;
        if (resumeSaver != null) resumeSaver.interrupt();
        final HttpServer h = http;
        final TorrentEngine e = engineRef;
        new Thread(() -> {
            if (h != null) h.stop();
            if (e != null) e.stop();
        }, "lampadl-stop").start();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private Notification buildNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Загрузки", NotificationManager.IMPORTANCE_LOW));
        PendingIntent pi = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("Lampa DL")
                .setContentText(text)
                .setOnlyAlertOnce(true)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }
}
