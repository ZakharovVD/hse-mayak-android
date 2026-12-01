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
import java.util.Collections;
import java.util.List;
import java.util.EnumMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;

final class HardwareSession implements AutoCloseable {
    interface Events {
        void qr(Bitmap bitmap);
        void progress(int current, int total, String label);
        void audio(float[] levels, float volume, float noise);
        void optical(float contrast, boolean pulse, int count, int prefix, boolean corrupted);
        void received(Protocol.Payload payload, long millis);
        void finished();
        void error(String message);
        default void lane(Protocol.Carrier carrier, boolean available, String message) {}
        default void hybridProgress(int qr, int sound) {}
        default void hybridRecovery(int blocks) {}
        default void hybridProgress(int qr, int sound, int total, int recovered) {
            progress(qr + sound, total, "Собираем данные");
            hybridProgress(qr, sound);
            if (recovered > 0) hybridRecovery(recovered);
        }
    }

    private static final int RATE = SoundModem.SAMPLE_RATE;
    private static final long HYBRID_WINDOW_MS = 180_000;
    private final Context context;
    private final Events events;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService work = Executors.newSingleThreadExecutor();
    private final ExecutorService audioWork = Executors.newSingleThreadExecutor();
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
    private long lastQrUpdate;
    private byte[] luminance;
    private int lanesEnded, laneFailures;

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

    void sendQr(Protocol.Payload payload) { playQr(payload, null, 0); }

    void sendHybrid(Protocol.Payload payload) {
        Protocol.HybridFrames frames = new Protocol.HybridFrames(payload);
        long deadline = SystemClock.uptimeMillis() + HYBRID_WINDOW_MS;
        playQr(null, frames, deadline);
        playSound(null, frames, deadline);
    }

