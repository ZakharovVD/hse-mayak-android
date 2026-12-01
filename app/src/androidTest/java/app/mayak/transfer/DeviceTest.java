package app.mayak.transfer;

import static org.junit.Assert.*;

import android.content.Context;
import android.graphics.Bitmap;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import com.google.zxing.qrcode.QRCodeWriter;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;

@RunWith(AndroidJUnit4.class)
public final class DeviceTest {
    @Test public void qrImageRoundTripOnAndroid() throws Exception {
        byte[] content = new byte[4096];
        new Random(17).nextBytes(content);
        Protocol.Payload input = new Protocol.Payload(Protocol.Kind.FILE, "маршрут.txt", content);
        Protocol.Assembly receiver = new Protocol.Assembly(Protocol.QR_CHUNK, Protocol.MAX_FILE);
        Protocol.Payload output = null;
        for (byte[] packet : Protocol.frames(input, Protocol.QR_CHUNK)) {
            output = receiver.accept(Protocol.readQr(qrRoundTrip(Protocol.qrText(packet))));
        }
        assertNotNull(output);
        assertEquals("маршрут.txt", output.name);
        assertArrayEquals(content, output.bytes);
    }

    @Test public void nativeSoundReconstructsBinaryFramesWithStreamingPcm() {
        Protocol.Payload input = new Protocol.Payload(Protocol.Kind.TEXT, "Сообщение",
                "Встречаемся у входа в 19:30. Тест звука.".getBytes(StandardCharsets.UTF_8));
        List<byte[]> frames = Protocol.frames(input, Protocol.AUDIO_CHUNK);
        assertTrue(frames.size() > 1);
        Protocol.Assembly receiver = new Protocol.Assembly(Protocol.AUDIO_CHUNK, Protocol.MAX_SOUND);
        Protocol.Payload received = null;
        for (byte[] packet : pcmRoundTrip(frames, false)) received = receiver.accept(packet);
        assertNotNull(received);
        assertArrayEquals(input.bytes, received.bytes);
    }

