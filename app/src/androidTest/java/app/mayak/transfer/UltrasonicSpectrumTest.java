package app.mayak.transfer;

import static org.junit.Assert.*;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.File;
import java.io.PrintWriter;
import java.util.Arrays;
import java.util.Locale;
import java.util.Random;
import org.junit.Test;

public final class UltrasonicSpectrumTest {
    private static final int SIZE = 4096, HOP = SIZE / 2;
    private static final double RATE = SoundModem.SAMPLE_RATE;
    record Energy(double audibleDb, double worstWindowDb, double speechDb, double audibleDbfs, double carrierDbfs) {}

    @Test public void packetEdgesAndAllToneTransitionsStayAboveTheAudibleBand() throws Exception {
        var context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        var analyzer = new Analyzer();
        short[] calibration = new short[48000];
        for (int i = 0; i < calibration.length; i++) {
            int edge = Math.min(i, calibration.length - 1 - i);
            double gain = edge < 480 ? .5 - .5 * Math.cos(Math.PI * edge / 479) : 1;
            calibration[i] = (short) Math.round(gain * (10000 * Math.sin(2 * Math.PI * 21000 * i / RATE)
                    + 100 * Math.sin(2 * Math.PI * 1500 * i / RATE)));
        }
        assertEquals(-40, analyzer.measure(calibration).audibleDb, 1);
        int tx = SoundModem.create(false);
        assertTrue(tx >= 0);
        try (PrintWriter csv = new PrintWriter(new File(context.getCacheDir(), "ultra-spectrum.csv"), "UTF-8")) {
            csv.println("level,format,seed,samples,below_20k_dbc,worst_window_dbc,below_8k_dbc");
            for (int level : new int[]{6, 18, 30}) for (int seed = 1; seed <= 3; seed++) {
                byte[] full = new byte[100];
                new Random(seed).nextBytes(full);
                byte[] brief = QuietChannelDeviceTest.packet(true, seed);
                for (byte[] packet : new byte[][]{brief, full}) {
                    short[] wave = SoundModem.encodeProfile(tx, packet, SoundProfile.ULTRA, level);
                    assertNotNull(wave);
                    assertEquals(0, wave[0]);
                    assertEquals(0, wave[wave.length - 1]);
                    Energy e = analyzer.measure(wave);
                    csv.printf(Locale.ROOT, "%d,%s,%d,%d,%.2f,%.2f,%.2f%n", level,
                            packet == brief ? "short" : "full", seed, wave.length, e.audibleDb, e.worstWindowDb, e.speechDb);
                    assertTrue("Total audible energy " + e, e.audibleDb < -60);
                    assertTrue("Audible transient " + e, e.worstWindowDb < -55);
                }
            }
            assertFalse(csv.checkError());
        } finally { SoundModem.destroy(tx); }
    }

    // Hann windows overlap by 50%. Zero padding includes the silence at both edges.
    static final class Analyzer {
        final double[] hann = new double[SIZE], cos = new double[HOP], sin = new double[HOP];
        final double[] re = new double[SIZE], im = new double[SIZE];
        final int[] reverse = new int[SIZE];
        Analyzer() {
            for (int i = 0; i < SIZE; i++) {
                hann[i] = .5 - .5 * Math.cos(2 * Math.PI * i / SIZE);
                reverse[i] = Integer.reverse(i) >>> (32 - Integer.numberOfTrailingZeros(SIZE));
            }
            for (int i = 0; i < HOP; i++) {
                cos[i] = Math.cos(2 * Math.PI * i / SIZE);
                sin[i] = -Math.sin(2 * Math.PI * i / SIZE);
            }
        }
        Energy measure(short[] samples) {
            return measure(samples, 20400, 21600);
        }
        Energy measure(short[] samples, double bandLowHz, double bandHighHz) {
            double audible = 0, carrier = 0, speech = 0, peakAudible = 0, peakCarrier = 0;
            for (int start = -HOP; start < samples.length; start += HOP) {
                Arrays.fill(im, 0);
                for (int i = 0; i < SIZE; i++) {
                    int at = start + i;
                    re[reverse[i]] = at < 0 || at >= samples.length ? 0 : samples[at] * hann[i];
                }
                for (int width = 2; width <= SIZE; width *= 2) {
                    int half = width / 2;
                    for (int a = 0; a < SIZE; a += width) for (int j = 0; j < half; j++) {
                        int l = a + j, r = l + half, k = j * (SIZE / width);
                        double x = re[r] * cos[k] - im[r] * sin[k];
                        double y = re[r] * sin[k] + im[r] * cos[k];
                        re[r] = re[l] - x; im[r] = im[l] - y;
                        re[l] += x; im[l] += y;
                    }
                }
                double low = 0, band = 0;
                for (int k = 1; k <= HOP; k++) {
                    double hz = k * RATE / SIZE, power = re[k] * re[k] + im[k] * im[k];
                    if (hz >= 20 && hz < 20000) low += power;
                    if (hz >= 20 && hz < 8000) speech += power;
                    if (hz >= bandLowHz && hz <= bandHighHz) band += power;
                }
                audible += low; carrier += band;
                peakAudible = Math.max(peakAudible, low);
                peakCarrier = Math.max(peakCarrier, band);
            }
            return new Energy(10 * Math.log10(audible / carrier), 10 * Math.log10(peakAudible / peakCarrier),
                    10 * Math.log10(speech / carrier), dbfs(audible, samples.length), dbfs(carrier, samples.length));
        }
        private static double dbfs(double sum, int samples) {
            // 50% overlap and mean square of the Hann window (3/8).
            return 10 * Math.log10(Math.max(sum, 1e-30) / (samples * (double) SIZE * .375 * 32768 * 32768));
        }
    }
}
