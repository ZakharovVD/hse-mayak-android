package app.mayak.transfer;

import static org.junit.Assert.*;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public final class SoundResyncDeviceTest {
    private static final short[] GAP = new short[SoundModem.SAMPLE_RATE / 2];

    private static final class Receiver implements AutoCloseable {
        long lastDelivery, lastRepeat;
        int repeats;
        final Protocol.SoundInbox inbox = new Protocol.SoundInbox((session, repeat) -> {
            if (repeat) { repeats++; lastRepeat = session; }
            else lastDelivery = session;
        });
        final List<Protocol.Payload> delivered = new ArrayList<>();
        final Random random;
        final short[] buffer = new short[2304];
        int handle = -1;
        long samples;
        Receiver(int seed) { random = new Random(seed); reopen(); }
        void reopen() {
            close();
            handle = SoundModem.create(true);
            assertTrue(handle >= 0);
        }
        void read(short[] wave, int offset, int length) {
            int end = offset + length;
            while (offset < end) {
                int n = Math.min(end - offset, 1 + random.nextInt(buffer.length));
                System.arraycopy(wave, offset, buffer, 0, n);
                samples += n;
                byte[] frame = SoundModem.decode(handle, buffer, n);
                Protocol.Payload message = inbox.accept(frame, samples * 1000 / SoundModem.SAMPLE_RATE);
                if (message != null) delivered.add(message);
                offset += n;
            }
        }
        void feed(short[] wave) { read(wave, 0, wave.length); }
        public void close() {
            if (handle >= 0) { SoundModem.destroy(handle); handle = -1; }
        }
    }

    private static Protocol.Payload text(String value) {
        return new Protocol.Payload(Protocol.Kind.TEXT, "", value.getBytes(StandardCharsets.UTF_8));
    }

    @Test public void cutOffWaveThenNewSessionRecoversThroughIrregularAudioReads() {
        int tx = SoundModem.create(false);
        assertTrue(tx >= 0);
        try {
            for (int seed = 1; seed <= 8; seed++) {
                for (SoundProfile profile : new SoundProfile[]{SoundProfile.QUIET, SoundProfile.FAST}) {
                    try (Receiver rx = new Receiver(seed)) {
                        boolean compact = profile == SoundProfile.QUIET;
                        short[] partial = SoundModem.encodeProfile(tx, Protocol.soundFrames(text("обрыв"), compact).get(0), profile);
                        rx.read(partial, 0, partial.length * (15 + seed * 6) / 100);
                        rx.feed(GAP);
                        String expected = "OK-" + seed;
                        short[] good = SoundModem.encodeProfile(tx, Protocol.soundFrames(text(expected), compact).get(0), profile);
                        rx.feed(good);
                        rx.feed(GAP);
                        rx.feed(good);
                        rx.feed(GAP);
                        assertEquals(profile + " seed " + seed, 1, rx.delivered.size());
                        assertEquals(expected, rx.delivered.get(0).preview());
                    }
                }
            }
        } finally { SoundModem.destroy(tx); }
    }

    @Test public void duplicatesAndPendingFileSurviveReopeningTheDecoder() {
        int tx = SoundModem.create(false);
        assertTrue(tx >= 0);
        try (Receiver rx = new Receiver(19)) {
            byte[] content = new byte[256];
            new Random(72).nextBytes(content);
            List<byte[]> frames = Protocol.soundFrames(new Protocol.Payload(Protocol.Kind.FILE, "data.bin", content), true);
            short[] first = SoundModem.encodeProfile(tx, frames.get(0), SoundProfile.FAST);
            rx.feed(first);
            rx.feed(GAP);
            short[] compact = SoundModem.encodeProfile(tx, Protocol.soundFrames(text("Привет"), true).get(0), SoundProfile.QUIET);
            rx.feed(compact);
            rx.feed(GAP);
            assertEquals(1, rx.delivered.size());
            long session = rx.lastDelivery;
            int repeatsBeforeReopen = rx.repeats;
            rx.reopen();
            rx.feed(compact);
            rx.feed(GAP);
            assertTrue(rx.repeats > repeatsBeforeReopen);
            assertEquals(session, rx.lastRepeat);
            rx.feed(first);
            rx.feed(GAP);
            for (int i = frames.size() - 1; i > 0; i--) {
                rx.feed(SoundModem.encodeProfile(tx, frames.get(i), SoundProfile.FAST));
                rx.feed(GAP);
            }
            assertEquals(2, rx.delivered.size());
            assertEquals("Привет", rx.delivered.get(0).preview());
            assertArrayEquals(content, rx.delivered.get(1).bytes);
        } finally { SoundModem.destroy(tx); }
    }

    @Test public void missingMiddleOfQuietFrameDoesNotDeliverUntilCleanCopy() {
        int tx = SoundModem.create(false);
        assertTrue(tx >= 0);
        try (Receiver rx = new Receiver(33)) {
            short[] wave = SoundModem.encodeProfile(tx, Protocol.soundFrames(text("тест"), true).get(0), SoundProfile.QUIET);
            short[] damaged = wave.clone();
            Arrays.fill(damaged, wave.length / 4, wave.length * 3 / 4, (short) 0);
            rx.feed(damaged);
            rx.feed(GAP);
            assertTrue(rx.delivered.isEmpty());
            rx.feed(wave);
            rx.feed(GAP);
            assertEquals(1, rx.delivered.size());
            assertEquals("тест", rx.delivered.get(0).preview());
        } finally { SoundModem.destroy(tx); }
    }
}
