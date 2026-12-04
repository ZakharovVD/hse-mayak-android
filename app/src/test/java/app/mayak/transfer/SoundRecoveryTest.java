package app.mayak.transfer;

import static org.junit.Assert.*;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.Test;

public final class SoundRecoveryTest {
    private static List<byte[]> file(int id, int size, Random random) {
        byte[] data = new byte[size];
        random.nextBytes(data);
        return Protocol.frames(new Protocol.Payload(Protocol.Kind.FILE, "file-" + id, data), Protocol.AUDIO_CHUNK);
    }

    @Test public void interleavedCorruptDuplicatedAndReorderedFramesDeliverExactlyOnce() {
        for (int seed = 0; seed < 96; seed++) {
            Random random = new Random(seed);
            Protocol.SoundInbox inbox = new Protocol.SoundInbox();
            List<byte[]> stream = new ArrayList<>();
            List<List<byte[]>> messages = new ArrayList<>();
            for (int id = 0; id < 4; id++) {
                List<byte[]> frames = file(id, 1 + random.nextInt(256), random);
                messages.add(frames);
                for (byte[] frame : frames) {
                    byte[] damaged = frame.clone();
                    damaged[random.nextInt(damaged.length)] ^= 1;
                    Collections.addAll(stream, damaged, frame, frame);
                }
            }
            Collections.shuffle(stream, random);
            Set<String> delivered = new HashSet<>();
            int now = 0;
            for (byte[] packet : stream) {
                Protocol.Payload result = inbox.accept(packet, ++now);
                if (result == null) continue;
                assertTrue("Duplicate, seed " + seed, delivered.add(result.name));
                int id = Integer.parseInt(result.name.substring(5));
                Protocol.Assembly reference = new Protocol.Assembly(Protocol.AUDIO_CHUNK, Protocol.MAX_SOUND);
                Protocol.Payload expected = null;
                for (byte[] frame : messages.get(id)) expected = reference.accept(frame);
                assertArrayEquals(expected.bytes, result.bytes);
            }
            assertEquals("Missing delivery, seed " + seed, 4, delivered.size());
        }
    }

    @Test public void stalePartialDoesNotLockTheSingleTransferScreenOrReportFalseProgress() {
        Random random = new Random(123);
        Protocol.SoundInbox inbox = new Protocol.SoundInbox();
        List<byte[]> broken = file(1, 255, random);
        List<byte[]> next = file(2, 256, random);
        List<Integer> progress = new ArrayList<>();
        assertNull(inbox.accept(broken.get(0), 0, (n, total) -> progress.add(n)));
        byte[] bad = next.get(0).clone();
        bad[18] ^= 1;
        assertNull(inbox.accept(bad, 1, (n, total) -> fail("Bad CRC advanced progress")));
        assertNull(inbox.accept(broken.get(0), 2, (n, total) -> fail("Repeat advanced progress")));
        Protocol.Payload result = null;
        for (int i = next.size() - 1; i >= 0; i--) {
            result = inbox.accept(next.get(i), 4 + next.size() - i, (n, total) -> {
                assertEquals(next.size(), total.intValue());
                progress.add(n);
            });
        }
        assertNotNull(result);
        assertEquals("file-2", result.name);
        assertEquals(1 + next.size(), progress.size());
        for (int i = 0; i < next.size(); i++) assertEquals(i + 1, progress.get(i + 1).intValue());
    }

    @Test public void pendingCapacityEvictionAndExactExpiryAllowFreshTransfers() {
        Random random = new Random(20);
        Protocol.SoundInbox inbox = new Protocol.SoundInbox();
        List<List<byte[]>> pending = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            List<byte[]> frames = file(i, 100, random);
            pending.add(frames);
            assertNull(inbox.accept(frames.get(0), i));
        }
        List<byte[]> oldest = pending.get(0);
        assertNull(inbox.accept(oldest.get(1), 10));
        assertEquals("file-0", inbox.accept(oldest.get(0), 11).name);
        assertNull(inbox.accept(oldest.get(0), 240_010));
        assertNull(inbox.accept(oldest.get(1), 240_011));
        assertEquals("file-0", inbox.accept(oldest.get(0), 240_012).name);
    }

    @Test public void duplicatesCannotKeepIncompleteTransfersAliveButNewFragmentsCan() {
        List<byte[]> frames = file(7, 200, new Random(3));
        assertEquals(4, frames.size());
        Protocol.SoundInbox inbox = new Protocol.SoundInbox();
        assertNull(inbox.accept(frames.get(0), 0));
        assertNull(inbox.accept(frames.get(0), 119_999));
        assertNull(inbox.accept(frames.get(1), 120_000));
        assertNull(inbox.accept(frames.get(2), 239_999));
        assertNull(inbox.accept(frames.get(3), 359_998));
        assertEquals("file-7", inbox.accept(frames.get(0), 479_997).name);
    }

    @Test public void repeatOfOldFrameCannotEvictAnotherTransferThatIsMakingProgress() {
        Random random = new Random(41);
        Protocol.SoundInbox inbox = new Protocol.SoundInbox();
        List<List<byte[]>> messages = new ArrayList<>();
        for (int i = 0; i < 9; i++) messages.add(file(i, 100, random));
        for (int i = 0; i < 8; i++) assertNull(inbox.accept(messages.get(i).get(0), i));
        assertNull(inbox.accept(messages.get(0).get(0), 8));
        assertNull(inbox.accept(messages.get(8).get(0), 9));
        Protocol.Payload received = inbox.accept(messages.get(1).get(1), 10);
        assertNotNull("An old duplicate displaced the more recent partial file", received);
        assertEquals("file-1", received.name);
    }

    @Test public void aCompleteSingleFrameDoesNotTakeAPendingSlot() {
        Random random = new Random(23);
        Protocol.SoundInbox inbox = new Protocol.SoundInbox();
        List<List<byte[]>> partials = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            partials.add(file(i, 100, random));
            assertNull(inbox.accept(partials.get(i).get(0), i));
        }
        assertEquals("file-9", inbox.accept(file(9, 1, random).get(0), 8).name);
        for (int i = 0; i < 8; i++) assertEquals("file-" + i, inbox.accept(partials.get(i).get(1), 9 + i).name);
    }
}
