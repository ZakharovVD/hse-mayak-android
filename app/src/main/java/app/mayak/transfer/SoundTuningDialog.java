package app.mayak.transfer;

import static app.mayak.transfer.Design.*;

import android.app.AlertDialog;
import android.content.res.ColorStateList;
import android.widget.LinearLayout;
import android.widget.CheckBox;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import java.nio.charset.StandardCharsets;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;

final class SoundTuningDialog {
    private final Design ui;
    private final SoundProfile profile;
    private final boolean chat;
    private final boolean example;
    private final List<byte[]> packets;
    private final List<byte[]> compactPackets;
    private CheckBox shortText;
    private CheckBox highBand;
    private final EnumMap<SoundTuning.Control, SeekBar> sliders = new EnumMap<>(SoundTuning.Control.class);
    private final TextView estimate;
    private final SoundTuning saved;

    SoundTuningDialog(Design ui, SoundProfile profile, boolean chat, Protocol.Payload payload) {
        this.ui = ui;
        this.profile = profile;
        this.chat = chat;
        saved = SoundTuning.load(ui.context, profile);
        example = payload == null;
        Protocol.Payload sample = example ? new Protocol.Payload(Protocol.Kind.TEXT, "Сообщение",
                "Привет".getBytes(StandardCharsets.UTF_8)) : payload;
        packets = Protocol.frames(sample, Protocol.AUDIO_CHUNK);
        compactPackets = profile.fixedBand() ? Protocol.soundFrames(sample, true) : packets;
        estimate = ui.text("", 14, Channel.SOUND.color, true);
    }

    AlertDialog show() {
        LinearLayout body = ui.col();
        ui.inset(body, 22, 12);
        ui.add(body, ui.text(profile.hint, 13, MUTED, false), 0);
        if (profile == SoundProfile.ULTRA) {
            highBand = new CheckBox(ui.context);
            highBand.setText(R.string.ultra_high_band);
            highBand.setTextColor(INK);
            highBand.setChecked(saved.highBand());
            ui.add(body, highBand, 8);
            ui.add(body, ui.text("Оба телефона должны быть обновлены. Приём автоматический. Если сообщения пропадают, выключите повышенную частоту.", 12, MUTED, false), 0);
        }
        if (profile.fixedBand()) {
            shortText = new CheckBox(ui.context);
            shortText.setText("Ускорять короткие сообщения");
            shortText.setTextColor(INK);
            shortText.setChecked(saved.shortText());
            shortText.setOnCheckedChangeListener((v, checked) -> updateEstimate());
            ui.add(body, shortText, 8);
            ui.add(body, ui.text("До 16 байт, например «Привет». На обоих телефонах нужен обновлённый Маяк.", 12, MUTED, false), 0);
        }
        for (SoundTuning.Control control : SoundTuning.Control.values()) {
            if (chat || control != SoundTuning.Control.TURNAROUND) addControl(body, control);
        }
        ui.add(body, estimate, 8);
        updateEstimate();
        ScrollView scroll = new ScrollView(ui.context);
        scroll.addView(body);
        AlertDialog dialog = new AlertDialog.Builder(ui.context)
                .setTitle("Звук · " + profile.label)
                .setView(scroll)
                .setPositiveButton("Сохранить", (d, w) -> settings().save(ui.context, profile))
                .setNegativeButton("Отмена", null)
                .setNeutralButton("Сбросить", null).create();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
            if (shortText != null) shortText.setChecked(profile == SoundProfile.ULTRA);
            if (highBand != null) highBand.setChecked(false);
            sliders.forEach((control, slider) -> {
                int initial = control == SoundTuning.Control.COPIES ? SoundTuning.defaultCopies(profile) : control.initial;
                slider.setProgress((initial - control.min) / control.step);
            });
        });
        return dialog;
    }

    private void addControl(LinearLayout body, SoundTuning.Control control) {
        LinearLayout row = ui.row();
        row.addView(ui.text(control.title, 15, INK, true), new LinearLayout.LayoutParams(0, -2, 1));
        TextView number = ui.text("", 14, Channel.SOUND.color, true);
        row.addView(number);
        ui.add(body, row, 16);
        SeekBar slider = new SeekBar(ui.context);
        slider.setMax((control.max - control.min) / control.step);
        slider.setProgress((saved.value(control) - control.min) / control.step);
        slider.setProgressTintList(ColorStateList.valueOf(Channel.SOUND.color));
        slider.setThumbTintList(ColorStateList.valueOf(Channel.SOUND.color));
        sliders.put(control, slider);
        Runnable render = () -> {
            String value = Integer.toString(value(control)) + (control.unit.isEmpty() ? "" : " " + control.unit);
            number.setText(value);
            slider.setContentDescription(control.title + ", " + value);
        };
        render.run();
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onStartTrackingTouch(SeekBar view) {}
            public void onStopTrackingTouch(SeekBar view) {}
            public void onProgressChanged(SeekBar view, int index, boolean fromUser) {
                render.run();
                updateEstimate();
            }
        });
        ui.addFixed(body, slider, 48, 0);
        String help = switch (control) {
            case LEVEL -> "Уровень внутри сигнала. Громкость динамика задаётся кнопками телефона.";
            case GAP -> "Интервал тишины между соседними пакетами и их копиями.";
            case COPIES -> "При пропуске первой копии приёмник может собрать сообщение из следующих.";
            case TURNAROUND -> "Время на затухание эха после последнего пакета.";
        };
        ui.add(body, ui.text(help, 12, MUTED, false), 0);
    }

    private int value(SoundTuning.Control control) {
        SeekBar slider = sliders.get(control);
        return slider == null ? saved.value(control) : control.min + slider.getProgress() * control.step;
    }

    private SoundTuning settings() {
        return new SoundTuning(value(SoundTuning.Control.LEVEL), value(SoundTuning.Control.GAP),
                value(SoundTuning.Control.COPIES), value(SoundTuning.Control.TURNAROUND),
                shortText != null && shortText.isChecked(), highBand != null && highBand.isChecked());
    }

    private void updateEstimate() {
        SoundTuning tuning = settings();
        long samples = 0;
        List<byte[]> selected = tuning.shortText() ? compactPackets : packets;
        for (byte[] packet : selected) samples += profile.packetSamples(packet);
        int transmissions = selected.size() * tuning.copies();
        double seconds = (double) samples * tuning.copies() / SoundModem.SAMPLE_RATE
                + ((transmissions - (chat ? 1 : 0)) * tuning.gapMs() + (chat ? tuning.turnaroundMs() : 0)) / 1000.0;
        String timing = chat ? "До возврата к приёму" : "Один проход";
        estimate.setText(String.format(Locale.forLanguageTag("ru"), "%s ≈ %.1f с%s",
                timing, seconds, example ? " для «Привет»" : ""));
    }
}
