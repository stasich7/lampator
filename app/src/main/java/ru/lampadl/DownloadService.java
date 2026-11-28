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

    private TorrentEngine engine;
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
        startForeground(1, buildNotification());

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
                engine = new TorrentEngine(this);
                engine.start();
                http = new HttpServer(this, engine);
                http.start();
                running = true;
                lastError = null;
                startResumeSaver();
            } catch (Throwable e) {
                Log.e(TAG, "start", e);
                lastError = e.toString();
            }
        }, "lampadl-start").start();
    }

    private void startResumeSaver() {
        resumeSaver = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(120000);
                    if (engine != null) engine.saveAllResume();
                } catch (InterruptedException e) {
                    return;
                } catch (Throwable e) {
                    Log.e(TAG, "resume saver", e);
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
        running = false;
        if (resumeSaver != null) resumeSaver.interrupt();
        final HttpServer h = http;
        final TorrentEngine e = engine;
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

    private Notification buildNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Загрузки", NotificationManager.IMPORTANCE_LOW));
        PendingIntent pi = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("Lampa DL")
                .setContentText("Сервер загрузок работает")
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }
}
