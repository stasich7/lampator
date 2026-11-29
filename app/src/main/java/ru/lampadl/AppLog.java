package ru.lampadl;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileWriter;
import java.io.RandomAccessFile;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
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

    public static String tailLines(int n) {
        String[] lines = tail(24000).split("\n");
        StringBuilder sb = new StringBuilder();
        for (int i = Math.max(0, lines.length - n); i < lines.length; i++) sb.append(lines[i]).append('\n');
        return sb.toString();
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

    private static Map<String, String[]> sampleTasks() {
        Map<String, String[]> m = new HashMap<>();
        File[] dirs = new File("/proc/self/task").listFiles();
        if (dirs == null) return m;
        for (File d : dirs) {
            try (FileInputStream in = new FileInputStream(new File(d, "stat"))) {
                byte[] buf = new byte[2048];
                int n = in.read(buf);
                if (n <= 0) continue;
                String s = new String(buf, 0, n, "UTF-8");
                int l = s.indexOf('(');
                int r = s.lastIndexOf(')');
                String comm = s.substring(l + 1, r);
                String[] f = s.substring(r + 2).split(" ");
                long ticks = Long.parseLong(f[11]) + Long.parseLong(f[12]);
                m.put(d.getName(), new String[]{comm, f[0], String.valueOf(ticks)});
            } catch (Throwable ignored) {
            }
        }
        return m;
    }

    public static String nativeThreads() {
        try {
            Map<String, String[]> a = sampleTasks();
            Thread.sleep(1000);
            Map<String, String[]> b = sampleTasks();
            List<String[]> rows = new ArrayList<>();
            for (Map.Entry<String, String[]> en : b.entrySet()) {
                String[] x = en.getValue();
                String[] y = a.get(en.getKey());
                long delta = y == null ? 0 : Long.parseLong(x[2]) - Long.parseLong(y[2]);
                rows.add(new String[]{String.valueOf(delta), en.getKey(), x[0], x[1]});
            }
            Collections.sort(rows, new Comparator<String[]>() {
                @Override
                public int compare(String[] p, String[] q) {
                    return Long.compare(Long.parseLong(q[0]), Long.parseLong(p[0]));
                }
            });
            StringBuilder sb = new StringBuilder("native threads (cpu% за 1 с, tid, имя, состояние R/S/D):\n");
            int shown = 0;
            for (String[] r : rows) {
                if (shown < 10 || r[3].equals("D")) {
                    sb.append("  ").append(r[0]).append("%  ").append(r[1]).append("  ").append(r[2]).append("  ").append(r[3]);
                    if (shown < 6 || r[3].equals("D")) {
                        String base = "/proc/self/task/" + r[1];
                        sb.append("  wchan=").append(readSmall(base + "/wchan"));
                        sb.append("  sys=").append(sysName(readSmall(base + "/syscall")));
                    }
                    sb.append('\n');
                    shown++;
                }
            }
            return sb.toString();
        } catch (Throwable e) {
            return "native threads: " + e;
        }
    }

    private static String readSmall(String path) {
        try (FileInputStream in = new FileInputStream(path)) {
            byte[] buf = new byte[256];
            int n = in.read(buf);
            return n <= 0 ? "-" : new String(buf, 0, n, "UTF-8").trim();
        } catch (Throwable e) {
            return "n/a";
        }
    }

    private static String sysName(String raw) {
        String first = raw.split(" ")[0];
        switch (first) {
            case "3": return "3(read)";
            case "4": return "4(write)";
            case "118": return "118(fsync)";
            case "148": return "148(fdatasync)";
            case "144": return "144(msync)";
            case "180": return "180(pread64)";
            case "181": return "181(pwrite64)";
            case "240": return "240(futex)";
            case "162": return "162(nanosleep)";
            case "265": return "265(clock_nanosleep)";
            case "168": return "168(poll)";
            case "336": return "336(ppoll)";
            case "346": return "346(epoll_pwait)";
            case "142": return "142(select)";
            case "54": return "54(ioctl)";
            default: return first;
        }
    }

    public static synchronized String dumpThreads() {
        long now = System.currentTimeMillis();
        if (now - lastDump < 60000) return "(дамп потоков уже был меньше минуты назад)";
        lastDump = now;
        StringBuilder sb = new StringBuilder();
        int idle = 0;
        for (Map.Entry<Thread, StackTraceElement[]> en : Thread.getAllStackTraces().entrySet()) {
            if (en.getKey() == Thread.currentThread()) continue;
            StackTraceElement[] st = en.getValue();
            String name = en.getKey().getName().toLowerCase(Locale.US);
            boolean relevant = name.contains("lampadl") || name.contains("libtorrent") || name.contains("ltsess");
            for (int i = 0; i < st.length && !relevant; i++) {
                String c = st[i].getClassName();
                if (c.contains("libtorrent4j") || c.contains("ru.lampadl")) relevant = true;
            }
            if (!relevant) continue;
            if (st.length > 0) {
                String top = st[0].getMethodName();
                if (top.equals("nativePollOnce") || top.equals("poll") || top.equals("wait_for_alert_ms")
                        || top.equals("sleep") || top.equals("park") || top.equals("wait")) {
                    idle++;
                    continue;
                }
            }
            sb.append(en.getKey().getName()).append(" [").append(en.getKey().getState()).append("] ");
            for (int i = 0; i < st.length && i < 3; i++) {
                String c = st[i].getClassName();
                sb.append(i == 0 ? "" : " <- ").append(c.substring(c.lastIndexOf('.') + 1)).append('.').append(st[i].getMethodName());
                if (st[i].getLineNumber() > 0) sb.append(':').append(st[i].getLineNumber());
            }
            sb.append('\n');
        }
        sb.append("(ждущих потоков пропущено: ").append(idle).append(")\n");
        return sb.toString();
    }
}
