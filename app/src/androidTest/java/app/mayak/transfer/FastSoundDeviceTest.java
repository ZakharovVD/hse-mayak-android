package app.mayak.transfer;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

@RunWith(AndroidJUnit4.class)
public final class FastSoundDeviceTest {
    @Test public void receiverDecodesOrdinaryAndFastestFramesInOneStream() {
        var random = new Random(9084);
        var packets = new ArrayList<byte[]>();
        var waves = new ArrayList<short[]>();
        int tx = SoundModem.create(false);
        int rx = SoundModem.create(true);
        try {
            assertTrue(tx >= 0 && rx >= 0);
            for (int size : new int[]{1, 21, 55, 80, 100}) {
                byte[] packet = new byte[size];
                random.nextBytes(packet);
                short[] ordinary = SoundModem.encode(tx, packet);
                short[] fastest = SoundModem.encodeFastest(tx, packet);
                assertNotNull(ordinary);
                assertNotNull(fastest);
                assertTrue("Expected shorter audio for " + size + " bytes", fastest.length < ordinary.length);
                packets.add(packet);
                waves.add(ordinary);
                packets.add(packet);
                waves.add(fastest);
            }
            byte[] recovery = new byte[102];
            random.nextBytes(recovery);
            assertNull(SoundModem.encode(tx, recovery));
            short[] fastestRecovery = SoundModem.encodeFastest(tx, recovery);
            assertNotNull(fastestRecovery);
            assertNull(SoundModem.encodeFastest(tx, new byte[103]));
            packets.add(recovery);
            waves.add(fastestRecovery);

            short[] stream = concatenateWithSilence(waves);
            short[] block = new short[2048];
            int received = 0;
            for (int start = 0, reads = 0; start < stream.length; reads++) {
                int count = Math.min(reads % 2 == 0 ? block.length : 1373, stream.length - start);
                System.arraycopy(stream, start, block, 0, count);
                byte[] decoded = SoundModem.decode(rx, block, count);
                if (decoded != null) {
                    assertTrue("Unexpected extra decoded packet", received < packets.size());
                    assertArrayEquals("Decoded packet " + received, packets.get(received), decoded);
                    received++;
                }
                start += count;
            }
            assertEquals(packets.size(), received);
        } finally {
            SoundModem.destroy(tx);
            SoundModem.destroy(rx);
        }
    }

    private static short[] concatenateWithSilence(List<short[]> waves) {
        int gap = SoundModem.SAMPLE_RATE / 2;
        int length = (waves.size() + 1) * gap;
        for (short[] wave : waves) length += wave.length;
        short[] stream = new short[length];
        int start = gap;
        for (short[] wave : waves) {
            System.arraycopy(wave, 0, stream, start, wave.length);
            start += wave.length + gap;
        }
        return stream;
    }
}
