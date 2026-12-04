package app.mayak.transfer;

enum SoundProfile {
    FAST(0, "Быстрый", "Слышимые тоны · для быстрой передачи вблизи"),
    ROBUST(1, "Устойчивый", "Слышимые тоны держатся дольше · для сложного приёма"),
    QUIET(2, "Тихий", "18–18,7 кГц · некоторые люди слышат эти тоны"),
    ULTRA(4, "Ультра", "Основная полоса 20,63–21,33 кГц · частоту отправки можно повысить");

    final int nativeId;
    final String label;
    final String hint;

    SoundProfile(int nativeId, String label, String hint) {
        this.nativeId = nativeId;
        this.label = label;
        this.hint = hint;
    }

    // Matching GGWave::encodeSize_samples at 48 kHz, 1024 samples per FFT window.
    // The device test compares this estimate with the length of actual encoded PCM.
    int packetSamples(int packetBytes) {
        return samplesForLength(fixedBand() ? 103 : packetBytes);
    }

    int packetSamples(byte[] packet) {
        if (fixedBand() && Protocol.isShortSoundPacket(packet)) return samplesForLength(Protocol.SHORT_PACKET);
        return packetSamples(packet.length);
    }

    private int samplesForLength(int length) {
        int parity = length < 4 ? 2 : Math.max(4, 2 * (length / 5));
        int windows;
        if (fixedBand()) {
            windows = (length + parity) * 2 * 3;
        } else {
            int symbols = (length + parity + 3 + 2) / 3;
            windows = 32 + symbols * (this == FAST ? 3 : 9);
        }
        return windows * 1024;
    }

    boolean fixedBand() { return this == QUIET || this == ULTRA; }
}
