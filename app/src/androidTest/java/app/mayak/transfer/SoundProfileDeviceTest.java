package app.mayak.transfer;

import static org.junit.Assert.*;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public final class SoundProfileDeviceTest {
    @Test public void oneReceiverAcceptsLegacyAndAllProfilesWithShortReads() {
        int tx = SoundModem.create(false);
        int rx = SoundModem.create(true);
        assertTrue(tx >= 0 && rx >= 0);
        try {
            Random random = new Random(95);
            List<byte[]> packets = new ArrayList<>();
            List<short[]> signals = new ArrayList<>();
            for (SoundProfile profile : SoundProfile.values()) {
                byte[] packet = new byte[100];
                random.nextBytes(packet);
                packets.add(packet);
                short[] signal = SoundModem.encodeProfile(tx, packet, profile);
                assertNotNull(profile.name(), signal);
                signals.add(signal);
            }
            byte[] legacy = {1, 3, 2, 9};
            packets.add(legacy);
            signals.add(SoundModem.encode(tx, legacy));
            byte[] compact = Protocol.soundFrames(new Protocol.Payload(Protocol.Kind.TEXT, "",
                    "Привет".getBytes(java.nio.charset.StandardCharsets.UTF_8)), true).get(0);
            packets.add(Protocol.expandSoundPacket(compact));
            short[] shortSignal = SoundModem.encodeProfile(tx, compact, SoundProfile.QUIET);
            assertNotNull(shortSignal);
            assertQuietBand(shortSignal);
            signals.add(shortSignal);
            assertTrue(signals.get(0).length < signals.get(1).length);
            assertTrue(signals.get(1).length < signals.get(2).length);
            for (short[] signal : signals) assertTrue(signal.length < 32 * SoundModem.SAMPLE_RATE);
            assertQuietBand(signals.get(2));

            List<byte[]> decoded = new ArrayList<>();
            feed(rx, new short[611], decoded);
            for (short[] signal : signals) {
                feed(rx, signal, decoded);
                feed(rx, new short[SoundModem.SAMPLE_RATE / 2], decoded);
            }
            assertEquals(packets.size(), decoded.size());
            for (int i = 0; i < packets.size(); i++) assertArrayEquals(packets.get(i), decoded.get(i));
        } finally {
            SoundModem.destroy(rx);
            SoundModem.destroy(tx);
        }
    }

    private static void feed(int rx, short[] pcm, List<byte[]> decoded) {
        short[] read = new short[2048];
        for (int start = 0, index = 0; start < pcm.length; index++) {
            int count = Math.min(index % 2 == 0 ? 2048 : 1373, pcm.length - start);
            System.arraycopy(pcm, start, read, 0, count);
            byte[] packet = SoundModem.decode(rx, read, count);
            if (packet != null && (decoded.isEmpty() || !Arrays.equals(decoded.get(decoded.size() - 1), packet))) {
                decoded.add(packet);
            }
            start += count;
        }
    }

    private static void assertQuietBand(short[] pcm) {
        // In central 1024-sample windows every symbol should be a single tone.
        for (int start = 1024; start + 1024 < pcm.length; start += 3072 * 37) {
            double energy = 0, inBand = 0;
            for (int i = 0; i < 1024; i++) energy += (double) pcm[start + i] * pcm[start + i];
            for (int bin = 384; bin <= 399; bin++) {
                double real = 0, imag = 0;
                for (int i = 0; i < 1024; i++) {
                    double phase = 2 * Math.PI * bin * i / 1024;
                    real += pcm[start + i] * Math.cos(phase);
                    imag += pcm[start + i] * Math.sin(phase);
                }
                inBand += 2 * (real * real + imag * imag) / 1024;
            }
            assertTrue("Unexpected out-of-band energy", energy > 0 && inBand / energy > .96);
        }
    }
}
