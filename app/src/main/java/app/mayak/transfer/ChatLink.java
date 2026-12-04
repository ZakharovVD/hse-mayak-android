package app.mayak.transfer;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.zip.CRC32;

/** Small, versioned control frames share the compact ultrasound modem with user messages. */
final class ChatLink {
    static final int HELLO = 1, DELIVERED = 2, SEEN = 3, CHECK = 4, MISSING = 5;
    private static final int MAGIC = 0x4d594331;
    private static final int PREFIX = 0x6d000000;
    static final long EXPIRY = 180_000;
    private static final long RECOVERY_WINDOW = 240_000;
    static final long DEDUPLICATION_WINDOW = RECOVERY_WINDOW + 60_000;
    static final int MAX_RETRIES = 2;
    private static final int MAX_PENDING = 24;
    private static final int MAX_CHECKS = 2;
    private static final long UNDECODED_CARRIER_LIMIT = 22_000;
    final int self;
    private final String alias;
    private final Random random;
    private final LinkedHashMap<Long, Pending> receipts = new LinkedHashMap<>();
    private final LinkedHashMap<Long, Outgoing> outgoing = new LinkedHashMap<>();
    private long nextHello, quietUntil, lastAnnouncement, lastHeard;
    private Control lastFrame;
    private int previousCarrier = -1;
    private long carrierChangedAt;
    private long busySince = -1, lastCarrierSample;
    private record Pending(int stage, int attempts, int limit, long due, long expires) {}
    private record Outgoing(Message message, int checks, int retries, boolean missing, long due, long expires) {}
    record Message(Protocol.Payload payload, SoundProfile profile, SoundTuning tuning, long id) {
        Message withCopies(int copies) {
            var copy = new SoundTuning(tuning.level(), tuning.gapMs(), copies, tuning.turnaroundMs(),
                    tuning.shortText(), tuning.highBand());
            return new Message(payload, profile, copy, id);
        }

