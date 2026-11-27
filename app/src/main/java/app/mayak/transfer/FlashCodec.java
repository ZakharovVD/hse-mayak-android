package app.mayak.transfer;

final class FlashCodec {
    static final int LEAD_ON_MS = 900;
    static final int GAP_MS = 380;
    static final int SHORT_MS = 220;
    static final int LONG_MS = 430;
    static final int WORD_BITS = 16;

    // CRC-8/ATM, polynomial 0x07. The second byte protects the one-byte code.
    static int word(int value) {
        int crc = value & 255;
        for (int i = 0; i < 8; i++) crc = ((crc << 1) ^ ((crc & 0x80) == 0 ? 0 : 0x07)) & 255;
        return (value & 255) << 8 | crc;
    }

    static int duration(int word, int index) {
        return (word & (1 << (WORD_BITS - 1 - index))) == 0 ? SHORT_MS : LONG_MS;
    }

    static final class Decoder {
        private double baseline = Double.NaN;
        private double threshold = 13;
        private double peak;
        private boolean high;
        private long onAt;
        private long offAt;
        private int count = -1;
        private int received;
        private long start;
        private boolean pulse;
        private boolean corrupt;

        int dataBits() { return Math.min(8, Math.max(0, count)); }
        int dataPrefix() { return count <= 8 ? received : received >>> (count - 8); }
        boolean sawPulse() { return pulse; }
        boolean isReceiving() { return count >= 0; }
        boolean corrupt() { return corrupt; }
        long start() { return start; }

        // Luminance is measured inside the reticle; exposure changes outside the reticle
        // are not treated as a message. Process every frame to keep the timebase stable.
        Integer accept(long ms, double level) {
            if (Double.isNaN(baseline)) baseline = level;
            if (count >= 0 && ms - offAt > 1250 && !high) count = -1;
            double diff = level - baseline;
            if (!high && diff >= threshold) {
                high = true;
                pulse = true;
                onAt = ms;
                peak = diff;
                return null;
            }
            if (high) {
                peak = Math.max(peak, diff);
                if (diff >= threshold * .54) return null;
                high = false;
                long width = ms - onAt;
                long off = offAt;
                offAt = ms;
                if (width >= 700 && width <= 1150) {
                    count = 0;
                    received = 0;
                    start = onAt;
                    corrupt = false;
                    threshold = Math.max(11, Math.min(36, peak * .30));
                    return null;
                }
                if (count < 0) return null;
                if (width < 105 || width > 610 || onAt - off < 160 || onAt - off > 780) {
                    corrupt = true;
                    count = -1;
                    return null;
                }
                received = received << 1 | (width >= 325 ? 1 : 0);
                count++;
                if (count == WORD_BITS) {
                    int value = received >>> 8;
                    corrupt = word(value) != received;
                    count = -1;
                    threshold = 13;
                    return corrupt ? null : value;
                }
            } else if (count < 0 || Math.abs(diff) < threshold * .54) {
                // Follow slow ambient drift between pulses, away from the rising edge.
                baseline = baseline * .95 + level * .05;
                if (count < 0) threshold = 13;
            }
            return null;
        }
    }

    private FlashCodec() {}
}
