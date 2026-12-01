package app.mayak.transfer;

import static app.mayak.transfer.Protocol.Carrier.QR;
import static app.mayak.transfer.Protocol.Carrier.SOUND;
import static org.junit.Assert.*;

import org.junit.Test;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.CRC32;

public final class HybridProtocolTest {
    private final Protocol.HybridAssembly receiver = new Protocol.HybridAssembly();

    @Test public void reconstructsAFileThatNeitherInputDeliveredOnItsOwn() {
        Protocol.Payload input = file(620);
        Protocol.HybridFrames frames = new Protocol.HybridFrames(input);
        List<byte[]> qr = frames.qr();
        assertEquals(3, qr.size());
        assertNull(receiver.accept(null, QR));
        assertNull(receiver.accept(qr.get(2), QR).payload());
        assertNull(receiver.accept(qr.get(0), QR).payload());
        assertNull(receiver.accept(qr.get(0), QR));

        assertNull(receiver.accept(frames.sound(5), SOUND).payload());
        assertNull(receiver.accept(frames.sound(4), SOUND).payload());
        Protocol.HybridUpdate done = receiver.accept(frames.sound(3), SOUND);
        assertEquals(3, done.sound());
        assertEquals(frames.count, done.qr() + done.sound());
        assertPayload(input, done.payload());
        assertNull(receiver.accept(qr.get(1), QR));
    }

    @Test public void mergesAnAcousticBlockAndItsMatchingOpticalGroupOnlyOnce() {
        Protocol.Payload input = file(119);
        Protocol.HybridFrames frames = new Protocol.HybridFrames(input);
        assertEquals(1, receiver.accept(frames.sound(0), SOUND).sound());
        Protocol.HybridUpdate update = receiver.accept(frames.qr().get(0), QR);
        assertEquals(frames.count - 1, update.qr());
        assertEquals(1, update.sound());
        assertPayload(input, update.payload());
    }

    @Test public void rejectsInvalidCrcForeignSessionAndLegacyFrames() {
        Protocol.Payload input = file(320);
        Protocol.HybridFrames frames = new Protocol.HybridFrames(input);
        byte[] corrupted = frames.sound(0);
        corrupted[17] ^= 0x20;
        assertNull(receiver.accept(corrupted, SOUND));
        assertNull(receiver.accept(Protocol.frames(input, Protocol.QR_CHUNK).get(0), QR));
        assertNull(receiver.accept(Protocol.frames(file(70), Protocol.AUDIO_CHUNK).get(0), SOUND));
        assertNull(receiver.accept(frames.sound(1), QR));

        assertNotNull(receiver.accept(frames.sound(0), SOUND));
        assertNull(receiver.accept(new Protocol.HybridFrames(input).qr().get(0), QR));
        assertNull(receiver.accept(frames.qr().get(0), SOUND));
        assertNotNull(receiver.accept(frames.qr().get(0), QR));
        assertPayload(input, receiver.accept(frames.qr().get(1), QR).payload());
        assertNull(new Protocol.Assembly(Protocol.QR_CHUNK, Protocol.MAX_FILE).accept(frames.qr().get(0)));
        assertNull(Protocol.readQr(Protocol.hybridQrText(frames.qr().get(0))));
        assertNull(Protocol.readHybridQr(Protocol.qrText(frames.qr().get(0))));
    }

    @Test public void rejectsConflictingOverlapWithoutCommittingItsNewBlocks() {
        Protocol.Payload input = file(120);
        Protocol.HybridFrames frames = new Protocol.HybridFrames(input);
        receiver.accept(frames.sound(0), SOUND);
        byte[] conflicting = frames.qr().get(0);
        conflicting[16] ^= 1;
        refreshCrc(conflicting);
        assertNull(receiver.accept(conflicting, QR));
        assertPayload(input, receiver.accept(frames.qr().get(0), QR).payload());
    }

    @Test public void rejectsBadPayloadHashEvenWhenEveryPacketCrcIsValid() {
        Protocol.HybridFrames frames = new Protocol.HybridFrames(file(210));
        List<byte[]> qr = frames.qr();
        for (int i = 0; i < qr.size() - 1; i++) assertNull(receiver.accept(qr.get(i), QR).payload());
        byte[] last = qr.get(qr.size() - 1);
        last[last.length - 5] ^= 0x01;
        refreshCrc(last);
        assertThrows(IllegalArgumentException.class, () -> receiver.accept(last, QR));
    }

    @Test public void opticalInputAloneCanRecoverTheMaximumFileInShuffledOrder() {
        Protocol.Payload input = file(Protocol.MAX_FILE);
        Protocol.HybridFrames frames = new Protocol.HybridFrames(input);
        List<byte[]> packets = new ArrayList<>(frames.qr());
        Collections.shuffle(packets, new Random(4));
        Protocol.Payload actual = null;
        for (byte[] packet : packets) {
            Protocol.HybridUpdate update = receiver.accept(Protocol.readHybridQr(Protocol.hybridQrText(packet)), QR);
            assertNotNull(update);
            actual = update.payload();
        }
        assertPayload(input, actual);
    }

