package app.mayak.transfer;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.View;

final class SignalArtwork {
    enum Mark {
        BEACON, QR, SOUND, FLASH, HYBRID, FILE, SEND, RECEIVE, HOME, HISTORY, METRICS,
        CHECK, BACK, NEXT, ERROR, ATTACH, UP, DOWN, CLOSE, COPY, REPLY, TUNE
    }

    static Mark mark(Channel channel) {
        return switch (channel) {
            case QR -> Mark.QR;
            case SOUND -> Mark.SOUND;
            case FLASH -> Mark.FLASH;
            case HYBRID -> Mark.HYBRID;
        };
    }

    static int tint(int color, int alpha) { return (color & 0x00ffffff) | (alpha << 24); }

    static final class Icon extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final Mark mark;
        private final float size;

        Icon(Context context, Mark mark, int color, int size) {
            super(context);
            this.mark = mark;
            this.size = size * getResources().getDisplayMetrics().density;
            paint.setColor(color);
            paint.setStrokeWidth(1.65f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override protected void onDraw(Canvas c) {
            c.save();
            float diameter = Math.min(size, Math.min(getWidth(), getHeight()));
            c.translate((getWidth() - diameter) / 2, (getHeight() - diameter) / 2);
            c.scale(diameter / 24, diameter / 24);
            paint.setStyle(Paint.Style.STROKE);
            switch (mark) {
                case BEACON -> {
                    c.drawCircle(12, 12, 8.5f, paint);
                    c.drawArc(6.5f, 6.5f, 17.5f, 17.5f, 20, 300, false, paint);
                    line(c, 12, 12, 19, 5);
                    paint.setStyle(Paint.Style.FILL);
                    c.drawCircle(12, 12, 1.45f, paint);
                }
                case QR -> {
                    c.drawRoundRect(3, 3, 9, 9, 1.3f, 1.3f, paint);
                    c.drawRoundRect(15, 3, 21, 9, 1.3f, 1.3f, paint);
                    c.drawRoundRect(3, 15, 9, 21, 1.3f, 1.3f, paint);
                    line(c, 14, 14, 18, 14, 18, 18, 21, 18, 21, 21);
                    line(c, 14, 18, 14, 21, 17, 21);
                }
                case HYBRID -> {
                    c.drawRoundRect(3, 4, 10, 11, 1.3f, 1.3f, paint);
                    c.drawRoundRect(3, 14, 10, 21, 1.3f, 1.3f, paint);
                    line(c, 14, 9, 14, 15);
                    line(c, 18, 5, 18, 19);
                    line(c, 22, 9, 22, 15);
                }
                case SOUND -> {
                    line(c, 3, 10, 3, 14);
                    line(c, 7.5f, 7, 7.5f, 17);
                    line(c, 12, 3, 12, 21);
                    line(c, 16.5f, 7, 16.5f, 17);
                    line(c, 21, 10, 21, 14);
                }
                case FLASH -> {
                    paint.setStyle(Paint.Style.FILL);
                    line(c, 12, 2, 14.8f, 9.2f, 22, 12, 14.8f, 14.8f, 12, 22,
                            9.2f, 14.8f, 2, 12, 9.2f, 9.2f, 12, 2);
                }
                case FILE -> {
                    line(c, 6, 3, 14, 3, 19, 8, 19, 21, 6, 21, 6, 3);
                    line(c, 14, 3, 14, 8, 19, 8);
                    line(c, 9, 12, 16, 12);
                    line(c, 9, 16, 14, 16);
                }
                case SEND -> {
                    line(c, 5, 19, 19, 5);
                    line(c, 9, 5, 19, 5, 19, 15);
                }
                case RECEIVE -> {
                    line(c, 19, 5, 5, 19);
                    line(c, 5, 9, 5, 19, 15, 19);
                }
                case HOME -> {
                    line(c, 3, 11, 12, 3.5f, 21, 11);
                    line(c, 5.5f, 10, 5.5f, 20, 18.5f, 20, 18.5f, 10);
                }
                case HISTORY -> {
                    c.drawArc(4, 4, 21, 21, 205, 315, false, paint);
                    line(c, 3, 4.5f, 3, 10, 8.5f, 10);
                    line(c, 12, 8, 12, 12.5f, 16, 15);
                }
                case METRICS -> {
                    line(c, 3, 20, 21, 20);
                    line(c, 6, 16, 6, 11);
                    line(c, 12, 16, 12, 5);
                    line(c, 18, 16, 18, 8);
                }
                case CHECK -> line(c, 5, 12, 10, 17, 19, 7);
                case BACK -> line(c, 14.5f, 6, 8.5f, 12, 14.5f, 18);
                case NEXT -> line(c, 9.5f, 6, 15.5f, 12, 9.5f, 18);
                case ATTACH -> {
                    path.rewind();
                    path.moveTo(16.5f, 9);
                    path.lineTo(9.5f, 16);
                    path.cubicTo(7.5f, 18, 4.75f, 15.25f, 6.75f, 13.25f);
                    path.lineTo(15, 5);
                    path.cubicTo(18.8f, 1.2f, 23, 6.2f, 19.5f, 9.8f);
                    path.lineTo(10.75f, 18.55f);
                    path.cubicTo(5.5f, 23.8f, 0, 18, 4.3f, 13.6f);
                    path.lineTo(11.8f, 6.1f);
                    c.drawPath(path, paint);
                }
                case UP -> {
                    line(c, 12, 19, 12, 5);
                    line(c, 6.5f, 10.5f, 12, 5, 17.5f, 10.5f);
                }
                case DOWN -> {
                    line(c, 12, 5, 12, 19);
                    line(c, 6.5f, 13.5f, 12, 19, 17.5f, 13.5f);
                }
                case TUNE -> {
                    line(c, 3, 7, 7, 7); line(c, 13, 7, 21, 7);
                    line(c, 3, 17, 12, 17); line(c, 18, 17, 21, 17);
                    c.drawCircle(10, 7, 3, paint);
                    c.drawCircle(15, 17, 3, paint);
                }
                case CLOSE -> {
                    line(c, 6, 6, 18, 18);
                    line(c, 18, 6, 6, 18);
                }
                case COPY -> {
                    c.drawRoundRect(8, 8, 20, 20, 2, 2, paint);
                    line(c, 16, 4, 6, 4, 4, 6, 4, 16);
                }
                case REPLY -> {
                    line(c, 10, 5, 4, 11, 10, 17);
                    path.rewind();
                    path.moveTo(4, 11);
                    path.lineTo(14, 11);
                    path.quadTo(20, 11, 20, 18);
                    c.drawPath(path, paint);
                }
                case ERROR -> {
                    line(c, 12, 5, 12, 14);
                    paint.setStyle(Paint.Style.FILL);
                    c.drawCircle(12, 18, 1.2f, paint);
                }
            }
            c.restore();
        }

        private void line(Canvas canvas, float... point) {
            path.rewind();
            path.moveTo(point[0], point[1]);
            for (int i = 2; i < point.length; i += 2) path.lineTo(point[i], point[i + 1]);
            canvas.drawPath(path, paint);
        }
    }

    static final class Rings extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int color;
        private final boolean seal;
        private Shader wash;
        private float radius;

        Rings(Context context, int color, boolean seal) {
            super(context);
            this.color = color;
            this.seal = seal;
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
            radius = Math.min(width, height) * (seal ? .49f : .67f);
            if (radius > 0) wash = new RadialGradient(width / 2f, height / 2f, radius,
                    tint(color, seal ? 52 : 32), tint(color, 0), Shader.TileMode.CLAMP);
        }

        @Override protected void onDraw(Canvas c) {
            float x = getWidth() / 2f, y = getHeight() / 2f;
            paint.setStyle(Paint.Style.FILL);
            paint.setAlpha(255);
            paint.setShader(wash);
            c.drawCircle(x, y, radius, paint);
            paint.setShader(null);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(getResources().getDisplayMetrics().density);
            for (int i = 0; i < 4; i++) {
                paint.setColor(tint(color, (seal ? 84 : 50) - i * 11));
                c.drawCircle(x, y, radius * (.51f + i * .15f), paint);
            }
            if (!seal) {
                paint.setColor(tint(color, 48));
                c.drawLine(0, y, getWidth(), y, paint);
                paint.setColor(tint(color, 112));
                c.drawArc(x - radius * .81f, y - radius * .81f, x + radius * .81f, y + radius * .81f,
                        209, 41, false, paint);
            }
        }
    }

