package app.mayak.transfer;

import static org.junit.Assert.*;
import android.content.Context;
import android.os.Debug;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.File;
import java.io.PrintWriter;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Random;
import java.util.zip.CRC32;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public final class QuietChannelDeviceTest {
    private static final int RATE = SoundModem.SAMPLE_RATE;
    private static final String TEXT = "Привет";
    private static final double[][] FRACTIONAL_DELAY = fractionalDelayTable();
    private enum Channel { CLEAN, ECHO_NOISE, ABOVE_BAND, IN_BAND, MOTION, LATE, DOUBLE, INTERFERENCE_ONLY, ROLLOFF, DROPOUT }

    // Fix the session and its CRC to reproduce exactly the same on-air bits in each build.
    static byte[] packet(boolean compact, int seed) {
        Protocol.Payload text = new Protocol.Payload(Protocol.Kind.TEXT, "", TEXT.getBytes(StandardCharsets.UTF_8));
        byte[] frame = Protocol.soundFrames(text, compact).get(0);
        ByteBuffer fields = ByteBuffer.wrap(frame);
        fields.putLong(4, new Random(seed).nextLong());
        int end = frame.length - 4;
        CRC32 crc = new CRC32();
        crc.update(frame, 0, end);
        fields.putInt(end, (int) crc.getValue());
        return frame;
    }

    @Test public void compareQuietTextChannels() throws Exception {
        compareChannels(SoundProfile.QUIET, 384, "quiet-channel.csv");
    }

    @Test public void compareUltrasonicTextChannels() throws Exception {
        compareChannels(SoundProfile.ULTRA, 440, "ultra-channel.csv");
    }

    private static void compareChannels(SoundProfile profile, int firstBin, String report) throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        int tx = SoundModem.create(false);
        assertTrue(tx >= 0);
        try (PrintWriter csv = new PrintWriter(new File(context.getCacheDir(), report), "UTF-8")) {
            csv.println("format,channel,seed,copies,signal_ms,first_valid_ms,deliveries,decode_cpu_ms_per_audio_s");
            StringBuilder failures = new StringBuilder();
            for (int seed = 1; seed <= 12; seed++) {
                for (boolean compact : new boolean[]{false, true}) {
                    byte[] packet = packet(compact, seed);
                    short[] signal = SoundModem.encodeProfile(tx, packet, profile, 18);
                    assertNotNull(signal);
                    assertEquals(profile.packetSamples(packet), signal.length);
                    for (Channel channel : Channel.values()) {
                        if (profile != SoundProfile.ULTRA && (channel == Channel.ROLLOFF || channel == Channel.DROPOUT)) continue;
                        if (!runChannel(csv, compact, seed, signal, channel, firstBin)) {
                            failures.append(channel).append('/').append(compact ? "short" : "full")
                                    .append('/').append(seed).append(' ');
                        }
                    }
                }
            }
            assertFalse(csv.checkError());
            assertEquals("Channel/format/seed failures", "", failures.toString());
        } finally { SoundModem.destroy(tx); }
    }

    private static boolean runChannel(PrintWriter csv, boolean compact, int seed, short[] signal, Channel channel, int firstBin) {
        boolean repeat = channel == Channel.DOUBLE || (compact && channel == Channel.LATE);
        int gap = RATE / 2;
        int span = repeat ? 2 * signal.length + gap : signal.length;
        int lead = 321 + 127 * seed, total = lead + span + RATE / 2;
        int start = channel == Channel.LATE ? lead + RATE * 6 : 0;
        int observed = total - start;
        double energy = 0;
        for (short s : signal) energy += (double) s * s;
        double rms = Math.sqrt(energy / signal.length);
        Random random = new Random(2099 + seed);
        short[] block = new short[1531]; // AudioRecord callbacks can straddle FFT windows.
        Protocol.SoundInbox inbox = new Protocol.SoundInbox();
        int firstValid = -1, deliveries = 0;
        long cpu = 0;
        int rx = SoundModem.create(true);
        assertTrue(rx >= 0);
        try {
            for (int pos = start; pos < total; pos += block.length) {
                int count = Math.min(block.length, total - pos);
                for (int i = 0; i < count; i++) {
                    int t = pos + i, k = t - lead;
                    if (repeat && k >= signal.length + gap) k -= signal.length + gap;
                    double sample = at(signal, k);
                    if (channel == Channel.ECHO_NOISE) {
                        sample += .7 * at(signal, k - 211) + .3 * at(signal, k - 547);
                        sample += 2 * rms * random.nextGaussian(); // broadband SNR about -6 dB before echoes
                    } else if (channel == Channel.ROLLOFF) {
                        // A two-tap low-pass attenuates 20.6–21.3 kHz by about 13–15 dB.
                        sample = .5 * (sample + at(signal, k - 1)) + rms / 3 * random.nextGaussian();
                    } else if (channel == Channel.DROPOUT) {
                        int dropoutStart = signal.length / 3 + seed * 211;
                        if (k >= dropoutStart && k < dropoutStart + RATE * 96 / 1000) sample = 0;
                    } else if (channel == Channel.MOTION) {
                        double shifted = k * (1 + .0015 * (seed % 2 == 0 ? 1 : -1));
                        sample = resample(signal, shifted);
                    } else if (channel == Channel.ABOVE_BAND || channel == Channel.IN_BAND ||
                            channel == Channel.INTERFERENCE_ONLY) {
                        boolean above = channel == Channel.ABOVE_BAND;
                        double bin = firstBin + (above ? 48 : 7) + (seed - 6.5) * .027;
                        double relativeAmplitude = above ? 64 : 4;
                        if (channel == Channel.INTERFERENCE_ONLY) sample = 0;
                        sample = sample / 64 + relativeAmplitude / 64 * rms * Math.sqrt(2)
                                * Math.sin(2 * Math.PI * bin * t / 1024);
                    }
                    block[i] = (short) Math.max(-32768, Math.min(32767, Math.round(sample)));
                }
                long before = Debug.threadCpuTimeNanos();
                byte[] frame = SoundModem.decode(rx, block, count);
                cpu += Debug.threadCpuTimeNanos() - before;
                if (frame != null) {
                    Protocol.Payload text = inbox.accept(frame, (pos + count) * 1000L / RATE);
                    if (text != null) {
                        assertEquals(TEXT, text.preview());
                        if (firstValid < 0) firstValid = (pos + count - lead) * 1000 / RATE;
                        deliveries++;
                    }
                }
            }
        } finally { SoundModem.destroy(rx); }
        csv.printf(Locale.ROOT, "%s,%s,%d,%d,%d,%d,%d,%.2f%n", compact ? "short" : "legacy", channel,
                seed, repeat ? 2 : 1, span * 1000 / RATE, firstValid, deliveries, cpu * 1e-6 * RATE / observed);
        boolean missed = channel == Channel.INTERFERENCE_ONLY || (!compact && channel == Channel.LATE);
        return deliveries == (missed ? 0 : 1);
    }

    private static int at(short[] signal, int k) { return k < 0 || k >= signal.length ? 0 : signal[k]; }

    // Linear interpolation at ~18 kHz would itself modulate the carrier amplitude.
    // A Hann-windowed sinc models the receiver clock change near the top of the band.
    private static double[][] fractionalDelayTable() {
        double[][] table = new double[256][32];
        for (int phase = 0; phase < table.length; phase++) {
            double sum = 0;
            for (int tap = 0; tap < 32; tap++) {
                double x = tap - 15 - phase / 256.0;
                double sinc = x == 0 ? 1 : Math.sin(Math.PI * x) / (Math.PI * x);
                table[phase][tap] = sinc * (.5 + .5 * Math.cos(Math.PI * x / 16));
                sum += table[phase][tap];
            }
            for (int tap = 0; tap < 32; tap++) table[phase][tap] /= sum;
        }
        return table;
    }

    private static double resample(short[] signal, double position) {
        int left = (int) Math.floor(position);
        double[] taps = FRACTIONAL_DELAY[(int)((position - left) * 256)];
        double result = 0;
        for (int t = 0; t < taps.length; t++) result += taps[t] * at(signal, left - 15 + t);
        return result;
    }
}