        Message forRetry() {
            boolean shortPacket = tuning.compactFor(profile) && payload.kind == Protocol.Kind.TEXT
                    && payload.bytes.length <= Protocol.SHORT_TEXT_LIMIT;
            return withCopies(shortPacket ? Math.min(2, tuning.copies()) : 1);
        }
    }
    sealed interface Action permits Control, Retry {}
    record Retry(Message message, int attempt) implements Action {}
    record Control(int stage, int sender, long reference, String alias) implements Action {
        byte[] bytes() {
            ByteBuffer b = ByteBuffer.allocate(Protocol.SHORT_PACKET);
            b.putInt(MAGIC).putInt(sender).put((byte)stage).putLong(reference);
            byte[] label = alias.getBytes(StandardCharsets.US_ASCII);
            b.put(label, 0, Math.min(label.length, 12));
            CRC32 crc = new CRC32();
            crc.update(b.array(), 0, 29);
            b.putInt(29, (int)crc.getValue());
            return b.array();
        }
    }
    ChatLink(int self, String name, Random random) {
        this.self = PREFIX | (self & 0xffffff);
        String clean = name.replaceAll("[^A-Za-z0-9 _-]", "").trim();
        this.alias = clean.substring(0, Math.min(clean.length(), 12));
        this.random = random;
    }
    static boolean member(int id) { return (id & 0xff000000) == PREFIX; }
    static int author(long message) { return (int)(message >>> 32); }
    static boolean confirms(int stage) { return stage == DELIVERED || stage == SEEN; }
    static String label(int id, String name) {
        return (name == null || name.isEmpty() ? "Маяк" : name) + " · " + String.format(Locale.ROOT,"%04X",id & 0xffff);
    }
    synchronized long newMessage() { return ((long) self << 32) | Integer.toUnsignedLong(random.nextInt()); }
    static boolean isControl(byte[] b) {
        return b != null && b.length == Protocol.SHORT_PACKET && ByteBuffer.wrap(b).getInt() == MAGIC;
    }
    static Control parse(byte[] bytes) {
        if (!isControl(bytes)) return null;
        ByteBuffer b = ByteBuffer.wrap(bytes);
        CRC32 crc = new CRC32(); crc.update(bytes,0,29);
        if ((int)crc.getValue() != b.getInt(29)) return null;
        int sender = b.getInt(4), stage = bytes[8] & 255;
        long ref = b.getLong(9);
        if (!member(sender) || stage < HELLO || stage > MISSING) return null;
        if (stage == HELLO ? ref != 0 : !member(author(ref))) return null;
        if (stage == CHECK && author(ref) != sender || stage != HELLO && stage != CHECK && author(ref) == sender) {
            return null;
        }
        int end = 17;
        while (end < 29 && bytes[end] != 0) {
            int c = bytes[end++] & 255;
            if (c < 32 || c > 126) return null;
        }
        return new Control(stage, sender, ref, new String(bytes,17,end-17,StandardCharsets.US_ASCII));
    }
    synchronized void opened(long now) {
        nextHello = now + 5000 + random.nextInt(11000);
        quietUntil = now + 1200;
        lastFrame = null;
        previousCarrier = -1;
        busySince = -1;
    }
    synchronized boolean heard(Control frame, long now) {
        if (frame == null || frame.sender == self) return false;
        // Overlapping decoder windows may report the same physical packet more than once.
        if (frame.equals(lastFrame) && now - lastHeard < 1500) return false;
        lastFrame = frame;
        lastHeard = now;
        if (author(frame.reference) == self) {
            if (confirms(frame.stage)) {
                outgoing.remove(frame.reference);
            } else if (frame.stage == MISSING) {
                Outgoing item = outgoing.get(frame.reference);
                if (item != null && item.checks > 0 && !item.missing && now < item.expires) {
                    outgoing.put(frame.reference, new Outgoing(item.message, item.checks, item.retries,
                            true, now + 1700 + random.nextInt(1800), item.expires));
                }
            }
        }
        if (lastAnnouncement == 0 || now - lastAnnouncement >= 30000) {
            nextHello = Math.min(nextHello, now + 1400 + random.nextInt(1600));
        }
        return true;
    }
    synchronized void carrier(long now) {
        busySince = now;
        defer(now);
    }

    private void defer(long now) { quietUntil = Math.max(quietUntil, now + 1150); }

    synchronized void carrier(int bin, long now) {
        if (bin < 0 || previousCarrier < 0 || Math.abs(previousCarrier - bin) > 1) {
            previousCarrier = bin;
            carrierChangedAt = now;
        }
        if (bin < 0) return;
        if (busySince < 0 || now - lastCarrierSample > 1150) busySince = now;
        lastCarrierSample = now;
        // Narrow hopping bins may still be interference. Real packets reset this window.
        if (now - carrierChangedAt < 440 && now - busySince < UNDECODED_CARRIER_LIMIT) defer(now);
    }
    synchronized void receipt(long id, int stage, long now) {
        if (!member(author(id)) || author(id) == self || !confirms(stage)) return;
        Pending old = receipts.get(id);
        if (old != null && confirms(old.stage) && old.stage >= stage && old.expires > now) return;
        queueReceipt(id, stage, 3, now);
    }

    synchronized void reply(long id, int knownStage, long now) {
        if (!member(author(id)) || author(id) == self) return;
        Pending prior = receipts.get(id);
        int stage = knownStage;
        if (prior != null && confirms(prior.stage) && now < prior.expires) {
            stage = confirms(stage) ? Math.max(stage, prior.stage) : prior.stage;
        }
        if (prior != null && prior.stage == stage && prior.due <= now + 1800 && prior.attempts < prior.limit
                && now < prior.expires) return;
        queueReceipt(id, stage, 1, now);
    }

