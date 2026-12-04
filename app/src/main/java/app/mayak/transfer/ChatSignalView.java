package app.mayak.transfer;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.View;
import java.util.Locale;

/** Frequency on the horizontal axis, microphone or transmitter magnitude (dBFS) on the vertical axis. */
final class ChatSignalView extends View {
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path line = new Path(), fill = new Path();
    private final float dp, sp;
    private static final int HISTORY_ROWS = 32;
    private final Bitmap history = Bitmap.createBitmap(ChatSpectrum.HALF, HISTORY_ROWS, Bitmap.Config.ARGB_8888);
    private final int[] row = new int[ChatSpectrum.HALF], colors = new int[81];
    private final Paint pixels = new Paint();
    private final Rect historySource = new Rect();
    private final RectF historyTarget = new RectF();
    private int nextRow;
    private boolean zoom = true, transmitting, active;
    private ChatSpectrum.Frame current, previous;
    private String source = "МИКРОФОН", peakLabel = "—";
    private long announced;
    private LinearGradient wash;
    ChatSignalView(Context context) {
        super(context);
        dp=getResources().getDisplayMetrics().density;
        sp=getResources().getDisplayMetrics().scaledDensity;
        setId(R.id.chat_spectrum);
        setFocusable(true);
        setOnClickListener(v -> { zoom=!zoom; updatePeak(); describe(); invalidate(); });
        setTooltipText("Переключить шкалу 0–24 / 18–24 кГц");
        resetHistory();
        describe();
    }
    void mode(boolean active, boolean transmitting) {
        if(this.active==active && this.transmitting==transmitting) return;
        this.active=active; this.transmitting=transmitting;
        source=transmitting ? "ПЕРЕДАТЧИК" : "МИКРОФОН";
        current=previous=null; peakLabel="—";
        resetHistory();
        gradient(); describe(); invalidate();
    }
    void frame(ChatSpectrum.Frame f) {
        if(!active) return;
        previous=ValueAnimator.areAnimatorsEnabled() ? current : null;
        current=f; updatePeak();
        for (int bin = 0; bin < row.length; bin++) {
            int level = Math.max(0, Math.min(80, Math.round(f.db()[bin] + 90)));
            row[bin] = colors[level];
        }
        history.setPixels(row, 0, row.length, 0, nextRow, row.length, 1);
        nextRow = (nextRow + 1) % HISTORY_ROWS;
        long now=SystemClock.uptimeMillis();
        if(now-announced>=1000) { describe(); announced=now; }
        postInvalidateOnAnimation();
    }
    private void updatePeak() {
        int bin=current==null ? -1 : zoom ? current.upperPeak() : current.widePeak();
        peakLabel=bin<0 ? (active ? "Фон" : "—") :
                String.format(Locale.forLanguageTag("ru"),"%.2f кГц",bin*ChatSpectrum.HZ/1000);
    }
    private void describe() {
        setContentDescription(source+", "+(zoom ? "18–24" : "0–24")+" кГц, пик: "+peakLabel+". Нажмите для смены шкалы");
    }
    @Override protected void onSizeChanged(int w,int h,int oldW,int oldH) { gradient(); }
    private int accent() { return transmitting ? Channel.SOUND.color : Design.MINT; }
    private void resetHistory() {
        int floor = 0xff132329;
        for (int i = 0; i < colors.length; i++) {
            float t = (float)Math.pow(i / 80f, .8);
            colors[i] = androidx.core.graphics.ColorUtils.blendARGB(floor, accent(), t);
        }
        nextRow = 0;
        history.eraseColor(floor);
    }
    private void gradient() {
        wash=new LinearGradient(0,20*dp,0,Math.max(21*dp,getHeight()-14*dp),
                (accent() & 0xffffff)|0x99000000,(accent() & 0xffffff)|0x11000000,Shader.TileMode.CLAMP);
    }
    private void text(Canvas c,String s,float x,float y,int color,float size,Paint.Align align) {
        p.setColor(color); p.setTextSize(size*sp); p.setTextAlign(align); c.drawText(s,x,y,p);
    }
    @Override protected void onDraw(Canvas c) {
        float w=getWidth(), h=getHeight(), left=12*dp, right=w-left, top=23*dp, base=h-39*dp;
        p.setStyle(Paint.Style.FILL); p.setColor(0xff142328); c.drawRoundRect(0,0,w,h,12*dp,12*dp,p);
        p.setTypeface(Typeface.create(Typeface.DEFAULT,Typeface.BOLD));
        text(c,source,left,15*dp,active ? accent() : Design.MUTED,10,Paint.Align.LEFT);
        text(c,peakLabel,right,15*dp,Design.INK,12,Paint.Align.RIGHT);
        p.setTypeface(Typeface.DEFAULT);
        for(int i=0;i<=3;i++){
            float x=left+(right-left)*i/3;
            p.setColor(0xff34474a); p.setStrokeWidth(dp*.65f); c.drawLine(x,top,x,base,p);
        }
        p.setColor(0xff304146); c.drawLine(left,base,right,base,p);
        c.drawLine(left,(top+base)*.5f,right,(top+base)*.5f,p);
        text(c,zoom?"18":"0",left,h-4*dp,Design.MUTED,10,Paint.Align.LEFT);
        text(c,zoom?"20":"8",left+(right-left)/3,h-4*dp,Design.MUTED,10,Paint.Align.CENTER);
        text(c,zoom?"22":"16",left+2*(right-left)/3,h-4*dp,Design.MUTED,10,Paint.Align.CENTER);
        text(c,"24 кГц  ⇄",right,h-4*dp,Design.MUTED,10,Paint.Align.RIGHT);
        if(previous!=null) drawTrace(c,previous,left,right,top,base,true);
        if(current!=null) drawTrace(c,current,left,right,top,base,false);
        // Recent spectra stack vertically. The newest slice is always at the bottom.
        float historyTop = base + 4*dp, historyBottom = h - 16*dp;
        float split = historyTop + (historyBottom-historyTop)*(HISTORY_ROWS-nextRow)/HISTORY_ROWS;
        drawHistory(c, left, right, historyTop, split, nextRow, HISTORY_ROWS);
        if (nextRow != 0) drawHistory(c, left, right, split, historyBottom, 0, nextRow);
    }
    private void drawHistory(Canvas c, float left, float right, float top, float bottom, int from, int to) {
        historySource.set(zoom ? 384 : 0, from, ChatSpectrum.HALF, to);
        historyTarget.set(left, top, right, bottom);
        c.drawBitmap(history, historySource, historyTarget, pixels);
    }
    private void drawTrace(Canvas c,ChatSpectrum.Frame f,float l,float r,float top,float base,boolean trail) {
        int low=zoom?384:0, bins=ChatSpectrum.HALF-low;
        int columns=Math.min(bins,Math.max(2,(int)((r-l)/(2*dp))));
        line.rewind(); fill.rewind(); fill.moveTo(l,base);
        for(int i=0;i<columns;i++){
            float level=-120;
            for(int k=low+i*bins/columns;k<low+(i+1)*bins/columns;k++) level=Math.max(level,f.db()[k]);
            float x=l+(r-l)*i/(columns-1f), y=height(level,top,base);
            if(i==0) line.moveTo(x,y); else line.lineTo(x,y);
            fill.lineTo(x,y);
        }
        if(!trail) {
            fill.lineTo(r,base); fill.close(); p.setColor(0xffffffff); p.setShader(wash);
            c.drawPath(fill,p); p.setShader(null);
        }
        p.setColor((accent()&0xffffff)|(trail ? 0x44000000 : 0xff000000));
        p.setStyle(Paint.Style.STROKE); p.setStrokeWidth((trail?1:1.45f)*dp); c.drawPath(line,p);
        p.setStyle(Paint.Style.FILL);
        int peak=zoom ? f.upperPeak() : f.widePeak();
        if(!trail && peak>=low) {
            float x=l+(r-l)*(peak-low)/bins,y=height(f.db()[peak],top,base);
            p.setColor((accent()&0xffffff)|0x44000000); c.drawCircle(x,y,4.8f*dp,p);
            p.setColor(accent()); c.drawCircle(x,y,2.1f*dp,p);
        }
    }
    private float height(float db,float top,float base) {
        return base-(base-top)*Math.max(0,Math.min(1,(db+90)/80));
    }
}
