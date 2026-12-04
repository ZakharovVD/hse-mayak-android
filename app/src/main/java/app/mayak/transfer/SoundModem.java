package app.mayak.transfer;

final class SoundModem {
    static final int SAMPLE_RATE = 48000;
    static {
        System.loadLibrary("mayak_audio");
    }

    static native int create(boolean receive);
    static native void destroy(int handle);
    static native short[] encode(int handle, byte[] packet);
    static native short[] encodeFastest(int handle, byte[] packet);
    static short[] encodeProfile(int handle, byte[] packet, SoundProfile profile) {
        return encodeProfile(handle, packet, profile, SoundTuning.DEFAULT.level());
    }
    static short[] encodeProfile(int handle, byte[] packet, SoundProfile profile, int level) {
        return encodeProfile(handle, packet, profile, level, false);
    }
    static short[] encodeProfile(int handle, byte[] packet, SoundProfile profile, int level, boolean highBand) {
        int format = profile == SoundProfile.ULTRA && highBand ? 6 : profile.nativeId;
        if (profile.fixedBand() && (Protocol.isShortSoundPacket(packet) || ChatLink.isControl(packet))) format++;
        return encodeWithProfile(handle, packet, format, level);
    }
    private static native short[] encodeWithProfile(int handle, byte[] packet, int profile, int level);
    static byte[] decode(int handle, short[] samples, int count) {
        return Protocol.expandSoundPacket(decodeNative(handle, samples, count));
    }
    private static native byte[] decodeNative(int handle, short[] samples, int count);

    private SoundModem() {}
}
