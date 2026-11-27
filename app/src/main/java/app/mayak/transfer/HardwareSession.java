package app.mayak.transfer;

import android.content.Context;
import android.graphics.Bitmap;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Size;
import androidx.annotation.NonNull;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.FocusMeteringAction;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.Preview;
import androidx.camera.core.resolutionselector.ResolutionSelector;
import androidx.camera.core.resolutionselector.ResolutionStrategy;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.LifecycleOwner;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.EncodeHintType;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.ReaderException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.EnumMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

final class HardwareSession implements AutoCloseable {
    interface Events {
        void qr(Bitmap bitmap);
        void progress(int current, int total, String label);
        void audio(float[] levels, float volume, float noise);
        void optical(float contrast, boolean pulse, int count, int prefix, boolean corrupted);
        void received(Protocol.Payload payload, long millis);
        void finished();
        void error(String message);
    }

    private static final int RATE = SoundModem.SAMPLE_RATE;
    private final Context context;
    private final Events events;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService work = Executors.newSingleThreadExecutor();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean finished = new AtomicBoolean();
    private final Object audioLock = new Object();
    private AudioRecord capture;
    private AudioTrack playback;
    private ProcessCameraProvider provider;
    private Preview preview;
    private ImageAnalysis analysis;
    private volatile long receiveStarted;
    private long lastUpdate;
    private byte[] luminance;

    HardwareSession(Context context, Events events) {
        this.context = context;
        this.events = events;
    }

    private boolean active() {
        return !closed.get() && !finished.get() && !Thread.currentThread().isInterrupted();
    }

    private void post(Runnable update) {
        main.post(() -> { if (!closed.get()) update.run(); });
    }

    private void fail(String message) {
        if (finished.compareAndSet(false, true)) post(() -> events.error(message));
    }

    private void deliver(Protocol.Payload payload, long elapsed) {
        if (finished.compareAndSet(false, true)) post(() -> events.received(payload, Math.max(1, elapsed)));
    }

    private void end() {
        if (finished.compareAndSet(false, true)) post(events::finished);
    }

