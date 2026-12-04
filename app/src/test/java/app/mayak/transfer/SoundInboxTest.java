package app.mayak.transfer;

import static org.junit.Assert.*;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.zip.CRC32;
import org.junit.Test;

public final class SoundInboxTest {
    @Test public void acceptsInterleavedTransfersAndSuppressesRepeats() {
        Protocol.SoundInbox inbox = new Protocol.SoundInbox();
        List<byte[]> a = frames("а".repeat(60));
        List<byte[]> b = frames("б".repeat(60));
        assertNull(inbox.accept(a.get(1), 1));
        assertNull(inbox.accept(b.get(0), 2));
        assertNull(inbox.accept(a.get(0), 3));
        assertEquals("а".repeat(60), inbox.accept(a.get(2), 4).preview());
        assertNull(inbox.accept(b.get(2), 5));
        assertEquals("б".repeat(60), inbox.accept(b.get(1), 6).preview());
        for (byte[] packet : a) assertNull(inbox.accept(packet, 25_000));
        assertEquals("дальше", inbox.accept(frames("дальше").get(0), 28_000).preview());
    }

    @Test public void invalidFilesDoNotEndChatAndCorrectRepeatRecovers() {
        Protocol.SoundInbox inbox = new Protocol.SoundInbox();
        List<byte[]> valid = frames("повтор");
        byte[] damaged = valid.get(0).clone();
        damaged[20] ^= 0x40;
        assertNull(inbox.accept(damaged, 0));
        int end = damaged.length - 4;
        CRC32 crc = new CRC32();
        crc.update(damaged, 0, end);
        ByteBuffer.wrap(damaged).putInt(end, (int) crc.getValue());
        assertNull(inbox.accept(damaged, 1));
        assertEquals("повтор", inbox.accept(valid.get(0), 2).preview());
    }

    @Test public void incompleteTransfersExpire() {
        Protocol.SoundInbox inbox = new Protocol.SoundInbox();
        List<byte[]> packets = frames("я".repeat(30));
        assertNull(inbox.accept(packets.get(0), 0));
        assertNull(inbox.accept(packets.get(1), 120_000));
        assertEquals("я".repeat(30), inbox.accept(packets.get(0), 120_100).preview());
    }

    private static List<byte[]> frames(String text) {
        return Protocol.frames(new Protocol.Payload(Protocol.Kind.TEXT, "Сообщение",
                text.getBytes(java.nio.charset.StandardCharsets.UTF_8)), Protocol.AUDIO_CHUNK);
    }
}
