package app.mayak.transfer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.EditText;
import android.widget.TextView;
import androidx.core.view.ViewCompat;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.Arrays;
import java.util.UUID;
import java.util.function.Predicate;

@RunWith(AndroidJUnit4.class)
public final class MotionUiTest {
    @Test public void selectingReceiveMethodKeepsOneAccessibleSelectionAndUpdatesAction() {
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
            scenario.onActivity(activity -> {
                clickText(content(activity), "Принять");
                assertSelection(content(activity), Channel.QR);
                requireText(content(activity), "Открыть камеру");

                click(method(content(activity), Channel.SOUND));
                assertSelection(content(activity), Channel.SOUND);
                requireText(content(activity), "Открыть микрофон");

                click(method(content(activity), Channel.FLASH));
                assertSelection(content(activity), Channel.FLASH);
                requireText(content(activity), "Открыть камеру");

                click(method(content(activity), Channel.HYBRID));
                assertSelection(content(activity), Channel.HYBRID);
                requireText(content(activity), "Открыть камеру и микрофон");
            });
        }
    }

    @Test public void composeReevaluatesSelectionWhenPayloadOutgrowsSound() {
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
            scenario.onActivity(activity -> {
                clickText(content(activity), "Отправить");
                clickText(content(activity), "Текст");
                View screen = content(activity);
                EditText input = (EditText) find(screen, view -> view instanceof EditText);
                assertNotNull("Text input", input);
                input.setText("Маяк");
                click(method(screen, Channel.SOUND));
                assertSelection(content(activity), Channel.SOUND);
                assertTrue(requireText(content(activity), "Продолжить со звуком").isEnabled());

                char[] multibyte = new char[129];
                Arrays.fill(multibyte, 'я');
                input.setText(new String(multibyte)); // 258 UTF-8 bytes, above the sound-only limit.
                screen = content(activity);
                assertSelection(screen, Channel.QR);
                View unsupported = method(screen, Channel.SOUND);
                assertFalse("Sound remains selectable for an oversized payload",
                        unsupported.isEnabled() && unsupported.isClickable());
                assertTrue(requireText(screen, "Продолжить по QR").isEnabled());

                click(method(screen, Channel.HYBRID));
                assertSelection(content(activity), Channel.HYBRID);
                assertTrue(requireText(content(activity), "Продолжить с QR и звуком").isEnabled());
            });
        }
    }

    @Test public void hybridDetailsAndResultFollowVerifiedEvents() {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String fixtureName = "motion-" + UUID.randomUUID() + ".bin";
        String recovered = "Восстановлено звуком · 3 блока";
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
            scenario.onActivity(activity -> {
                clickText(content(activity), "Принять");
                click(method(content(activity), Channel.HYBRID));
                activity.listenScreen();
                View screen = content(activity);
                View details = find(screen, view -> view.isClickable() && view.getContentDescription() != null
                        && view.getContentDescription().toString().startsWith("Подробности каналов"));
                assertNotNull("The details control has no accessible label", details);
                assertTrue(details.isFocusable());
                assertDetailsState(details, "Свёрнуто");
                click(details);
                assertDetailsState(details, "Развёрнуто");
                click(details);
                assertDetailsState(details, "Свёрнуто");

                HardwareSession.Events events = activity.sessionEvents(SystemClock.uptimeMillis());
                events.lane(Protocol.Carrier.QR, true, "Камера включена");
                events.lane(Protocol.Carrier.SOUND, true, "Микрофон включён");
                events.audio(new float[32], 0.4f, 0.1f);
                assertNull("Readiness or room noise confirmed an unreceived file", text(screen, "Файл принят"));
                events.progress(4, 7, "Собираем данные");
                events.hybridProgress(3, 1, 7, 0);
                assertTrue("No visible progress for four unique blocks",
                        find(screen, view -> view instanceof TextView label && label.getText().toString().contains("4 из 7")) != null);

                events.progress(7, 7, "Собираем данные");
                events.hybridProgress(3, 4, 7, 3);
                assertNull("The recovery receipt appeared before delivery", text(screen, recovered));
                events.received(new Protocol.Payload(Protocol.Kind.FILE, fixtureName, new byte[]{3, 2, 1}), 2300);
                requireText(content(activity), "Файл принят");
                requireText(content(activity), recovered);
            });

            scenario.recreate();
            scenario.onActivity(activity -> {
                View screen = content(activity);
                requireText(screen, "Файл принят");
                requireText(screen, recovered);
                Design.ReceiptSeal receipt = (Design.ReceiptSeal) find(screen, view -> view instanceof Design.ReceiptSeal);
                assertNotNull("Confirmation after recreation", receipt);
                Bitmap actual = bitmap(receipt, 104, 104);
                Bitmap complete = bitmap(new Design.ReceiptSeal(activity), 104, 104);
                try {
                    assertTrue("The restored receipt should already be complete", actual.sameAs(complete));
                } finally {
                    actual.recycle();
                    complete.recycle();
                }
            });
        } finally {
            try (Journal journal = new Journal(context)) {
                journal.getWritableDatabase().delete("attempts", "name = ?", new String[]{fixtureName});
            }
        }
    }

    @Test public void zeroMotionHybridMeterUpdatesBothChannelsImmediately() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
            Design.Meter meter = new Design.Meter(context, Design.MINT, false);
            meter.hybrid(97, 0, 0, 100, false);
            Bitmap incomplete = bitmap(meter, 360, 20);
            meter.hybrid(100, 0, 0, 100, false);
            Bitmap complete = bitmap(meter, 360, 20);
            meter.hybrid(70, 30, 0, 100, false);
            Bitmap twoChannels = bitmap(meter, 360, 20);
            try {
                assertFalse("The bar was already visually full at 97/100", incomplete.sameAs(complete));
                assertFalse("Identical total but different channel contributions did not redraw", complete.sameAs(twoChannels));
            } finally {
                incomplete.recycle();
                complete.recycle();
                twoChannels.recycle();
            }
        });
    }

    private static void assertDetailsState(View details, String state) {
        CharSequence description = ViewCompat.getStateDescription(details);
        assertNotNull("The details control has no accessible expanded/collapsed state", description);
        assertEquals(state, description.toString());
    }

    private static Bitmap bitmap(View view, int width, int height) {
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        view.layout(0, 0, width, height);
        Bitmap pixels = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        view.draw(new Canvas(pixels));
        return pixels;
    }

    private static View content(MainActivity activity) { return activity.findViewById(android.R.id.content); }

    private static View method(View root, Channel channel) {
        View row = find(root, view -> {
            CharSequence label = view.getContentDescription();
            return view instanceof ViewGroup && label != null
                    && (channel.label.contentEquals(label) || label.toString().startsWith(channel.label + "."));
        });
        assertNotNull("Missing method row " + channel.label, row);
        return row;
    }

    private static void assertSelection(View root, Channel selected) {
        for (Channel channel : Channel.values()) {
            View row = method(root, channel);
            AccessibilityNodeInfo info = row.createAccessibilityNodeInfo();
            try {
                assertEquals(channel.label, channel == selected, info.isSelected());
            } finally {
                info.recycle();
            }
        }
    }

    private static TextView requireText(View root, String text) {
        TextView view = text(root, text);
        assertNotNull("Missing text " + text, view);
        return view;
    }

    private static TextView text(View root, String text) {
        return (TextView) find(root, child -> child instanceof TextView label && text.contentEquals(label.getText()));
    }

    private static void clickText(View root, String text) {
        View target = requireText(root, text);
        while (!target.isClickable() && target.getParent() instanceof View parent) target = parent;
        click(target);
    }

    private static void click(View view) {
        assertTrue("View is disabled", view.isEnabled());
        assertTrue("No click handler", view.performClick());
    }

    private static View find(View view, Predicate<View> predicate) {
        if (predicate.test(view)) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View match = find(group.getChildAt(i), predicate);
                if (match != null) return match;
            }
        }
        return null;
    }
}