    private void playQr(Protocol.Payload payload, Protocol.HybridFrames hybrid, long deadline) {
        work.execute(() -> {
            try {
                List<byte[]> frames = hybrid == null ? Protocol.frames(payload, Protocol.QR_CHUNK) : hybrid.qr();
                Function<byte[], String> text = hybrid == null ? Protocol::qrText : Protocol::hybridQrText;
                QRCodeWriter writer = new QRCodeWriter();
                List<BitMatrix> codes = new ArrayList<>(frames.size());
                EnumMap<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
                hints.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M);
                hints.put(EncodeHintType.MARGIN, 4);
                for (byte[] frame : frames) {
                    if (!active()) return;
                    codes.add(writer.encode(text.apply(frame), com.google.zxing.BarcodeFormat.QR_CODE,
                            0, 0, hints));
                }
                long started = SystemClock.uptimeMillis();
                long stop = hybrid == null ? started + 180_000 : deadline;
                int index = 0;
                do {
                    BitMatrix code = codes.get(index);
                    Bitmap bitmap = bitmap(code, 4);
                    int current = index + 1;
                    post(() -> {
                        events.qr(bitmap);
                        String label = "Кадр " + current + " из " + frames.size();
                        if (hybrid == null) events.progress(current, frames.size(), label);
                        else events.lane(Protocol.Carrier.QR, true, label);
                    });
                    if (codes.size() == 1) {
                        Thread.sleep(Math.max(0, stop - SystemClock.uptimeMillis()));
                        break;
                    }
                    index = (index + 1) % codes.size();
                    Thread.sleep(175);
                } while (active() && SystemClock.uptimeMillis() < stop);
                if (active()) {
                    if (hybrid == null) end();
                    else finishLane(Protocol.Carrier.QR, null);
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                laneError(hybrid != null, Protocol.Carrier.QR, "Не удалось показать QR-коды.");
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
        listenCamera(owner, surface, channel, null);
    }

    void receiveHybrid(LifecycleOwner owner, PreviewView surface) {
        Protocol.HybridAssembly shared = new Protocol.HybridAssembly();
        receiveStarted = SystemClock.uptimeMillis();
        try {
            listenCamera(owner, surface, Channel.HYBRID, shared);
        } catch (RuntimeException cameraFailure) {
            finishLane(Protocol.Carrier.QR, "Камера недоступна.");
        }
        listenSound(shared);
    }

    private void listenCamera(LifecycleOwner owner, PreviewView surface, Channel channel, Protocol.HybridAssembly hybrid) {
        Consumer<String> decoded;
        if (hybrid == null) {
            Protocol.Assembly assembler = new Protocol.Assembly(Protocol.QR_CHUNK, Protocol.MAX_FILE);
            decoded = text -> accept(assembler, Protocol.readQr(text), "Собираем файл");
        } else {
            decoded = text -> acceptHybrid(hybrid, Protocol.readHybridQr(text), Protocol.Carrier.QR);
        }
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
                        if (channel != Channel.FLASH) readQr(image, reader, decoded);
                        else readFlash(image, optical);
                    } catch (IllegalArgumentException damaged) {
                        fail("Данные не прошли проверку целостности. Попросите начать передачу заново.");
                    } finally {
                        image.close();
                    }
                });
                if (hybrid == null) receiveStarted = SystemClock.uptimeMillis();
                Camera camera = provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis);
                surface.setOnClickListener(view -> {
                    var point = surface.getMeteringPointFactory().createPoint(surface.getWidth() / 2f, surface.getHeight() / 2f);
                    camera.getCameraControl().startFocusAndMetering(new FocusMeteringAction.Builder(point,
                            FocusMeteringAction.FLAG_AF).setAutoCancelDuration(3, TimeUnit.SECONDS).build());
                });
                if (hybrid == null) {
                    events.progress(0, 0, channel == Channel.QR ? "Камера готова · ждём QR-код" : "Камера готова · ждём вспышку");
                } else {
                    events.lane(Protocol.Carrier.QR, true, "Камера готова");
                }
            } catch (Exception e) {
                if (analysis != null) analysis.clearAnalyzer();
                laneError(hybrid != null, Protocol.Carrier.QR, "Камера недоступна. Проверьте разрешение и закройте другие приложения с камерой.");
            }
        }, ContextCompat.getMainExecutor(context));
    }

    private void readQr(ImageProxy image, QRCodeReader reader, Consumer<String> decoded) {
        long now = SystemClock.uptimeMillis();
        if (now - lastQrUpdate < 45) return;
        lastQrUpdate = now;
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
            decoded.accept(text);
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

    private void acceptHybrid(Protocol.HybridAssembly assembler, byte[] packet, Protocol.Carrier carrier) {
        synchronized (assembler) {
            if (!active()) return;
            try {
                Protocol.HybridUpdate update = assembler.accept(packet, carrier);
                if (update == null) return;
                post(() -> events.hybridProgress(update.qr(), update.sound(), update.total(), update.recovered()));
                if (update.payload() != null) deliver(update.payload(), SystemClock.uptimeMillis() - receiveStarted);
            } catch (IllegalArgumentException damaged) {
                fail("Данные не прошли проверку SHA-256. Начните передачу заново.");
            }
        }
    }

    private void laneError(boolean hybrid, Protocol.Carrier carrier, String message) {
        if (hybrid) finishLane(carrier, message);
        else fail(message);
    }

    private synchronized void finishLane(Protocol.Carrier carrier, String message) {
        if (!active()) return;
        if (message != null) {
            laneFailures++;
            post(() -> events.lane(carrier, false, message));
        }
        if (++lanesEnded == 2) {
            if (laneFailures == 2) fail("QR и звук недоступны. Проверьте оба канала и повторите.");
            else end();
        }
    }

    void sendSound(Protocol.Payload data) { playSound(data, null, 0); }

    private void playSound(Protocol.Payload data, Protocol.HybridFrames hybrid, long deadline) {
        (hybrid == null ? work : audioWork).execute(() -> {
            AudioTrack player = null;
            int handle = -1;
            try {
                handle = SoundModem.create(false);
                List<short[]> waveforms = new ArrayList<>();
                List<byte[]> packets = hybrid == null ? Protocol.frames(data, Protocol.AUDIO_CHUNK) : Collections.emptyList();
                for (byte[] packet : packets) {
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
                if (hybrid == null) post(() -> events.progress(0, waveforms.size(), "Воспроизводим тоны"));
                long start = SystemClock.elapsedRealtime();
                short[] gap = new short[RATE / 2];
                int countFrames = hybrid == null ? waveforms.size() : hybrid.count;
                int recoveryCount = hybrid == null ? 0 : hybrid.recoveryCount();
                int soundStep = 0;
                int recoveryIndex = 0;
                int directIndex = countFrames - 1;
                do {
                    for (int i = 0; i < countFrames && active() &&
                            (hybrid == null || SystemClock.uptimeMillis() < deadline); i++) {
                        // Keep direct blocks in the rotation so a short transfer can still finish without QR.
                        boolean repair = recoveryCount > 0 && soundStep++ % 4 < 3;
                        short[] wave;
                        if (hybrid == null) {
                            wave = waveforms.get(i);
                        } else if (repair) {
                            wave = SoundModem.encodeFastest(handle, hybrid.recovery(recoveryIndex));
                            recoveryIndex = (recoveryIndex + 1) % recoveryCount;
                        } else {
                            wave = SoundModem.encodeFastest(handle, hybrid.sound(directIndex));
                            directIndex = directIndex == 0 ? countFrames - 1 : directIndex - 1;
                        }
                        if (wave == null) throw new IllegalStateException("Кодирование звука");
                        int number = i + 1;
                        post(() -> {
                            String label = repair ? "Звучит блок восстановления" : "Звучит блок " + number + " из " + countFrames;
                            if (hybrid == null) events.progress(number, countFrames, label);
                            else events.lane(Protocol.Carrier.SOUND, true, label);
                        });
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
                } while (active() && (hybrid == null ? SystemClock.elapsedRealtime() - start < 160_000 :
                        SystemClock.uptimeMillis() < deadline));
                if (active()) {
                    if (hybrid == null) end();
                    else finishLane(Protocol.Carrier.SOUND, null);
                }
            } catch (RuntimeException | LinkageError e) {
                laneError(hybrid != null, Protocol.Carrier.SOUND, "Не удалось запустить звук. Проверьте аудиовыход телефона.");
            } finally {
                synchronized (audioLock) {
                    playback = null;
                    if (player != null) player.release();
                }
                if (handle >= 0) SoundModem.destroy(handle);
            }
        });
    }

    void receiveSound() { listenSound(null); }

    @android.annotation.SuppressLint("MissingPermission")
    private void listenSound(Protocol.HybridAssembly hybrid) {
        (hybrid == null ? work : audioWork).execute(() -> {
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
                    if (hybrid == null) receiveStarted = SystemClock.uptimeMillis();
                }
                if (hybrid == null) post(() -> events.progress(0, 0, "Микрофон включён · слушаем тоны"));
                else post(() -> events.lane(Protocol.Carrier.SOUND, true, "Микрофон включён"));
                Protocol.Assembly assembler = new Protocol.Assembly(Protocol.AUDIO_CHUNK, Protocol.MAX_SOUND);
                short[] samples = new short[2048];
                float noise = .01f;
                while (active()) {
                    int count = recorder.read(samples, 0, samples.length, AudioRecord.READ_BLOCKING);
                    if (count <= 0) {
                        if (active()) laneError(hybrid != null, Protocol.Carrier.SOUND, "Микрофон прервал запись. Запустите приём снова.");
                        return;
                    }
                    byte[] frame = SoundModem.decode(handle, samples, count);
                    if (frame != null) {
                        if (hybrid == null) accept(assembler, frame, "Декодируем");
                        else acceptHybrid(hybrid, frame, Protocol.Carrier.SOUND);
                    }
                    float rms = volume(samples, 0, count);
                    if (assembler.received() == 0) noise = Math.min(rms, noise * .94f + rms * .06f);
                    if (SystemClock.uptimeMillis() - lastUpdate > 125) meter(samples, 0, count, noise);
                }
            } catch (IllegalArgumentException damaged) {
                fail("Звуковые данные не прошли проверку. Попробуйте передать ещё раз.");
            } catch (RuntimeException | LinkageError e) {
                laneError(hybrid != null, Protocol.Carrier.SOUND, "Микрофон недоступен. Проверьте разрешение и закройте другие приложения с записью.");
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
        audioWork.shutdownNow();
    }
}
