package app.mayak.transfer;

import static org.junit.Assert.*;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Random;
import org.junit.Test;

public final class UpperBandDeviceTest {
    @Test public void serviceFramesSurviveTheRealCodecInBothUltrasonicBands() {
        int tx = SoundModem.create(false), rx = SoundModem.create(true);
        assertTrue(tx >= 0 && rx >= 0);
        try {
            ChatSpectrum analyzer = new ChatSpectrum();
            ChatLink listener = new ChatLink(0x14, "Receiver", new Random(4));
            long samplesProcessed = 0;
            for (boolean upper : new boolean[]{false, true}) {
                for (int stage : new int[]{ChatLink.HELLO, ChatLink.DELIVERED, ChatLink.SEEN,
                        ChatLink.CHECK, ChatLink.MISSING}) {
                    long reference = switch (stage) {
                        case ChatLink.HELLO -> 0;
                        case ChatLink.CHECK -> 0x6d00001500000123L;
                        default -> 0x6d00001400000123L;
                    };
                    var expected = new ChatLink.Control(stage, 0x6d000015, reference, "Mayak-15");
                    short[] pcm = SoundModem.encodeProfile(tx, expected.bytes(), SoundProfile.ULTRA, 18, upper);
                    assertNotNull(pcm);
                    assertEquals(270 * 1024, pcm.length);
                    int firstBin = upper ? 472 : 440;
                    for (int start = 1024; start + 1024 < pcm.length; start += 19 * 3072) {
                        var frame = analyzer.measure(pcm, start, 1024);
                        assertTrue(frame.busy());
                        assertTrue(frame.upperPeak() >= firstBin && frame.upperPeak() < firstBin + 16);
                    }
                    int received = 0;
                    short[] block = new short[2048];
                    for (int pos = 0; pos < pcm.length + 24000; pos += block.length) {
                        java.util.Arrays.fill(block, (short)0);
                        if (pos < pcm.length) System.arraycopy(pcm, pos, block, 0, Math.min(block.length, pcm.length - pos));
                        byte[] packet = SoundModem.decode(rx, block, block.length);
                        samplesProcessed += block.length;
                        if (packet != null) {
                            var decoded = ChatLink.parse(packet);
                            assertEquals(expected, decoded);
                            if (listener.heard(decoded, samplesProcessed * 1000 / SoundModem.SAMPLE_RATE)) received++;
                        }
                    }
                    assertEquals(1, received);
                }
            }
        } finally { SoundModem.destroy(tx); SoundModem.destroy(rx); }
    }
    @Test public void highBandHoldsItsFrequencyForBothPacketSizesAndEveryLevel() {
        int tx = SoundModem.create(false);
        assertTrue(tx >= 0);
        var fft = new UltrasonicSpectrumTest.Analyzer();
        double worstLeak = -300;
        try {
            for (boolean compact : new boolean[]{true, false}) {
                byte[] packet = QuietChannelDeviceTest.packet(compact, 19);
                for (int level : new int[]{6, 18, 30}) {
                    short[] wave = SoundModem.encodeProfile(tx, packet, SoundProfile.ULTRA, level, true);
                    assertEquals(SoundProfile.ULTRA.packetSamples(packet), wave.length);
                    assertEquals(0, wave[0]);
                    assertEquals(0, wave[wave.length - 1]);
                    assertCarrierGrid(wave);
                    var high = fft.measure(wave, 21900, 23100);
                    var basic = fft.measure(wave);
                    assertTrue("Upper band should dominate the basic band", high.carrierDbfs() - basic.carrierDbfs() > 50);
                    assertTrue("Leak below 20 kHz: " + high.audibleDb(), high.audibleDb() < -65);
                    assertTrue("Transient below 20 kHz: " + high.worstWindowDb(), high.worstWindowDb() < -55);
                    worstLeak = Math.max(worstLeak, high.audibleDb());
                }
            }
            System.out.printf(Locale.ROOT, "Upper band, 6 waveforms: worst audible energy %.2f dBc%n", worstLeak);
        } finally { SoundModem.destroy(tx); }
    }

    @Test public void sameReceiverAcceptsAlternatingBandsThroughEchoAndNoise() {
        int tx = SoundModem.create(false);
        int rx = SoundModem.create(true);
        assertTrue(tx >= 0 && rx >= 0);
        try {
            var inbox = new Protocol.SoundInbox();
            long elapsedSamples = 0;
            for (int trial = 0; trial < 24; trial++) {
                boolean high = trial % 2 == 0, compact = (trial / 2) % 2 == 0;
                String expected = "e" + trial;
                var payload = new Protocol.Payload(Protocol.Kind.TEXT, "", expected.getBytes(StandardCharsets.UTF_8));
                byte[] packet = Protocol.soundFrames(payload, compact).get(0);
                short[] wave = SoundModem.encodeProfile(tx, packet, SoundProfile.ULTRA, 18, high);
                short[] input = new short[1531];
                Random noise = new Random(trial + 700);
                int lead = 137 + 179 * trial, tail = 24000, deliveries = 0;
                int total = lead + wave.length + tail;
                for (int pos = 0; pos < total; pos += input.length) {
                    int count = Math.min(total - pos, input.length);
                    for (int i = 0; i < count; i++) {
                        int t = pos + i - lead;
                        double received = at(wave, t) + .6 * at(wave, t - 211) + .24 * at(wave, t - 547)
                                + 5000 * noise.nextGaussian();
                        input[i] = (short) Math.round(Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, received)));
                    }
                    byte[] frame = SoundModem.decode(rx, input, count);
                    elapsedSamples += count;
                    var message = inbox.accept(frame, elapsedSamples * 1000 / SoundModem.SAMPLE_RATE);
                    if (message != null) {
                        assertArrayEquals(payload.bytes, message.bytes);
                        deliveries++;
                    }
                }
                assertEquals("trial " + trial + " high=" + high + " compact=" + compact, 1, deliveries);
            }
        } finally { SoundModem.destroy(tx); SoundModem.destroy(rx); }
    }

    private static int at(short[] wave, int index) {
        return index < 0 || index >= wave.length ? 0 : wave[index];
    }

    private static void assertCarrierGrid(short[] wave) {
        // A centre FFT window contains one stationary tone. Parseval's identity
        // lets us verify that the 16 specified bins account for its energy.
        for (int start = 1024; start + 1024 < wave.length; start += 3072 * 13) {
            double total = 0, inBand = 0;
            for (int i = 0; i < 1024; i++) total += (double) wave[start + i] * wave[start + i];
            for (int bin = 472; bin <= 487; bin++) {
                double real = 0, imag = 0;
                for (int i = 0; i < 1024; i++) {
                    double phase = 2 * Math.PI * bin * i / 1024;
                    real += wave[start + i] * Math.cos(phase);
                    imag += wave[start + i] * Math.sin(phase);
                }
                inBand += 2 * (real * real + imag * imag) / 1024;
            }
            assertTrue("Carrier off the upper frequency grid", inBand > .999 * total);
        }
    }
}