    @Test public void acousticInputAloneCanRecoverSmallDataInReverseOrder() {
        Protocol.Payload input = file(Protocol.MAX_SOUND);
        Protocol.HybridFrames frames = new Protocol.HybridFrames(input);
        Protocol.Payload actual = null;
        for (int i = frames.count - 1; i >= 0; i--) {
            byte[] packet = frames.sound(i);
            assertTrue(packet.length <= 100);
            actual = receiver.accept(packet, SOUND).payload();
        }
        assertPayload(input, actual);
    }

    @Test public void repairsEveryPossibleSingleQrLossAcrossTheWholeFile() {
        Protocol.Payload input = file(4096);
        Protocol.HybridFrames frames = new Protocol.HybridFrames(input);
        List<byte[]> qr = frames.qr();
        for (int omitted = 0; omitted < qr.size(); omitted++) {
            Protocol.HybridAssembly assembly = new Protocol.HybridAssembly();
            int firstStripe = omitted / 4 * 3;
            int afterLastStripe = Math.min(firstStripe + 3, frames.recoveryCount());
            for (int i = afterLastStripe - 1; i >= firstStripe; i--) {
                assertNull(assembly.accept(frames.recovery(i), SOUND));
            }
            Protocol.HybridUpdate done = null;
            for (int i = qr.size() - 1; i >= 0; i--) {
                if (i != omitted) done = assembly.accept(qr.get(i), QR);
            }
            assertNotNull("omitted QR " + omitted, done);
            int expectedRecovery = Math.min(3, frames.count - 3 * omitted);
            assertEquals(expectedRecovery, done.recovered());
            assertEquals(expectedRecovery, done.sound());
            assertEquals(frames.count, done.qr() + done.sound());
            assertPayload(input, done.payload());
            assertNull(assembly.accept(qr.get(omitted), QR));
        }
    }

    @Test public void repairsSeparateLossesAcrossIndependentGroups() {
        Protocol.Payload input = file(4096);
        Protocol.HybridFrames frames = new Protocol.HybridFrames(input);
        List<byte[]> qr = frames.qr();
        for (int i = 0; i < qr.size(); i++) {
            if (i != 1 && i != 4) assertNull(receiver.accept(qr.get(i), QR).payload());
        }
        Protocol.HybridUpdate done = null;
        for (int i = 0; i < 6; i++) done = receiver.accept(frames.recovery(i), SOUND);
        assertNotNull(done);
        assertEquals(6, done.recovered());
        assertPayload(input, done.payload());
    }

    @Test public void waitsForDirectDataWhenTwoFramesAreLostFromOneGroup() {
        Protocol.Payload input = file(780);
        Protocol.HybridFrames frames = new Protocol.HybridFrames(input);
        List<byte[]> qr = frames.qr();
        for (int i = 2; i < qr.size(); i++) assertNull(receiver.accept(qr.get(i), QR).payload());
        for (int i = 0; i < frames.recoveryCount(); i++) assertNull(receiver.accept(frames.recovery(i), SOUND));
        Protocol.HybridUpdate done = receiver.accept(qr.get(1), QR);
        assertEquals(3, done.recovered());
        assertPayload(input, done.payload());
    }

    @Test public void recoversATailThatContainsOnlyOneShortBlock() {
        Protocol.Payload input = file(951);
        Protocol.HybridFrames frames = new Protocol.HybridFrames(input);
        List<byte[]> qr = frames.qr();
        assertEquals(5, qr.size());
        assertEquals(4, frames.recoveryCount());
        for (int i = 0; i < qr.size() - 1; i++) assertNull(receiver.accept(qr.get(i), QR).payload());
        Protocol.HybridUpdate done = receiver.accept(frames.recovery(3), SOUND);
        assertEquals(1, done.recovered());
        assertPayload(input, done.payload());
    }

    @Test public void keepsDirectFramesUsableAfterParityFailsTheFinalHash() {
        Protocol.Payload input = file(620);
        Protocol.HybridFrames frames = new Protocol.HybridFrames(input);
        List<byte[]> qr = frames.qr();
        receiver.accept(qr.get(1), QR);
        receiver.accept(qr.get(2), QR);
        byte[] damaged = frames.recovery(0);
        damaged[23] ^= 1;
        refreshCrc(damaged);
        assertNull(receiver.accept(damaged, SOUND));
        assertNull(receiver.accept(frames.recovery(1), SOUND));
        assertNull(receiver.accept(frames.recovery(2), SOUND));
        Protocol.HybridUpdate done = receiver.accept(qr.get(0), QR);
        assertEquals(0, done.recovered());
        assertPayload(input, done.payload());
    }