    private static String qrRoundTrip(String value) throws Exception {
        Bitmap bitmap = HardwareSession.bitmap(new QRCodeWriter().encode(value, BarcodeFormat.QR_CODE, 0, 0), 4);
        try {
            int width = bitmap.getWidth();
            int height = bitmap.getHeight();
            int[] pixels = new int[width * height];
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height);
            return new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(
                    new RGBLuminanceSource(width, height, pixels))),
                    Collections.singletonMap(DecodeHintType.PURE_BARCODE, true)).getText();
        } finally {
            bitmap.recycle();
        }
    }

    private static List<byte[]> pcmRoundTrip(List<byte[]> frames, boolean fastest) {
        int tx = SoundModem.create(false);
        int rx = SoundModem.create(true);
        List<byte[]> decoded = new ArrayList<>();
        try {
            assertTrue(tx >= 0 && rx >= 0);
            List<short[]> audio = new ArrayList<>();
            int gap = SoundModem.SAMPLE_RATE / 2;
            int count = gap;
            for (byte[] frame : frames) {
                short[] pcm = fastest ? SoundModem.encodeFastest(tx, frame) : SoundModem.encode(tx, frame);
                assertNotNull(pcm);
                audio.add(pcm);
                count += pcm.length + gap;
            }
            short[] stream = new short[count + gap];
            int start = gap;
            for (short[] wave : audio) {
                System.arraycopy(wave, 0, stream, start, wave.length);
                start += wave.length + gap;
            }
            int index = 0;
            final int audioReadSize = 2048;
            for (int offset = 0; offset < stream.length; offset += audioReadSize) {
                short[] block = Arrays.copyOfRange(stream, offset, Math.min(offset + audioReadSize, stream.length));
                byte[] output = SoundModem.decode(rx, block, block.length);
                if (output == null) continue;
                assertTrue("ggwave decoded an extra packet", index < frames.size());
                assertArrayEquals(frames.get(index++), output);
                decoded.add(output);
            }
            assertEquals("ggwave packet count", frames.size(), index);
        } finally {
            SoundModem.destroy(tx);
            SoundModem.destroy(rx);
        }
        return decoded;
    }

    @Test public void hybridReconstructsMissingQrGroupWithNativeSound() throws Exception {
        byte[] bytes = new byte[620];
        new Random(32).nextBytes(bytes);
        Protocol.Payload input = new Protocol.Payload(Protocol.Kind.FILE, "телефон.bin", bytes);
        Protocol.HybridFrames frames = new Protocol.HybridFrames(input);
        Protocol.HybridAssembly receiver = new Protocol.HybridAssembly();
        List<byte[]> optical = frames.qr();
        assertTrue(optical.size() > 1);
        for (int i = 0; i < optical.size() - 1; i++) {
            String text = qrRoundTrip(Protocol.hybridQrText(optical.get(i)));
            assertNull(receiver.accept(Protocol.readHybridQr(text), Protocol.Carrier.QR).payload());
        }
        List<byte[]> missing = new ArrayList<>();
        int firstMissing = (optical.size() - 1) * 3;
        for (int i = frames.count - 1; i >= firstMissing; i--) missing.add(frames.sound(i));
        Protocol.HybridUpdate complete = null;
        for (byte[] packet : pcmRoundTrip(missing, false)) complete = receiver.accept(packet, Protocol.Carrier.SOUND);
        assertNotNull(complete);
        assertTrue(complete.qr() > 0 && complete.sound() > 0);
        assertNotNull(complete.payload());
        assertEquals(input.name, complete.payload().name);
        assertArrayEquals(bytes, complete.payload().bytes);
    }

    @Test public void fastestPcmRepairsMissingMiddleAndPartialLastQrGroups() throws Exception {
        byte[] bytes = new byte[800];
        new Random(51).nextBytes(bytes);
        Protocol.Payload input = new Protocol.Payload(Protocol.Kind.FILE, "телефон.bin", bytes);
        Protocol.HybridFrames frames = new Protocol.HybridFrames(input);
        List<byte[]> optical = new ArrayList<>();
        for (byte[] packet : frames.qr()) {
            optical.add(Protocol.readHybridQr(qrRoundTrip(Protocol.hybridQrText(packet))));
        }
        assertEquals(11, frames.count);
        assertEquals(4, optical.size());
        assertEquals(3, frames.recoveryCount());
        List<byte[]> repairPackets = new ArrayList<>();
        for (int i = frames.recoveryCount() - 1; i >= 0; i--) repairPackets.add(frames.recovery(i));
        List<byte[]> audibleRepair = pcmRoundTrip(repairPackets, true);

        for (int lostGroup : new int[]{1, 3}) {
            Protocol.HybridAssembly receiver = new Protocol.HybridAssembly();
            for (int i = 0; i < optical.size(); i++) {
                if (i != lostGroup) assertNull(receiver.accept(optical.get(i), Protocol.Carrier.QR).payload());
            }
            Protocol.HybridUpdate complete = null;
            for (byte[] packet : audibleRepair) {
                Protocol.HybridUpdate update = receiver.accept(packet, Protocol.Carrier.SOUND);
                if (update != null && update.payload() != null) complete = update;
            }
            assertNotNull("No recovery for QR group " + lostGroup, complete);
            int recovered = lostGroup == 3 ? 2 : 3;
            assertEquals(recovered, complete.recovered());
            assertEquals(recovered, complete.sound());
            assertEquals(frames.count, complete.qr() + complete.sound());
            assertEquals(input.kind, complete.payload().kind);
            assertEquals(input.name, complete.payload().name);
            assertArrayEquals(input.bytes, complete.payload().bytes);
        }
    }

    @Test public void localJournalSurvivesReopenAndKeepsOutcomes() {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String name = "test-journal-" + java.util.UUID.randomUUID() + ".db";
        try (Journal first = new Journal(context, name)) {
            long id = first.add(Channel.QR, "маршрут.txt", 4096, 3200, true, "SHA-256 совпал");
            first.add(Channel.FLASH, "Попытка приёма", 0, 8000, false, "Тайм-аут");
            first.saved(id);
        }
        try (Journal second = new Journal(context, name)) {
            List<Journal.Attempt> rows = second.list(0);
            assertEquals(2, rows.size());
            assertFalse(rows.get(0).success());
            assertEquals("маршрут.txt", rows.get(1).name());
            assertTrue(rows.get(1).detail().startsWith("Файл сохранён"));
        } finally { context.deleteDatabase(name); }
    }

    @Test public void androidDocumentRoundTripPreservesBytes() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        java.io.File file = java.io.File.createTempFile("mayak-document-", ".bin", context.getCacheDir());
        byte[] bytes = new byte[4096];
        new Random(91).nextBytes(bytes);
        Protocol.Payload source = new Protocol.Payload(Protocol.Kind.FILE, "payload.bin", bytes);
        try {
            android.net.Uri uri = android.net.Uri.fromFile(file);
            Documents.write(context.getContentResolver(), uri, source);
            Protocol.Payload copy = Documents.read(context.getContentResolver(), uri);
            assertArrayEquals(source.bytes, copy.bytes);
            assertArrayEquals(Protocol.digest(source.bytes), Protocol.digest(copy.bytes));
        } finally {
            assertTrue(file.delete());
        }
    }
}
