package app.mayak.transfer;

import static org.junit.Assert.*;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Random;
import org.junit.Test;

public final class ChatTelemetryTest {
    private final ChatLink alice = new ChatLink(101, "HONOR", new Random(11));
    private final ChatLink bob = new ChatLink(102, "Samsung", new Random(37));
    private final long message = alice.newMessage();
    private final ChatSpectrum spectrum = new ChatSpectrum();

    private static Protocol.Payload text(String value) {
        return new Protocol.Payload(Protocol.Kind.TEXT, "", value.getBytes(StandardCharsets.UTF_8));
    }

    @Test public void compactAndLongMessagesPreserveSenderAndReference() {
        assertNotEquals(message, alice.newMessage());
        for (String value : new String[]{"Да", "a".repeat(Protocol.MAX_SOUND)}) {
            for (byte[] p : Protocol.soundFrames(text(value), true, message)) {
                assertEquals(message, ByteBuffer.wrap(Protocol.expandSoundPacket(p)).getLong(4));
            }
        }
        assertEquals(alice.self, ChatLink.author(message));
    }

    @Test public void eachControlRoundTripsAndNeverBecomesAChatMessage() {
        for (int stage : new int[]{ChatLink.HELLO, ChatLink.DELIVERED, ChatLink.SEEN}) {
            var control = new ChatLink.Control(stage, bob.self, stage == ChatLink.HELLO ? 0 : message, "Samsung");
            assertEquals(control, ChatLink.parse(control.bytes()));
            assertNull(new Protocol.SoundInbox().accept(control.bytes(), 0));
            for (int bit = 0; bit < Protocol.SHORT_PACKET * 8; bit++) {
                byte[] corrupted = control.bytes();
                corrupted[bit / 8] ^= (byte)(1 << (bit % 8));
                assertNull(ChatLink.parse(corrupted));
            }
        }
    }

    @Test public void invalidReferencesStagesAndLegacyDataAreRejected() {
        assertNull(ChatLink.parse(new ChatLink.Control(0, bob.self, message, "").bytes()));
        assertNull(ChatLink.parse(new ChatLink.Control(ChatLink.HELLO, bob.self, message, "").bytes()));
        assertNull(ChatLink.parse(new ChatLink.Control(ChatLink.SEEN, bob.self, 42, "").bytes()));
        assertNull(ChatLink.parse(Protocol.soundFrames(text("old"), true).get(0)));
        bob.opened(0);
        bob.receipt(bob.newMessage(), ChatLink.SEEN, 0);
        assertNull(bob.next(3000));
    }

    @Test public void receiptsPrecedePresenceAndNeverDowngradeAfterViewing() {
        bob.opened(0);
        bob.receipt(message, ChatLink.DELIVERED, 0);
        assertEquals(ChatLink.DELIVERED, ((ChatLink.Control) bob.next(3000)).stage());
        bob.receipt(message, ChatLink.SEEN, 3000);
        bob.receipt(message, ChatLink.DELIVERED, 3001);
        assertEquals(ChatLink.SEEN, ((ChatLink.Control) bob.next(17000)).stage());
        bob.carrier(17000);
        assertNull(bob.next(18000));
        assertEquals(message, ((ChatLink.Control) bob.next(18200)).reference());
    }

    @Test public void interruptedReceiptRetriesAndSuccessfulRepeatsAreBounded() {
        bob.opened(0);
        bob.receipt(message, ChatLink.SEEN, 0);
        bob.finished(bob.next(2100), false, 2200);
        for (int i = 1; i <= 3; i++) {
            long now = 20_000L * i;
            var receipt = (ChatLink.Control) bob.next(now);
            assertEquals(ChatLink.SEEN, receipt.stage());
            bob.finished(receipt, true, now);
        }
        assertNull(bob.next(80000));
        assertEquals(ChatLink.HELLO, ((ChatLink.Control) bob.next(110000)).stage());
        assertEquals(ChatLink.HELLO, ((ChatLink.Control) bob.next(200000)).stage());
    }

