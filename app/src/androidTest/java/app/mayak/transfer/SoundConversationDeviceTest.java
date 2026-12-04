package app.mayak.transfer;

import static org.junit.Assert.*;

import android.Manifest;
import android.content.Context;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.filters.SdkSuppress;
import androidx.test.platform.app.InstrumentationRegistry;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.Random;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
@SdkSuppress(minSdkVersion = 28)
public final class SoundConversationDeviceTest {
    @Test public void foregroundPlaybackInterruptsAnActiveRetryAndThenTheRetryResumes() throws Exception {
        var instrumentation = InstrumentationRegistry.getInstrumentation();
        Context context = instrumentation.getTargetContext();
        instrumentation.getUiAutomation().grantRuntimePermission(context.getPackageName(), Manifest.permission.RECORD_AUDIO);
        var link = new ChatLink(100, "Android", new Random(7));
        var id = link.newMessage();
        var missed = new Protocol.Payload(Protocol.Kind.TEXT, "Старое", new byte[Protocol.MAX_SOUND]);
        var fresh = new Protocol.Payload(Protocol.Kind.TEXT, "Новое", new byte[]{'N'});
        long now = SystemClock.uptimeMillis();
        link.sent(new ChatLink.Message(missed, SoundProfile.FAST, SoundTuning.DEFAULT, id), now - 60_000);
        link.finished(new ChatLink.Control(ChatLink.CHECK, link.self, id, "Android"), true, now - 22_000);
        link.heard(new ChatLink.Control(ChatLink.MISSING, link.self ^ 1, id, "Peer"), now - 10_000);

        var sessionRef = new AtomicReference<HardwareSession>();
        var failure = new AtomicReference<String>();
        var readyToPlay = new CountDownLatch(1);
        var freshSent = new CountDownLatch(1);
        var retryResumed = new CountDownLatch(1);
        var foregroundAt = new AtomicLong();
        var latency = new AtomicLong();
        var backgroundAttempts = new AtomicInteger();
        Handler main = new Handler(Looper.getMainLooper());
        HardwareSession.Events events = new HardwareSession.Events() {
            @Override public void qr(Bitmap bitmap) {}
            @Override public void progress(int current, int total, String label) {}
            @Override public void audio(float[] levels, float volume, float noise) {}
            @Override public void optical(float contrast, boolean pulse, int count, int prefix, boolean corrupted) {}
            @Override public void received(Protocol.Payload payload, long millis) {}
            @Override public void finished() {}
            @Override public void error(String message) { failure.set(message); }
            @Override public void conversationSendError(String message) { failure.set(message); }
            @Override public void service(String label) {
                if (label == null || !label.startsWith("Досылаю сообщение")) return;
                if (backgroundAttempts.incrementAndGet() == 1) {
                    main.postDelayed(() -> {
                        foregroundAt.set(SystemClock.uptimeMillis());
                        if (!sessionRef.get().sendConversation(fresh, SoundProfile.FAST)) {
                            failure.set("The foreground message was rejected");
                        }
                    }, 500);
                } else {
                    if (freshSent.getCount() != 0) failure.set("The retry took precedence");
                    if (!label.endsWith("1/2")) failure.set("The interruption consumed a retry");
                    retryResumed.countDown();
                }
            }
            @Override public void playbackPosition(ChatPlayback.Position position) {
                if (position.played() > 0 && readyToPlay.getCount() != 0) {
                    latency.set(SystemClock.uptimeMillis() - foregroundAt.get());
                    readyToPlay.countDown();
                }
            }
            @Override public void conversationSent(Protocol.Payload payload, long messageId) {
                if (payload == fresh) freshSent.countDown();
                else failure.set("Background playback created an outgoing bubble");
            }
        };
        try (HardwareSession session = new HardwareSession(context, events)) {
            sessionRef.set(session);
            session.startSoundConversation(new Protocol.SoundInbox(), link);
            assertTrue(failure.get(), readyToPlay.await(10, TimeUnit.SECONDS));
            assertTrue("Foreground playback started after " + latency.get() + " ms", latency.get() < 3000);
            assertTrue(failure.get(), freshSent.await(10, TimeUnit.SECONDS));
            assertTrue(failure.get(), retryResumed.await(10, TimeUnit.SECONDS));
            assertNull(failure.get());
        } finally {
            main.removeCallbacksAndMessages(null);
        }
    }

    @Test public void microphoneResumesAfterPlaybackAndCanSendAgain() throws Exception {
        var instrumentation = InstrumentationRegistry.getInstrumentation();
        Context context = instrumentation.getTargetContext();
        instrumentation.getUiAutomation().grantRuntimePermission(context.getPackageName(), Manifest.permission.RECORD_AUDIO);
        CountDownLatch listening = new CountDownLatch(1);
        CountDownLatch sent = new CountDownLatch(2);
        CountDownLatch resumed = new CountDownLatch(2);
        AtomicBoolean justSent = new AtomicBoolean();
        AtomicReference<String> failure = new AtomicReference<>();
        HardwareSession.Events events = new HardwareSession.Events() {
            @Override public void qr(Bitmap bitmap) {}
            @Override public void progress(int current, int total, String label) {}
            @Override public void audio(float[] levels, float volume, float noise) {}
            @Override public void optical(float contrast, boolean pulse, int count, int prefix, boolean corrupted) {}
            @Override public void received(Protocol.Payload payload, long millis) {}
            @Override public void finished() {}
            @Override public void error(String message) { failure.set(message); }
            @Override public void conversationSendError(String message) { failure.set(message); }
            @Override public void conversationSent(Protocol.Payload payload) {
                justSent.set(true);
                sent.countDown();
            }
            @Override public void conversation(boolean sending, String status) {
                if (sending) return;
                listening.countDown();
                if (justSent.getAndSet(false)) resumed.countDown();
            }
        };
        Protocol.Payload first = new Protocol.Payload(Protocol.Kind.TEXT, "Сообщение", new byte[]{'A'});
        Protocol.Payload second = new Protocol.Payload(Protocol.Kind.TEXT, "Сообщение", new byte[]{'B'});
        try (HardwareSession session = new HardwareSession(context, events)) {
            session.startSoundConversation();
            assertTrue(failure.get(), listening.await(8, TimeUnit.SECONDS));
            assertTrue(session.sendConversation(first, SoundProfile.FAST));
            assertFalse(session.sendConversation(second, SoundProfile.FAST));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (resumed.getCount() == 2 && failure.get() == null && System.nanoTime() < deadline) {
                Thread.sleep(25);
            }
            assertNull(failure.get());
            assertEquals(1, resumed.getCount());
            assertTrue(session.sendConversation(second, SoundProfile.FAST));
            assertTrue(failure.get(), sent.await(10, TimeUnit.SECONDS));
            assertTrue(failure.get(), resumed.await(5, TimeUnit.SECONDS));
            assertNull(failure.get());
        }
    }
}
