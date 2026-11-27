package app.mayak.transfer;

import java.util.Arrays;
import java.util.Locale;

final class Measures {
    private static final Locale RU = Locale.forLanguageTag("ru-RU");

    static String size(int bytes) {
        return bytes < 1024 ? bytes + " Б" : String.format(RU, "%.1f КиБ", bytes / 1024.0);
    }

    static String time(long ms) {
        return String.format(RU, "%.2f с", ms / 1000.0);
    }

    static String rate(long bytes, long ms) {
        if (ms <= 0 || bytes <= 0) return "—";
        double bytesPerSecond = 1000.0 * bytes / ms;
        if (bytesPerSecond < 1) return String.format(RU, "%.2f бит/с", bytesPerSecond * 8);
        if (bytesPerSecond >= 1024) return String.format(RU, "%.2f КиБ/с", bytesPerSecond / 1024);
        return String.format(RU, "%.1f Б/с", bytesPerSecond);
    }

    static double median(long[] timings) {
        if (timings.length == 0) return Double.NaN;
        long[] sorted = timings.clone();
        Arrays.sort(sorted);
        int middle = sorted.length / 2;
        if (sorted.length % 2 != 0) return sorted[middle];
        return sorted[middle - 1] / 2.0 + sorted[middle] / 2.0;
    }

    private Measures() {}
}
