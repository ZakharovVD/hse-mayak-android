package app.mayak.transfer;

import static app.mayak.transfer.Design.*;
import static app.mayak.transfer.SignalArtwork.Mark.*;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.animation.OvershootInterpolator;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.core.view.ViewCompat;
import androidx.core.view.OneShotPreDrawListener;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat;

import java.util.function.Consumer;

final class ChatView {
    private static final int ACCENT = Channel.SOUND.color;
    private static final int SURFACE = 0xff1c292f;
    private static final int OUTGOING = 0xff302b41;
    private static final int QUOTE_SURFACE = 0xff252134;
    private static final int OUTLINE = 0xff514560;
    private static final int DARK_INK = 0xff231d30;
    private static final int ROW_HEIGHT = 48;

    final EditText input;
    final ChatSignalView spectrum;
    final TextView retry;

    private final Design ui;
    private final Context context;
    private final ScrollView scroll;
    private final LinearLayout body;
    private final LinearLayout messages;
    private final TextView status, counter, latest, accessoryTitle, accessorySubtitle;
    private final View dot;
    private final FrameLayout send, attach;
    private final LinearLayout accessory;
    private final SignalArtwork.Icon sendArrow, sendCheck, accessoryFile, accessoryReply;
    private final ProgressBar spinner;
    private final LinearLayout transfer;
    private final TextView transferStatus, transferTime;
    private final ProgressBar transferBar;
    private final java.util.Map<Long,TextView> labels = new java.util.HashMap<>();
    private final java.util.Map<Long,View> unread = new java.util.HashMap<>();
    private final java.util.function.LongPredicate seen;
    private String peer, serviceLabel, connectionLabel;
    private boolean listening;
    private final Runnable expirePeer = () -> { peer=null; renderStatus(); };
    private View empty;
    private TextView emptyHint;
    private PopupWindow menu;
    private int pending;
    private boolean readingEnd = true;
    private boolean sending;
    private boolean confirming;
    private boolean followScheduled;
    private boolean smoothFollow;
    private boolean overLimit;
    private int sendFill;

