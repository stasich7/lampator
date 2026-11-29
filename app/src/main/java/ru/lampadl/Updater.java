package ru.lampadl;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.app.PendingIntent;
import android.os.Build;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** Проверка, скачивание и установка новой версии приложения из GitHub Releases. */
public class Updater {

    private static final String BASE = "https://github.com/stasich7/lampator/releases/latest/download/";

    public static class Info {
        public long code;
        public String name;
    }

    public interface Progress {
        void onProgress(long done, long total);
    }

    private static HttpURLConnection open(String name) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(BASE + name).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setInstanceFollowRedirects(true);
        int code = c.getResponseCode();
        if (code != 200) throw new Exception("HTTP " + code);
        return c;
    }

    public static Info check() throws Exception {
        HttpURLConnection c = open("version.json");
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            JSONObject o = new JSONObject(bo.toString("UTF-8"));
            Info i = new Info();
            i.code = o.getLong("versionCode");
            i.name = o.optString("versionName", String.valueOf(i.code));
            return i;
        } finally {
            c.disconnect();
        }
    }

    public static long currentCode(Context ctx) {
        try {
            return ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).getLongVersionCode();
        } catch (PackageManager.NameNotFoundException e) {
            return 0;
        }
    }

    public static String currentName(Context ctx) {
        try {
            return ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return "?";
        }
    }

    public static File download(Context ctx, Progress progress) throws Exception {
        File dir = new File(ctx.getCacheDir(), "update");
        dir.mkdirs();
        File out = new File(dir, "LampaDL.apk");
        if (out.exists()) out.delete();
        HttpURLConnection c = open("LampaDL.apk");
        try (InputStream in = c.getInputStream(); OutputStream os = new FileOutputStream(out)) {
            long total = c.getContentLengthLong();
            long done = 0;
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                os.write(buf, 0, n);
                done += n;
                progress.onProgress(done, total);
            }
        } finally {
            c.disconnect();
        }
        return out;
    }

    public static void install(Context ctx, File apk) throws Exception {
        PackageInstaller pi = ctx.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams sp = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        int id = pi.createSession(sp);
        try (PackageInstaller.Session s = pi.openSession(id)) {
            try (InputStream in = new java.io.FileInputStream(apk); OutputStream os = s.openWrite("LampaDL", 0, apk.length())) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                s.fsync(os);
            }
            Intent i = new Intent(ctx, UpdateReceiver.class);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            PendingIntent pend = PendingIntent.getBroadcast(ctx, id, i, flags);
            s.commit(pend.getIntentSender());
        }
    }
}
