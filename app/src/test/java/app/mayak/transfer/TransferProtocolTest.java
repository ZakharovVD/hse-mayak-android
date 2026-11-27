package app.mayak.transfer;

import static org.junit.Assert.*;

import org.junit.Test;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

public final class TransferProtocolTest {
    @Test public void maximumFileAssemblesInAnyOrderWithDuplicateFrames() {
        byte[] bytes = new byte[Protocol.MAX_FILE];
        new Random(4).nextBytes(bytes);
        Protocol.Payload source = new Protocol.Payload(Protocol.Kind.FILE, "маршрут.txt", bytes);
        List<byte[]> frames = Protocol.frames(source, Protocol.QR_CHUNK);
        Collections.shuffle(frames, new Random(2));
        Protocol.Assembly receiver = new Protocol.Assembly(Protocol.QR_CHUNK, Protocol.MAX_FILE);
        Protocol.Payload actual = null;
        for (byte[] frame : frames) {
            actual = receiver.accept(Protocol.readQr(Protocol.qrText(frame)));
            assertNull(receiver.accept(frame));
        }
        assertNotNull(actual);
        assertEquals(source.name, actual.name);
        assertArrayEquals(bytes, actual.bytes);
        assertEquals(frames.size(), receiver.received());
    }

    @Test public void disallowsCorruptAndForeignFragmentsButAcceptsValidRetry() {
        Protocol.Payload source = new Protocol.Payload(Protocol.Kind.FILE, "../данные.bin", new byte[768]);
        List<byte[]> frames = Protocol.frames(source, Protocol.QR_CHUNK);
        List<byte[]> other = Protocol.frames(source, Protocol.QR_CHUNK);
        Protocol.Assembly receiver = new Protocol.Assembly(Protocol.QR_CHUNK, Protocol.MAX_FILE);
        byte[] corrupt = frames.get(0).clone();
        corrupt[19] ^= 42;
        assertNull(receiver.accept(corrupt));
        assertEquals(0, receiver.received());
        assertNull(receiver.accept(frames.get(0)));
        assertNull(receiver.accept(other.get(1)));
        assertEquals(1, receiver.received());
        Protocol.Payload decoded = receiver.accept(frames.get(1));
        assertNotNull(decoded);
        assertEquals("_данные.bin", decoded.name);
        assertArrayEquals(source.bytes, decoded.bytes);
    }

    @Test public void audioPreservesUnicodeAndEmbeddedZeroes() {
        byte[] text = "Встречаемся у входа в 19:30. 🔦\u0000Проверка".getBytes(StandardCharsets.UTF_8);
        Protocol.Payload source = new Protocol.Payload(Protocol.Kind.TEXT, "ignored", text);
        Protocol.Payload actual = null;
        Protocol.Assembly receiver = new Protocol.Assembly(Protocol.AUDIO_CHUNK, Protocol.MAX_SOUND);
        for (byte[] frame : Protocol.frames(source, Protocol.AUDIO_CHUNK)) actual = receiver.accept(frame);
        assertNotNull(actual);
        assertArrayEquals(source.bytes, actual.bytes);
        assertEquals(source.preview(), actual.preview());
    }

    @Test public void keepsTransportLimitsAndRejectsEmptyData() {
        assertThrows(IllegalArgumentException.class, () -> new Protocol.Payload(Protocol.Kind.FILE, "empty", new byte[0]));
        Protocol.Payload large = new Protocol.Payload(Protocol.Kind.FILE, "large", new byte[257]);
        assertTrue(Channel.QR.supports(large));
        assertFalse(Channel.SOUND.supports(large));
        assertFalse(Channel.FLASH.supports(large));
        assertThrows(IllegalArgumentException.class, () -> Protocol.frames(large, Protocol.AUDIO_CHUNK));
        assertNull(Protocol.readQr("https://example.org/"));
    }

    @Test public void flashReadsEveryByteInJitteredCameraSamples() {
        for (int code = 0; code < 256; code++) {
            assertEquals(code, simulate(FlashCodec.word(code), code).intValue());
        }
    }

    @Test public void flashRejectsDamagedChecksum() {
        assertNull(simulate(FlashCodec.word(0xa5) ^ 1, 47));
    }

    private Integer simulate(int word, int seed) {
        List<int[]> pulses = new ArrayList<>();
        int time = 360;
        pulses.add(new int[]{time, time + FlashCodec.LEAD_ON_MS});
        time += FlashCodec.LEAD_ON_MS + FlashCodec.GAP_MS;
        for (int i = 0; i < FlashCodec.WORD_BITS; i++) {
            int duration = FlashCodec.duration(word, i);
            pulses.add(new int[]{time, time + duration});
            time += duration + FlashCodec.GAP_MS;
        }
        FlashCodec.Decoder rx = new FlashCodec.Decoder();
        Random random = new Random(seed);
        for (int t = 0; t <= time; t += 28 + random.nextInt(10)) {
            boolean high = false;
            for (int[] p : pulses) if (t >= p[0] && t < p[1]) high = true;
            double level = (high ? 115 : 34) + 0.0005 * t + random.nextInt(7) - 3;
            Integer actual = rx.accept(t, level);
            if (actual != null) return actual;
        }
        return null;
    }

    @Test public void derivesRatesAndMediansFromSourceValues() {
        assertEquals(12400, Measures.median(new long[]{13200, 11600, 8700, 17100}), 0);
        assertEquals("1,25 КиБ/с", Measures.rate(4096, 3200));
        assertEquals("8,0 Б/с", Measures.rate(46, 5750));
        assertEquals("0,50 бит/с", Measures.rate(1, 16000));
    }
}
