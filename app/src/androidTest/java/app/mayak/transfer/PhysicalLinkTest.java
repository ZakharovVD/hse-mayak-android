package app.mayak.transfer;

import static org.junit.Assert.*;

import android.app.Instrumentation;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;
import androidx.camera.view.PreviewView;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

@RunWith(AndroidJUnit4.class)
public final class PhysicalLinkTest {
    private final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();

    @Test public void link() throws Exception {
        Bundle args = InstrumentationRegistry.getArguments();
        String role = args.getString("role");
        Assume.assumeTrue("Run with the two-device ADB coordinator", role != null);
        String token = args.getString("token", "");
        assertTrue("Invalid role", "tx".equals(role) || "rx".equals(role));
        assertTrue("Invalid trial token", token.matches("[0-9a-f]{32}"));
        Channel channel = Channel.valueOf(args.getString("channel"));
        Protocol.Payload expected = payload(args, token);
        assertTrue("Payload exceeds the channel limits", channel.supports(expected));
        int seconds = Integer.parseInt(args.getString("seconds", "45"));
        int quietSeconds = Integer.parseInt(args.getString("quiet", "0"));
        assertTrue(seconds >= 5 && seconds <= 140 && quietSeconds >= 0 && quietSeconds <= 15);
        boolean receiving = "rx".equals(role);
        int dropQrGroup = Integer.parseInt(args.getString("drop_qr_group", "-1"));
        assertTrue("Invalid QR group index", dropQrGroup >= -1);
        int qrGroups = 0;
        if (dropQrGroup >= 0) {
            assertTrue("QR loss injection requires a hybrid sender", !receiving && channel == Channel.HYBRID);
            qrGroups = new Protocol.HybridFrames(expected).qr().size();
            assertTrue("QR loss requires a multi-frame fixture and an existing group",
                    qrGroups > 1 && dropQrGroup < qrGroups);
        }
        Context context = instrumentation.getTargetContext();
        File stop = new File(context.getCacheDir(), "link-" + token + ".stop");
        File ready = new File(context.getCacheDir(), "link-" + token + ".ready");
        MainActivity activity = null;
        Observer observer = new Observer(token, channel, receiving, ready, dropQrGroup, qrGroups);
        try {
            assertTrue("Unlock the phone and keep its display on",
                    context.getSystemService(PowerManager.class).isInteractive()
                            && !context.getSystemService(KeyguardManager.class).isKeyguardLocked());
            activity = (MainActivity) instrumentation.startActivitySync(
                    new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
            MainActivity screen = activity;
            instrumentation.runOnMainSync(() -> observer.start(screen, expected));
            long started = SystemClock.elapsedRealtime();
            long deadline = started + seconds * 1000L;
            while (SystemClock.elapsedRealtime() < deadline && !stop.exists()) {
                if (observer.error != null) fail(observer.error);
                if (observer.screenClosed) fail("Test activity moved to the background");
                if (receiving && observer.received != null) break;
                if (!receiving && observer.finished) break;
                if (receiving && quietSeconds > 0 && observer.readyAt > 0
                        && SystemClock.elapsedRealtime() - observer.readyAt >= quietSeconds * 1000L) break;
                SystemClock.sleep(75);
            }
            if (observer.error != null) fail(observer.error);
            if (observer.screenClosed) fail("Test activity moved to the background");
            if (receiving) {
                assertTrue("Receiver did not become ready", observer.readyAt > 0);
                if (quietSeconds > 0) {
                    assertNull("Receiver accepted data during the quiet interval", observer.received);
                    assertTrue("Quiet interval was interrupted",
                            SystemClock.elapsedRealtime() - observer.readyAt >= quietSeconds * 1000L);
                    observer.emit("quiet", observer.stats().put("quiet_ms", quietSeconds * 1000));
                } else {
                    assertNotNull("No complete payload within the receive window", observer.received);
                    Received got = observer.received;
                    assertEquals(expected.kind, got.payload.kind);
                    assertEquals(expected.name, got.payload.name);
                    assertArrayEquals("Payload differs from the fixture", expected.bytes, got.payload.bytes);
                    verifyStorage(context, channel, got, token);
                    observer.emit("received", observer.stats()
                            .put("ms", got.millis).put("bytes", got.payload.bytes.length)
                            .put("sha256", digest(got.payload.bytes))
                            .put("journal_verified", true)
                            .put("file_verified", got.payload.kind == Protocol.Kind.FILE));
                }
            } else {
                assertTrue("Sender produced no frames or pulses", observer.signal);
                if (dropQrGroup >= 0) assertTrue("No QR frame was suppressed", observer.qrFramesSuppressed > 0);
                if (channel == Channel.FLASH) assertTrue("Torch sequence was interrupted", observer.finished);
                else assertTrue("Sender timed out before acknowledgment", stop.exists());
                observer.emit("sent", observer.stats()
                        .put("ms", SystemClock.elapsedRealtime() - started)
                        .put("bytes", expected.bytes.length).put("sha256", digest(expected.bytes))
                        .put("completed", observer.finished));
            }
        } catch (Exception | AssertionError failure) {
            observer.emit("failure", observer.stats().put("message", String.valueOf(failure.getMessage())));
            throw failure;
        } finally {
            MainActivity screen = activity;
            instrumentation.runOnMainSync(() -> {
                if (observer.session != null) observer.session.close();
                if (screen != null) screen.finish();
            });
            if (stop.exists()) assertTrue("Could not clean up the stop marker", stop.delete());
            if (ready.exists()) assertTrue("Could not clean up the readiness marker", ready.delete());
        }
    }

    static Protocol.Payload payload(Bundle args, String token) {
        Protocol.Kind kind = Protocol.Kind.valueOf(args.getString("kind"));
        int value = Integer.parseInt(args.getString("value"));
        int seed = Integer.parseInt(args.getString("seed"));
        return switch (kind) {
            case CODE -> {
                assertTrue(value >= 0 && value <= 255);
                yield new Protocol.Payload(kind, "Код", new byte[]{(byte) value});
            }
            case TEXT -> new Protocol.Payload(kind, "Сообщение",
                    (args.containsKey("short_fixture") ? "Привет" : "Маяк " + seed + " • Привет 🌍\n").getBytes(StandardCharsets.UTF_8));
            case FILE -> {
                assertTrue(value >= 1 && value <= Protocol.MAX_FILE);
                byte[] bytes = new byte[value];
                for (int i = 0; i < value; i++) bytes[i] = (byte) (seed + i * 31 + (i >>> 8) * 17);
                yield new Protocol.Payload(kind, "mayak-" + token.substring(0, 8) + "-тест.bin", bytes);
            }
        };
    }

    static String digest(byte[] bytes) {
        StringBuilder out = new StringBuilder(64);
        for (byte part : Protocol.digest(bytes)) out.append(String.format(Locale.ROOT, "%02x", part & 255));
        return out.toString();
    }

    private static void verifyStorage(Context context, Channel channel, Received result, String token) throws Exception {
        Protocol.Payload payload = result.payload;
        String name = payload.kind == Protocol.Kind.CODE ? "Код " + payload.preview() : payload.name;
        String check = channel == Channel.FLASH ? "CRC-8 совпал" : "SHA-256 совпал";
        String database = "link-" + token + ".db";
        try {
            long id;
            try (Journal journal = new Journal(context, database)) {
                id = journal.add(channel, name, payload.bytes.length, result.millis, true, check);
                if (payload.kind == Protocol.Kind.FILE) {
                    File copy = File.createTempFile("mayak-link-", ".bin", context.getCacheDir());
                    try {
                        Uri uri = Uri.fromFile(copy);
                        Documents.write(context.getContentResolver(), uri, payload);
                        assertArrayEquals(payload.bytes, Documents.read(context.getContentResolver(), uri).bytes);
                        journal.saved(id);
                    } finally {
                        assertTrue("Could not clean up the test document", copy.delete());
                    }
                }
            }
            try (Journal journal = new Journal(context, database)) {
                List<Journal.Attempt> rows = journal.list(0);
                assertEquals(1, rows.size());
                Journal.Attempt row = rows.get(0);
                assertEquals(id, row.id());
                assertEquals(channel, row.channel());
                assertEquals(name, row.name());
                assertEquals(payload.bytes.length, row.bytes());
                assertEquals(result.millis, row.duration());
                assertTrue(row.success());
                assertTrue(row.detail().contains(check));
                assertEquals(payload.kind == Protocol.Kind.FILE, row.detail().startsWith("Файл сохранён"));
            }
        } finally {
            context.deleteDatabase(database);
        }
    }

    private record Received(Protocol.Payload payload, long millis) {}

    private final class Observer implements HardwareSession.Events {
        private final String token;
        private final Channel channel;
        private final boolean receiving;
        private final File readyMarker;
        private final int dropQrGroup;
        private final int qrGroups;
        private HardwareSession session;
        private ImageView qr;
        private int qrDisplays;
        private volatile Received received;
        private volatile String error;
        private volatile boolean finished, signal, screenClosed, pulse, damaged;
        private volatile long readyAt;
        private volatile int progress, total;
        private volatile int qrBlocks, soundBlocks, parityBlocks, qrFramesSuppressed;
        private volatile boolean cameraReady, audioReady;
        private volatile float peak, noise, contrast;
        private SoundProfile sendProfile;
        private SoundTuning sendTuning;

        Observer(String token, Channel channel, boolean receiving, File readyMarker, int dropQrGroup, int qrGroups) {
            this.token = token;
            this.channel = channel;
            this.receiving = receiving;
            this.readyMarker = readyMarker;
            this.dropQrGroup = dropQrGroup;
            this.qrGroups = qrGroups;
        }

        void start(MainActivity screen, Protocol.Payload payload) {
            Design design = new Design(screen);
            screen.getLifecycle().addObserver(new androidx.lifecycle.DefaultLifecycleObserver() {
                @Override public void onStop(androidx.lifecycle.LifecycleOwner owner) { screenClosed = true; }
            });
            screen.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            WindowManager.LayoutParams params = screen.getWindow().getAttributes();
            if (!receiving && (channel == Channel.QR || channel == Channel.HYBRID)) {
                params.screenBrightness = .94f;
                screen.getWindow().setAttributes(params);
            }
            FrameLayout layout = new FrameLayout(screen);
            layout.setBackgroundColor(Design.NIGHT);
            TextView status = new TextView(screen);
            status.setTextColor(Color.WHITE);
            status.setGravity(Gravity.CENTER);
            status.setText((receiving ? "Приём · " : "Отправка · ") + channel.label);
            screen.setContentView(layout);
            session = new HardwareSession(screen, this);

            if (receiving && channel != Channel.SOUND) {
                PreviewView preview = new PreviewView(screen);
                preview.setImplementationMode(PreviewView.ImplementationMode.COMPATIBLE);
                preview.setScaleType(PreviewView.ScaleType.FIT_CENTER);
                FrameLayout camera = new FrameLayout(screen);
                FrameLayout.LayoutParams bounds = new FrameLayout.LayoutParams(-1,
                        design.dp(channel == Channel.FLASH ? 198 : channel == Channel.HYBRID ? 212 : 236), Gravity.CENTER);
                bounds.setMargins(design.dp(18), 0, design.dp(18), 0);
                layout.addView(camera, bounds);
                camera.addView(preview, new FrameLayout.LayoutParams(-1, -1));
                camera.addView(new Design.Reticle(screen, channel == Channel.FLASH), new FrameLayout.LayoutParams(-1, -1));
                if (channel == Channel.QR || channel == Channel.HYBRID) {
                    preview.getPreviewStreamState().observe(screen, state -> {
                        if (state == PreviewView.StreamState.STREAMING && !cameraReady) {
                            preview.performClick();
                            cameraReady = true;
                            if (channel == Channel.HYBRID) hybridReady();
                            else ready();
                        }
                    });
                }
                if (channel == Channel.HYBRID) session.receiveHybrid(screen, preview);
                else session.receiveCamera(screen, preview, channel);
            } else if (receiving) {
                session.receiveSound();
            } else {
                switch (channel) {
                    case QR, HYBRID -> {
                        qr = new ImageView(screen);
                        qr.setScaleType(ImageView.ScaleType.FIT_CENTER);
                        qr.setBackgroundColor(Color.WHITE);
                        FrameLayout.LayoutParams size = new FrameLayout.LayoutParams(
                                design.dp(195), design.dp(195), Gravity.CENTER);
                        layout.addView(qr, size);
                        if (channel == Channel.HYBRID) session.sendHybrid(payload);
                        else session.sendQr(payload);
                    }
                    case SOUND -> {
                        String name = InstrumentationRegistry.getArguments().getString("sound_profile");
                        sendProfile = name == null ? null : SoundProfile.valueOf(name);
                        sendTuning = sendProfile == null ? SoundTuning.DEFAULT : SoundTuning.load(screen, sendProfile);
                        String shortFormat = InstrumentationRegistry.getArguments().getString("short_format");
                        if (shortFormat != null) {
                            sendTuning = new SoundTuning(18, 500, 1, 250, "1".equals(shortFormat));
                        }
                        session.sendSound(payload, sendProfile, sendTuning);
                    }
                    case FLASH -> session.sendFlash(payload.bytes[0], false);
                }
            }
            FrameLayout.LayoutParams label = new FrameLayout.LayoutParams(-1, design.dp(48), Gravity.CENTER_HORIZONTAL | Gravity.BOTTOM);
            label.bottomMargin = design.dp(30);
            layout.addView(status, label);
        }

        private void ready() {
            if (readyAt > 0) return;
            try {
                if (!readyMarker.createNewFile()) {
                    error = "The readiness marker already exists for this trial";
                    return;
                }
                readyAt = SystemClock.elapsedRealtime();
                emit("ready", new JSONObject());
            } catch (IOException failure) {
                error = "Could not publish sensor readiness";
            }
        }

        @Override public void qr(Bitmap bitmap) {
            // The hybrid sender displays every QR group in order, then repeats from group zero.
            if (dropQrGroup >= 0 && qrDisplays++ % qrGroups == dropQrGroup) {
                qr.setImageBitmap(null);
                bitmap.recycle();
                qrFramesSuppressed++;
                return;
            }
            qr.setImageBitmap(bitmap);
        }

        @Override public void progress(int current, int count, String label) {
            progress = Math.max(progress, current);
            total = Math.max(total, count);
            if (!receiving && current > 0 && !signal) {
                firstSignal();
            }
        }

        @Override public void audio(float[] levels, float volume, float floor) {
            peak = Math.max(peak, volume);
            noise = Math.max(noise, floor);
            if (channel == Channel.HYBRID) {
                if (receiving || volume > 0) {
                    audioReady = true;
                    hybridReady();
                }
            } else if (receiving) ready();
        }

        @Override public void lane(Protocol.Carrier carrier, boolean available, String message) {
            if (!available) {
                error = message;
            } else if (!receiving && carrier == Protocol.Carrier.QR) {
                cameraReady = true;
                hybridReady();
            }
        }

        @Override public void hybridProgress(int qr, int sound) {
            qrBlocks = qr;
            soundBlocks = sound;
        }

        @Override public void hybridRecovery(int blocks) { parityBlocks = blocks; }

        private void hybridReady() {
            if (!cameraReady || !audioReady) return;
            if (receiving) ready();
            else if (!signal) firstSignal();
        }

        private void firstSignal() {
            ready();
            signal = readyAt > 0;
            if (signal) emit("signal", stats());
        }

        @Override public void optical(float level, boolean sawPulse, int count, int prefix, boolean corrupt) {
            contrast = Math.max(contrast, level);
            progress = Math.max(progress, count);
            total = 8;
            pulse |= sawPulse;
            damaged |= corrupt;
            ready();
        }

        @Override public void received(Protocol.Payload payload, long millis) {
            received = new Received(payload, millis);
        }
        @Override public void finished() { finished = true; }
        @Override public void error(String message) { error = message; }

        JSONObject stats() {
            try {
                JSONObject fields = new JSONObject();
                if (sendTuning != null) {
                    fields.put("sound_profile", sendProfile == null ? "LEGACY" : sendProfile.name())
                            .put("signal_level", sendTuning.level()).put("gap_ms", sendTuning.gapMs())
                            .put("copies", sendTuning.copies()).put("short_text", sendTuning.shortText());
                }
                return fields.put("progress", progress).put("total", total)
                        .put("qr_blocks", qrBlocks).put("sound_blocks", soundBlocks)
                        .put("parity_blocks", parityBlocks).put("drop_qr_group", dropQrGroup)
                        .put("qr_frames_suppressed", qrFramesSuppressed)
                        .put("qr_ready", cameraReady).put("audio_ready", audioReady)
                        .put("audio_peak", peak).put("noise_peak", noise).put("contrast_peak", contrast)
                        .put("pulse_seen", pulse).put("damaged", damaged);
            } catch (JSONException failure) {
                throw new AssertionError(failure);
            }
        }

        void emit(String event, JSONObject values) {
            try {
                Bundle status = new Bundle();
                status.putString("mayak", values.put("event", event).put("token", token).toString());
                instrumentation.sendStatus(2, status);
            } catch (JSONException failure) {
                throw new AssertionError(failure);
            }
        }
    }
}
