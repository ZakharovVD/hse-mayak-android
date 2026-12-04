package app.mayak.transfer;

import android.content.Context;
import android.content.SharedPreferences;

/** Per-profile transmitter settings. Each send takes an immutable snapshot. */
record SoundTuning(int level, int gapMs, int copies, int turnaroundMs, boolean shortText, boolean highBand) {
    SoundTuning(int level, int gapMs, int copies, int turnaroundMs, boolean shortText) {
        this(level, gapMs, copies, turnaroundMs, shortText, false);
    }
    SoundTuning(int level, int gapMs, int copies, int turnaroundMs) {
        this(level, gapMs, copies, turnaroundMs, false);
    }

    boolean compactFor(SoundProfile profile) { return shortText && profile != null && profile.fixedBand(); }
    enum Control {
        LEVEL("Амплитуда сигнала", "%", 6, 30, 1, 18),
        GAP("Пауза между пакетами", "мс", 200, 1000, 50, 500),
        COPIES("Копий каждого пакета", "", 1, 3, 1, 1),
        TURNAROUND("Пауза перед приёмом", "мс", 100, 800, 50, 250);

        final String title, unit;
        final int min, max, step, initial;
        Control(String title, String unit, int min, int max, int step, int initial) {
            this.title = title;
            this.unit = unit;
            this.min = min;
            this.max = max;
            this.step = step;
            this.initial = initial;
        }
        int checked(int value) {
            return value >= min && value <= max && (value - min) % step == 0 ? value : initial;
        }
    }

    static final SoundTuning DEFAULT = new SoundTuning(Control.LEVEL.initial, Control.GAP.initial,
            Control.COPIES.initial, Control.TURNAROUND.initial);

    SoundTuning {
        level = Control.LEVEL.checked(level);
        gapMs = Control.GAP.checked(gapMs);
        copies = Control.COPIES.checked(copies);
        turnaroundMs = Control.TURNAROUND.checked(turnaroundMs);
    }

    int value(Control control) {
        return switch (control) {
            case LEVEL -> level;
            case GAP -> gapMs;
            case COPIES -> copies;
            case TURNAROUND -> turnaroundMs;
        };
    }

    private static SharedPreferences preferences(Context context, SoundProfile profile) {
        return context.getSharedPreferences("sound.tuning." + profile.name(), Context.MODE_PRIVATE);
    }

    static SoundTuning load(Context context, SoundProfile profile) {
        SharedPreferences prefs = preferences(context, profile);
        return new SoundTuning(read(prefs, Control.LEVEL), read(prefs, Control.GAP),
                prefs.getInt(Control.COPIES.name(), defaultCopies(profile)), read(prefs, Control.TURNAROUND),
                prefs.getBoolean("shortText", profile == SoundProfile.ULTRA),
                profile == SoundProfile.ULTRA && prefs.getBoolean("highBand", false));
    }

    static int defaultCopies(SoundProfile profile) { return profile == SoundProfile.ULTRA ? 2 : Control.COPIES.initial; }

    private static int read(SharedPreferences prefs, Control control) {
        return prefs.getInt(control.name(), control.initial);
    }

    void save(Context context, SoundProfile profile) {
        SharedPreferences.Editor editor = preferences(context, profile).edit();
        for (Control control : Control.values()) editor.putInt(control.name(), value(control));
        editor.putBoolean("shortText", compactFor(profile))
                .putBoolean("highBand", profile == SoundProfile.ULTRA && highBand).apply();
    }

    int gapSamples() { return SoundModem.SAMPLE_RATE * gapMs / 1000; }
}