    static final class Bits extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final boolean showValues;
        private final float dp;
        private int count;
        private int prefix;
        private int revealFrom;
        private float reveal = 1;
        private ValueAnimator bitMotion;

        Bits(Context context, boolean showValues) {
            super(context);
            this.showValues = showValues;
            dp = getResources().getDisplayMetrics().density;
            paint.setTypeface(Typeface.MONOSPACE);
            paint.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11,
                    getResources().getDisplayMetrics()));
            paint.setTextAlign(Paint.Align.CENTER);
            setContentDescription("0 из 8 бит");
        }

        void update(int received, int value) {
            int clamped = Math.max(0, Math.min(8, received));
            if (clamped == count && value == prefix) return;
            int previous = count;
            count = clamped;
            prefix = value;
            StringBuilder description = new StringBuilder(count + " из 8 бит");
            if (showValues) {
                for (int i = 0; i < count; i++) description.append(i == 0 ? ". " : " ").append(bit(i));
            }
            setContentDescription(description);
            if (bitMotion != null) bitMotion.cancel();
            reveal = 1;
            if (count > previous && isAttachedToWindow() && ValueAnimator.areAnimatorsEnabled()) {
                revealFrom = previous;
                reveal = 0;
                bitMotion = ValueAnimator.ofFloat(0, 1).setDuration(150);
                bitMotion.addUpdateListener(animator -> {
                    reveal = (float) animator.getAnimatedValue();
                    invalidate();
                });
                bitMotion.start();
            }
            invalidate();
        }

        private int bit(int i) { return (prefix >>> (count - 1 - i)) & 1; }

        @Override protected void onDetachedFromWindow() {
            if (bitMotion != null) {
                bitMotion.cancel();
                bitMotion = null;
            }
            reveal = 1;
            super.onDetachedFromWindow();
        }

        @Override protected void onDraw(Canvas c) {
            float slot = getWidth() / 8f;
            float bottom = getHeight() * (showValues ? .44f : .88f);
            int channel = Channel.FLASH.color;
            for (int i = 0; i < 8; i++) {
                boolean known = i < count;
                boolean high = known && bit(i) == 1;
                float left = slot * i, right = left + slot - dp * 3;
                float height = dp * (high ? 13 : known ? 5 : 2);
                if (known && i >= revealFrom) height = dp * 2 + (height - dp * 2) * reveal;
                paint.setColor(tint(channel, high ? 255 : known ? 155 : 54));
                c.drawRoundRect(left, bottom - height, right, bottom, dp * 2, dp * 2, paint);
                if (showValues) {
                    paint.setColor(tint(channel, known ? 44 : 17));
                    c.drawRoundRect(left, bottom + dp * 4, right, getHeight(), dp * 4, dp * 4, paint);
                    paint.setColor(known ? channel : Design.MUTED);
                    String digit = high ? "1" : known ? "0" : "·";
                    c.drawText(digit, (left + right) / 2,
                            (bottom + dp * 4 + getHeight() - paint.ascent() - paint.descent()) / 2, paint);
                }
            }
        }
    }

    private SignalArtwork() {}
}
