package app.mayak.transfer;

import static org.junit.Assert.*;
import android.content.Context;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.os.SystemClock;
import android.view.WindowManager;
import androidx.test.core.app.ActivityScenario;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.Assume;
import org.junit.Test;

/** Explicit bench test of a single phone's physical speaker and microphone. */
public final class UltrasonicAirTest {
    @Test public void builtInSpeakerToBuiltInMicrophone() throws Exception {
        Assume.assumeTrue("Use -e physical_loop 1 for the acoustic test",
                "1".equals(InstrumentationRegistry.getArguments().getString("physical_loop")));
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        var manager = context.getSystemService(AudioManager.class);
        int volume = manager.getStreamVolume(AudioManager.STREAM_MUSIC);
        int tx = SoundModem.create(false);
        assertTrue(tx >= 0);
        int delivered = 0;
        ExecutorService playback = Executors.newSingleThreadExecutor();
        var analyzer = new UltrasonicSpectrumTest.Analyzer();
        try (var screen = ActivityScenario.launch(MainActivity.class);
             var csv = new PrintWriter(new File(context.getCacheDir(), "ultra-air.csv"), "UTF-8")) {
            screen.onActivity(a -> a.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON));
            csv.println("trial,reported_media_index,media_max,speaker_type,mic_type,baseline_audible_dbfs,signal_audible_dbfs,baseline_carrier_dbfs,signal_carrier_dbfs,delivered");
            for (int trial = 1; trial <= 3; trial++) {
                String expected = "ULTRA-" + trial;
                var payload = new Protocol.Payload(Protocol.Kind.TEXT, "", expected.getBytes(StandardCharsets.UTF_8));
                short[] wave = SoundModem.encodeProfile(tx, Protocol.soundFrames(payload, true).get(0), SoundProfile.ULTRA, 18);
                assertNotNull(wave);
                AudioRecord mic = HardwareSession.soundCapture(context);
                AudioTrack speaker = null;
                try {
                    speaker = HardwareSession.soundPlayback(context, true);
                    mic.startRecording();
                    speaker.play();
                    HardwareSession.confirmSpeaker(speaker);
                    short[] background = capture(mic, 48000);
                    var out = speaker.getRoutedDevice();
                    var in = mic.getRoutedDevice();
                    assertNotNull("No playback route", out);
                    assertNotNull("No capture route", in);
                    assertEquals("Select built-in speaker before testing", AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, out.getType());
                    assertEquals("Select built-in microphone before testing", AudioDeviceInfo.TYPE_BUILTIN_MIC, in.getType());
                    AudioTrack track = speaker;
                    Future<?> writer = playback.submit(() -> {
                        int sent = 0;
                        while (sent < wave.length) {
                            int n = track.write(wave, sent, Math.min(2048, wave.length - sent));
                            if (n <= 0) throw new IllegalStateException("AudioTrack write " + n);
                            sent += n;
                        }
                    });
                    short[] recorded = capture(mic, wave.length + 48000);
                    writer.get(3, TimeUnit.SECONDS);
                    mic.stop();
                    var base = analyzer.measure(Arrays.copyOfRange(background, 12000, background.length));
                    var active = analyzer.measure(Arrays.copyOfRange(recorded, 36000, wave.length - 12000));
                    boolean exact = decode(recorded, expected);
                    if (exact) delivered++;
                    csv.printf(Locale.ROOT, "%d,%d,%d,%d,%d,%.2f,%.2f,%.2f,%.2f,%b%n", trial, volume,
                            manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC), out.getType(), in.getType(),
                            base.audibleDbfs(), active.audibleDbfs(), base.carrierDbfs(), active.carrierDbfs(), exact);
                    csv.flush();
                } finally {
                    if (speaker != null) speaker.release();
                    mic.release();
                }
            }
            assertFalse(csv.checkError());
            assertEquals("Physical loop deliveries; see ultra-air.csv", 3, delivered);
        } finally {
            playback.shutdownNow();
            SoundModem.destroy(tx);
        }
    }

    private static short[] capture(AudioRecord mic, int length) {
        short[] buffer = new short[length];
        long deadline = SystemClock.elapsedRealtime() + length * 1000L / 48000 + 3000;
        int offset = 0;
        while (offset < length) {
            int n = mic.read(buffer, offset, Math.min(2048, length - offset), AudioRecord.READ_NON_BLOCKING);
            assertTrue("AudioRecord error " + n, n >= 0);
            offset += n;
            if (n == 0) SystemClock.sleep(3);
            assertTrue("No microphone samples", SystemClock.elapsedRealtime() < deadline);
        }
        return buffer;
    }

    private static boolean decode(short[] recording, String expected) {
        int rx = SoundModem.create(true);
        assertTrue(rx >= 0);
        try {
            Protocol.SoundInbox inbox = new Protocol.SoundInbox();
            short[] block = new short[2048];
            int deliveries = 0;
            for (int offset = 0; offset < recording.length; offset += block.length) {
                int count = Math.min(block.length, recording.length - offset);
                System.arraycopy(recording, offset, block, 0, count);
                var payload = inbox.accept(SoundModem.decode(rx, block, count), offset * 1000L / 48000);
                if (payload != null) {
                    assertEquals(expected, payload.preview());
                    deliveries++;
                }
            }
            return deliveries == 1;
        } finally { SoundModem.destroy(rx); }
    }
}