    @Test public void acceptsReplacementParityAfterCorruptionWithoutCountingDuplicates() {
        Protocol.Payload input = file(620);
        Protocol.HybridFrames frames = new Protocol.HybridFrames(input);
        List<byte[]> qr = frames.qr();
        receiver.accept(qr.get(1), QR);
        receiver.accept(qr.get(2), QR);
        byte[] damaged = frames.recovery(0);
        damaged[23] ^= 1;
        refreshCrc(damaged);
        assertNull(receiver.accept(damaged, SOUND));
        assertNull(receiver.accept(frames.recovery(1), SOUND));
        assertNull(receiver.accept(frames.recovery(2), SOUND));
        assertNull(receiver.accept(frames.recovery(2), SOUND));
        Protocol.HybridUpdate done = receiver.accept(frames.recovery(0), SOUND);
        assertEquals(3, done.recovered());
        assertPayload(input, done.payload());
    }

    @Test public void ignoresInvalidParityMetadataCrcCarrierAndForeignSession() {
        Protocol.Payload input = file(620);
        Protocol.HybridFrames frames = new Protocol.HybridFrames(input);
        List<byte[]> qr = frames.qr();
        receiver.accept(qr.get(1), QR);
        receiver.accept(qr.get(2), QR);
        assertNull(receiver.accept(new Protocol.HybridFrames(input).recovery(0), SOUND));
        assertNull(receiver.accept(frames.recovery(0), QR));
        byte[] damaged = frames.recovery(0);
        damaged[23] ^= 1;
        assertNull(receiver.accept(damaged, SOUND));
        byte[] badLength = frames.recovery(0);
        ByteBuffer.wrap(badLength).putShort(16, (short) 0);
        refreshCrc(badLength);
        assertNull(receiver.accept(badLength, SOUND));
        byte[] badIndex = frames.recovery(0);
        ByteBuffer.wrap(badIndex).putShort(12, (short) 3);
        refreshCrc(badIndex);
        assertNull(receiver.accept(badIndex, SOUND));
        assertNull(receiver.accept(frames.recovery(1), SOUND));
        assertNull(receiver.accept(frames.recovery(2), SOUND));
        assertPayload(input, receiver.accept(frames.recovery(0), SOUND).payload());
    }

    @Test public void singleQrUsesOnlyDirectSoundBlocks() {
        Protocol.HybridFrames frames = new Protocol.HybridFrames(file(100));
        assertEquals(1, frames.qr().size());
        assertEquals(0, frames.recoveryCount());
        assertThrows(IndexOutOfBoundsException.class, () -> frames.recovery(0));
    }

    @Test public void concurrentContributorsDeliverExactlyOnce() throws Exception {
        Protocol.Payload input = file(4096);
        Protocol.HybridFrames frames = new Protocol.HybridFrames(input);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger deliveries = new AtomicInteger();
        AtomicReference<Protocol.Payload> actual = new AtomicReference<>();
        var workers = Executors.newFixedThreadPool(2);
        try {
            var optical = workers.submit(() -> {
                start.await();
                for (byte[] packet : frames.qr()) record(receiver.accept(packet, QR), deliveries, actual);
                return null;
            });
            var acoustic = workers.submit(() -> {
                start.await();
                for (int i = frames.count - 1; i >= 0; i--) record(receiver.accept(frames.sound(i), SOUND), deliveries, actual);
                return null;
            });
            start.countDown();
            optical.get(5, TimeUnit.SECONDS);
            acoustic.get(5, TimeUnit.SECONDS);
        } finally {
            workers.shutdownNow();
        }
        assertEquals(1, deliveries.get());
        assertPayload(input, actual.get());
    }

    private static Protocol.Payload file(int size) {
        byte[] bytes = new byte[size];
        new Random(size).nextBytes(bytes);
        return new Protocol.Payload(Protocol.Kind.FILE, "файл.bin", bytes);
    }

    private static void assertPayload(Protocol.Payload expected, Protocol.Payload actual) {
        assertNotNull(actual);
        assertEquals(expected.name, actual.name);
        assertEquals(expected.kind, actual.kind);
        assertArrayEquals(expected.bytes, actual.bytes);
    }

    private static void record(Protocol.HybridUpdate update, AtomicInteger deliveries, AtomicReference<Protocol.Payload> result) {
        if (update != null && update.payload() != null) {
            deliveries.incrementAndGet();
            result.set(update.payload());
        }
    }

    private static void refreshCrc(byte[] packet) {
        CRC32 crc = new CRC32();
        crc.update(packet, 0, packet.length - 4);
        ByteBuffer.wrap(packet).putInt(packet.length - 4, (int) crc.getValue());
    }
}
