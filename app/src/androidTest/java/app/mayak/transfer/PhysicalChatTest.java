package app.mayak.transfer;

import static org.junit.Assert.*;
import android.app.Instrumentation;
import android.app.KeyguardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Base64;
import android.view.WindowManager;
import android.widget.TextView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;

/** Two real half-duplex chats. ADB supplies the fixture and retrieves observations. */
@RunWith(AndroidJUnit4.class)
public final class PhysicalChatTest implements HardwareSession.Events {
    private record Event(String type, Protocol.Payload data, String detail, long time) {}
    private final LinkedBlockingQueue<Event> events = new LinkedBlockingQueue<>();
    private volatile long lastDelivery, repeatAt;
    private final Protocol.SoundInbox inbox = new Protocol.SoundInbox((sessionId, repeat) -> {
        if (!repeat) {
            lastDelivery = sessionId;
            repeatAt = 0;
        } else if (lastDelivery == sessionId) {
            repeatAt = SystemClock.elapsedRealtime();
        }
    });
    private final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
    private HardwareSession session;
    private MainActivity activity;
    private TextView status;
    private File stop;
    private String token, role;
    private long deadline;
    private volatile boolean backgrounded, focused;

    @Test public void exchange() throws Exception {
        Bundle args = InstrumentationRegistry.getArguments();
        role = args.getString("role");
        Assume.assumeTrue("Run with the chat pair coordinator", role != null);
        assertTrue("Unknown role", "tx".equals(role) || "rx".equals(role));
        token = args.getString("token", "");
        assertTrue(token.matches("[0-9a-f]{32}"));
        JSONArray turns = new JSONArray(new String(Base64.decode(args.getString("script"), Base64.URL_SAFE),
                StandardCharsets.UTF_8));
        assertTrue(turns.length() > 0 && turns.length() <= 16);
        Context context = instrumentation.getTargetContext();
        assertTrue("Unlock the phone", context.getSystemService(PowerManager.class).isInteractive()
                && !context.getSystemService(KeyguardManager.class).isKeyguardLocked());
        File ready = new File(context.getCacheDir(), "link-" + token + ".ready");
        stop = new File(context.getCacheDir(), "link-" + token + ".stop");
        deadline = SystemClock.elapsedRealtime() + 180_000;
        int index = -1;
        try (ActivityScenario<MainActivity> screen = ActivityScenario.launch(MainActivity.class)) {
            screen.onActivity(a -> {
                activity = a;
                a.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                status = new TextView(a);
                status.setGravity(android.view.Gravity.CENTER);
                status.setText("Проверка звукового чата");
                a.setContentView(status);
                focused = a.hasWindowFocus();
                status.getViewTreeObserver().addOnWindowFocusChangeListener(value -> focused = value);
                a.getLifecycle().addObserver((androidx.lifecycle.LifecycleEventObserver) (owner, event) -> {
                    if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) backgrounded = true;
                });
            });
            try {
                long focusDeadline = SystemClock.elapsedRealtime() + 5_000;
                while (!focused && !backgrounded && SystemClock.elapsedRealtime() < focusDeadline) SystemClock.sleep(50);
                assertTrue("Close the notification shade and keep Mayak QA in the foreground", focused && !backgrounded);
                reopen();
                assertTrue("Could not publish readiness", ready.createNewFile());
                emit("ready", new JSONObject());
                for (index = 0; index < turns.length(); index++) exchangeTurn(index, turns.getJSONObject(index));
                quietFor(600);
                emit("dialog_done", new JSONObject().put("turns", index));
            } finally {
                instrumentation.runOnMainSync(() -> { if (session != null) session.close(); });
            }
        } catch (Exception | AssertionError failure) {
            emit("failure", new JSONObject().put("message", "step " + index + ": " + failure));
            throw failure;
        } finally {
            if (ready.exists()) assertTrue(ready.delete());
            if (stop.exists()) assertTrue(stop.delete());
        }
    }

    private void reopen() throws Exception {
        instrumentation.runOnMainSync(() -> {
            if (session != null) session.close();
            session = new HardwareSession(activity, this);
            session.startSoundConversation(inbox);
        });
        expect("listen", 10_000);
    }

    private void exchangeTurn(int index, JSONObject turn) throws Exception {
        boolean sender = role.equals(turn.getString("sender"));
        String label = turn.getString("label");
        String action = turn.getString("action");
        instrumentation.runOnMainSync(() -> status.setText((sender ? "Отправляю · " : "Слушаю · ") + label));
        SoundProfile profile = SoundProfile.valueOf(turn.getString("profile"));
        SoundTuning tuning = new SoundTuning(18, 500, turn.getInt("copies"), 250, turn.getBoolean("compact"),
                turn.optBoolean("highBand", false));
        Protocol.Payload expected = new Protocol.Payload(Protocol.Kind.valueOf(turn.getString("kind")),
                "test.bin", Base64.decode(turn.getString("data"), Base64.DEFAULT));
        long start = SystemClock.elapsedRealtime();
        long interruptedMs = 0, repeatDelay = 0;
        Event proof;
        if (sender) {
            if ("interrupt".equals(action)) {
                Protocol.Payload interrupted = new Protocol.Payload(Protocol.Kind.FILE, "partial.bin", new byte[256]);
                assertTrue(session.sendConversation(interrupted, SoundProfile.FAST));
                expect("sending", 5_000);
                long playingAt = SystemClock.elapsedRealtime();
                quietFor(5_400); // Interrupt after approximately one FAST frame of a multi-frame file.
                interruptedMs = SystemClock.elapsedRealtime() - playingAt;
                reopen();
            }
            assertTrue("Chat refused the message", session.sendConversation(expected, profile, tuning));
            expect("sending", 5_000);
            proof = expect("played", 55_000);
            expect("listen", 10_000);
        } else {
            proof = expect("incoming", 65_000);
        }
        assertEquals(label, expected.kind, proof.data.kind);
        assertEquals(label, expected.name, proof.data.name);
        assertArrayEquals(label, expected.bytes, proof.data.bytes);
        if (!sender) {
            long reopenedAt = 0;
            if ("reopen".equals(action)) {
                reopen();
                reopenedAt = SystemClock.elapsedRealtime();
            }
            // Earliest decode can precede the end of a repeated waveform.
            // Stay in RX until the other phone can listen to the reply.
            List<byte[]> packets = Protocol.soundFrames(expected, tuning.compactFor(profile));
            byte[] last = packets.get(packets.size() - 1);
            long copyMs = profile.packetSamples(last) * 1000L / SoundModem.SAMPLE_RATE + tuning.gapMs();
            quietFor(1_200 + (tuning.copies() - 1) * copyMs);
            if ("reopen".equals(action)) {
                repeatDelay = repeatAt - proof.time;
                assertTrue("Message arrived, but the fresh receiver did not decode a second copy of its session",
                        repeatAt >= reopenedAt && repeatDelay >= 5_000);
            }
        }
        emit("step_" + index, new JSONObject().put("label", label).put("action", sender ? "played" : "received")
                .put("kind", proof.data.kind.name()).put("bytes", proof.data.bytes.length)
                .put("sha256", PhysicalLinkTest.digest(proof.data.bytes)).put("ms", Math.max(1, proof.time - start))
                .put("repeat_after_reopen_ms", repeatDelay).put("interrupted_ms", interruptedMs)
                .put("highBand", tuning.highBand()));
    }

    private Event pollUntil(long until) throws Exception {
        while (true) {
            if (stop.exists()) throw new AssertionError("Coordinator stopped the trial");
            if (backgrounded) throw new AssertionError("Test activity moved to the background");
            long now = SystemClock.elapsedRealtime();
            if (now >= deadline) throw new AssertionError("Conversation deadline exceeded");
            if (now >= until) return null;
            Event event = events.poll(Math.min(100, until - now), TimeUnit.MILLISECONDS);
            if (event != null) return event;
        }
    }

    private Event expect(String type, long timeout) throws Exception {
        Event event = pollUntil(SystemClock.elapsedRealtime() + timeout);
        assertNotNull("Timed out waiting for " + type, event);
        assertEquals("Expected " + type + ", observed " + event.type + " " + event.detail, type, event.type);
        return event;
    }

    private void quietFor(long ms) throws Exception {
        Event extra = pollUntil(SystemClock.elapsedRealtime() + ms);
        if (extra != null) fail("Unexpected callback during listening or interruption: " + extra.type + " " + extra.detail);
    }

    private void emit(String name, JSONObject fields) throws Exception {
        Bundle status = new Bundle();
        status.putString("mayak", fields.put("event", name).put("token", token).toString());
        instrumentation.sendStatus(2, status);
    }

    private void event(String type, Protocol.Payload payload, String detail) {
        events.add(new Event(type, payload, detail, SystemClock.elapsedRealtime()));
    }
    public void conversation(boolean sending, String status) { event(sending ? "sending" : "listen", null, status); }
    public void conversationSent(Protocol.Payload payload) { event("played", payload, ""); }
    public void received(Protocol.Payload payload, long ms) { event("incoming", payload, ""); }
    public void conversationSendError(String message) { event("error", null, message); }
    public void error(String message) { event("error", null, message); }
    public void finished() { event("end", null, ""); }
    public void qr(Bitmap bitmap) {}
    public void progress(int current, int total, String label) {}
    public void audio(float[] levels, float volume, float noise) {}
    public void optical(float contrast, boolean pulse, int count, int prefix, boolean corrupted) {}
}
