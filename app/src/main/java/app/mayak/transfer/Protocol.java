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
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.zip.CRC32;

final class Protocol {
    static final int MAX_FILE = 64 * 1024;
    static final int MAX_SOUND = 256;
    static final int QR_CHUNK = 416;
    static final int AUDIO_CHUNK = 80;
    static final int SHORT_TEXT_LIMIT = 16; // UTF-8 bytes
    static final int SHORT_PACKET = 4 + 8 + 1 + SHORT_TEXT_LIMIT + 4;
    private static final int SHORT_MAGIC = 0x4d595331; // MYS1
    private static final int NAME_LIMIT = 144;
    private static final int FRAME_HEADER = 16;
    private static final int MAX_FRAMES = 160;
    private static final int FRAME_MAGIC = 0x4d594631; // MYF1
    private static final int HYBRID_MAGIC = 0x4d594632; // MYF2
    private static final int RECOVERY_MAGIC = 0x4d595231; // MYR1
    private static final int QR_UNITS = 3;
    // Each recovery stripe XORs the same block position across up to four QR frames.
    private static final int RECOVERY_GROUP = 4 * QR_UNITS;
    private static final int RECOVERY_TAIL = Short.BYTES;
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
        return frames(payload, chunkSize, RANDOM.nextLong());
    }

    private static List<byte[]> frames(Payload payload, int chunkSize, long session) {
        if (chunkSize != QR_CHUNK && chunkSize != AUDIO_CHUNK) throw new IllegalArgumentException("Размер блока");
        if (chunkSize == AUDIO_CHUNK && payload.bytes.length > MAX_SOUND) {
            throw new IllegalArgumentException("Для звука доступно до 256 Б");
        }
        byte[] message = pack(payload);
        int count = (message.length + chunkSize - 1) / chunkSize;
        List<byte[]> frames = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int length = Math.min(chunkSize, message.length - i * chunkSize);
            frames.add(frame(FRAME_MAGIC, session, i, count, message, i * chunkSize, length));
        }
        return frames;
    }

    static List<byte[]> soundFrames(Payload payload, boolean shortText) {
        return soundFrames(payload, shortText, RANDOM.nextLong());
    }

    static List<byte[]> soundFrames(Payload payload, boolean shortText, long session) {
        if (!shortText || payload.kind != Kind.TEXT || payload.bytes.length > SHORT_TEXT_LIMIT) {
            return frames(payload, AUDIO_CHUNK, session);
        }
        ByteBuffer packet = ByteBuffer.allocate(SHORT_PACKET);
        packet.putInt(SHORT_MAGIC).putLong(session).put((byte) payload.bytes.length).put(payload.bytes);
        packet.putInt(SHORT_PACKET - 4, crc(packet.array(), SHORT_PACKET - 4));
        return java.util.Collections.singletonList(packet.array());
    }

    static boolean isShortSoundPacket(byte[] packet) {
        return packet != null && packet.length == SHORT_PACKET && ByteBuffer.wrap(packet).getInt() == SHORT_MAGIC;
    }

    // Feed the ordinary assembly and duplicate filter with the original sender's session id.
    static byte[] expandSoundPacket(byte[] packet) {
        if (!isShortSoundPacket(packet)) return packet;
        ByteBuffer header = ByteBuffer.wrap(packet);
        long session = header.getLong(4);
        int size = Byte.toUnsignedInt(header.get(12));
        if (size < 1 || size > SHORT_TEXT_LIMIT || header.getInt(SHORT_PACKET - 4) != crc(packet, SHORT_PACKET - 4)) {
            return null;
        }
        byte[] packed = pack(new Payload(Kind.TEXT, "", Arrays.copyOfRange(packet, 13, 13 + size)));
        return frame(FRAME_MAGIC, session, 0, 1, packed, 0, packed.length);
    }

    static String qrText(byte[] frame) {
        return "MY1:" + Base64.getUrlEncoder().withoutPadding().encodeToString(frame);
    }

    static byte[] readQr(String text) {
        return readQr(text, "MY1:");
    }

    static String hybridQrText(byte[] frame) {
        return "MY2:" + Base64.getUrlEncoder().withoutPadding().encodeToString(frame);
    }

    static byte[] readHybridQr(String text) {
        return readQr(text, "MY2:");
    }

    private static byte[] readQr(String text, String prefix) {
        if (text == null || !text.startsWith(prefix) || text.length() > 700) return null;
        try { return Base64.getUrlDecoder().decode(text.substring(4)); }
        catch (IllegalArgumentException malformed) { return null; }
    }

    private static byte[] frame(int magic, long session, int index, int count, byte[] message, int offset, int length) {
        ByteBuffer frame = ByteBuffer.allocate(FRAME_HEADER + length + 4);
        frame.putInt(magic).putLong(session).putShort((short) index).putShort((short) count);
        frame.put(message, offset, length);
        frame.putInt(crc(frame.array(), frame.position()));
        return frame.array();
    }

    private static int units(int length) { return (length + AUDIO_CHUNK - 1) / AUDIO_CHUNK; }

    private static int recoveryCount(int count) {
        if (count <= QR_UNITS) return 0;
        return (count - 1) / RECOVERY_GROUP * QR_UNITS + Math.min(QR_UNITS, (count - 1) % RECOVERY_GROUP + 1);
    }

    private static int recoveryStart(int ordinal) {
        return ordinal / QR_UNITS * RECOVERY_GROUP + ordinal % QR_UNITS;
    }

    private static int crc(byte[] data, int length) {
        CRC32 crc = new CRC32();
        crc.update(data, 0, length);
        return (int) crc.getValue();
    }

    private record DataHeader(long session, int index, int count, int end) {}

    private static DataHeader readDataHeader(byte[] bytes, int chunkSize, int payloadLimit) {
        if (bytes == null || bytes.length <= FRAME_HEADER + 4 || bytes.length > FRAME_HEADER + chunkSize + 4) return null;
        int end = bytes.length - 4;
        ByteBuffer frame = ByteBuffer.wrap(bytes);
        if (frame.getInt(end) != crc(bytes, end) || frame.getInt() != FRAME_MAGIC) return null;
        long session = frame.getLong();
        int index = Short.toUnsignedInt(frame.getShort());
        int count = Short.toUnsignedInt(frame.getShort());
        int maxCount = Math.min(MAX_FRAMES, (payloadLimit + 11 + NAME_LIMIT + HASH + chunkSize - 1) / chunkSize);
        if (count < 1 || count > maxCount || index >= count ||
                (index < count - 1 && end - FRAME_HEADER != chunkSize)) return null;
        return new DataHeader(session, index, count, end);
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
            DataHeader header = readDataHeader(bytes, chunkSize, payloadLimit);
            return header == null ? null : accept(bytes, header);
        }

        private Payload accept(byte[] bytes, DataHeader header) {
            if (pieces == null) {
                session = header.session();
                pieces = new byte[header.count()][];
            }
            if (header.session() != session || header.count() != pieces.length || pieces[header.index()] != null) return null;
            pieces[header.index()] = Arrays.copyOfRange(bytes, FRAME_HEADER, header.end());
            accepted++;
            if (accepted < pieces.length) return null;

            ByteArrayOutputStream collected = new ByteArrayOutputStream(pieces.length * chunkSize);
            for (byte[] part : pieces) collected.write(part, 0, part.length);
            Payload payload = unpack(collected.toByteArray());
            if (payload.bytes.length > payloadLimit) throw invalidData();
            return payload;
        }
    }

    static final class SoundInbox {
        interface DeliveryObserver {
            void observed(long session, boolean repeat);
        }
        private static final int MAX_PENDING = 8;
        private static final int MAX_RECENT = 64;
        private static final long INCOMPLETE_MS = 120_000;
        private static final long REPEAT_MS = 240_000;
        // Evict the session that last made progress furthest in the past.
        // Reading an already stored frame must not refresh its position.
        private final LinkedHashMap<Long, Pending> pending = new LinkedHashMap<>();
        private final LinkedHashMap<Long, Long> delivered = new LinkedHashMap<>();
        private final DeliveryObserver observer;
        private final long repeatWindow;

        SoundInbox() { this(null); }
        SoundInbox(DeliveryObserver observer) { this(observer, REPEAT_MS); }
        SoundInbox(DeliveryObserver observer, long repeatWindow) {
            this.observer = observer;
            this.repeatWindow = repeatWindow;
        }

        boolean wasDelivered(long id, long nowMillis) {
            Long timestamp = delivered.get(id);
            return timestamp != null && nowMillis - timestamp < repeatWindow;
        }

        private static final class Pending {
            final Assembly assembly = new Assembly(AUDIO_CHUNK, MAX_SOUND);
            long updatedAt;
            Pending(long time) { updatedAt = time; }
        }

        Payload accept(byte[] packet, long nowMillis) {
            return accept(packet, nowMillis, null);
        }

        Payload accept(byte[] packet, long nowMillis, java.util.function.BiConsumer<Integer, Integer> progress) {
            DataHeader header = readDataHeader(packet, AUDIO_CHUNK, MAX_SOUND);
            if (header == null) return null;
            pending.values().removeIf(entry -> nowMillis - entry.updatedAt >= INCOMPLETE_MS);
            delivered.values().removeIf(time -> nowMillis - time >= repeatWindow);
            long session = header.session();
            if (delivered.containsKey(session)) {
                if (observer != null) observer.observed(session, true);
                return null;
            }
            Pending message = pending.get(session);
            if (message == null) message = new Pending(nowMillis);
            int previous = message.assembly.received();
            try {
                Payload payload = message.assembly.accept(packet, header);
                int accepted = message.assembly.received();
                if (payload != null) {
                    pending.remove(session);
                    if (delivered.size() == MAX_RECENT) delivered.remove(delivered.keySet().iterator().next());
                    delivered.put(session, nowMillis);
                    if (observer != null) observer.observed(session, false);
                } else if (accepted > previous) {
                    message.updatedAt = nowMillis;
                    pending.remove(session);
                    if (pending.size() == MAX_PENDING) pending.remove(pending.keySet().iterator().next());
                    pending.put(session, message);
                }
                if (progress != null && accepted > previous) progress.accept(accepted, header.count());
                return payload;
            } catch (IllegalArgumentException damaged) {
                pending.remove(session);
                return null;
            }
        }
    }

    static final class HybridFrames {
        private final byte[] message;
        private final long session = RANDOM.nextLong();
        final int count;

        HybridFrames(Payload payload) {
            message = pack(payload);
            count = units(message.length);
        }

        List<byte[]> qr() {
            List<byte[]> frames = new ArrayList<>((count + QR_UNITS - 1) / QR_UNITS);
            for (int i = 0; i < count; i += QR_UNITS) frames.add(packet(i, QR_UNITS));
            return frames;
        }

        byte[] sound(int index) { return packet(index, 1); }

        int recoveryCount() { return Protocol.recoveryCount(count); }

        byte[] recovery(int ordinal) {
            if (ordinal < 0 || ordinal >= recoveryCount()) throw new IndexOutOfBoundsException("Recovery stripe");
            int start = recoveryStart(ordinal);
            int stop = Math.min(count, (ordinal / QR_UNITS + 1) * RECOVERY_GROUP);
            byte[] parity = new byte[RECOVERY_TAIL + AUDIO_CHUNK];
            int tailSize = message.length - (count - 1) * AUDIO_CHUNK;
            ByteBuffer.wrap(parity).putShort((short) tailSize);
            for (int unit = start; unit < stop; unit += QR_UNITS) {
                int offset = unit * AUDIO_CHUNK;
                int length = Math.min(AUDIO_CHUNK, message.length - offset);
                for (int i = 0; i < length; i++) parity[RECOVERY_TAIL + i] ^= message[offset + i];
            }
            return frame(RECOVERY_MAGIC, session, start, count, parity, 0, parity.length);
        }

        private byte[] packet(int index, int span) {
            int offset = index * AUDIO_CHUNK;
            int length = Math.min(span * AUDIO_CHUNK, message.length - offset);
            return frame(HYBRID_MAGIC, session, index, count, message, offset, length);
        }
    }

    enum Carrier { QR, SOUND }

    record HybridUpdate(int qr, int sound, int total, Payload payload, int recovered) {}

    static final class HybridAssembly {
        private static final int MAX_UNITS = units(MAX_FILE + 11 + NAME_LIMIT + HASH);
        private final BitSet present = new BitSet();
        private byte[] message;
        private byte[][] recovery;
        private long session;
        private int total, qr, sound, finalLength, recoveryReceived;
        private boolean delivered;

        synchronized HybridUpdate accept(byte[] packet, Carrier carrier) {
            int capacity = carrier == Carrier.QR ? QR_UNITS : 1;
            int maxLength = FRAME_HEADER + capacity * AUDIO_CHUNK + 4;
            if (carrier == Carrier.SOUND) maxLength += RECOVERY_TAIL;
            if (delivered || packet == null || packet.length <= FRAME_HEADER + 4
                    || packet.length > maxLength) return null;
            int end = packet.length - 4;
            ByteBuffer header = ByteBuffer.wrap(packet);
            if (header.getInt(end) != crc(packet, end)) return null;
            int magic = header.getInt();
            if (magic != HYBRID_MAGIC && magic != RECOVERY_MAGIC) return null;
            long candidate = header.getLong();
            int index = Short.toUnsignedInt(header.getShort());
            int count = Short.toUnsignedInt(header.getShort());
            if (count < 1 || count > MAX_UNITS || index >= count) return null;
            if (message != null && (candidate != session || count != total)) return null;
            int length = end - FRAME_HEADER;
            if (magic == RECOVERY_MAGIC) {
                if (carrier != Carrier.SOUND || count <= QR_UNITS || index % RECOVERY_GROUP >= QR_UNITS
                        || length != AUDIO_CHUNK + RECOVERY_TAIL) return null;
                int tailSize = Short.toUnsignedInt(header.getShort());
                if (tailSize < 1 || tailSize > AUDIO_CHUNK) return null;
                if (!canFit(count, tailSize)) return null;
                initialize(candidate, count);
                int ordinal = index / RECOVERY_GROUP * QR_UNITS + index % RECOVERY_GROUP;
                byte[] stripe = Arrays.copyOfRange(packet, FRAME_HEADER, end);
                if (Arrays.equals(recovery[ordinal], stripe)) return null;
                if (recovery[ordinal] == null) recoveryReceived++;
                recovery[ordinal] = stripe;
                return tryRecovery();
            }

            if (index % capacity != 0) return null;
            int span = Math.min(capacity, count - index);
            if (units(length) != span || (index + span < count && length != span * AUDIO_CHUNK)) return null;
            int offset = index * AUDIO_CHUNK;
            int tail = offset + length;
            if (index + span == count && !canFit(count, tail - (count - 1) * AUDIO_CHUNK)) return null;
            initialize(candidate, count);
            if (index + span == total && finalLength != 0 && tail != finalLength) return null;
            // Check the overlap before accepting any new block from this packet.
            for (int i = present.nextSetBit(index); i >= 0 && i < index + span; i = present.nextSetBit(i + 1)) {
                int start = i * AUDIO_CHUNK;
                int stop = Math.min(start + AUDIO_CHUNK, tail);
                for (int j = start; j < stop; j++) {
                    if (message[j] != packet[FRAME_HEADER + j - offset]) return null;
                }
            }
            int added = 0;
            for (int i = present.nextClearBit(index); i < index + span; i = present.nextClearBit(i + 1)) {
                int start = i * AUDIO_CHUNK;
                System.arraycopy(packet, FRAME_HEADER + start - offset, message, start, Math.min(AUDIO_CHUNK, tail - start));
                present.set(i);
                added++;
            }
            if (added == 0) return null;
            if (index + span == total) finalLength = tail;
            if (carrier == Carrier.QR) qr += added;
            else sound += added;
            if (qr + sound == total) {
                Payload payload = unpack(Arrays.copyOf(message, finalLength));
                delivered = true;
                return new HybridUpdate(qr, sound, total, payload, 0);
            }
            HybridUpdate repaired = tryRecovery();
            return repaired != null ? repaired : new HybridUpdate(qr, sound, total, null, 0);
        }

        private static boolean canFit(int count, int tailSize) {
            return (count - 1) * AUDIO_CHUNK + tailSize <= MAX_FILE + 11 + NAME_LIMIT + HASH;
        }

        private void initialize(long candidate, int count) {
            if (message != null) return;
            session = candidate;
            total = count;
            message = new byte[count * AUDIO_CHUNK];
            recovery = new byte[recoveryCount(count)][];
        }

        private HybridUpdate tryRecovery() {
            int missing = total - qr - sound;
            if (missing > recoveryReceived) return null;
            int repairable = 0;
            for (int ordinal = 0; ordinal < recovery.length; ordinal++) {
                if (recovery[ordinal] != null && singleMissing(ordinal) >= 0) repairable++;
            }
            if (repairable != missing) return null;

            // Verify the repaired copy before counting or replacing any received block.
            byte[] candidate = message.clone();
            int length = finalLength;
            for (int ordinal = 0; ordinal < recovery.length; ordinal++) {
                byte[] stripe = recovery[ordinal];
                if (stripe == null) continue;
                int unit = singleMissing(ordinal);
                if (unit < 0) continue;
                int offset = unit * AUDIO_CHUNK;
                System.arraycopy(stripe, RECOVERY_TAIL, candidate, offset, AUDIO_CHUNK);
                int stop = Math.min(total, (ordinal / QR_UNITS + 1) * RECOVERY_GROUP);
                for (int known = recoveryStart(ordinal); known < stop; known += QR_UNITS) {
                    if (known == unit) continue;
                    for (int i = 0; i < AUDIO_CHUNK; i++) candidate[offset + i] ^= message[known * AUDIO_CHUNK + i];
                }
                if (unit == total - 1) length = offset + Short.toUnsignedInt(ByteBuffer.wrap(stripe).getShort());
            }
            try {
                Payload payload = unpack(Arrays.copyOf(candidate, length));
                delivered = true;
                return new HybridUpdate(qr, sound + missing, total, payload, missing);
            } catch (IllegalArgumentException corruptedRecovery) {
                // A later direct frame or replacement stripe may still complete this transfer.
                return null;
            }
        }

        private int singleMissing(int ordinal) {
            int missing = -1;
            int stop = Math.min(total, (ordinal / QR_UNITS + 1) * RECOVERY_GROUP);
            for (int unit = recoveryStart(ordinal); unit < stop; unit += QR_UNITS) {
                if (present.get(unit)) continue;
                if (missing >= 0) return -1;
                missing = unit;
            }
            return missing;
        }
    }

    private Protocol() {}
}
