package ru.lampadl;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileWriter;
import java.io.RandomAccessFile;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Map;

public final class AppLog {

    private static final long MAX = 512 * 1024;
    private static File file;
    private static boolean handlerSet;
    private static long lastDump;

    private AppLog() {
    }

    public static synchronized void init(Context ctx) {
        if (file == null) file = new File(ctx.getApplicationContext().getFilesDir(), "lampadl.log");
        if (!handlerSet) {
            handlerSet = true;
            final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler((t, ex) -> {
                error("CRASH", "uncaught in " + t.getName(), ex);
                if (prev != null) prev.uncaughtException(t, ex);
            });
        }
    }

    public static void warn(String tag, String msg) {
        Log.w(tag, msg);
        write("W", tag, msg);
    }

    public static void error(String tag, String msg, Throwable t) {
        Log.e(tag, msg, t);
        write("E", tag, t == null ? msg : msg + "\n" + Log.getStackTraceString(t));
    }

    private static synchronized void write(String level, String tag, String msg) {
        if (file == null) return;
        try {
            if (file.length() > MAX) {
                File old = new File(file.getPath() + ".1");
                //noinspection ResultOfMethodCallIgnored
                old.delete();
                //noinspection ResultOfMethodCallIgnored
                file.renameTo(old);
            }
            String time = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date());
            try (FileWriter w = new FileWriter(file, true)) {
                w.write(time + " " + level + "/" + tag + ": " + msg + "\n");
            }
        } catch (Throwable ignored) {
        }
    }

    public static synchronized String tail(int maxBytes) {
        if (file == null || !file.exists()) return "Лог пуст";
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long len = raf.length();
            long start = Math.max(0, len - maxBytes);
            raf.seek(start);
            byte[] buf = new byte[(int) (len - start)];
            raf.readFully(buf);
            String s = new String(buf, "UTF-8");
            int nl = start > 0 ? s.indexOf('\n') : -1;
            return nl >= 0 ? s.substring(nl + 1) : s;
        } catch (Throwable e) {
            return "Не удалось прочитать лог: " + e;
        }
    }

    public static synchronized String dumpThreads() {
        long now = System.currentTimeMillis();
        if (now - lastDump < 60000) return "(дамп потоков уже был меньше минуты назад)";
        lastDump = now;
        StringBuilder sb = new StringBuilder();
        int skipped = 0;
        for (Map.Entry<Thread, StackTraceElement[]> en : Thread.getAllStackTraces().entrySet()) {
            StackTraceElement[] st = en.getValue();
            String name = en.getKey().getName().toLowerCase(Locale.US);
            boolean relevant = name.contains("lampadl") || name.contains("libtorrent");
            for (int i = 0; i < st.length && !relevant; i++) {
                String c = st[i].getClassName();
                if (c.contains("libtorrent4j") || c.contains("ru.lampadl")) relevant = true;
            }
            if (!relevant) {
                skipped++;
                continue;
            }
            sb.append("--- ").append(en.getKey().getName()).append(" [").append(en.getKey().getState()).append("]\n");
            for (int i = 0; i < st.length && i < 12; i++) sb.append("    at ").append(st[i]).append('\n');
        }
        sb.append("(пропущено потоков без libtorrent/lampadl: ").append(skipped).append(")\n");
        return sb.toString();
    }
}
