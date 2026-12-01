package app.mayak.transfer;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ArgbEvaluator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;
import android.view.animation.PathInterpolator;
import android.widget.LinearLayout;

/** Draws a shared selection indicator over channel rows without changing their layout. */
final class ModePicker extends LinearLayout {
    private static final ArgbEvaluator COLORS = new ArgbEvaluator();
    private static final PathInterpolator EASE_OUT = new PathInterpolator(.20f, .75f, .20f, 1f);

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF indicator = new RectF();
    private final RectF destination = new RectF();
    private final float stroke;
    private final float radius;
    private Channel channel;
    private ValueAnimator motion;
    private int color, destinationColor;
    private boolean animateOnLayout;

    ModePicker(Context context) {
        super(context);
        setOrientation(VERTICAL);
        float density = getResources().getDisplayMetrics().density;
        stroke = 1.4f * density;
        radius = 14 * density - stroke / 2;
    }

    void select(Channel channel, boolean animate) {
        this.channel = channel;
        View row = selectedRow();
        syncSelection(row);
        if (channel != null && (isLayoutRequested() || (row != null && !row.isLaidOut()))) {
            animateOnLayout = animate;
            stopMotion();
            return;
        }
        animateOnLayout = false;
        updateIndicator(row, animate);
    }

    @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        View row = selectedRow();
        syncSelection(row);
        boolean animate = animateOnLayout || motion != null;
        animateOnLayout = false;
        updateIndicator(row, animate);
    }

    @Override protected void dispatchDraw(Canvas canvas) {
        super.dispatchDraw(canvas);
        if (indicator.isEmpty()) return;
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(SignalArtwork.tint(color, 13));
        canvas.drawRoundRect(indicator, radius, radius, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(stroke);
        paint.setColor(SignalArtwork.tint(color, 195));
        canvas.drawRoundRect(indicator, radius, radius, paint);
    }

    @Override protected void onDetachedFromWindow() {
        animateOnLayout = false;
        updateIndicator(selectedRow(), false);
        super.onDetachedFromWindow();
    }

    private View selectedRow() {
        if (channel == null) return null;
        View row = getChildAt(channel.ordinal());
        return row != null && row.isEnabled() && row.getVisibility() == VISIBLE ? row : null;
    }

    private void syncSelection(View selected) {
        for (int index = 0; index < getChildCount(); index++) {
            View row = getChildAt(index);
            row.setSelected(row == selected);
        }
    }

    private void updateIndicator(View row, boolean animate) {
        if (row == null || row.getWidth() == 0 || row.getHeight() == 0) {
            stopMotion();
            indicator.setEmpty();
            destination.setEmpty();
            invalidate();
            return;
        }
        float inset = stroke / 2;
        float left = row.getLeft() + inset;
        float top = row.getTop() + inset;
        float right = row.getRight() - inset;
        float bottom = row.getBottom() - inset;
        int targetColor = channel.color;
        boolean move = animate && isAttachedToWindow() && ValueAnimator.areAnimatorsEnabled();
        if (move && motion != null && destination.left == left && destination.top == top
                && destination.right == right && destination.bottom == bottom && targetColor == destinationColor) return;

        stopMotion();
        destination.set(left, top, right, bottom);
        destinationColor = targetColor;
        if (!move || indicator.isEmpty() || indicator.equals(destination)) {
            indicator.set(destination);
            color = targetColor;
            invalidate();
            return;
        }

        RectF start = new RectF(indicator);
        int startColor = color;
        motion = ValueAnimator.ofFloat(0f, 1f);
        motion.setDuration(225);
        motion.setInterpolator(EASE_OUT);
        motion.addUpdateListener(animation -> {
            float fraction = animation.getAnimatedFraction();
            indicator.set(lerp(start.left, left, fraction), lerp(start.top, top, fraction),
                    lerp(start.right, right, fraction), lerp(start.bottom, bottom, fraction));
            color = (int) COLORS.evaluate(fraction, startColor, targetColor);
            invalidate();
        });
        motion.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animation) {
                if (animation == motion) motion = null;
            }
        });
        motion.start();
    }

    private void stopMotion() {
        if (motion != null) motion.cancel();
    }

    private static float lerp(float start, float end, float fraction) {
        return start + (end - start) * fraction;
    }
}
