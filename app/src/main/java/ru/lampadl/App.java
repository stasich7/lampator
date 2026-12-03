package ru.lampadl;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class App extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        AppLog.init(this);
        AppLog.warn("LampaDL", "process start, version " + Updater.currentName(this)
                + ", memAvailable=" + memAvailable()
                + ", heapMax=" + (Runtime.getRuntime().maxMemory() >> 20) + "MB");
        logExitReasons();
    }

    private static String memAvailable() {
        try (BufferedReader r = new BufferedReader(new FileReader("/proc/meminfo"))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.startsWith("MemAvailable:")) return line.substring(13).trim();
            }
        } catch (Throwable e) {
            return "n/a";
        }
        return "n/a";
    }

    private void logExitReasons() {
        if (Build.VERSION.SDK_INT < 30) return;
        try {
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            List<ApplicationExitInfo> list = am.getHistoricalProcessExitReasons(null, 0, 5);
            SharedPreferences sp = getSharedPreferences("lampadl", MODE_PRIVATE);
            long last = sp.getLong("exit_ts", 0);
            long max = last;
            SimpleDateFormat f = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US);
            for (int i = list.size() - 1; i >= 0; i--) {
                ApplicationExitInfo info = list.get(i);
                long ts = info.getTimestamp();
                if (ts <= last) continue;
                if (ts > max) max = ts;
                AppLog.warn("LampaDL", "prev exit " + f.format(new Date(ts)) + " reason=" + reasonName(info.getReason())
                        + " status=" + info.getStatus() + " importance=" + info.getImportance()
                        + " pss=" + (info.getPss() >> 10) + "MB rss=" + (info.getRss() >> 10) + "MB"
                        + " desc=" + info.getDescription());
                if (info.getReason() == ApplicationExitInfo.REASON_CRASH_NATIVE) logTrace(info);
            }
            if (max > last) sp.edit().putLong("exit_ts", max).apply();
        } catch (Throwable e) {
            AppLog.error("LampaDL", "exit reasons", e);
        }
    }

    private void logTrace(ApplicationExitInfo info) {
        try (InputStream in = info.getTraceInputStream()) {
            if (in == null) {
                AppLog.warn("LampaDL", "native trace: none");
                return;
            }
            byte[] buf = new byte[16384];
            int n = in.read(buf);
            if (n <= 0) return;
            String[] lines = new String(buf, 0, n, "UTF-8").split("\n");
            int bt = -1;
            for (String line : lines) {
                String s = line.trim();
                if (s.startsWith("signal ") || s.startsWith("Abort message")) {
                    AppLog.warn("LampaDL", "native: " + cut(s));
                } else if (s.startsWith("backtrace:")) {
                    bt = 0;
                } else if (bt >= 0 && bt < 8 && s.startsWith("#")) {
                    AppLog.warn("LampaDL", "native: " + cut(s));
                    bt++;
                }
            }
        } catch (Throwable e) {
            AppLog.warn("LampaDL", "native trace: " + e);
        }
    }

    private static String cut(String s) {
        return s.length() > 150 ? s.substring(0, 150) : s;
    }

    private static String reasonName(int r) {
        switch (r) {
            case ApplicationExitInfo.REASON_CRASH: return "CRASH";
            case ApplicationExitInfo.REASON_CRASH_NATIVE: return "CRASH_NATIVE";
            case ApplicationExitInfo.REASON_LOW_MEMORY: return "LOW_MEMORY";
            case ApplicationExitInfo.REASON_SIGNALED: return "SIGNALED";
            case ApplicationExitInfo.REASON_EXIT_SELF: return "EXIT_SELF";
            case ApplicationExitInfo.REASON_ANR: return "ANR";
            case ApplicationExitInfo.REASON_DEPENDENCY_DIED: return "DEPENDENCY_DIED";
            case ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE: return "EXCESSIVE_RESOURCE_USAGE";
            case ApplicationExitInfo.REASON_INITIALIZATION_FAILURE: return "INIT_FAILURE";
            case ApplicationExitInfo.REASON_PERMISSION_CHANGE: return "PERMISSION_CHANGE";
            case ApplicationExitInfo.REASON_USER_REQUESTED: return "USER_REQUESTED";
            case ApplicationExitInfo.REASON_USER_STOPPED: return "USER_STOPPED";
            case ApplicationExitInfo.REASON_OTHER: return "OTHER";
            default: return "UNKNOWN(" + r + ")";
        }
    }
}