    ChatView(Design ui, LinearLayout root, LinearLayout body, LinearLayout microphone, View profiles, Runnable retryAction,
             String draft, Consumer<String> changeDraft, Runnable attachAction, Runnable removeAccessory,
             Runnable sendAction, java.util.function.LongPredicate seen) {
        this.ui = ui;
        this.seen = seen;
        context = ui.context;
        this.body = body;
        scroll = (ScrollView) body.getParent();
        scroll.setId(R.id.chat_conversation_scroll);

        LinearLayout connection = ui.col();
        connection.setPadding(ui.dp(14), ui.dp(2), ui.dp(14), ui.dp(7));
        dot = new View(context);
        microphone.addView(dot, new LinearLayout.LayoutParams(ui.dp(5), ui.dp(5)));
        status = ui.text("", 12, MUTED, false);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        LinearLayout.LayoutParams statusParams = new LinearLayout.LayoutParams(0, -2, 1);
        statusParams.leftMargin = ui.dp(8);
        microphone.addView(status, statusParams);
        ui.add(connection, profiles, 0);
        spectrum = new ChatSignalView(context);
        ui.addFixed(connection,spectrum,94,5);
        retry = ui.button("Подключить микрофон", INK, PANEL, retryAction);
        retry.setVisibility(View.GONE);
        ui.add(connection, retry, 4);
        root.addView(connection, 1, new LinearLayout.LayoutParams(-1, -2));

        FrameLayout timeline = new FrameLayout(context);
        int scrollPosition = root.indexOfChild(scroll);
        root.removeView(scroll);
        timeline.addView(scroll, new FrameLayout.LayoutParams(-1, -1));
        root.addView(timeline, scrollPosition, new LinearLayout.LayoutParams(-1, 0, 1));
        body.setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(12));
        body.setGravity(Gravity.CENTER_VERTICAL);
        messages = ui.col();
        ui.add(body, messages, 0);
        showEmpty();
        latest = ui.button("К последним", INK, SURFACE, () -> goToEnd(true));
        latest.setId(R.id.chat_latest);
        latest.setTextSize(13);
        latest.setMinHeight(ui.dp(48));
        latest.setVisibility(View.GONE);
        FrameLayout.LayoutParams latestPosition = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.END);
        latestPosition.setMargins(ui.dp(12), 0, ui.dp(12), ui.dp(10));
        timeline.addView(latest, latestPosition);
        scroll.setOnScrollChangeListener((view, x, y, oldX, oldY) -> {
            readingEnd = remaining() <= ui.dp(48);
            updateLatest();
            visibleMessages();
        });
        scroll.addOnLayoutChangeListener((view, l, t, r, b, oldL, oldT, oldR, oldB) -> {
            if (b - t != oldB - oldT && readingEnd) goToEnd(false);
        });

        LinearLayout composer = ui.col();
        composer.setPadding(ui.dp(10), ui.dp(4), ui.dp(10), ui.dp(9));
        root.addView(composer, new LinearLayout.LayoutParams(-1, -2));
        transfer=ui.col();
        transfer.setBackground(ui.card(OUTGOING,0,12));
        ui.inset(transfer,11,7);
        LinearLayout info=ui.row();
        transferStatus=ui.text("Подготовка сигнала…",12,INK,true);
        transferStatus.setId(R.id.chat_transfer_status);
        info.addView(transferStatus,new LinearLayout.LayoutParams(0,-2,1));
        transferTime=ui.text("",12,ACCENT,true);
        info.addView(transferTime);
        ui.add(transfer,info,0);
        transferBar=new ProgressBar(context,null,android.R.attr.progressBarStyleHorizontal);
        transferBar.setProgressTintList(ColorStateList.valueOf(ACCENT));
        transferBar.setProgressBackgroundTintList(ColorStateList.valueOf(OUTLINE));
        transferBar.setMax(1000);
        transferBar.setId(R.id.chat_transfer_progress);
        ui.addFixed(transfer,transferBar,6,4);
        transfer.setVisibility(View.GONE);
        ui.add(composer,transfer,0);
        counter = ui.text("", 11, MUTED, true);
        counter.setGravity(Gravity.END);
        counter.setPadding(0, 0, ui.dp(6), 0);
        counter.setVisibility(View.GONE);
        ui.add(composer, counter, 0);

        accessory = ui.row();
        accessory.setId(R.id.chat_draft_accessory);
        accessory.setBackground(ui.card(OUTGOING, OUTLINE, 15));
        accessory.setPadding(ui.dp(6), 0, ui.dp(2), 0);
        FrameLayout badge = new FrameLayout(context);
        accessoryFile = icon(FILE, ACCENT, 20);
        accessoryReply = icon(REPLY, ACCENT, 20);
        badge.addView(accessoryFile, new FrameLayout.LayoutParams(-1, -1));
        badge.addView(accessoryReply, new FrameLayout.LayoutParams(-1, -1));
        accessory.addView(badge, new LinearLayout.LayoutParams(ui.dp(38), ui.dp(38)));
        LinearLayout preview = ui.col();
        accessoryTitle = ui.text("", 12, ACCENT, true);
        accessorySubtitle = ui.text("", 13, INK, false);
        accessorySubtitle.setSingleLine(true);
        accessorySubtitle.setEllipsize(TextUtils.TruncateAt.END);
        ui.add(preview, accessoryTitle, 0);
        ui.add(preview, accessorySubtitle, 3);
        accessory.addView(preview, new LinearLayout.LayoutParams(0, -2, 1));
        FrameLayout remove = action("Убрать из черновика", CLOSE, MUTED, removeAccessory);
        remove.setId(R.id.chat_remove_accessory);
        accessory.addView(remove, new LinearLayout.LayoutParams(ui.dp(ROW_HEIGHT), ui.dp(ROW_HEIGHT)));
        accessory.setVisibility(View.GONE);
        ui.add(composer, accessory, 3);

        LinearLayout row = ui.row();
        row.setGravity(Gravity.BOTTOM);
        LinearLayout field = ui.row();
        field.setGravity(Gravity.BOTTOM);
        field.setBackground(ui.card(SURFACE, LINE, 23));
        attach = action("Прикрепить файл", ATTACH, ACCENT, attachAction);
        attach.setId(R.id.chat_attach);
        field.addView(attach, new LinearLayout.LayoutParams(ui.dp(ROW_HEIGHT), ui.dp(ROW_HEIGHT)));
        input = new EditText(context);
        input.setId(R.id.chat_message_input);
        input.setTextColor(INK);
        input.setHintTextColor(MUTED);
        input.setTextSize(16);
        input.setBackgroundColor(Color.TRANSPARENT);
        input.setPadding(0, ui.dp(13), ui.dp(12), ui.dp(12));
        input.setHint("Сообщение");
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE |
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setMinHeight(ui.dp(ROW_HEIGHT));
        input.setMaxLines(4);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(8192)});
        input.setVerticalScrollBarEnabled(true);
        input.setText(draft);
        input.setSelection(input.length());
        input.setOnFocusChangeListener((view, focused) ->
                field.setBackground(ui.card(SURFACE, focused ? OUTLINE : LINE, 23)));
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                changeDraft.accept(s.toString());
            }
            @Override public void afterTextChanged(Editable s) {}
        });
        field.addView(input, new LinearLayout.LayoutParams(0, -2, 1));
        row.addView(field, new LinearLayout.LayoutParams(0, -2, 1));

        send = action("Отправить", null, DARK_INK, sendAction);
        send.setId(R.id.chat_send);
        send.setSoundEffectsEnabled(false);
        sendArrow = icon(UP, DARK_INK, 23);
        sendCheck = icon(CHECK, DARK_INK, 22);
        send.addView(sendArrow, new FrameLayout.LayoutParams(-1, -1));
        send.addView(sendCheck, new FrameLayout.LayoutParams(-1, -1));
        spinner = new ProgressBar(context, null, android.R.attr.progressBarStyleSmall);
        spinner.setIndeterminateTintList(ColorStateList.valueOf(DARK_INK));
        spinner.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        send.addView(spinner, new FrameLayout.LayoutParams(ui.dp(21), ui.dp(21), Gravity.CENTER));
        LinearLayout.LayoutParams sendPosition = new LinearLayout.LayoutParams(ui.dp(ROW_HEIGHT), ui.dp(ROW_HEIGHT));
        sendPosition.leftMargin = ui.dp(7);
        row.addView(send, sendPosition);
        ui.add(composer, row, 4);

        root.setFocusableInTouchMode(true);
        root.requestFocus();
        connection("Подключаем микрофон…", false, false);
        updateDraft(0, false, false);
    }

    void connection(String message, boolean listening, boolean sending) {
        boolean starting=sending && !this.sending;
        this.sending = sending;
        this.listening=listening;
        connectionLabel=message;
        serviceLabel=null;
        renderStatus();
        dot.setBackground(ui.card(listening ? MINT : sending ? ACCENT : MUTED, 0, 3));
        spectrum.mode(listening || sending,sending);
        transfer.setVisibility(sending ? View.VISIBLE : View.GONE);
        if(starting) {
            transferStatus.setText("Подготовка сигнала…"); transferTime.setText("");
            transferBar.setProgress(0);
        }
        renderSend();
    }

    void position(ChatPlayback.Position p) {
        if(!sending) return;
        String step=p.gap() ? "Пауза" : "Пакет "+p.packet()+"/"+p.packets();
        if(p.copies()>1) step+=" · копия "+p.copy()+"/"+p.copies();
        String timing=p.percent()+"% · "+p.secondsLeft()+" с";
        if(!TextUtils.equals(transferStatus.getText(),step)) transferStatus.setText(step);
        if(!TextUtils.equals(transferTime.getText(),timing)) transferTime.setText(timing);
        transferBar.setProgress((int)(1000*p.played()/p.total()),ValueAnimator.areAnimatorsEnabled());
    }

    void peer(String name) {
        peer=name; status.removeCallbacks(expirePeer); status.postDelayed(expirePeer,85000);
        renderStatus();
    }
    void service(String label) {
        serviceLabel=label;
        spectrum.mode(label!=null || listening || sending,label!=null || sending);
        renderStatus();
    }
    private void renderStatus() {
        String value=serviceLabel!=null && !sending ? "Служебный эфир · "+serviceLabel :
                listening && peer!=null ? "На связи · "+peer : connectionLabel;
        if(!TextUtils.equals(value,status.getText())) status.setText(value);
        if (emptyHint != null) {
            String hint = sending ? "Идёт передача первого сообщения" : peer != null
                    ? "Можно отправить первое сообщение" : "Откройте звуковой чат\nна втором телефоне.";
            if (!TextUtils.equals(hint, emptyHint.getText())) emptyHint.setText(hint);
        }
    }

    void updateDraft(int bytes, boolean canSend, boolean fileLoading) {
        boolean invalid = bytes > Protocol.MAX_SOUND;
        boolean hadCounter = counter.getVisibility() == View.VISIBLE;
        if (bytes >= Protocol.MAX_SOUND - 64) {
            counter.setText(context.getString(R.string.chat_byte_count, bytes, Protocol.MAX_SOUND));
            counter.setTextColor(invalid ? Design.ERROR : MUTED);
            counter.setVisibility(View.VISIBLE);
            if (!hadCounter) arrive(counter, 4, .98f);
        } else if (hadCounter) counter.setVisibility(View.GONE);
        if (invalid != overLimit) {
            ViewCompat.setStateDescription(input, invalid ? "Превышен звуковой лимит" : null);
            overLimit = invalid;
        }
        boolean wasEnabled = send.isEnabled();
        send.setEnabled(canSend);
        attach.setEnabled(!fileLoading);
        attach.setAlpha(fileLoading ? .5f : 1);
        renderSend();
        if (!wasEnabled && canSend && !confirming) arrive(sendArrow, 3, .78f);
    }

    void draftAccessory(Protocol.Payload file, String quote, boolean animate) {
        boolean isFile = file != null;
        input.setEnabled(!isFile);
        input.setHint(isFile ? "Текст после файла" : "Сообщение");
        if (!isFile && quote.isEmpty()) {
            accessory.setVisibility(View.GONE);
            return;
        }
        accessoryTitle.setText(isFile ? file.bytes.length + " Б · Файл" : "Ответ на сообщение");
        accessorySubtitle.setText(isFile ? file.name : quote);
        accessoryFile.setVisibility(isFile ? View.VISIBLE : View.GONE);
        accessoryReply.setVisibility(isFile ? View.GONE : View.VISIBLE);
        accessory.setVisibility(View.VISIBLE);
        if (animate) arrive(accessory, 6, .97f);
    }

    void focusReply() {
        input.requestFocus();
        input.setSelection(input.length());
        input.post(() -> context.getSystemService(InputMethodManager.class)
                .showSoftInput(input, InputMethodManager.SHOW_IMPLICIT));
    }

    void played() {
        connection("Воспроизведено · включаем микрофон",false,false);
        confirming = true;
        renderSend();
        arrive(sendCheck, 3, .72f);
        send.postDelayed(() -> {
            confirming = false;
            renderSend();
        }, 440);
    }

    private void renderSend() {
        int fill = confirming ? MINT : send.isEnabled() || sending ? ACCENT : 0xff47555c;
        if (fill != sendFill) {
            send.setBackground(ui.ripple(ui.card(fill, 0, 24), 24));
            sendFill = fill;
        }
        send.setContentDescription(confirming ? "Сигнал воспроизведён" : sending ? "Отправка" : "Отправить");
        sendCheck.setVisibility(confirming ? View.VISIBLE : View.INVISIBLE);
        sendArrow.setVisibility(!sending && !confirming ? View.VISIBLE : View.INVISIBLE);
        spinner.setVisibility(sending && !confirming ? View.VISIBLE : View.GONE);
    }

    void append(Protocol.Payload payload, boolean received, long id, boolean needsSeen, String time, boolean animate, boolean trim,
                Runnable copy, Consumer<String> reply, Runnable save) {
        boolean follow = readingEnd || !received;
        if (empty != null) {
            messages.removeView(empty);
            empty = null;
            emptyHint = null;
            body.setGravity(Gravity.BOTTOM);
        } else if (trim) {
            View oldest = messages.getChildAt(0);
            if(oldest.getTag() instanceof Long key) { labels.remove(key); unread.remove(key); }
            LinearLayout.LayoutParams margins = (LinearLayout.LayoutParams) oldest.getLayoutParams();
            int removedHeight = oldest.getHeight() + margins.topMargin + margins.bottomMargin;
            messages.removeViewAt(0);
            if (!follow) scroll.scrollBy(0, -removedHeight);
        }
        boolean isFile = payload.kind == Protocol.Kind.FILE;
        LinearLayout container = ui.col();
        container.setTag(id);
        container.setPadding(received ? 0 : ui.dp(44), ui.dp(4), received ? ui.dp(44) : 0, 0);
        container.setGravity(received ? Gravity.START : Gravity.END);
        LinearLayout bubble = ui.col();
        GradientDrawable surface = ui.card(received ? SURFACE : OUTGOING, received ? LINE : OUTLINE, 17);
        float large = ui.dp(17), small = ui.dp(5);
        surface.setCornerRadii(new float[]{large, large, large, large,
                received ? large : small, received ? large : small,
                received ? small : large, received ? small : large});
        bubble.setBackground(surface);
        ui.inset(bubble, 12, 8);
        String value = payload.preview();
        int quoteEnd = payload.kind == Protocol.Kind.TEXT && value.startsWith("> ") ? value.indexOf('\n') : -1;
        boolean quoted = quoteEnd > 2 && quoteEnd < value.length() - 1;
        if (quoted) {
            TextView quote = ui.text(value.substring(2, quoteEnd), 13, received ? MINT : ACCENT, false);
            quote.setBackground(ui.card(received ? NIGHT : QUOTE_SURFACE, 0, 8));
            quote.setMaxLines(2);
            quote.setEllipsize(TextUtils.TruncateAt.END);
            ui.inset(quote, 8, 5);
            ui.add(bubble, quote, 0);
            value = value.substring(quoteEnd + 1);
        }
        TextView content = ui.text(value, 16, INK, isFile);
        if (isFile) {
            TextView fileLabel = ui.label("ФАЙЛ · " + payload.bytes.length + " Б", received ? MINT : ACCENT);
            ui.add(bubble, fileLabel, 0);
        }
        ui.add(bubble, content, isFile || quoted ? 4 : 0);
        TextView meta = ui.text(time, 11, received ? MUTED : ACCENT, false);
        meta.setGravity(Gravity.END);
        ui.add(bubble, meta, 5);
        if (isFile) {
            bubble.setOnClickListener(view -> save.run());
            ViewCompat.replaceAccessibilityAction(bubble, AccessibilityActionCompat.ACTION_CLICK, "Сохранить файл", null);
        }
        String replyText = value;
        Runnable replyAction = reply == null ? null : () -> reply.accept(replyText);
        bubble.setOnLongClickListener(anchor -> {
            showMenu(anchor, received, copy, replyAction, save);
            return true;
        });
        ViewCompat.replaceAccessibilityAction(bubble, AccessibilityActionCompat.ACTION_LONG_CLICK,
                "Действия с сообщением", null);
        container.addView(bubble, new LinearLayout.LayoutParams(-2, -2));
        ui.add(messages, container, 2);
        if(id!=0) {
            labels.put(id,meta);
            if(needsSeen) {
                unread.put(id,content);
                OneShotPreDrawListener.add(scroll,this::visibleMessages);
            }
        }
        if (!animate) return;
        arrive(bubble, 8, .98f);
        if (follow) goToEnd(false);
        else {
            pending++;
            updateLatest();
        }
    }

    void metadata(long id,String value) {
        TextView label=labels.get(id);
        if(label!=null && !TextUtils.equals(label.getText(),value)) label.setText(value);
    }
    void visibleMessages() {
        if(unread.isEmpty() || !scroll.isShown() || !scroll.hasWindowFocus()) return;
        Rect rect=new Rect();
        for(var it=unread.entrySet().iterator();it.hasNext();) {
            var entry=it.next();
            View text=entry.getValue();
            if(text.getGlobalVisibleRect(rect) && rect.height()>=Math.min(text.getHeight(),ui.dp(16)) && rect.height()>0) {
                if (seen.test(entry.getKey())) it.remove();
            }
        }
    }

    void goToEnd(boolean smooth) {
        readingEnd = true;
        pending = 0;
        latest.setVisibility(View.GONE);
        smoothFollow |= smooth;
        if (followScheduled) return;
        followScheduled = true;
        OneShotPreDrawListener.add(scroll, () -> {
            if (smoothFollow && ValueAnimator.areAnimatorsEnabled()) scroll.smoothScrollTo(0, body.getHeight());
            else scroll.scrollTo(0, body.getHeight());
            followScheduled = false;
            smoothFollow = false;
        });
        scroll.invalidate();
    }

    void closeMenu() {
        if (menu != null) menu.dismiss();
    }

    private void showEmpty() {
        LinearLayout welcome = ui.col();
        welcome.setGravity(Gravity.CENTER_HORIZONTAL);
        SignalArtwork.Icon mark = icon(SOUND, ACCENT, 25);
        welcome.addView(mark, new LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)));
        TextView hint = ui.text("Откройте звуковой чат\nна втором телефоне.", 14, MUTED, false);
        emptyHint = hint;
        hint.setGravity(Gravity.CENTER);
        ui.add(welcome, hint, 4);
        ui.add(messages, welcome, 0);
        empty = welcome;
    }

    private int remaining() {
        return body.getHeight() - scroll.getHeight() - scroll.getScrollY();
    }

    private void updateLatest() {
        if (remaining() <= ui.dp(16)) pending = 0;
        if (remaining() <= ui.dp(48) && pending == 0) {
            latest.setVisibility(View.GONE);
            return;
        }
        String caption = pending > 0 ? "↓  Новые · " + pending : "↓  К последним";
        if (!TextUtils.equals(latest.getText(), caption)) latest.setText(caption);
        if (latest.getVisibility() != View.VISIBLE) {
            latest.setVisibility(View.VISIBLE);
            arrive(latest, 5, .95f);
        }
    }

    private void showMenu(View anchor, boolean received, Runnable copy, Runnable reply, Runnable save) {
        closeMenu();
        LinearLayout options = ui.tile(0xff253138, LINE, 16);
        ui.inset(options, 4, 4);
        addOption(options, "Копировать", COPY, copy);
        if (reply != null) addOption(options, "Ответить", REPLY, reply);
        if (save != null) addOption(options, "Сохранить файл", FILE, save);
        int width = ui.dp(186);
        options.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int height = options.getMeasuredHeight();
        int gap = ui.dp(5);
        Rect timeline = new Rect();
        scroll.getGlobalVisibleRect(timeline);
        Rect anchorBounds = new Rect();
        anchor.getGlobalVisibleRect(anchorBounds);
        boolean above = timeline.bottom - anchorBounds.bottom < height + gap;
        int offset = above ? -anchor.getHeight() - height - gap : gap;
        menu = new PopupWindow(options, width, height, true);
        menu.setBackgroundDrawable(ui.card(Color.TRANSPARENT, 0, 16));
        menu.setOutsideTouchable(true);
        menu.setElevation(ui.dp(8));
        menu.setAnimationStyle(0);
        menu.setOnDismissListener(() -> menu = null);
        menu.showAsDropDown(anchor, 0, offset, received ? Gravity.START : Gravity.END);
        options.setPivotX(received ? 0 : width);
        options.setPivotY(above ? height : 0);
        arrive(options, above ? -5 : 5, .94f);
    }

    private void addOption(LinearLayout options, String text, SignalArtwork.Mark mark, Runnable run) {
        TextView option = ui.button(text, INK, Color.TRANSPARENT, () -> {
            closeMenu();
            run.run();
        });
        option.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        option.setTextSize(14);
        LinearLayout line = ui.row();
        line.addView(icon(mark, ACCENT, 19), new LinearLayout.LayoutParams(ui.dp(36), ui.dp(48)));
        line.addView(option, new LinearLayout.LayoutParams(0, -2, 1));
        line.setBackground(ui.ripple(ui.card(Color.TRANSPARENT, 0, 12), 12));
        line.setOnClickListener(view -> option.performClick());
        line.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        ui.add(options, line, 0);
    }

    private FrameLayout action(String label, SignalArtwork.Mark mark, int color, Runnable run) {
        FrameLayout button = new FrameLayout(context);
        button.setBackground(ui.ripple(ui.card(Color.TRANSPARENT, 0, 24), 24));
        button.setContentDescription(label);
        button.setFocusable(true);
        button.setOnClickListener(view -> run.run());
        button.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName("android.widget.Button");
            }
        });
        if (mark != null) button.addView(icon(mark, color, 22), new FrameLayout.LayoutParams(-1, -1));
        return button;
    }

    private SignalArtwork.Icon icon(SignalArtwork.Mark mark, int color, int size) {
        return new SignalArtwork.Icon(context, mark, color, size);
    }

    private void arrive(View view, int rise, float scale) {
        if (!ValueAnimator.areAnimatorsEnabled()) return;
        view.animate().cancel();
        view.setTranslationY(ui.dp(rise));
        view.setAlpha(.35f);
        view.setScaleX(scale);
        view.setScaleY(scale);
        view.animate().translationY(0).alpha(1).scaleX(1).scaleY(1)
                .setInterpolator(new OvershootInterpolator(.66f)).setDuration(210).start();
    }

}
