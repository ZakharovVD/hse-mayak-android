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
import java.util.Arrays;
import java.util.List;

@RunWith(AndroidJUnit4.class)
public final class DeviceTest {
    @Test public void qrImageRoundTripOnAndroid() throws Exception {
        byte[] content = new byte[4096];
        new java.util.Random(17).nextBytes(content);
        Protocol.Payload input = new Protocol.Payload(Protocol.Kind.FILE, "маршрут.txt", content);
        Protocol.Assembly receiver = new Protocol.Assembly(Protocol.QR_CHUNK, Protocol.MAX_FILE);
        Protocol.Payload output = null;
        for (byte[] packet : Protocol.frames(input, Protocol.QR_CHUNK)) {
            Bitmap bitmap = HardwareSession.bitmap(new QRCodeWriter().encode(
                    Protocol.qrText(packet), BarcodeFormat.QR_CODE, 0, 0), 4);
            int width = bitmap.getWidth();
            int height = bitmap.getHeight();
            int[] pixels = new int[width * height];
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height);
            String decoded = new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(
                    new RGBLuminanceSource(width, height, pixels))),
                    java.util.Collections.singletonMap(DecodeHintType.PURE_BARCODE, true)).getText();
            output = receiver.accept(Protocol.readQr(decoded));
            bitmap.recycle();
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
        int tx = SoundModem.create(false);
        int rx = SoundModem.create(true);
        assertTrue(tx >= 0 && rx >= 0);
        Protocol.Assembly receiver = new Protocol.Assembly(Protocol.AUDIO_CHUNK, Protocol.MAX_SOUND);
        Protocol.Payload received = null;
        try {
            java.util.ArrayList<short[]> audio = new java.util.ArrayList<>();
            int gap = SoundModem.SAMPLE_RATE / 2;
            int count = gap;
            for (byte[] frame : frames) {
                short[] pcm = SoundModem.encode(tx, frame);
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
            for (int offset = 0; offset < stream.length; offset += 1024) {
                short[] block = Arrays.copyOfRange(stream, offset, Math.min(offset + 1024, stream.length));
                byte[] output = SoundModem.decode(rx, block, block.length);
                if (output == null) continue;
                assertTrue("ggwave decoded an extra packet", index < frames.size());
                assertArrayEquals(frames.get(index++), output);
                received = receiver.accept(output);
            }
            assertEquals("ggwave packet count", frames.size(), index);
        } finally {
            SoundModem.destroy(tx);
            SoundModem.destroy(rx);
        }
        assertNotNull(received);
        assertArrayEquals(input.bytes, received.bytes);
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
        new java.util.Random(91).nextBytes(bytes);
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