    static String torchId(Context context) {
        try {
            CameraManager manager = context.getSystemService(CameraManager.class);
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics c = manager.getCameraCharacteristics(id);
                if (Boolean.TRUE.equals(c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE)) &&
                        Integer.valueOf(CameraCharacteristics.LENS_FACING_BACK).equals(c.get(CameraCharacteristics.LENS_FACING))) return id;
            }
        } catch (Exception ignored) {
            return null;
        }
        return null;
    }

    void sendQr(Protocol.Payload payload) {
        work.execute(() -> {
            try {
                List<byte[]> frames = Protocol.frames(payload, Protocol.QR_CHUNK);
                QRCodeWriter writer = new QRCodeWriter();
                List<BitMatrix> codes = new ArrayList<>(frames.size());
                EnumMap<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
                hints.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M);
                hints.put(EncodeHintType.MARGIN, 4);
                for (byte[] frame : frames) {
                    if (!active()) return;
                    codes.add(writer.encode(Protocol.qrText(frame), com.google.zxing.BarcodeFormat.QR_CODE,
                            0, 0, hints));
                }
                long started = SystemClock.uptimeMillis();
                int index = 0;
                do {
                    BitMatrix code = codes.get(index);
                    Bitmap bitmap = bitmap(code, 4);
                    int current = index + 1;
                    post(() -> {
                        events.qr(bitmap);
                        events.progress(current, frames.size(), "Кадр " + current + " из " + frames.size());
                    });
                    if (codes.size() == 1) {
                        Thread.sleep(180_000);
                        break;
                    }
                    index = (index + 1) % codes.size();
                    Thread.sleep(175);
                } while (active() && SystemClock.uptimeMillis() - started < 180_000);
                if (active()) end();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                fail("Не удалось показать QR-коды. Выберите файл меньшего размера.");
            }
        });
    }

    static Bitmap bitmap(BitMatrix code, int scale) {
        int width = code.getWidth() * scale;
        int height = code.getHeight() * scale;
        int[] pixels = new int[width * height];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                pixels[y * width + x] = code.get(x / scale, y / scale) ? 0xff000000 : 0xffffffff;
            }
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.RGB_565);
    }

    void receiveCamera(LifecycleOwner owner, PreviewView surface, Channel channel) {
        Protocol.Assembly assembler = new Protocol.Assembly(Protocol.QR_CHUNK, Protocol.MAX_FILE);
        QRCodeReader reader = new QRCodeReader();
        FlashCodec.Decoder optical = new FlashCodec.Decoder();
        var ready = ProcessCameraProvider.getInstance(context);
        ready.addListener(() -> {
            if (!active()) return;
            try {
                provider = ready.get();
                ResolutionSelector resolution = new ResolutionSelector.Builder().setResolutionStrategy(
                        new ResolutionStrategy(new Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)).build();
                preview = new Preview.Builder().setResolutionSelector(resolution).build();
                preview.setSurfaceProvider(surface.getSurfaceProvider());
                analysis = new ImageAnalysis.Builder()
                        .setResolutionSelector(resolution)
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                        .build();
                analysis.setAnalyzer(work, image -> {
                    try {
                        if (!active()) return;
                        if (channel == Channel.QR) readQr(image, reader, assembler);
                        else readFlash(image, optical);
                    } catch (IllegalArgumentException damaged) {
                        fail("Данные не прошли проверку целостности. Попросите начать передачу заново.");
                    } finally {
                        image.close();
                    }
                });
                receiveStarted = SystemClock.uptimeMillis();
                Camera camera = provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis);
                surface.setOnClickListener(view -> {
                    var point = surface.getMeteringPointFactory().createPoint(surface.getWidth() / 2f, surface.getHeight() / 2f);
                    camera.getCameraControl().startFocusAndMetering(new FocusMeteringAction.Builder(point,
                            FocusMeteringAction.FLAG_AF).setAutoCancelDuration(3, TimeUnit.SECONDS).build());
                });
                events.progress(0, 0, channel == Channel.QR ? "Камера готова · ждём QR-код" : "Камера готова · ждём вспышку");
            } catch (Exception e) {
                fail("Камера недоступна. Проверьте разрешение и закройте другие приложения с камерой.");
            }
        }, ContextCompat.getMainExecutor(context));
    }

    private void readQr(ImageProxy image, QRCodeReader reader, Protocol.Assembly assembler) {
        long now = SystemClock.uptimeMillis();
        if (now - lastUpdate < 45) return;
        lastUpdate = now;
        ImageProxy.PlaneProxy y = image.getPlanes()[0];
        ByteBuffer source = y.getBuffer();
        int side = Math.min(image.getWidth(), image.getHeight()) * 9 / 10;
        int top = (image.getHeight() - side) / 2;
        int left = (image.getWidth() - side) / 2;
        if (luminance == null || luminance.length != side * side) luminance = new byte[side * side];
        ByteBuffer cursor = source.duplicate();
        for (int row = 0; row < side; row++) {
            int offset = source.position() + (top + row) * y.getRowStride() + left * y.getPixelStride();
            if (y.getPixelStride() == 1) {
                cursor.position(offset);
                cursor.get(luminance, row * side, side);
            } else {
                for (int col = 0; col < side; col++) luminance[row * side + col] = source.get(offset + col * y.getPixelStride());
            }
        }
        try {
            String text = reader.decode(new BinaryBitmap(new HybridBinarizer(
                    new PlanarYUVLuminanceSource(luminance, side, side, 0, 0, side, side, false))),
                    java.util.Collections.singletonMap(DecodeHintType.TRY_HARDER, true)).getText();
            accept(assembler, Protocol.readQr(text), "Собираем файл");
        } catch (ReaderException ignored) {
            // A blurred or absent code is a normal camera frame.
        }
    }

    private void readFlash(ImageProxy image, FlashCodec.Decoder decoder) {
        var y = image.getPlanes()[0];
        ByteBuffer source = y.getBuffer();
        int cx = image.getWidth() / 2;
        int cy = image.getHeight() / 2;
        int radius = Math.min(cx, cy) / 8;
        if (radius < 4) return;
        // The torch may occupy only a few pixels. A small peak cluster is more useful than full-frame exposure.
        int peak = 0;
        int samples = 0;
        int sum = 0;
        for (int row = cy - radius; row <= cy + radius; row += 2) {
            for (int col = cx - radius; col <= cx + radius; col += 2) {
                int light = luma(source, y, col, row);
                peak = Math.max(peak, light);
                sum += light;
                samples++;
            }
        }
        int background = (luma(source, y, cx - 2 * radius, cy) + luma(source, y, cx + 2 * radius, cy)
                + luma(source, y, cx, cy - 2 * radius) + luma(source, y, cx, cy + 2 * radius)) / 4;
        double contrast = peak * .75 + (sum / (double) samples) * .25 - background;
        long ms = image.getImageInfo().getTimestamp() / 1_000_000;
        Integer value = decoder.accept(ms, contrast);
        long now = SystemClock.uptimeMillis();
        if (now - lastUpdate > 145 || value != null) {
            lastUpdate = now;
            int count = decoder.dataBits();
            int prefix = decoder.dataPrefix();
            boolean seen = decoder.sawPulse();
            boolean corrupt = decoder.corrupt();
            post(() -> events.optical((float) contrast, seen, count, prefix, corrupt));
        }
        if (value != null) {
            deliver(new Protocol.Payload(Protocol.Kind.CODE, "Код", new byte[]{value.byteValue()}), now - receiveStarted);
        }
    }

    private static int luma(ByteBuffer bytes, ImageProxy.PlaneProxy y, int col, int row) {
        return bytes.get(bytes.position() + row * y.getRowStride() + col * y.getPixelStride()) & 255;
    }

    private void accept(Protocol.Assembly assembler, byte[] packet, String label) {
        int before = assembler.received();
        Protocol.Payload result = assembler.accept(packet);
        int accepted = assembler.received();
        long now = SystemClock.uptimeMillis();
        if (accepted > before) {
            final int total = assembler.total();
            post(() -> events.progress(accepted, total, label));
        }
        if (result != null) deliver(result, now - receiveStarted);
    }

    void sendSound(Protocol.Payload data) {
        work.execute(() -> {
            AudioTrack player = null;
            int handle = -1;
            try {
                handle = SoundModem.create(false);
                List<short[]> waveforms = new ArrayList<>();
                for (byte[] packet : Protocol.frames(data, Protocol.AUDIO_CHUNK)) {
                    if (!active()) return;
                    short[] wave = SoundModem.encode(handle, packet);
                    if (wave == null) throw new IllegalStateException("Кодирование звука");
                    waveforms.add(wave);
                }
                AudioFormat format = new AudioFormat.Builder().setSampleRate(RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build();
                int minimum = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
                player = new AudioTrack.Builder().setAudioFormat(format)
                        .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
                        .setBufferSizeInBytes(Math.max(minimum, 4096)).setTransferMode(AudioTrack.MODE_STREAM).build();
                synchronized (audioLock) {
                    if (!active()) return;
                    playback = player;
                    player.play();
                }
                post(() -> events.progress(0, waveforms.size(), "Воспроизводим тоны"));
                long start = SystemClock.elapsedRealtime();
                short[] gap = new short[RATE / 2];
                do {
                    for (int i = 0; i < waveforms.size() && active(); i++) {
                        short[] wave = waveforms.get(i);
                        int number = i + 1;
                        post(() -> events.progress(number, waveforms.size(), "Звучит блок " + number + " из " + waveforms.size()));
                        for (int offset = 0; offset < wave.length && active();) {
                            int count = Math.min(2048, wave.length - offset);
                            int written = player.write(wave, offset, count, AudioTrack.WRITE_BLOCKING);
                            if (written <= 0 && active()) throw new IllegalStateException("Аудиовыход остановился");
                            if (written <= 0) break;
                            if (SystemClock.uptimeMillis() - lastUpdate > 100) meter(wave, offset, written, 0);
                            offset += written;
                        }
                        if (active()) player.write(gap, 0, gap.length, AudioTrack.WRITE_BLOCKING);
                    }
                } while (active() && SystemClock.elapsedRealtime() - start < 160_000);
                if (active()) end();
            } catch (RuntimeException | LinkageError e) {
                fail("Не удалось запустить звук. Проверьте аудиовыход телефона.");
            } finally {
                synchronized (audioLock) {
                    playback = null;
                    if (player != null) player.release();
                }
                if (handle >= 0) SoundModem.destroy(handle);
            }
        });
    }

    @android.annotation.SuppressLint("MissingPermission")
    void receiveSound() {
        work.execute(() -> {
            AudioRecord recorder = null;
            int handle = -1;
            try {
                handle = SoundModem.create(true);
                if (handle < 0) throw new IllegalStateException("Инициализация модема");
                int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                AudioManager manager = context.getSystemService(AudioManager.class);
                int source = "true".equals(manager.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED)) ?
                        MediaRecorder.AudioSource.UNPROCESSED : MediaRecorder.AudioSource.VOICE_RECOGNITION;
                recorder = new AudioRecord.Builder().setAudioSource(source)
                        .setAudioFormat(new AudioFormat.Builder().setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                        .setBufferSizeInBytes(Math.max(min * 2, 8192)).build();
                synchronized (audioLock) {
                    if (!active()) return;
                    capture = recorder;
                    recorder.startRecording();
                    receiveStarted = SystemClock.uptimeMillis();
                }
                post(() -> events.progress(0, 0, "Микрофон включён · слушаем тоны"));
                Protocol.Assembly assembler = new Protocol.Assembly(Protocol.AUDIO_CHUNK, Protocol.MAX_SOUND);
                short[] samples = new short[2048];
                float noise = .01f;
                while (active()) {
                    int count = recorder.read(samples, 0, samples.length, AudioRecord.READ_BLOCKING);
                    if (count <= 0) {
                        if (active()) fail("Микрофон прервал запись. Запустите приём снова.");
                        return;
                    }
                    byte[] frame = SoundModem.decode(handle, samples, count);
                    if (frame != null) accept(assembler, frame, "Декодируем");
                    float rms = volume(samples, 0, count);
                    if (assembler.received() == 0) noise = Math.min(rms, noise * .94f + rms * .06f);
                    if (SystemClock.uptimeMillis() - lastUpdate > 125) meter(samples, 0, count, noise);
                }
            } catch (IllegalArgumentException damaged) {
                fail("Звуковые данные не прошли проверку. Попробуйте передать ещё раз.");
            } catch (RuntimeException | LinkageError e) {
                fail("Микрофон недоступен. Проверьте разрешение и закройте другие приложения с записью.");
            } finally {
                synchronized (audioLock) {
                    capture = null;
                    if (recorder != null) recorder.release();
                }
                if (handle >= 0) SoundModem.destroy(handle);
            }
        });
    }

    private void meter(short[] source, int offset, int length, float noise) {
        lastUpdate = SystemClock.uptimeMillis();
        int bins = 32;
        float[] wave = new float[bins];
        for (int i = 0; i < bins; i++) {
            int start = offset + i * length / bins;
            int end = offset + (i + 1) * length / bins;
            wave[i] = volume(source, start, end - start);
        }
        float rms = volume(source, offset, length);
        post(() -> events.audio(wave, rms, noise));
    }

    private static float volume(short[] source, int offset, int length) {
        if (length == 0) return 0;
        double energy = 0;
        for (int i = offset; i < offset + length; i++) energy += (double) source[i] * source[i];
        return (float) Math.min(1, Math.sqrt(energy / length) / 6500);
    }

    void sendFlash(byte code, boolean probe) {
        work.execute(() -> {
            CameraManager camera = context.getSystemService(CameraManager.class);
            String id = torchId(context);
            if (id == null) { fail("Фонарик недоступен на этом устройстве."); return; }
            boolean success = false;
            try {
                if (!active()) return;
                if (probe) {
                    pulse(camera, id, 440);
                } else {
                    int word = FlashCodec.word(code);
                    Thread.sleep(FlashCodec.GAP_MS);
                    pulse(camera, id, FlashCodec.LEAD_ON_MS);
                    for (int i = 0; i < FlashCodec.WORD_BITS && active(); i++) {
                        pulse(camera, id, FlashCodec.duration(word, i));
                        int sent = i + 1;
                        post(() -> events.progress(Math.min(8, sent), 8, sent <= 8 ?
                                "Передано " + sent + " из 8 бит" : "Передаём контрольную сумму"));
                    }
                }
                success = active();
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } catch (Exception badTorch) {
                fail("Не удалось включить фонарик. Закройте другие приложения с камерой.");
            } finally {
                try { camera.setTorchMode(id, false); } catch (Exception ignored) {}
            }
            if (success) end();
        });
    }

    private static void pulse(@NonNull CameraManager camera, String id, int length) throws Exception {
        camera.setTorchMode(id, true);
        Thread.sleep(length);
        camera.setTorchMode(id, false);
        Thread.sleep(FlashCodec.GAP_MS);
    }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        main.removeCallbacksAndMessages(null);
        if (analysis != null) analysis.clearAnalyzer();
        if (provider != null && preview != null && analysis != null) provider.unbind(preview, analysis);
        synchronized (audioLock) {
            if (capture != null) {
                try { capture.stop(); } catch (IllegalStateException ignored) {}
            }
            if (playback != null) {
                try { playback.pause(); playback.flush(); } catch (IllegalStateException ignored) {}
            }
        }
        work.shutdownNow();
    }
}
