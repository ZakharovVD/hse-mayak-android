package app.mayak.transfer;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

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

    static final class Meter extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int color;
        private final boolean waveform;
        private Shader waveGradient;
        private float[] values = new float[32];
        private int slots = 12;
        private int done;

        Meter(Context context, int color, boolean waveform) {
            super(context);
            this.color = color;
            this.waveform = waveform;
        }

        void wave(float[] data) {
            values = data;
            invalidate();
        }

        void segments(int done, int total) {
            slots = Math.max(1, Math.min(total, 24));
            this.done = total > 0 ? (int) Math.ceil(slots * (double) done / total) : 0;
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int oldWidth, int oldHeight) {
            super.onSizeChanged(w, h, oldWidth, oldHeight);
            if (waveform && h > 0) waveGradient = new LinearGradient(0, 0, 0, h,
                    new int[]{0x339685d8, color, 0x339685d8}, null, Shader.TileMode.CLAMP);
        }

        @Override protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            if (!waveform) {
                float step = w / slots;
                for (int i = 0; i < slots; i++) {
                    paint.setColor(i < done ? color : 0xff3b494a);
                    canvas.drawRoundRect(i * step, h * .16f, (i + 1) * step - Math.min(3, step / 3),
                            h * .84f, 3, 3, paint);
                }
                return;
            }
            paint.setColor(SignalArtwork.tint(color, 22));
            for (int i = 1; i < 6; i++) canvas.drawLine(0, h * i / 6, w, h * i / 6, paint);
            for (int i = 1; i < 12; i++) canvas.drawLine(w * i / 12, 0, w * i / 12, h, paint);
            paint.setColor(SignalArtwork.tint(color, 66));
            canvas.drawLine(0, h / 2, w, h / 2, paint);
            float step = w / values.length;
            paint.setAlpha(255);
            paint.setShader(waveGradient);
            for (int i = 0; i < values.length; i++) {
                float amplitude = Math.max(.025f, Math.min(.95f, values[i]));
                float scale = amplitude * h / 2;
                float inset = step * .19f;
                canvas.drawRoundRect(i * step + inset, h / 2 - scale, (i + 1) * step - inset, h / 2 + scale,
                        step / 3, step / 3, paint);
            }
            paint.setShader(null);
        }
    }

    static final class Reticle extends View {
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final boolean torch;

        Reticle(Context context, boolean torch) {
            super(context);
            this.torch = torch;
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override protected void onDraw(Canvas c) {
            float size = Math.min(getWidth(), getHeight()) * (torch ? .33f : .75f);
            float midX = getWidth() / 2f, midY = getHeight() / 2f;
            float l = midX - size / 2, r = midX + size / 2, t = midY - size / 2, b = midY + size / 2;
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(2 * getResources().getDisplayMetrics().density);
            stroke.setStrokeCap(Paint.Cap.ROUND);
            stroke.setColor(torch ? Channel.FLASH.color : MINT);
            if (torch) {
                c.drawRoundRect(l, t, r, b, 12, 12, stroke);
                stroke.setColor(SignalArtwork.tint(Channel.FLASH.color, 96));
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
}
