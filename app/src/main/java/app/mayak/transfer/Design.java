package app.mayak.transfer;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathMeasure;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Arrays;

final class Design {
    static final int NIGHT = 0xff101a1d;
    static final int PANEL = 0xff19272c;
    static final int LINE = 0xff314248;
    static final int INK = 0xfff1f2eb;
    static final int MUTED = 0xffa9babc;
    static final int GOLD = 0xffffc685;
    static final int MINT = 0xffa7e4cd;
    static final int ERROR = 0xfff5b4a5;
    static final int PALE = 0xff17211e;

    final Context context;

    Design(Context context) { this.context = context; }
    int dp(float value) { return Math.round(value * context.getResources().getDisplayMetrics().density); }

    GradientDrawable card(int fill, int stroke, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radius));
        if (stroke != 0) d.setStroke(dp(1), stroke);
        return d;
    }

    GradientDrawable surface(int top, int bottom, int stroke, int radius) {
        GradientDrawable d = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{top, bottom});
        d.setCornerRadius(dp(radius));
        d.setStroke(dp(1), stroke);
        return d;
    }

    RippleDrawable ripple(GradientDrawable shape, int radius) {
        return new RippleDrawable(ColorStateList.valueOf(0x21ffffff), shape, card(Color.WHITE, 0, radius));
    }

    LinearLayout col() {
        LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    LinearLayout row() {
        LinearLayout row = new LinearLayout(context);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    void inset(View view, int x, int y) { view.setPadding(dp(x), dp(y), dp(x), dp(y)); }

    TextView text(String value, int sp, int color, boolean bold) {
        TextView tv = new TextView(context);
        tv.setText(value);
        tv.setTextColor(color);
        tv.setTextSize(sp);
        tv.setIncludeFontPadding(false);
        tv.setLineSpacing(dp(2), 1);
        if (bold) tv.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        return tv;
    }

    TextView button(String value, int color, int background, Runnable action) {
        TextView b = text(value, 15, color, true);
        b.setGravity(Gravity.CENTER);
        b.setMinHeight(dp(49));
        inset(b, 11, 9);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(color == INK || color == MUTED ? 0x22ffffff : 0x26091614),
                card(background, background == Color.TRANSPARENT ? 0 : background == PANEL ? LINE : background, 14),
                card(Color.WHITE, 0, 14)));
        b.setAccessibilityDelegate(new View.AccessibilityDelegate(){
            @Override public void onInitializeAccessibilityNodeInfo(View v, android.view.accessibility.AccessibilityNodeInfo n) {
                super.onInitializeAccessibilityNodeInfo(v, n);
                n.setClassName("android.widget.Button");
            }
        });
        b.setFocusable(true);
        b.setOnClickListener(view -> action.run());
        return b;
    }

    LinearLayout tile(int background, int border, int radius) {
        LinearLayout out = col();
        out.setBackground(card(background, border, radius));
        inset(out, 13, 12);
        return out;
    }

    void add(LinearLayout parent, View v, int marginTop) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(marginTop);
        parent.addView(v, params);
    }

    void addFixed(LinearLayout parent, View v, int height, int marginTop) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, dp(height));
        params.topMargin = dp(marginTop);
        parent.addView(v, params);
    }

    TextView label(String value, int color) {
        TextView text = text(value, 11, color, true);
        text.setLetterSpacing(.04f);
        return text;
    }

    private static boolean canAnimate(View view) {
        return view.isAttachedToWindow() && ValueAnimator.areAnimatorsEnabled();
    }

    private static float unit(float value) {
        return Float.isFinite(value) ? Math.max(0, Math.min(1, value)) : 0;
    }

    static final class Meter extends View {
        private static final int WAVE_BINS = 32;
        private static final long WAVE_IDLE_MS = 190;
        private static final int TRACK = 0xff3b494a;
        private static final int STRIPE = 0x77433762;

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path clip = new Path();
        private final float density;
        private final int color;
        private final boolean waveform;
        private final float[] shown;
        private final float[] start;
        private final float[] target;
        private final Runnable clearWave = () -> updateWave(null);
        private Shader waveGradient;
        private ValueAnimator change;
        private int slots = 12;
        private boolean combined;

        Meter(Context context, int color, boolean waveform) {
            super(context);
            density = getResources().getDisplayMetrics().density;
            this.color = color;
            this.waveform = waveform;
            int size = waveform ? WAVE_BINS : 3;
            shown = new float[size];
            start = new float[size];
            target = new float[size];
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        void wave(float[] data) {
            if (!waveform) return;
            removeCallbacks(clearWave);
            if (updateWave(data) && isAttachedToWindow()) postDelayed(clearWave, WAVE_IDLE_MS);
        }

        private boolean updateWave(float[] data) {
            boolean hasSignal = false, changed = false;
            for (int i = 0; i < WAVE_BINS; i++) {
                float sample = data == null || data.length == 0 ? 0 :
                        unit(data[(int) ((long) i * data.length / WAVE_BINS)]);
                hasSignal |= sample > 0;
                changed |= sample != target[i];
                target[i] = sample;
            }
            refresh(true, changed);
            return hasSignal;
        }

        void segments(int done, int total) {
            if (waveform) return;
            segments(false, total, total > 0 ? unit((float) done / total) : 0, 0, 0, true);
        }

        void hybrid(int qr, int sound, int recovered, int total, boolean animate) {
            if (waveform) return;
            int count = Math.max(0, total);
            int qrBlocks = Math.min(count, Math.max(0, qr));
            int soundBlocks = Math.min(count - qrBlocks, Math.max(0, sound));
            int recoveredBlocks = Math.min(soundBlocks, Math.max(0, recovered));
            float denominator = Math.max(1, count);
            segments(true, count, qrBlocks / denominator, (soundBlocks - recoveredBlocks) / denominator,
                    recoveredBlocks / denominator, animate);
        }

        private void segments(boolean hybrid, int total, float first, float second, float third, boolean animate) {
            int nextSlots = total <= 0 ? 12 : Math.min(total, 24);
            boolean layoutChanged = combined != hybrid || slots != nextSlots;
            combined = hybrid;
            slots = nextSlots;
            boolean changed = first != target[0] || second != target[1] || third != target[2];
            target[0] = first;
            target[1] = second;
            target[2] = third;
            refresh(animate, changed);
            if (layoutChanged) invalidate();
        }

        private void refresh(boolean animate, boolean changed) {
            if (!animate || !canAnimate(this)) {
                if (change != null) change.cancel();
                System.arraycopy(target, 0, shown, 0, shown.length);
                invalidate();
                return;
            }
            if (!changed) return;
            if (change == null) {
                change = ValueAnimator.ofFloat(0, 1);
                change.setDuration(waveform ? 105 : 180);
                change.setInterpolator(new DecelerateInterpolator());
                change.addUpdateListener(animator -> {
                    float fraction = animator.getAnimatedFraction();
                    for (int i = 0; i < shown.length; i++) {
                        shown[i] = fraction == 1 ? target[i] : start[i] + (target[i] - start[i]) * fraction;
                    }
                    invalidate();
                });
            } else change.cancel();
            System.arraycopy(shown, 0, start, 0, shown.length);
            change.start();
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if (waveform) postDelayed(clearWave, WAVE_IDLE_MS);
        }

        @Override protected void onDetachedFromWindow() {
            removeCallbacks(clearWave);
            if (change != null) change.cancel();
            if (waveform) Arrays.fill(target, 0);
            System.arraycopy(target, 0, shown, 0, shown.length);
            super.onDetachedFromWindow();
        }

        @Override protected void onSizeChanged(int w, int h, int oldWidth, int oldHeight) {
            super.onSizeChanged(w, h, oldWidth, oldHeight);
            if (waveform && h > 0) waveGradient = new LinearGradient(0, 0, 0, h,
                    new int[]{0x339685d8, color, 0x339685d8}, null, Shader.TileMode.CLAMP);
        }

        @Override protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            if (!waveform) {
                drawSegments(canvas, w, h);
                return;
            }
            paint.setColor(SignalArtwork.tint(color, 22));
            for (int i = 1; i < 6; i++) canvas.drawLine(0, h * i / 6, w, h * i / 6, paint);
            for (int i = 1; i < 12; i++) canvas.drawLine(w * i / 12, 0, w * i / 12, h, paint);
            paint.setColor(SignalArtwork.tint(color, 66));
            canvas.drawLine(0, h / 2, w, h / 2, paint);
            float step = w / WAVE_BINS;
            paint.setAlpha(255);
            paint.setShader(waveGradient);
            for (int i = 0; i < WAVE_BINS; i++) {
                float amplitude = Math.min(.95f, shown[i]);
                if (amplitude < .025f) continue;
                float scale = amplitude * h / 2;
                float inset = step * .19f;
                canvas.drawRoundRect(i * step + inset, h / 2 - scale, (i + 1) * step - inset, h / 2 + scale,
                        step / 3, step / 3, paint);
            }
            paint.setShader(null);
        }

        private void drawSegments(Canvas canvas, float width, float height) {
            float step = width / slots;
            float slotWidth = step - Math.min(3 * density, step / 3);
            float top = height * .16f, bottom = height * .84f;
            float radius = Math.min(3 * density, Math.min(slotWidth, bottom - top) / 2);
            float qrEdge = shown[0] * slots;
            float soundEdge = qrEdge + shown[1] * slots;
            float recoveredEdge = soundEdge + shown[2] * slots;
            for (int i = 0; i < slots; i++) {
                float left = i * step, right = left + slotWidth;
                paint.setColor(TRACK);
                canvas.drawRoundRect(left, top, right, bottom, radius, radius, paint);
                float done = unit(recoveredEdge - i);
                if (done == 0) continue;
                clip.rewind();
                clip.addRoundRect(left, top, right, bottom, radius, radius, Path.Direction.CW);
                int saved = canvas.save();
                canvas.clipPath(clip);
                float qrEnd = left + slotWidth * unit(qrEdge - i);
                paint.setColor(combined ? GOLD : color);
                canvas.drawRect(left, top, qrEnd, bottom, paint);
                float doneEnd = left + slotWidth * done;
                if (combined && doneEnd > qrEnd) {
                    paint.setColor(Channel.SOUND.color);
                    canvas.drawRect(qrEnd, top, doneEnd, bottom, paint);
                    float soundEnd = left + slotWidth * unit(soundEdge - i);
                    if (doneEnd > soundEnd) drawStripes(canvas, soundEnd, top, doneEnd, bottom);
                }
                canvas.restoreToCount(saved);
            }
        }

        private void drawStripes(Canvas canvas, float left, float top, float right, float bottom) {
            int saved = canvas.save();
            canvas.clipRect(left, top, right, bottom);
            paint.setColor(STRIPE);
            paint.setStrokeWidth(density);
            float slant = bottom - top;
            for (float x = left - slant; x < right; x += 4 * density) {
                canvas.drawLine(x, bottom, x + slant, top, paint);
            }
            canvas.restoreToCount(saved);
        }
    }

    static final class Reticle extends View {
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final boolean torch;
        private ValueAnimator pulse;
        private float beat;

        Reticle(Context context, boolean torch) {
            super(context);
            this.torch = torch;
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        void pulse() {
            if (!canAnimate(this)) return;
            if (pulse == null) {
                pulse = ValueAnimator.ofFloat(0, 1);
                pulse.setDuration(torch ? 250 : 180);
                pulse.addUpdateListener(animator -> {
                    beat = (float) Math.sin(Math.PI * animator.getAnimatedFraction());
                    invalidate();
                });
            }
            if (!pulse.isRunning()) pulse.start();
        }

        @Override protected void onDetachedFromWindow() {
            if (pulse != null) pulse.cancel();
            beat = 0;
            super.onDetachedFromWindow();
        }

        @Override protected void onDraw(Canvas c) {
            float size = Math.min(getWidth(), getHeight()) * (torch ? .33f : .75f);
            if (!torch) size -= size * .055f * beat;
            float midX = getWidth() / 2f, midY = getHeight() / 2f;
            float l = midX - size / 2, r = midX + size / 2, t = midY - size / 2, b = midY + size / 2;
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(2 * getResources().getDisplayMetrics().density);
            stroke.setStrokeCap(Paint.Cap.ROUND);
            stroke.setColor(torch ? Channel.FLASH.color : MINT);
            if (torch) {
                if (beat > 0) {
                    stroke.setStyle(Paint.Style.FILL);
                    stroke.setColor(SignalArtwork.tint(Channel.FLASH.color, Math.round(42 * beat)));
                    c.drawRoundRect(l, t, r, b, 12, 12, stroke);
                    stroke.setStyle(Paint.Style.STROKE);
                    stroke.setColor(Channel.FLASH.color);
                }
                c.drawRoundRect(l, t, r, b, 12, 12, stroke);
                stroke.setColor(SignalArtwork.tint(Channel.FLASH.color, 96 + Math.round(62 * beat)));
                c.drawCircle(midX, midY, size * .29f, stroke);
                stroke.setColor(Channel.FLASH.color);
                c.drawLine(midX - 9, midY, midX + 9, midY, stroke);
                c.drawLine(midX, midY - 9, midX, midY + 9, stroke);
                return;
            }
            float corner = size * .16f;
            c.drawLine(l, t + corner, l, t, stroke);
            c.drawLine(l, t, l + corner, t, stroke);
            c.drawLine(r - corner, t, r, t, stroke);
            c.drawLine(r, t, r, t + corner, stroke);
            c.drawLine(l, b - corner, l, b, stroke);
            c.drawLine(l, b, l + corner, b, stroke);
            c.drawLine(r - corner, b, r, b, stroke);
            c.drawLine(r, b, r, b - corner, stroke);
        }
    }

    static final class ReceiptSeal extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path reveal = new Path();
        private final PathMeasure check;
        private final Shader glow = new RadialGradient(50, 50, 48, SignalArtwork.tint(MINT, 58),
                SignalArtwork.tint(MINT, 0), Shader.TileMode.CLAMP);
        private ValueAnimator animation;
        private boolean requested, started;
        private float progress = 1;

        ReceiptSeal(Context context) {
            super(context);
            Path path = new Path();
            path.moveTo(38, 50);
            path.lineTo(47, 59);
            path.lineTo(64, 42);
            check = new PathMeasure(path, false);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        void play() {
            requested = true;
            if (isAttachedToWindow()) startAnimation();
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if (requested) startAnimation();
        }

        private void startAnimation() {
            if (started) return;
            started = true;
            if (!canAnimate(this)) return;
            progress = 0;
            animation = ValueAnimator.ofFloat(0, 1);
            animation.setDuration(430);
            animation.setInterpolator(new DecelerateInterpolator());
            animation.addUpdateListener(animator -> {
                progress = animator.getAnimatedFraction();
                invalidate();
            });
            animation.start();
        }

        @Override protected void onDetachedFromWindow() {
            if (animation != null) {
                animation.cancel();
                animation = null;
            }
            progress = 1;
            super.onDetachedFromWindow();
        }

        @Override protected void onDraw(Canvas canvas) {
            float size = Math.min(getWidth(), getHeight());
            int saved = canvas.save();
            canvas.translate((getWidth() - size) / 2, (getHeight() - size) / 2);
            canvas.scale(size / 100, size / 100);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(MINT);
            paint.setShader(glow);
            canvas.drawCircle(50, 50, 48, paint);
            paint.setShader(null);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1);
            for (int i = 0; i < 4; i++) {
                paint.setColor(SignalArtwork.tint(MINT, 75 - i * 12));
                canvas.drawCircle(50, 50, 23 + i * 7, paint);
            }
            paint.setColor(SignalArtwork.tint(MINT, 152));
            paint.setStrokeWidth(1.4f);
            canvas.drawArc(9, 9, 91, 91, -90, 360 * progress, false, paint);
            reveal.rewind();
            float checkFraction = unit((progress - .22f) / .78f);
            if (check.getSegment(0, check.getLength() * checkFraction, reveal, true)) {
                paint.setColor(MINT);
                paint.setStrokeWidth(2.8f);
                canvas.drawPath(reveal, paint);
            }
            canvas.restoreToCount(saved);
        }
    }
}