    synchronized void duplicate(long id, long now) {
        Pending prior = receipts.get(id);
        if (prior == null || !confirms(prior.stage)) return;
        if (prior.attempts >= prior.limit && now >= prior.due) reply(id, prior.stage, now);
    }

    private void queueReceipt(long id, int stage, int limit, long now) {
        if (!receipts.containsKey(id) && receipts.size() >= MAX_PENDING) {
            receipts.remove(receipts.keySet().iterator().next());
        }
        receipts.put(id, new Pending(stage, 0, limit, now + 1200 + random.nextInt(850), now + EXPIRY));
    }

    synchronized void sent(Message message, long now) {
        if (author(message.id) != self) return;
        if (outgoing.size() >= MAX_PENDING) outgoing.remove(outgoing.keySet().iterator().next());
        outgoing.put(message.id, new Outgoing(message, 0, 0, false,
                now + 18_000 + random.nextInt(6000), now + RECOVERY_WINDOW));
    }

    synchronized Action next(long now) {
        if (now < quietUntil) return null;
        for (Iterator<Map.Entry<Long, Pending>> i = receipts.entrySet().iterator(); i.hasNext();) {
            var item = i.next();
            Pending pending = item.getValue();
            if (now >= pending.expires) {
                i.remove();
            } else if (pending.attempts < pending.limit && now >= pending.due) {
                return new Control(pending.stage, self, item.getKey(), alias);
            }
        }
        for (Iterator<Outgoing> i = outgoing.values().iterator(); i.hasNext();) {
            Outgoing item = i.next();
            if (now >= item.expires || item.retries == MAX_RETRIES && item.checks >= MAX_CHECKS) {
                i.remove();
                continue;
            }
            if (now < item.due) continue;
            if (item.retries < MAX_RETRIES && (item.missing || item.checks >= MAX_CHECKS)) {
                return new Retry(item.message, item.retries + 1);
            }
            return new Control(CHECK, self, item.message.id, alias);
        }
        return now >= nextHello ? new Control(HELLO, self, 0, alias) : null;
    }

    synchronized boolean stillNeeded(Action action) {
        if (action instanceof Retry retry) return outgoing.containsKey(retry.message.id);
        Control control = (Control) action;
        if (control.stage == CHECK) return outgoing.containsKey(control.reference);
        if (control.stage == HELLO) return true;
        Pending current = receipts.get(control.reference);
        return current != null && current.stage == control.stage;
    }

    synchronized void finished(Action action, boolean transmitted, long now) {
        quietUntil = now + 1250 + random.nextInt(1000);
        if (action instanceof Retry retry) {
            Outgoing item = outgoing.get(retry.message.id);
            if (item == null) return;
            outgoing.put(retry.message.id, transmitted
                    ? new Outgoing(item.message, 0, retry.attempt, false, now + 16_000 + random.nextInt(5000), item.expires)
                    : new Outgoing(item.message, item.checks, item.retries, item.missing,
                            now + 2500 + random.nextInt(2500), item.expires));
            return;
        }
        Control frame = (Control) action;
        if (transmitted) lastAnnouncement = now;
        if (transmitted || frame.stage == HELLO) nextHello = now + 30_000 + random.nextInt(15_000);
        if (frame.stage == CHECK) {
            Outgoing item = outgoing.get(frame.reference);
            if (item != null) {
                outgoing.put(frame.reference, new Outgoing(item.message, item.checks + (transmitted ? 1 : 0),
                        item.retries, item.missing, now + (transmitted ? 13_000 : 2500) + random.nextInt(4000),
                        item.expires));
            }
            return;
        }
        Pending pending = receipts.get(frame.reference);
        if (pending != null && pending.stage == frame.stage) {
            receipts.put(frame.reference, new Pending(pending.stage, pending.attempts + (transmitted ? 1 : 0),
                    pending.limit, now + (transmitted ? 14000 : 2000) + random.nextInt(5000), pending.expires));
        }
    }
}
