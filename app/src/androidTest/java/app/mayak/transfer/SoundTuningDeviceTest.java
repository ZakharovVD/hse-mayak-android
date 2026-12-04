package app.mayak.transfer;

import static org.junit.Assert.*;

import android.content.Context;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.File;
import java.io.PrintWriter;
import java.util.Arrays;
import java.util.Locale;
import java.util.Random;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public final class SoundTuningDeviceTest {
    @Test public void highBandIsOptInAndRetainedOnlyForUltra() {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        var upper = SoundTuning.load(context, SoundProfile.ULTRA);
        var quiet = SoundTuning.load(context, SoundProfile.QUIET);
        try {
            context.getSharedPreferences("sound.tuning.ULTRA", Context.MODE_PRIVATE).edit().remove("highBand").commit();
            assertFalse(SoundTuning.load(context, SoundProfile.ULTRA).highBand());
            var custom = new SoundTuning(18, 500, 2, 250, true, true);
            custom.save(context, SoundProfile.ULTRA);
            custom.save(context, SoundProfile.QUIET);
            assertEquals(custom, SoundTuning.load(context, SoundProfile.ULTRA));
            assertFalse(SoundTuning.load(context, SoundProfile.QUIET).highBand());
        } finally { upper.save(context, SoundProfile.ULTRA); quiet.save(context, SoundProfile.QUIET); }
    }
    @Test public void everyProfileHasIndependentPersistentSettings() {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        SoundTuning fast = SoundTuning.load(context, SoundProfile.FAST);
        SoundTuning quiet = SoundTuning.load(context, SoundProfile.QUIET);
        try {
            SoundTuning custom = new SoundTuning(11, 350, 2, 400);
            custom.save(context, SoundProfile.FAST);
            assertEquals(custom, SoundTuning.load(context, SoundProfile.FAST));
            assertEquals(quiet, SoundTuning.load(context, SoundProfile.QUIET));
            assertEquals(16_800, custom.gapSamples());
            assertEquals(SoundTuning.DEFAULT, new SoundTuning(-2, 17, 4, 90));
        } finally {
            fast.save(context, SoundProfile.FAST);
        }
    }

    @Test public void amplitudeAndDurationMatchEncodedSamples() {
        int tx = SoundModem.create(false);
        assertTrue(tx >= 0);
        try {
            for (SoundProfile profile : SoundProfile.values()) {
                for (int size : new int[]{1, 19, 64, 99, 100}) {
                    byte[] packet = new byte[size];
                    new Random(51 + size).nextBytes(packet);
                    short[] low = SoundModem.encodeProfile(tx, packet, profile, 6);
                    short[] high = SoundModem.encodeProfile(tx, packet, profile, 30);
                    assertNotNull(low);
                    assertEquals(profile.packetSamples(size), low.length);
                    assertEquals(low.length, high.length);
                    assertEquals(5.0, rms(high) / rms(low), .04);
                }
            }
        } finally { SoundModem.destroy(tx); }
    }

    @Test public void seededNoiseExperiment() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File output = new File(context.getCacheDir(), "sound-noise.csv");
        int tx = SoundModem.create(false);
        assertTrue(tx >= 0);
        try (PrintWriter csv = new PrintWriter(output, "UTF-8")) {
            csv.println("profile,packet_bytes,level,snr_db,seed,signal_ms,exact");
            for (SoundProfile profile : SoundProfile.values()) {
                for (int seed = 1; seed <= 3; seed++) {
                    byte[] packet = new byte[100];
                    new Random(seed).nextBytes(packet);
                    short[] pcm = SoundModem.encodeProfile(tx, packet, profile, 18);
                    for (int snr : new int[]{12, 0, -12}) {
                        double sigma = rms(pcm) / Math.pow(10, snr / 20.0);
                        boolean exact = receivedWithNoise(pcm, packet, sigma, seed);
                        csv.printf(Locale.ROOT, "%s,100,18,%d,%d,%.1f,%b%n", profile, snr, seed,
                                pcm.length * 1000.0 / SoundModem.SAMPLE_RATE, exact);
                        if (snr == 12) assertTrue(profile + " at +12 dB", exact);
                    }
                }
            }
            assertFalse(csv.checkError());
        } finally { SoundModem.destroy(tx); }
    }

    private static double rms(short[] pcm) {
        double energy = 0;
        for (short point : pcm) energy += (double) point * point;
        return Math.sqrt(energy / pcm.length);
    }

    private static boolean receivedWithNoise(short[] pcm, byte[] expected, double sigma, int seed) {
        int rx = SoundModem.create(true);
        assertTrue(rx >= 0);
        try {
            Random noise = new Random(247L + seed);
            int lead = 611, size = lead + pcm.length + SoundModem.SAMPLE_RATE / 2;
            short[] buffer = new short[2048];
            boolean exact = false;
            for (int start = 0; start < size; start += buffer.length) {
                int count = Math.min(buffer.length, size - start);
                for (int i = 0; i < count; i++) {
                    int index = start + i - lead;
                    double signal = index >= 0 && index < pcm.length ? pcm[index] : 0;
                    buffer[i] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE,
                            Math.round(signal + noise.nextGaussian() * sigma)));
                }
                byte[] result = SoundModem.decode(rx, buffer, count);
                if (result != null) exact |= Arrays.equals(expected, result);
            }
            return exact;
        } finally { SoundModem.destroy(rx); }
    }
}
