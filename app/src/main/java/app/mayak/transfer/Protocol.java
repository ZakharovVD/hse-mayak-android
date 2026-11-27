package app.mayak.transfer;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.zip.CRC32;

final class Protocol {
    static final int MAX_FILE = 64 * 1024;
    static final int MAX_SOUND = 256;
    static final int QR_CHUNK = 416;
    static final int AUDIO_CHUNK = 80;
    private static final int NAME_LIMIT = 144;
    private static final int FRAME_HEADER = 16;
    private static final int MAX_FRAMES = 160;
    private static final int FRAME_MAGIC = 0x4d594631; // MYF1
    private static final int DATA_MAGIC = 0x4d594431;  // MYD1
    private static final int HASH = 32;
    private static final SecureRandom RANDOM = new SecureRandom();

    enum Kind { FILE, TEXT, CODE }

    static final class Payload {
        final Kind kind;
        final String name;
        final byte[] bytes;

        Payload(Kind kind, String name, byte[] bytes) {
            if (bytes.length == 0 || bytes.length > MAX_FILE || (kind == Kind.CODE && bytes.length != 1)) {
                throw new IllegalArgumentException("Неподдерживаемый размер данных");
            }
            this.kind = kind;
            this.name = kind == Kind.FILE ? safeName(name) : kind == Kind.TEXT ? "Сообщение" : "Код";
            this.bytes = bytes.clone();
        }

        String preview() {
            if (kind == Kind.CODE) return String.format(java.util.Locale.ROOT, "%02X", bytes[0] & 255);
            if (kind == Kind.TEXT) return new String(bytes, StandardCharsets.UTF_8);
            return name;
        }
    }

    static String safeName(String raw) {
        if (raw == null) return "файл";
        String clean = raw.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}\\p{Cf}]", "_").trim();
        clean = clean.replaceFirst("^\\.+", "");
        if (clean.trim().isEmpty()) return "файл";
        while (clean.getBytes(StandardCharsets.UTF_8).length > NAME_LIMIT) {
            clean = clean.substring(0, clean.offsetByCodePoints(clean.length(), -1));
        }
        return clean;
    }

    static byte[] digest(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    static String hashLabel(Payload payload) {
        byte[] hash = digest(payload.bytes);
        StringBuilder prefix = new StringBuilder();
        for (int i = 0; i < 6; i++) prefix.append(String.format(java.util.Locale.ROOT, "%02x", hash[i] & 255));
        return prefix + "…";
    }

    private static byte[] pack(Payload payload) {
        byte[] name = payload.name.getBytes(StandardCharsets.UTF_8);
        ByteBuffer result = ByteBuffer.allocate(11 + name.length + payload.bytes.length + HASH);
        result.putInt(DATA_MAGIC).put((byte) payload.kind.ordinal()).putShort((short) name.length)
                .putInt(payload.bytes.length).put(name).put(payload.bytes);
        result.put(digest(Arrays.copyOf(result.array(), result.position())));
        return result.array();
    }

    private static Payload unpack(byte[] message) {
        if (message.length < 11 + HASH + 1) throw invalidData();
        int bodyEnd = message.length - HASH;
        if (!MessageDigest.isEqual(digest(Arrays.copyOf(message, bodyEnd)), Arrays.copyOfRange(message, bodyEnd, message.length))) {
            throw invalidData();
        }
        ByteBuffer data = ByteBuffer.wrap(message, 0, bodyEnd);
        if (data.getInt() != DATA_MAGIC) throw invalidData();
        int kind = Byte.toUnsignedInt(data.get());
        int nameSize = Short.toUnsignedInt(data.getShort());
        int size = data.getInt();
        if (kind >= Kind.values().length || nameSize > NAME_LIMIT || size < 1 || size > MAX_FILE ||
                nameSize + size != data.remaining()) throw invalidData();
        byte[] name = new byte[nameSize];
        byte[] content = new byte[size];
        data.get(name).get(content);
        return new Payload(Kind.values()[kind], new String(name, StandardCharsets.UTF_8), content);
    }

    private static IllegalArgumentException invalidData() {
        return new IllegalArgumentException("Данные не прошли проверку целостности");
    }

    static List<byte[]> frames(Payload payload, int chunkSize) {
        if (chunkSize != QR_CHUNK && chunkSize != AUDIO_CHUNK) throw new IllegalArgumentException("Размер блока");
        if (chunkSize == AUDIO_CHUNK && payload.bytes.length > MAX_SOUND) {
            throw new IllegalArgumentException("Для звука доступно до 256 Б");
        }
        byte[] message = pack(payload);
        long session = RANDOM.nextLong();
        int count = (message.length + chunkSize - 1) / chunkSize;
        List<byte[]> frames = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int length = Math.min(chunkSize, message.length - i * chunkSize);
            ByteBuffer frame = ByteBuffer.allocate(FRAME_HEADER + length + 4);
            frame.putInt(FRAME_MAGIC).putLong(session).putShort((short) i).putShort((short) count);
            frame.put(message, i * chunkSize, length);
            frame.putInt(crc(frame.array(), frame.position()));
            frames.add(frame.array());
        }
        return frames;
    }

    static String qrText(byte[] frame) {
        return "MY1:" + Base64.getUrlEncoder().withoutPadding().encodeToString(frame);
    }

    static byte[] readQr(String text) {
        if (text == null || !text.startsWith("MY1:") || text.length() > 700) return null;
        try { return Base64.getUrlDecoder().decode(text.substring(4)); }
        catch (IllegalArgumentException malformed) { return null; }
    }

    private static int crc(byte[] data, int length) {
        CRC32 crc = new CRC32();
        crc.update(data, 0, length);
        return (int) crc.getValue();
    }

    static final class Assembly {
        private final int chunkSize;
        private final int payloadLimit;
        private byte[][] pieces;
        private long session;
        private int accepted;

        Assembly(int chunkSize, int payloadLimit) {
            this.chunkSize = chunkSize;
            this.payloadLimit = payloadLimit;
        }

        int received() { return accepted; }
        int total() { return pieces == null ? 0 : pieces.length; }

        Payload accept(byte[] bytes) {
            if (bytes == null || bytes.length <= FRAME_HEADER + 4 || bytes.length > FRAME_HEADER + chunkSize + 4) return null;
            int crcIndex = bytes.length - 4;
            ByteBuffer frame = ByteBuffer.wrap(bytes);
            if (frame.getInt(crcIndex) != crc(bytes, crcIndex) || frame.getInt() != FRAME_MAGIC) return null;
            long candidate = frame.getLong();
            int index = Short.toUnsignedInt(frame.getShort());
            int count = Short.toUnsignedInt(frame.getShort());
            int length = crcIndex - FRAME_HEADER;
            int maxCount = Math.min(MAX_FRAMES, (payloadLimit + 11 + NAME_LIMIT + HASH + chunkSize - 1) / chunkSize);
            if (count < 1 || count > maxCount || index >= count || (index < count - 1 && length != chunkSize)) return null;
            if (pieces == null) {
                session = candidate;
                pieces = new byte[count][];
            }
            if (candidate != session || count != pieces.length || pieces[index] != null) return null;
            pieces[index] = Arrays.copyOfRange(bytes, FRAME_HEADER, crcIndex);
            accepted++;
            if (accepted < pieces.length) return null;

            ByteArrayOutputStream collected = new ByteArrayOutputStream(count * chunkSize);
            for (byte[] part : pieces) collected.write(part, 0, part.length);
            Payload payload = unpack(collected.toByteArray());
            if (payload.bytes.length > payloadLimit) throw invalidData();
            return payload;
        }
    }

    private Protocol() {}
}
