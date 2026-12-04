package app.mayak.transfer;

import static org.junit.Assert.*;
import java.nio.charset.StandardCharsets;
import org.junit.Test;

public final class ShortSoundPacketTest {
    private static Protocol.Payload text(String value) {
        return new Protocol.Payload(Protocol.Kind.TEXT, "", value.getBytes(StandardCharsets.UTF_8));
    }

    @Test public void shortUtf8AndDuplicateUseTheOrdinaryInbox() {
        for (String value : new String[]{"A", "Привет", "🙂🙂🙂🙂", "1234567890123456"}) {
            byte[] packet = Protocol.soundFrames(text(value), true).get(0);
            assertTrue(Protocol.isShortSoundPacket(packet));
            byte[] frame = Protocol.expandSoundPacket(packet);
            Protocol.SoundInbox inbox = new Protocol.SoundInbox();
            assertEquals(value, inbox.accept(frame, 1).preview());
            assertNull(inbox.accept(Protocol.expandSoundPacket(packet), 2));
            byte[] second = Protocol.soundFrames(text(value), true).get(0);
            assertEquals(value, inbox.accept(Protocol.expandSoundPacket(second), 3).preview());
        }
    }

    @Test public void bitErrorsCannotCreateAcceptedShortMessages() {
        byte[] packet = Protocol.soundFrames(text("Да"), true).get(0);
        for (int bit = 0; bit < 8 * packet.length; bit++) {
            byte[] damaged = packet.clone();
            damaged[bit / 8] ^= (byte)(1 << (bit % 8));
            assertNull(new Protocol.SoundInbox().accept(Protocol.expandSoundPacket(damaged), 0));
        }
    }

    @Test public void longerTextFilesCodesAndOldSettingsUseCompatibleFormat() {
        assertFalse(Protocol.isShortSoundPacket(Protocol.soundFrames(text("Привет"), false).get(0)));
        for (Protocol.Payload payload : new Protocol.Payload[]{text("🙂🙂🙂🙂!"),
                new Protocol.Payload(Protocol.Kind.FILE, "x", new byte[]{1}),
                new Protocol.Payload(Protocol.Kind.CODE, "", new byte[]{42})}) {
            Protocol.SoundInbox inbox = new Protocol.SoundInbox();
            Protocol.Payload decoded = null;
            for (byte[] frame : Protocol.soundFrames(payload, true)) {
                assertFalse(Protocol.isShortSoundPacket(frame));
                assertSame(frame, Protocol.expandSoundPacket(frame));
                decoded = inbox.accept(frame, 0);
            }
            assertNotNull(decoded);
            assertEquals(payload.kind, decoded.kind);
            assertArrayEquals(payload.bytes, decoded.bytes);
        }
    }
}
