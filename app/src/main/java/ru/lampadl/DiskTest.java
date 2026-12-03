package ru.lampadl;

import android.content.Context;
import android.os.Environment;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;

public final class DiskTest {

    private static final long SEQ_BYTES = 128L * 1024 * 1024;
    private static final long FILE_BYTES = 256L * 1024 * 1024;
    private static final int BLOCK = 16 * 1024;
    private static final int RANDOM_OPS = 4096;
    private static final long RANDOM_CAP_MS = 25000;

    private DiskTest() {
    }

    public static String run(Context ctx) {
        List<String[]> targets = new ArrayList<>();
        File[] dirs = ctx.getExternalFilesDirs(null);
        if (dirs != null) {
            for (File d : dirs) {
                if (d == null) continue;
                boolean removable;
                try {
                    removable = Environment.isExternalStorageRemovable(d);
                } catch (Exception e) {
                    removable = false;
                }
                targets.add(new String[]{removable ? "Флешка/внешний диск" : "Общая память (эмулируемая)", d.getAbsolutePath()});
            }
        }
        targets.add(new String[]{"Внутренняя память приложения", ctx.getFilesDir().getAbsolutePath()});

        StringBuilder sb = new StringBuilder();
        for (String[] t : targets) {
            sb.append("== ").append(t[0]).append('\n').append(t[1]).append('\n');
            sb.append(testDir(new File(t[1]))).append('\n');
        }
        return sb.toString();
    }

    private static String bigFile(File base) {
        long big = 2L * 1024 * 1024 * 1024;
        File bf = new File(base, "big.bin");
        try {
            long free = base.getUsableSpace();
            if (free < big + 300L * 1024 * 1024) return "  большой файл 2 ГБ: мало места (" + Fmt.size(free) + ")\n";
            try (RandomAccessFile r = new RandomAccessFile(bf, "rw")) {
                long c0 = System.nanoTime();
                r.setLength(big);
                long createMs = (System.nanoTime() - c0) / 1000000;
                byte[] blk = new byte[BLOCK];
                new Random(4).nextBytes(blk);
                long w0 = System.nanoTime();
                r.seek(1536L * 1024 * 1024);
                r.write(blk);
                r.getFD().sync();
                long writeMs = (System.nanoTime() - w0) / 1000000;
                return String.format(Locale.US, "  большой файл 2 ГБ: создание %d мс, запись 16 КБ по смещению 1,5 ГБ %d мс\n", createMs, writeMs);
            }
        } catch (Throwable e) {
            AppLog.error("LampaDL", "big file test " + base, e);
            return "  большой файл: ошибка " + e + "\n";
        } finally {
            bf.delete();
        }
    }

    private static String testDir(File dir) {
        File base = new File(dir, "disktest");
        File f = new File(base, "t.bin");
        try {
            base.mkdirs();
            long free = dir.getUsableSpace();
            if (free < FILE_BYTES + 100L * 1024 * 1024) return "  мало места: " + Fmt.size(free) + "\n";
            StringBuilder sb = new StringBuilder();

            byte[] buf = new byte[1024 * 1024];
            new Random(1).nextBytes(buf);
            long t0 = System.nanoTime();
            try (FileOutputStream out = new FileOutputStream(f)) {
                for (long w = 0; w < SEQ_BYTES; w += buf.length) out.write(buf);
                out.getFD().sync();
            }
            double secs = (System.nanoTime() - t0) / 1e9;
            sb.append(String.format(Locale.US, "  посл. запись %d МБ: %.1f МБ/с\n", SEQ_BYTES >> 20, (SEQ_BYTES / 1048576.0) / secs));
            f.delete();

            try (RandomAccessFile raf = new RandomAccessFile(f, "rw")) {
                long c0 = System.nanoTime();
                raf.setLength(FILE_BYTES);
                long createMs = (System.nanoTime() - c0) / 1000000;
                sb.append(String.format(Locale.US, "  создание файла %d МБ: %d мс\n", FILE_BYTES >> 20, createMs));

                byte[] blk = new byte[BLOCK];
                new Random(2).nextBytes(blk);
                Random rnd = new Random(3);
                long blocks = FILE_BYTES / BLOCK;
                long r0 = System.nanoTime();
                int done = 0;
                for (; done < RANDOM_OPS; done++) {
                    if ((System.nanoTime() - r0) / 1000000 > RANDOM_CAP_MS) break;
                    raf.seek((long) (rnd.nextDouble() * blocks) * BLOCK);
                    raf.write(blk);
                }
                raf.getFD().sync();
                double rs = (System.nanoTime() - r0) / 1e9;
                double mb = done * (double) BLOCK / 1048576.0;
                sb.append(String.format(Locale.US, "  случ. запись 16 КБ: %.1f МБ/с, %.0f оп/с (%d из %d)\n", mb / rs, done / rs, done, RANDOM_OPS));
            }
            sb.append(bigFile(base));
            return sb.toString();
        } catch (Throwable e) {
            AppLog.error("LampaDL", "disk test " + dir, e);
            return "  ошибка: " + e + "\n";
        } finally {
            f.delete();
            base.delete();
        }
    }
}