    @Test public void stationaryToneDoesNotSuppressReceiptButHoppingDoes() {
        bob.opened(0);
        bob.receipt(message, ChatLink.DELIVERED, 0);
        for (long at = 0; at <= 3000; at += 80) bob.carrier(450, at);
        assertEquals(ChatLink.DELIVERED, ((ChatLink.Control) bob.next(3000)).stage());
        for (int at = 3000; at < 5000; at += 80) bob.carrier(472 + (at / 80) % 8 * 2, at);
        assertNull(bob.next(5000));
        assertEquals(ChatLink.DELIVERED, ((ChatLink.Control) bob.next(6400)).stage());
    }

    private ChatSpectrum.Frame tone(double frequency, double amplitude) {
        short[] pcm = new short[ChatSpectrum.N];
        for (int i = 0; i < pcm.length; i++) {
            pcm[i] = (short)Math.round(amplitude * 32767 * Math.sin(2 * Math.PI * frequency * i / 48000));
        }
        return spectrum.measure(pcm, 0, pcm.length);
    }

    @Test public void ultrasoundPeakMatchesFrequencyAndCalibratedLevel() {
        var f = tone(22500, .25);
        assertEquals(480, f.upperPeak());
        assertEquals(480, f.widePeak());
        assertEquals(-12.04, f.db()[480], .08);
        assertTrue(f.busy());
    }

    @Test public void silenceAndOutOfBandTonesDoNotBlockIdleExchange() {
        var quiet = tone(0, 0);
        assertEquals(-1, quiet.upperPeak());
        assertEquals(-1, quiet.widePeak());
        assertFalse(quiet.busy());
        assertFalse(tone(23156.25, .5).busy());
        var audible = tone(1000, .5);
        assertEquals(1000, audible.widePeak() * ChatSpectrum.HZ, ChatSpectrum.HZ);
        assertEquals(-1, audible.upperPeak());
    }

    @Test public void higherBandCarrierIsDetectedUnderALouderLowerBandTone() {
        short[] pcm = new short[ChatSpectrum.N];
        for (int i = 0; i < pcm.length; i++) {
            double phase = 2 * Math.PI * i / ChatSpectrum.N;
            pcm[i] = (short)Math.round(8000 * Math.sin(450 * phase) + 400 * Math.sin(480 * phase));
        }
        var frame = spectrum.measure(pcm, 0, pcm.length);
        assertEquals(450, frame.upperPeak());
        assertEquals(480, frame.carrierBin());
    }

    @Test public void undecodableInterferenceCannotSuppressServiceIndefinitely() {
        bob.opened(0);
        bob.receipt(message, ChatLink.DELIVERED, 0);
        for (int at = 0; at <= 22000; at += 80) bob.carrier((at / 80) % 2 == 0 ? 474 : 486, at);
        assertNull(bob.next(22000));
        for (int at = 22080; at <= 26000; at += 80) bob.carrier((at / 80) % 2 == 0 ? 474 : 486, at);
        assertEquals(ChatLink.DELIVERED, ((ChatLink.Control) bob.next(26000)).stage());
        bob.carrier(26000);
        assertNull(bob.next(26200));
    }

    @Test public void progressIncludesSilentGapsBetweenCopiesAndPackets() {
        var settings = new SoundTuning(18, 500, 2, 250);
        List<byte[]> packets = List.of(new byte[36], new byte[64]);
        var timeline = new ChatPlayback(packets, SoundProfile.ROBUST, settings);
        long first = SoundProfile.ROBUST.packetSamples(packets.get(0));
        long gap = settings.gapSamples();
        assertEquals(0, timeline.at(-1).percent());
        assertTrue(timeline.at(first).gap());
        var repeat = timeline.at(first + gap);
        assertFalse(repeat.gap());
        assertEquals(2, repeat.copy());
        assertEquals(2, timeline.at(2 * first + gap).packet());
        assertTrue(timeline.at(2 * first + gap).gap());
        assertEquals(1, timeline.at(timeline.total - 1).secondsLeft());
        assertEquals(100, timeline.at(timeline.total + 1).percent());
        assertEquals(0, timeline.at(timeline.total).secondsLeft());
    }
}
