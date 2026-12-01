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
    static native byte[] decode(int handle, short[] samples, int count);

    private SoundModem() {}
}
