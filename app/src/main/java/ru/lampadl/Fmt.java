package ru.lampadl;

import java.util.Locale;

final class Fmt {
    private Fmt() {
    }

    static String size(double b) {
        String[] u = {"Б", "КБ", "МБ", "ГБ", "ТБ"};
        int i = 0;
        while (b >= 1024 && i < u.length - 1) {
            b /= 1024;
            i++;
        }
        return String.format(Locale.US, i > 1 ? "%.1f %s" : "%.0f %s", b, u[i]);
    }

    static String eta(long s) {
        if (s < 0) return "—";
        long h = s / 3600, m = (s % 3600) / 60;
        if (h > 0) return h + " ч " + m + " мин";
        return m > 0 ? m + " мин" : "< 1 мин";
    }
}
