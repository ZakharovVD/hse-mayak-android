package app.mayak.transfer;

import static app.mayak.transfer.Design.*;

import android.Manifest;
import android.animation.ValueAnimator;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputFilter;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.transition.AutoTransition;
import android.transition.TransitionManager;
import android.transition.TransitionSet;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.ComponentActivity;
import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.camera.view.PreviewView;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;

import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends ComponentActivity {
    enum Page { HOME, COMPOSE, RECEIVE, PREPARE, TRANSMIT, LISTEN, CHAT, RESULT, HISTORY, METRICS, ERROR, PRIVACY }
    private static final int DARK = 0xff172321;
    private static final int GOOD_PANEL = 0xff1b3028;
    private static final int BAD_PANEL = 0xff302727;
    private static final int BAD_LINE = 0xff75534e;
    private static final int AUDIO_PANEL = 0xff232435;
    private static final int OPTICAL_PANEL = 0xff1b303b;
    private static final Locale RU = Locale.forLanguageTag("ru-RU");
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private String receiptAccessKey = "";
    private Design ui;
    private Journal journal;
    private Page page = Page.HOME;
    private LinearLayout root, body;
    private FrameLayout badgeSlot;
    private Channel mode = Channel.QR;
    private SoundProfile soundProfile = SoundProfile.ULTRA;
    private AlertDialog tuningDialog;
    private Protocol.Kind kind = Protocol.Kind.FILE;
    private Protocol.Payload file, outgoing, incoming;
    private String text = "", code = "";
    private String draftError = "";
    private String errorMessage = "";
    private boolean errorReceiving;
    private boolean probeShown;
    private boolean probeInFlight;
    private boolean samples;
    private boolean saving;
    private boolean loadingFile;
    private Channel historyFilter;
    private Uri savedUri;
    private long receiveStarted;
    private long receiveMs;
    private long receiveId;
    private HardwareSession session;
    private Runnable permissionAction;
    private TextView stageStatus, progressText, micStatus, noiseStatus, dataStatus, opticalStatus, timer;
    private TextView hybridCamera, hybridSound, hybridBlocks;
    private TextView hybridQrDetail, hybridSoundDetail, hybridRecoveredDetail;
    private int hybridQrCount, hybridSoundCount, hybridRecoveredCount, hybridTotal;
    private Design.Meter wave, packetBar, micBar, noiseBar;
    private Design.Reticle reticle;
    private SignalArtwork.Bits opticalBits;
    private ImageView qrImage;
    private boolean didHaptic;
    private final ArrayList<ChatEntry> chatLog = new ArrayList<>();
    private ChatView chat;
    private String chatDraft = "", chatQuote = "";
    private boolean chatListening;
    private boolean chatLoadingAttachment;
    private Protocol.Payload chatFile, chatAttachment;
    private ChatSend chatSending;
    private final Protocol.SoundInbox chatInbox = new Protocol.SoundInbox(null, ChatLink.DEDUPLICATION_WINDOW);
    private ChatLink chatLink;
    private final java.util.LinkedHashMap<Integer,String> peerNames = new java.util.LinkedHashMap<>();

    private record ChatEntry(Protocol.Payload payload, boolean received, long timestamp, long id, int receipt) {
        ChatEntry withReceipt(int next) { return new ChatEntry(payload,received,timestamp,id,next); }
    }
    private record ChatSend(Protocol.Payload payload, String draft, String quote) {}

    private final ActivityResultLauncher<String[]> pickDocument = registerForActivityResult(
            new ActivityResultContracts.OpenDocument(), uri -> {
                if (uri == null) return;
                loadingFile = true;
                draftError = "";
                if (page == Page.COMPOSE) compose();
                io.execute(() -> {
                    try {
                        Protocol.Payload result = Documents.read(getContentResolver(), uri);
                        handler.post(() -> {
                            if (isDestroyed()) return;
                            loadingFile = false;
                            file = result;
                            if (page == Page.COMPOSE && kind == Protocol.Kind.FILE) compose();
                        });
                    } catch (Exception e) {
                        handler.post(() -> {
                            if (isDestroyed()) return;
                            loadingFile = false;
                            draftError = e instanceof IllegalArgumentException ? e.getMessage() :
                                    "Не удалось прочитать файл. Выберите доступный документ.";
                            if (page == Page.COMPOSE) compose();
                        });
                    }
                });
            });
    private final ActivityResultLauncher<Intent> createDocument = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), result -> {
                Uri uri = result.getData() == null ? null : result.getData().getData();
                if (result.getResultCode() != RESULT_OK || uri == null || incoming == null) return;
                Protocol.Payload payload = incoming;
                long id = receiveId;
                saving = true;
                errorMessage = "";
                result();
                io.execute(() -> {
                    try {
                        Documents.write(getContentResolver(), uri, payload);
                        String detail = "Файл сохранён · SHA-256 совпал";
                        try { journal.saved(id); }
                        catch (RuntimeException failure) { detail = "Файл сохранён, запись в журнале не обновилась"; }
                        String status = detail;
                        handler.post(() -> {
                            if (isDestroyed() || incoming != payload) return;
                            saving = false;
                            savedUri = uri;
                            if (!status.endsWith("совпал")) errorMessage = status;
                            if (page == Page.RESULT) result();
                        });
                    } catch (Exception failure) {
                        handler.post(() -> {
                            if (isDestroyed() || incoming != payload) return;
                            saving = false;
                            errorMessage = "Не удалось сохранить файл. Выберите другую папку и повторите.";
                            if (page == Page.RESULT) result();
                        });
                    }
                });
            });
    private final ActivityResultLauncher<String> permit = registerForActivityResult(
            new ActivityResultContracts.RequestPermission(), granted -> {
                Runnable action = permissionAction;
                permissionAction = null;
                if (granted && action != null) action.run();
                else if (!granted) failScreen(mode == Channel.SOUND ? "Нет доступа к микрофону." : "Нет доступа к камере.",
                        page == Page.RECEIVE);
            });
    private final ActivityResultLauncher<String[]> permitHybrid = registerForActivityResult(
            new ActivityResultContracts.RequestMultiplePermissions(), granted -> {
                if (page != Page.RECEIVE || mode != Channel.HYBRID) return;
                if (hasHybridPermissions()) listen();
                else failScreen("Нет доступа к камере или микрофону. Для «QR + звук» нужны оба разрешения.", true);
            });
    private final ActivityResultLauncher<String> permitChat = registerForActivityResult(
            new ActivityResultContracts.RequestPermission(), granted -> {
                if (page != Page.CHAT) return;
                if (granted) startChat();
                else chatUnavailable("Для общения разрешите доступ к микрофону.");
            });
    private final ActivityResultLauncher<String[]> pickChatDocument = registerForActivityResult(
            new ActivityResultContracts.OpenDocument(), uri -> {
                if (uri == null) return;
                chatLoadingAttachment = true;
                refreshChatSend();
                io.execute(() -> {
                    try {
                        Protocol.Payload payload = Documents.readSoundAttachment(getContentResolver(), uri);
                        handler.post(() -> {
                            if (isDestroyed()) return;
                            chatAttachment = payload;
                            chatLoadingAttachment = false;
                            refreshChatAccessory(true);
                        });
                    } catch (Exception error) {
                        String message = error instanceof IllegalArgumentException ? error.getMessage() :
                                "Не удалось прочитать файл. Выберите доступный документ.";
                        handler.post(() -> {
                            if (isDestroyed()) return;
                            chatLoadingAttachment = false;
                            refreshChatSend();
                            Toast.makeText(this, message, Toast.LENGTH_LONG).show();
                        });
                    }
                });
            });
    private final ActivityResultLauncher<String> saveChatDocument = registerForActivityResult(
            new ActivityResultContracts.CreateDocument("application/octet-stream"), uri -> {
                Protocol.Payload payload = chatFile;
                chatFile = null;
                if (uri == null || payload == null) return;
                io.execute(() -> {
                    String message;
                    try {
                        Documents.write(getContentResolver(), uri, payload);
                        message = "Файл сохранён";
                    } catch (Exception failure) {
                        message = "Не удалось сохранить файл";
                    }
                    String status = message;
                    handler.post(() -> {
                        if (!isDestroyed()) Toast.makeText(this, status, Toast.LENGTH_SHORT).show();
                    });
                });
            });

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        var prefs=getSharedPreferences("chat.identity",MODE_PRIVATE);
        var entropy=new java.security.SecureRandom();
        int station=prefs.getInt("station",0);
        if(!ChatLink.member(station)) {
            station=0x6d000000|(entropy.nextInt()&0xffffff);
            prefs.edit().putInt("station",station).apply();
        }
        chatLink=new ChatLink(station,android.os.Build.MANUFACTURER,entropy);
        ui = new Design(this);
        journal = new Journal(this);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        getWindow().setVolumeControlStream(android.media.AudioManager.STREAM_MUSIC);
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() { back(); }
        });
        if (state != null) {
            mode = Channel.valueOf(state.getString("mode", "QR"));
            soundProfile = SoundProfile.valueOf(state.getString("soundProfile", SoundProfile.ULTRA.name()));
            kind = Protocol.Kind.valueOf(state.getString("kind", "FILE"));
            file = restore(state, "file");
            incoming = restore(state, "incoming");
            text = state.getString("text", "");
            code = state.getString("code", "");
            receiveMs = state.getLong("time");
            receiveId = state.getLong("entry");
            String uri = state.getString("savedUri");
            if (uri != null) savedUri = Uri.parse(uri);
            int[] counts = state.getIntArray("hybridCounts");
            if (counts != null && counts.length == 4) {
                hybridQrCount = counts[0];
                hybridSoundCount = counts[1];
                hybridRecoveredCount = counts[2];
                hybridTotal = counts[3];
            }
            Page prior = Page.valueOf(state.getString("page", "HOME"));
            chatDraft = state.getString("chatDraft", "");
            chatQuote = state.getString("chatQuote", "");
            Bundle names=state.getBundle("chatPeers");
            if(names!=null) for(String k:names.keySet()) peerNames.put(Integer.parseInt(k),names.getString(k));
            chatFile = restore(state, "chatFile");
            chatAttachment = restore(state, "chatAttachment");
            for (int i = 0; i < Math.min(24, state.getInt("chatLength")); i++) {
                String key = "chat-" + i;
                Protocol.Payload payload = restore(state, key);
                if (payload != null) chatLog.add(new ChatEntry(payload, state.getBoolean(key + "Received"),
                        state.getLong(key + "Time", System.currentTimeMillis()),state.getLong(key+"Id"),state.getInt(key+"Receipt")));
            }
            if (prior == Page.CHAT) {
                soundChat();
                return;
            }
            if (prior == Page.RESULT && incoming != null) { result(); return; }
            if (prior == Page.COMPOSE) { compose(); return; }
            if (prior == Page.RECEIVE) { receivePicker(); return; }
            if (prior == Page.HISTORY) { history(false); return; }
            if (prior == Page.METRICS) { history(true); return; }
            if (prior == Page.PRIVACY) { privacy(); return; }
        }
        home();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("page", page.name());
        out.putString("mode", mode.name());
        out.putString("soundProfile", soundProfile.name());
        out.putString("kind", kind.name());
        out.putString("text", text);
        out.putString("code", code);
        store(out, "file", file);
        store(out, "incoming", incoming);
        out.putLong("time", receiveMs);
        out.putLong("entry", receiveId);
        if (page == Page.RESULT && mode == Channel.HYBRID) {
            out.putIntArray("hybridCounts", new int[]{hybridQrCount, hybridSoundCount, hybridRecoveredCount, hybridTotal});
        }
        if (savedUri != null) out.putString("savedUri", savedUri.toString());
        out.putString("chatDraft", chatDraft);
        out.putString("chatQuote", chatQuote);
        Bundle names=new Bundle();
        for(var peer:peerNames.entrySet()) names.putString(String.valueOf(peer.getKey()),peer.getValue());
        out.putBundle("chatPeers",names);
        out.putInt("chatLength", chatLog.size());
        store(out, "chatFile", chatFile);
        store(out, "chatAttachment", chatAttachment);
        for (int i = 0; i < chatLog.size(); i++) {
            ChatEntry entry = chatLog.get(i);
            String key = "chat-" + i;
            store(out, key, entry.payload());
            out.putBoolean(key + "Received", entry.received());
            out.putLong(key + "Time", entry.timestamp());
            out.putLong(key+"Id",entry.id());
            out.putInt(key+"Receipt",entry.receipt());
        }
    }

    private static void store(Bundle state, String key, Protocol.Payload p) {
        if (p == null) return;
        state.putString(key + "Kind", p.kind.name());
        state.putString(key + "Name", p.name);
        state.putByteArray(key, p.bytes);
    }

    private static Protocol.Payload restore(Bundle state, String key) {
        byte[] value = state.getByteArray(key);
        return value == null ? null : new Protocol.Payload(Protocol.Kind.valueOf(state.getString(key + "Kind")),
                state.getString(key + "Name"), value);
    }

    private void screen(Page target, String title, Channel badge) {
        screen(target, title, badge, null);
    }

    private void screen(Page target, String title, Channel badge, View subtitle) {
        if (chat != null) chat.closeMenu();
        if (page == Page.CHAT && target != Page.CHAT) hideKeyboard();
        page = target;
        root = ui.col();
        root.setBackgroundColor(NIGHT);
        ViewCompat.setOnApplyWindowInsetsListener(root, (view, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            Insets keyboard = insets.getInsets(WindowInsetsCompat.Type.ime());
            view.setPadding(bars.left, bars.top, bars.right, Math.max(bars.bottom, keyboard.bottom));
            return insets;
        });
        LinearLayout header = ui.row();
        ui.inset(header, 18, 6);
        if (target == Page.HOME) {
            View logo = new SignalArtwork.Icon(this, SignalArtwork.Mark.BEACON, GOLD, 20);
            logo.setBackground(ui.card(0xff382919, 0xff5b4833, 9));
            header.addView(logo, new LinearLayout.LayoutParams(ui.dp(33), ui.dp(33)));
        } else if (target != Page.HISTORY && target != Page.METRICS) {
            FrameLayout arrow = new FrameLayout(this);
            arrow.addView(new SignalArtwork.Icon(this, SignalArtwork.Mark.BACK, INK, 18),
                    new FrameLayout.LayoutParams(ui.dp(33), ui.dp(33), Gravity.CENTER));
            arrow.setBackground(ui.ripple(ui.card(PANEL, LINE, 12), 12));
            arrow.setContentDescription("Назад");
            arrow.setFocusable(true);
            arrow.setOnClickListener(v -> back());
            header.addView(arrow, new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));
        }
        TextView titleView = ui.text(title, 19, INK, true);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(0, -2, 1);
        if (header.getChildCount() > 0) titleParams.leftMargin = ui.dp(11);
        if (subtitle == null) header.addView(titleView, titleParams);
        else {
            LinearLayout titles = ui.col();
            ui.add(titles, titleView, 0);
            ui.add(titles, subtitle, 2);
            header.addView(titles, titleParams);
        }
        badgeSlot = badge == null ? null : new FrameLayout(this);
        if (badgeSlot != null) {
            updateBadge(badge);
            header.addView(badgeSlot, new LinearLayout.LayoutParams(-2, -2));
        }
        header.setMinimumHeight(ui.dp(56));
        root.addView(header, new LinearLayout.LayoutParams(-1, -2));
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.setVerticalScrollBarEnabled(false);
        body = ui.col();
        body.setPadding(ui.dp(18), ui.dp(10), ui.dp(18), ui.dp(15));
        scroll.addView(body, new ScrollView.LayoutParams(-1, -2));
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        if (target == Page.HOME || target == Page.HISTORY || target == Page.METRICS) navigation();
        setContentView(root);
        ViewCompat.requestApplyInsets(root);
        stageStatus = progressText = micStatus = noiseStatus = dataStatus = opticalStatus = timer = null;
        hybridCamera = hybridSound = hybridBlocks = null;
        hybridQrDetail = hybridSoundDetail = hybridRecoveredDetail = null;
        wave = packetBar = micBar = noiseBar = null;
        reticle = null;
        opticalBits = null;
        qrImage = null;
        chat = null;
        chatListening = false;
        chatSending = null;
    }

    private void updateBadge(Channel badge) {
        badgeSlot.removeAllViews();
        badgeSlot.addView(channelChip(badge), new FrameLayout.LayoutParams(-2, -2));
    }

    private void navigation() {
        LinearLayout nav = ui.row();
        ui.inset(nav, 11, 5);
        nav.setBackgroundColor(0xff152125);
        View divider = new View(this);
        divider.setBackgroundColor(LINE);
        root.addView(divider, new LinearLayout.LayoutParams(-1, ui.dp(1)));
        Page[] pages = {Page.HOME, Page.HISTORY, Page.METRICS};
        String[] titles = {"Главная", "История", "Метрики"};
        SignalArtwork.Mark[] marks = {SignalArtwork.Mark.HOME, SignalArtwork.Mark.HISTORY, SignalArtwork.Mark.METRICS};
        for (int i = 0; i < pages.length; i++) {
            Page item = pages[i];
            boolean selected = item == page;
            int ink = selected ? GOLD : MUTED;
            LinearLayout button = ui.col();
            button.setGravity(Gravity.CENTER);
            button.setMinimumHeight(ui.dp(49));
            ui.inset(button, 3, 5);
            button.setBackground(ui.ripple(ui.card(selected ? 0xff342a20 : Color.TRANSPARENT,
                    selected ? 0xff49392a : 0, 12), 12));
            button.addView(new SignalArtwork.Icon(this, marks[i], ink, 17),
                    new LinearLayout.LayoutParams(ui.dp(22), ui.dp(22)));
            TextView label = ui.text(titles[i], 11, ink, selected);
            label.setGravity(Gravity.CENTER);
            label.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            button.addView(label);
            button.setSelected(selected);
            button.setContentDescription(titles[i]);
            button.setFocusable(true);
            button.setOnClickListener(v -> {
                if (item == Page.HOME) home(); else history(item == Page.METRICS);
            });
            LinearLayout.LayoutParams pos = new LinearLayout.LayoutParams(0, -2, 1);
            pos.setMargins(ui.dp(2), 0, ui.dp(2), 0);
            nav.addView(button, pos);
        }
        root.addView(nav, new LinearLayout.LayoutParams(-1, -2));
    }

    private void heading(String title, String summary) {
        TextView titleView = ui.text(title, 30, INK, true);
        titleView.setLetterSpacing(-.038f);
        ViewCompat.setAccessibilityHeading(titleView, true);
        ui.add(body, titleView, 0);
        ui.add(body, ui.text(summary, 14, MUTED, false), 8);
    }

    private TextView footer(String main, int tint, Runnable action, String secondary, Runnable alternative) {
        body.addView(new View(this), new LinearLayout.LayoutParams(-1, ui.dp(12), 1));
        boolean darkText = tint != PANEL && tint != Color.TRANSPARENT;
        TextView primary = ui.button(main, darkText ? DARK : INK, tint, action);
        ui.add(body, primary, 12);
        if (secondary != null) {
            int background = page == Page.RESULT || page == Page.ERROR ? PANEL : Color.TRANSPARENT;
            ui.add(body, ui.button(secondary, background == PANEL ? INK : MUTED, background, alternative), 7);
        }
        return primary;
    }

    private LinearLayout info(String title, String note, int tone, int background, int border) {
        LinearLayout card = ui.tile(background, border, 14);
        ui.add(card, ui.text(title, 14, tone, true), 0);
        if (note != null) ui.add(card, ui.text(note, 12, MUTED, false), 6);
        return card;
    }

    private void home() {
        endSession();
        screen(Page.HOME, "Маяк", null);
        FrameLayout banner = new FrameLayout(this);
        banner.setBackground(ui.card(PANEL, LINE, 23));
        banner.setForeground(ui.card(Color.TRANSPARENT, LINE, 23));
        banner.setClipToOutline(true);
        ImageView art = new ImageView(this);
        art.setImageResource(R.drawable.lens);
        art.setScaleType(ImageView.ScaleType.CENTER_CROP);
        art.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        banner.addView(art, new FrameLayout.LayoutParams(-1, -1));
        View fade = new View(this);
        fade.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x00000000, 0x1611191d, 0xff11191d}));
        banner.addView(fade, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout copy = ui.col();
        ui.inset(copy, 17, 17);
        TextView big = ui.text("Передача без сети", 27, INK, true);
        big.setLetterSpacing(-.057f);
        ui.add(copy, big, 0);
        ui.add(copy, ui.text("QR-коды, звук и вспышки", 14, INK, false), 5);
        banner.addView(copy, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        var configuration = getResources().getConfiguration();
        int bannerHeight = configuration.screenWidthDp < 380 ? 128 : 148;
        ui.addFixed(body, banner, Math.max(bannerHeight, Math.round(112 * configuration.fontScale)), 0);
        ui.add(body, tileAction(SignalArtwork.Mark.SEND, "Отправить", "Файл, текст или код", GOLD, this::compose), 13);
        ui.add(body, tileAction(SignalArtwork.Mark.RECEIVE, "Принять", "Выбрать способ приёма", PANEL, this::receivePicker), 9);
        ui.add(body, tileAction(SignalArtwork.Mark.SOUND, "Звуковой чат", "Переписка по звуку",
                Channel.SOUND.color, this::openSoundChat), 9);
        ui.add(body, ui.button(getString(R.string.privacy_title), MUTED, Color.TRANSPARENT, this::privacy), 8);
    }

    private void privacy() {
        screen(Page.PRIVACY, getString(R.string.privacy_title), null);
        ui.add(body, ui.text(getString(R.string.privacy_intro), 16, INK, true), 0);
        ui.add(body, info(getString(R.string.privacy_sensors_title), getString(R.string.privacy_sensors), INK, PANEL, LINE), 14);
        ui.add(body, info(getString(R.string.privacy_transfer_title), getString(R.string.privacy_transfer), INK, PANEL, LINE), 10);
        ui.add(body, info(getString(R.string.privacy_storage_title), getString(R.string.privacy_storage), INK, PANEL, LINE), 10);
        ui.add(body, info(getString(R.string.privacy_registry_title), getString(R.string.privacy_registry), INK, PANEL, LINE), 10);
        ui.add(body, info(getString(R.string.privacy_support_title), getString(R.string.privacy_support), INK, PANEL, LINE), 10);
    }

    private LinearLayout channelChip(Channel channel) {
        LinearLayout chip = ui.row();
        chip.setGravity(Gravity.CENTER);
        int tint = channel.color;
        chip.setBackground(ui.card(SignalArtwork.tint(tint, 12), SignalArtwork.tint(tint, 40), 8));
        ui.inset(chip, 8, 5);
        chip.addView(new SignalArtwork.Icon(this, SignalArtwork.mark(channel), tint, 11),
                new LinearLayout.LayoutParams(ui.dp(15), ui.dp(15)));
        TextView label = ui.label(channel.label, tint);
        label.setLetterSpacing(0);
        LinearLayout.LayoutParams pos = new LinearLayout.LayoutParams(-2, -2);
        pos.leftMargin = ui.dp(4);
        chip.addView(label, pos);
        return chip;
    }

    private View insetIcon(SignalArtwork.Mark mark, int color, int fill, int size) {
        View icon = new SignalArtwork.Icon(this, mark, color, size);
        icon.setBackground(ui.card(fill, 0, 10));
        return icon;
    }

    private LinearLayout tileAction(SignalArtwork.Mark glyph, String title, String subtitle, int color, Runnable action) {
        int ink = color == GOLD ? DARK : INK;
        LinearLayout row = ui.row();
        row.setBackground(ui.ripple(color == GOLD ? ui.surface(0xffffd29e, 0xffffbc76, GOLD, 16) :
                ui.surface(0xff203239, PANEL, LINE, 16), 16));
        row.setMinimumHeight(ui.dp(62));
        ui.inset(row, 11, 8);
        View icon = insetIcon(glyph, color == GOLD ? DARK : MINT, color == GOLD ? 0xffeba966 : 0xff25423a, 19);
        row.addView(icon, new LinearLayout.LayoutParams(ui.dp(35), ui.dp(35)));
        LinearLayout copy = ui.col();
        ui.add(copy, ui.text(title, 16, ink, true), 0);
        ui.add(copy, ui.text(subtitle, 12, color == GOLD ? 0xff604535 : MUTED, false), 3);
        LinearLayout.LayoutParams text = new LinearLayout.LayoutParams(0, -2, 1);
        text.leftMargin = ui.dp(10);
        row.addView(copy, text);
        row.addView(new SignalArtwork.Icon(this, SignalArtwork.Mark.NEXT, ink, 16),
                new LinearLayout.LayoutParams(ui.dp(20), ui.dp(20)));
        row.setContentDescription(title);
        row.setFocusable(true);
        row.setOnClickListener(v -> action.run());
        return row;
    }

    private void compose() {
        endSession();
        screen(Page.COMPOSE, "Отправить", null);
        heading("Что передаём?", "Выберите данные и подходящий способ.");
        ui.add(body, segments(new String[]{"Файл", "Текст", "Код"}, kind.ordinal(), selected -> {
            kind = Protocol.Kind.values()[selected];
            draftError = "";
            compose();
        }), 13);

        EditText input = null;
        TextView count = null;
        if (kind == Protocol.Kind.FILE) {
            if (file != null) ui.add(body, payloadCard(file), 12);
            TextView choose = ui.button(loadingFile ? "Читаем файл…" : file == null ? "Выбрать файл" : "Заменить файл",
                    INK, PANEL, () -> pickDocument.launch(new String[]{"*/*"}));
            choose.setEnabled(!loadingFile);
            ui.add(body, choose, 10);
            ui.add(body, ui.text("Файл до 64 КиБ · исходное содержимое", 12, MUTED, false), 6);
        } else {
            input = new EditText(this);
            boolean hex = kind == Protocol.Kind.CODE;
            input.setSingleLine(hex);
            input.setGravity(Gravity.TOP | Gravity.START);
            input.setTextColor(INK);
            input.setHintTextColor(MUTED);
            input.setHint(hex ? "Например, A5" : "Короткое сообщение");
            input.setContentDescription(hex ? "Две шестнадцатеричные цифры" : "Текст сообщения");
            input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(hex ? 2 : Protocol.MAX_FILE)});
            input.setBackground(ui.card(PANEL, LINE, 14));
            ui.inset(input, 13, 11);
            input.setMinLines(hex ? 1 : 3);
            input.setText(hex ? code : text);
            count = ui.text("", 12, MUTED, false);
            ui.add(body, input, 12);
            ui.add(body, count, 6);
        }
        if (!draftError.isEmpty()) ui.add(body, info("Проверьте данные", draftError, ERROR, BAD_PANEL, BAD_LINE), 10);
        ui.add(body, ui.label("СПОСОБ ПЕРЕДАЧИ", MUTED), 14);
        ModePicker choices = new ModePicker(this);
        ui.add(body, choices, 3);
        TextView next = ui.button("Продолжить", DARK, GOLD, () -> {
            outgoing = draft();
            if (!mode.supports(outgoing)) return;
            hideKeyboard();
            probeShown = false;
            prepare();
        });
        body.addView(new View(this), new LinearLayout.LayoutParams(-1, ui.dp(8), 1));
        ui.add(body, next, 11);
        TextView sizeLabel = count;
        Runnable updateNext = () -> {
            next.setEnabled(!loadingFile && choices.getChildAt(mode.ordinal()).isEnabled());
            next.setAlpha(next.isEnabled() ? 1f : .42f);
            next.setBackground(ui.ripple(ui.card(mode.color, 0, 14), 14));
            next.setText(switch (mode) {
                case QR -> "Продолжить по QR";
                case SOUND -> "Продолжить со звуком";
                case FLASH -> "Продолжить со вспышками";
                case HYBRID -> "Продолжить с QR и звуком";
            });
        };
        Runnable update = () -> {
            Protocol.Payload candidate = draft();
            if (candidate != null && !mode.supports(candidate)) mode = Channel.QR;
            if (sizeLabel != null) sizeLabel.setText(kind == Protocol.Kind.CODE ?
                    "Две цифры от 0–9 или A–F · 1 Б" : Measures.size(text.getBytes(StandardCharsets.UTF_8).length) + " · UTF-8");
            choices.removeAllViews();
            for (Channel channel : Channel.values()) {
                boolean enabled = channel.supports(candidate) && (channel != Channel.FLASH ||
                        getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH));
                String reason = candidate == null ? channel.hint : !enabled ?
                        channel == Channel.FLASH ? (candidate.kind != Protocol.Kind.CODE ? "Для кода длиной 1 Б" : "Фонарик недоступен") :
                                "Допустимый размер для звука — до 256 Б" : channel.hint;
                ui.add(choices, method(channel, enabled, reason, () -> {
                    mode = channel;
                    choices.select(mode, true);
                    updateNext.run();
                }), 7);
            }
            choices.select(choices.getChildAt(mode.ordinal()).isEnabled() ? mode : null, false);
            updateNext.run();
        };
        if (input != null) input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int n) {
                if (kind == Protocol.Kind.CODE) code = s.toString();
                else text = s.toString();
                update.run();
            }
            @Override public void afterTextChanged(Editable s) {}
        });
        update.run();
    }

    private Protocol.Payload draft() {
        if (kind == Protocol.Kind.FILE) return file;
        if (kind == Protocol.Kind.CODE) {
            if (!code.matches("[0-9a-fA-F]{2}")) return null;
            return new Protocol.Payload(kind, "Код", new byte[]{(byte) Integer.parseInt(code, 16)});
        }
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < 1 || bytes.length > Protocol.MAX_FILE) return null;
        return new Protocol.Payload(kind, "Сообщение", bytes);
    }

    private LinearLayout method(Channel channel, boolean enabled, String hint, Runnable select) {
        LinearLayout row = ui.row();
        int tint = channel.color;
        GradientDrawable shape = ui.card(PANEL, LINE, 14);
        row.setBackground(enabled ? ui.ripple(shape, 14) : shape);
        ui.inset(row, 11, 10);
        row.setMinimumHeight(ui.dp(62));
        View glyph = insetIcon(SignalArtwork.mark(channel), tint, SignalArtwork.tint(tint, 23), 18);
        row.addView(glyph, new LinearLayout.LayoutParams(ui.dp(34), ui.dp(34)));
        LinearLayout label = ui.col();
        ui.add(label, ui.text(channel.label, 14, INK, true), 0);
        ui.add(label, ui.text(channel.route + "\n" + hint, 11, MUTED, false), 3);
        LinearLayout.LayoutParams pos = new LinearLayout.LayoutParams(0, -2, 1);
        pos.leftMargin = ui.dp(9);
        row.addView(label, pos);
        if (!enabled) {
            TextView state = ui.text("Недоступен", 10, MUTED, true);
            state.setBackground(ui.card(0xff253239, 0, 6));
            ui.inset(state, 6, 4);
            row.addView(state);
        } else {
            row.addView(new SignalArtwork.Icon(this, SignalArtwork.Mark.NEXT, tint, 14),
                    new LinearLayout.LayoutParams(ui.dp(20), ui.dp(20)));
        }
        if (enabled) {
            row.setFocusable(true);
            row.setOnClickListener(v -> select.run());
        }
        row.setEnabled(enabled);
        row.setContentDescription(channel.label + ". " + hint + (enabled ? "" : ". Недоступен"));
        return row;
    }

    private View segments(String[] segments, int selected, java.util.function.IntConsumer select) {
        LinearLayout group = ui.row();
        boolean scrollable = segments.length > 4;
        ui.inset(group, 4, 4);
        group.setBackground(ui.card(0xff172529, LINE, 12));
        for (int i = 0; i < segments.length; i++) {
            int index = i;
            TextView segment = ui.button(segments[i], i == selected ? GOLD : MUTED,
                    i == selected ? 0xff384234 : Color.TRANSPARENT, () -> select.accept(index));
            segment.setTextSize(12);
            segment.setMinHeight(ui.dp(43));
            segment.setSelected(i == selected);
            if (scrollable) {
                segment.setSingleLine(true);
                ui.inset(segment, 8, 9);
            }
            group.addView(segment, new LinearLayout.LayoutParams(scrollable ? -2 : 0, -2, 1));
        }
        if (!scrollable) return group;
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setFillViewport(true);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.addView(group, new FrameLayout.LayoutParams(-2, -2));
        return scroll;
    }

    private LinearLayout payloadCard(Protocol.Payload payload) {
        boolean code = payload.kind == Protocol.Kind.CODE;
        String type = switch (payload.kind) {
            case FILE -> "Файл";
            case TEXT -> "Текст UTF-8";
            case CODE -> "Шестнадцатеричный код";
        };
        int tint = code ? mode.color : GOLD;
        LinearLayout card = ui.row();
        card.setBackground(ui.surface(0xff1f2e33, PANEL, LINE, 15));
        ui.inset(card, 12, 11);
        card.addView(insetIcon(code ? SignalArtwork.mark(mode) : SignalArtwork.Mark.FILE,
                tint, SignalArtwork.tint(tint, 34), 23), new LinearLayout.LayoutParams(ui.dp(43), ui.dp(43)));
        LinearLayout copy = ui.col();
        TextView name = ui.text(payload.preview(), code ? 29 : 16, code ? tint : INK, true);
        name.setMaxLines(payload.kind == Protocol.Kind.TEXT ? 5 : 2);
        name.setEllipsize(TextUtils.TruncateAt.END);
        if (code) {
            name.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            name.setLetterSpacing(.12f);
        }
        ui.add(copy, name, 0);
        ui.add(copy, ui.text(Measures.size(payload.bytes.length) + " · " + type, 12, MUTED, false), 4);
        LinearLayout.LayoutParams position = new LinearLayout.LayoutParams(0, -2, 1);
        position.leftMargin = ui.dp(11);
        card.addView(copy, position);
        return card;
    }

    private void prepare() {
        endSession();
        if (outgoing == null || !mode.supports(outgoing)) { compose(); return; }
        screen(Page.PREPARE, "Подготовка", mode);
        switch (mode) {
            case QR -> {
                heading("Файл на экране", "На втором телефоне выберите «Принять» → «QR-коды».");
                ui.add(body, payloadCard(outgoing), 13);
                ui.add(body, info("Экран → камера", "Держите QR-код в рамке до подтверждения на телефоне получателя.",
                        GOLD, PANEL, LINE), 10);
                footer("Показать QR-коды", GOLD, this::transmit, "Сменить способ", this::compose);
            }
            case SOUND -> {
                heading("Передать звуком", "Положите телефоны рядом, динамиком к микрофону.");
                ui.add(body, payloadCard(outgoing), 13);
                ui.add(body, soundProfiles(), 10);
                ui.add(body, info("Выход · динамик телефона", "Отсоедините наушники. Сначала откройте приём звука на втором телефоне.",
                        mode.color, AUDIO_PANEL, 0xff514764), 10);
                footer("Воспроизвести сигнал", mode.color, this::transmit, "Сменить способ", this::compose);
            }
            case HYBRID -> {
                heading("Передать по QR и звуку", "На втором телефоне откройте приём «QR + звук».");
                ui.add(body, payloadCard(outgoing), 13);
                ui.add(body, info("Экран и динамик работают вместе",
                        "Направьте камеру получателя на экран. Оставьте динамик и микрофон рядом.",
                        mode.color, GOOD_PANEL, 0xff39534a), 10);
                footer("Показать QR и включить звук", mode.color, this::transmit, "Сменить способ", this::compose);
            }
            case FLASH -> {
                heading("Передать вспышками", "Поверните фонарик к камере второго телефона.");
                ui.add(body, payloadCard(outgoing), 13);
                ui.add(body, info(probeShown ? "Импульс подан" : "Пробный режим", probeShown ?
                                "Убедитесь, что получатель увидел источник света в метке." :
                                "На получателе откройте «Вспышки». Начните с одного пробного импульса.",
                        mode.color, OPTICAL_PANEL, 0xff476776), 10);
                footer(probeShown ? "Передать код" : "Подать пробный импульс", mode.color,
                        () -> withPermission(Manifest.permission.CAMERA, probeShown ? this::transmit : this::probe),
                        probeShown ? "Повторить пробный импульс" : "Сменить способ",
                        probeShown ? () -> withPermission(Manifest.permission.CAMERA, this::probe) : this::compose);
            }
        }
    }

    private void probe() {
        endSession();
        probeInFlight = true;
        screen(Page.TRANSMIT, "Пробный импульс", Channel.FLASH);
        heading("Проверяем фонарик", "Камера второго телефона должна смотреть на источник света.");
        footer("Остановить", PANEL, this::prepare, null, null);
        startSession();
        session.sendFlash((byte) 0, true);
    }

    private void transmit() {
        endSession();
        probeInFlight = false;
        screen(Page.TRANSMIT, "Отправка", mode);
        switch (mode) {
            case QR, HYBRID -> {
                boolean hybrid = mode == Channel.HYBRID;
                heading(hybrid ? "Передаём по QR и звуку" : "Покажите QR-коды",
                        "Наведите камеру второго телефона на этот экран.");
                FrameLayout signal = new FrameLayout(this);
                signal.setBackground(ui.surface(0xff282820, 0xff192325, 0xff695640, 22));
                signal.setClipToOutline(true);
                signal.addView(new SignalArtwork.Rings(this, GOLD, false), new FrameLayout.LayoutParams(-1, -1));
                LinearLayout content = ui.col();
                content.setGravity(Gravity.CENTER_HORIZONTAL);
                ui.inset(content, 12, 15);
                qrImage = new ImageView(this);
                qrImage.setScaleType(ImageView.ScaleType.FIT_CENTER);
                qrImage.setContentDescription("QR-код передачи");
                qrImage.setBackground(ui.card(Color.WHITE, 0, 10));
                qrImage.setClipToOutline(true);
                qrImage.setPadding(ui.dp(3), ui.dp(3), ui.dp(3), ui.dp(3));
                content.addView(qrImage, new LinearLayout.LayoutParams(ui.dp(195), ui.dp(195)));
                stageStatus = ui.label("Готовим кадры…", GOLD);
                stageStatus.setGravity(Gravity.CENTER);
                ui.add(content, stageStatus, 12);
                signal.addView(content, new FrameLayout.LayoutParams(-1, -2));
                ui.addFixed(body, signal, 255, 13);
                if (hybrid) hybridPanel(false);
            }
            case SOUND -> {
                heading("Звучит сигнал", soundProfile.label + " · " + soundProfile.hint);
                audioPanel(false);
            }
            case FLASH -> {
                heading("Идут вспышки", "Держите фонарик в поле зрения камеры.");
                LinearLayout optical = ui.tile(OPTICAL_PANEL, 0xff476776, 18);
                optical.setBackground(ui.surface(0xff234252, OPTICAL_PANEL, 0xff436372, 18));
                stageStatus = ui.label("Готовим фонарик…", mode.color);
                ui.add(optical, stageStatus, 0);
                FrameLayout optic = new FrameLayout(this);
                optic.setBackground(ui.card(0xff1b323e, 0, 14));
                FrameLayout lens = new FrameLayout(this);
                lens.setBackground(ui.card(0xff1b323e, 0xff4c7a88, 80));
                lens.setClipToOutline(true);
                ImageView art = new ImageView(this);
                art.setImageResource(R.drawable.lens);
                art.setScaleType(ImageView.ScaleType.CENTER_CROP);
                art.setAlpha(.73f);
                art.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                lens.addView(art, new FrameLayout.LayoutParams(-1, -1));
                optic.addView(lens, new FrameLayout.LayoutParams(ui.dp(120), ui.dp(120), Gravity.CENTER));
                optic.addView(new SignalArtwork.Rings(this, mode.color, false), new FrameLayout.LayoutParams(-1, -1));
                ui.addFixed(optical, optic, 159, 10);
                opticalBits = new SignalArtwork.Bits(this, false);
                ui.addFixed(optical, opticalBits, 21, 5);
                ui.add(body, optical, 13);
            }
        }
        ui.add(body, payloadCard(outgoing), 12);
        if (mode == Channel.SOUND) {
            LinearLayout playback = ui.tile(PANEL, LINE, 15);
            LinearLayout elapsed = ui.row();
            elapsed.addView(ui.text("С начала воспроизведения", 12, MUTED, false), new LinearLayout.LayoutParams(0, -2, 1));
            timer = ui.text("0,00 с", 14, mode.color, true);
            elapsed.addView(timer);
            ui.add(playback, elapsed, 0);
            ui.add(body, playback, 10);
        } else {
            ui.add(body, ui.text("Подтверждение результата появится у получателя.", 12, MUTED, false), 10);
        }
        String stop = switch (mode) {
            case QR -> "Завершить показ";
            case SOUND -> "Остановить звук";
            case FLASH -> "Остановить вспышки";
            case HYBRID -> "Остановить передачу";
        };
        footer(stop,
                mode == Channel.QR ? PANEL : mode.color, this::transmitDone, null, null);
        startSession();
        HardwareSession active = session;
        if (mode == Channel.QR || mode == Channel.HYBRID) {
            WindowManager.LayoutParams attributes = getWindow().getAttributes();
            attributes.screenBrightness = .94f;
            getWindow().setAttributes(attributes);
            if (mode == Channel.HYBRID) active.sendHybrid(outgoing);
            else active.sendQr(outgoing);
        } else if (mode == Channel.SOUND) {
            active.sendSound(outgoing, soundProfile, SoundTuning.load(this, soundProfile));
        } else {
            active.sendFlash(outgoing.bytes[0], false);
        }
    }

    private void receivePicker() {
        endSession();
        screen(Page.RECEIVE, "Принять", mode);
        heading("Выберите способ", "Используйте тот же способ, что и отправитель.");
        ModePicker choices = new ModePicker(this);
        ui.add(body, choices, 0);
        LinearLayout accessCard = ui.tile(PANEL, LINE, 14);
        TextView accessTitle = ui.text("", 14, mode.color, true);
        ui.add(accessCard, accessTitle, 0);
        ui.add(accessCard, ui.text("Системный запрос появится при первом запуске приёма.", 12, MUTED, false), 6);
        ui.add(body, accessCard, 12);
        TextView primary = footer("", mode.color, this::beginListening, "Звуковой чат", this::openSoundChat);
        View chatAction = body.getChildAt(body.getChildCount() - 1);
        Runnable render = () -> {
            accessTitle.setText(switch (mode) {
                case SOUND -> "Для звука нужен микрофон";
                case HYBRID -> "Для приёма нужны камера и микрофон";
                default -> "Для приёма нужна камера";
            });
            accessTitle.setTextColor(mode.color);
            primary.setText(switch (mode) {
                case SOUND -> "Открыть микрофон";
                case HYBRID -> "Открыть камеру и микрофон";
                default -> "Открыть камеру";
            });
            primary.setBackground(ui.ripple(ui.card(mode.color, 0, 14), 14));
            chatAction.setVisibility(mode == Channel.SOUND ? View.VISIBLE : View.GONE);
            updateBadge(mode);
        };
        for (Channel channel : Channel.values()) {
            ui.add(choices, method(channel, true, channel.hint, () -> {
                mode = channel;
                choices.select(mode, true);
                render.run();
            }), 10);
        }
        choices.select(mode, false);
        render.run();
    }

    private View soundProfiles() { return soundProfiles(false); }

    private View soundProfiles(boolean compact) {
        LinearLayout panel = compact ? ui.col() : ui.tile(AUDIO_PANEL, 0xff514764, 16);
        if (compact) panel.setBackground(ui.card(PANEL, 0, 14));
        else ui.add(panel, ui.label("ПРОФИЛЬ ОТПРАВКИ", Channel.SOUND.color), 0);
        LinearLayout choices = ui.row();
        SoundProfile[] profiles = {SoundProfile.ULTRA, SoundProfile.QUIET, SoundProfile.FAST, SoundProfile.ROBUST};
        TextView[] buttons = new TextView[profiles.length];
        TextView hint = ui.text("", 12, MUTED, false);
        Runnable update = () -> {
            for (int i = 0; i < profiles.length; i++) {
                boolean selected = profiles[i] == soundProfile;
                buttons[i].setSelected(selected);
                buttons[i].setTextColor(selected ? DARK : compact ? MUTED : INK);
                int fill = selected ? Channel.SOUND.color : PANEL;
                buttons[i].setBackground(ui.ripple(ui.card(fill, compact ? 0 : LINE, 10), 10));
            }
            if (!compact) hint.setText(soundProfile.hint);
        };
        for (int i = 0; i < profiles.length; i++) {
            SoundProfile profile = profiles[i];
            TextView button = ui.button(profile.label, INK, PANEL, () -> {
                soundProfile = profile;
                update.run();
            });
            button.setTextSize(12);
            if (compact) {
                button.setMinHeight(ui.dp(48));
                button.setTooltipText(profile.hint);
                button.setContentDescription(profile.label + ". " + profile.hint);
            }
            ui.inset(button, 3, 7);
            LinearLayout.LayoutParams position = new LinearLayout.LayoutParams(0, -1,
                    compact && profile == SoundProfile.ROBUST ? 1.25f : 1f);
            if (i > 0) position.leftMargin = ui.dp(4);
            choices.addView(button, position);
            buttons[i] = button;
        }
        FrameLayout tune = new FrameLayout(this);
        tune.addView(new SignalArtwork.Icon(this, SignalArtwork.Mark.TUNE, Channel.SOUND.color, 20),
                new FrameLayout.LayoutParams(-1, -1));
        tune.setContentDescription("Настройки звука");
        tune.setTooltipText("Настройки звука");
        tune.setFocusable(true);
        tune.setBackground(ui.ripple(ui.card(Color.TRANSPARENT, 0, 12), 12));
        tune.setOnClickListener(v -> {
            Protocol.Payload sample = compact ? chatAttachment : outgoing;
            if (compact && sample == null && !chatDraft.trim().isEmpty()) {
                byte[] bytes = chatMessage().getBytes(StandardCharsets.UTF_8);
                if (bytes.length <= Protocol.MAX_SOUND) sample = new Protocol.Payload(Protocol.Kind.TEXT, "Сообщение", bytes);
            }
            tuningDialog = new SoundTuningDialog(ui, soundProfile, compact, sample).show();
            tuningDialog.setOnDismissListener(d -> tuningDialog = null);
        });
        choices.addView(tune, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        ui.add(panel, choices, compact ? 0 : 8);
        if (!compact) ui.add(panel, hint, 7);
        update.run();
        return panel;
    }

    private void openSoundChat() {
        soundChat();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startChat();
        else permitChat.launch(Manifest.permission.RECORD_AUDIO);
    }

    private void soundChat() {
        endSession();
        mode = Channel.SOUND;
        LinearLayout microphone = ui.row();
        screen(Page.CHAT, "Звуковой чат", null, microphone);
        chat = new ChatView(ui, root, body, microphone, soundProfiles(true), this::retryChatPermission, chatDraft, value -> {
            chatDraft = value;
            refreshChatSend();
        }, this::chooseChatAttachment, () -> {
            if (chatAttachment != null) chatAttachment = null;
            else chatQuote = "";
            refreshChatAccessory(false);
        }, this::sendChat, this::chatSeen);
        for (ChatEntry entry : chatLog) addChatLine(entry, false, false);
        chat.goToEnd(false);
        refreshChatAccessory(false);
    }

    private void retryChatPermission() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startChat();
        else if (shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
            permitChat.launch(Manifest.permission.RECORD_AUDIO);
        } else {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", getPackageName(), null)));
        }
    }

    private void chooseChatAttachment() {
        try {
            pickChatDocument.launch(new String[]{"*/*"});
        } catch (android.content.ActivityNotFoundException unavailable) {
            Toast.makeText(this, "Выбор файла недоступен", Toast.LENGTH_SHORT).show();
        }
    }

    private void refreshChatAccessory(boolean animate) {
        if (chat == null) return;
        chat.draftAccessory(chatAttachment, chatQuote, animate);
        refreshChatSend();
    }

    private String chatMessage() {
        return chatQuote.isEmpty() ? chatDraft : "> " + chatQuote + "\n" + chatDraft;
    }

    private boolean canSendChat(int count) {
        return chatListening && chatSending == null && !chatLoadingAttachment && count <= Protocol.MAX_SOUND
                && (chatAttachment != null || !chatDraft.trim().isEmpty());
    }

    private void refreshChatSend() {
        if (chat == null) return;
        int count = chatAttachment != null ? chatAttachment.bytes.length :
                chatMessage().getBytes(StandardCharsets.UTF_8).length;
        chat.updateDraft(count, canSendChat(count), chatLoadingAttachment);
    }

    private void startChat() {
        if (page != Page.CHAT || session != null) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            chatUnavailable("Для общения разрешите доступ к микрофону.");
            return;
        }
        chat.retry.setVisibility(View.GONE);
        chat.connection("Подключаем микрофон…", false, false);
        startSession();
        session.startSoundConversation(chatInbox,chatLink);
        long cutoff = System.currentTimeMillis() - ChatLink.EXPIRY;
        for (ChatEntry entry : chatLog) {
            if (entry.received() && entry.id() != 0 && entry.timestamp() >= cutoff) {
                chatLink.receipt(entry.id(), entry.receipt(), SystemClock.uptimeMillis());
            }
        }
        chat.visibleMessages();
    }

    private void chatUnavailable(String message) {
        endSession();
        chatListening = false;
        chatSending = null;
        chat.connection(message, false, false);
        chat.retry.setVisibility(View.VISIBLE);
        refreshChatSend();
    }

    private void sendChat() {
        if (session == null) return;
        byte[] bytes = chatAttachment == null ? chatMessage().getBytes(StandardCharsets.UTF_8) : chatAttachment.bytes;
        if (!canSendChat(bytes.length)) return;
        Protocol.Payload payload = chatAttachment != null ? chatAttachment :
                new Protocol.Payload(Protocol.Kind.TEXT, "Сообщение", bytes);
        if (session.sendConversation(payload, soundProfile, SoundTuning.load(this, soundProfile))) {
            chatSending = new ChatSend(payload, chatDraft, chatQuote);
            chatListening = false;
            chat.connection("Готовим звуковой сигнал…", false, true);
            refreshChatSend();
        }
    }

    private void chatLine(Protocol.Payload payload, boolean received) {
        chatLine(payload,received,0);
    }
    private void chatLine(Protocol.Payload payload, boolean received,long id) {
        boolean trim = chatLog.size() == 24;
        if (trim) chatLog.remove(0);
        ChatEntry entry = new ChatEntry(payload,received,System.currentTimeMillis(),id,received ? ChatLink.DELIVERED : 0);
        chatLog.add(entry);
        addChatLine(entry, true, trim);
    }

    private void addChatLine(ChatEntry entry, boolean animate, boolean trim) {
        Protocol.Payload payload = entry.payload();
        Runnable save = payload.kind == Protocol.Kind.FILE ? () -> saveChatAttachment(payload) : null;
        chat.append(payload,entry.received(),entry.id(),entry.received() && entry.receipt()<ChatLink.SEEN,
                chatMeta(entry),animate,trim,() -> copyChat(payload.preview()),
                payload.kind == Protocol.Kind.TEXT ? this::replyToChat : null, save);
    }

    private String chatMeta(ChatEntry e) {
        String time=android.text.format.DateFormat.getTimeFormat(this).format(e.timestamp());
        if(e.id()==0) return time;
        int author=ChatLink.author(e.id());
        if(e.received()) return (ChatLink.member(author) ? ChatLink.label(author,peerNames.get(author)) : "Собеседник")+"  ·  "+time;
        String receipt=e.receipt()==ChatLink.SEEN ? "Просмотрено" : e.receipt()==ChatLink.DELIVERED ? "Доставлено" : "Воспроизведено";
        return time+"  ·  "+receipt;
    }
    private boolean chatSeen(long id) {
        if(page!=Page.CHAT || session==null || !hasWindowFocus()) return false;
        for(int i=0;i<chatLog.size();i++) {
            ChatEntry entry=chatLog.get(i);
            if(entry.received() && entry.id()==id) {
                chatLog.set(i,entry.withReceipt(ChatLink.SEEN));
                chatLink.receipt(id,ChatLink.SEEN,SystemClock.uptimeMillis());
                return true;
            }
        }
        return false;
    }
    private void handlePeer(ChatLink.Control frame) {
        if(page!=Page.CHAT || chat==null) return;
        if(peerNames.size()>=32 && !peerNames.containsKey(frame.sender())) peerNames.remove(peerNames.keySet().iterator().next());
        peerNames.put(frame.sender(),frame.alias());
        chat.peer(ChatLink.label(frame.sender(),frame.alias()));
        for(int i=0;i<chatLog.size();i++) {
            ChatEntry entry=chatLog.get(i);
            if(!entry.received() && ChatLink.confirms(frame.stage()) && entry.id()==frame.reference()
                    && ChatLink.author(entry.id())==chatLink.self && frame.stage()>entry.receipt()) {
                entry=entry.withReceipt(frame.stage());
                chatLog.set(i,entry);
                chat.metadata(entry.id(),chatMeta(entry));
            } else if(entry.received() && ChatLink.author(entry.id())==frame.sender()) {
                chat.metadata(entry.id(),chatMeta(entry));
            }
        }
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if(focused && chat!=null && page==Page.CHAT) chat.visibleMessages();
    }

    private void copyChat(String value) {
        try {
            getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("Сообщение", value));
            if (android.os.Build.VERSION.SDK_INT < 33) {
                Toast.makeText(this, "Скопировано", Toast.LENGTH_SHORT).show();
            }
        } catch (RuntimeException unavailable) {
            Toast.makeText(this, "Не удалось скопировать", Toast.LENGTH_SHORT).show();
        }
    }

    private void replyToChat(String text) {
        if (chatAttachment != null) {
            Toast.makeText(this, "Сначала отправьте или уберите вложение", Toast.LENGTH_SHORT).show();
            return;
        }
        String snippet = text.replaceAll("[\\s\\p{Z}]+", " ").trim();
        if (snippet.codePointCount(0, snippet.length()) > 28) {
            snippet = snippet.substring(0, snippet.offsetByCodePoints(0, 28)) + "…";
        }
        chatQuote = snippet;
        refreshChatAccessory(true);
        chat.focusReply();
    }

    private void saveChatAttachment(Protocol.Payload payload) {
        chatFile = payload;
        try {
            saveChatDocument.launch(payload.name);
        } catch (android.content.ActivityNotFoundException unavailable) {
            chatFile = null;
            Toast.makeText(this, "Системное окно сохранения недоступно", Toast.LENGTH_SHORT).show();
        }
    }

    private void beginListening() {
        if (mode == Channel.HYBRID) {
            if (hasHybridPermissions()) listen();
            else permitHybrid.launch(new String[]{Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO});
        } else {
            withPermission(mode == Channel.SOUND ? Manifest.permission.RECORD_AUDIO : Manifest.permission.CAMERA, this::listen);
        }
    }

    private boolean hasHybridPermissions() {
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private void withPermission(String permission, Runnable action) {
        if (checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) action.run();
        else {
            permissionAction = action;
            permit.launch(permission);
        }
    }

    private void listen() {
        PreviewView camera = listenScreen();
        startSession();
        HardwareSession active = session;
        if (mode == Channel.HYBRID) active.receiveHybrid(this, camera);
        else if (mode == Channel.SOUND) active.receiveSound();
        else active.receiveCamera(this, camera, mode);
        handler.postDelayed(() -> {
            if (session == active && page == Page.LISTEN) {
                failScreen(switch (mode) {
                    case SOUND -> "Не удалось распознать звук. Поднесите телефоны ближе и уберите шум.";
                    case FLASH -> "Код не принят. Проверьте фон, положение фонарика и повторите.";
                    case HYBRID -> "Не все блоки получены. Проверьте QR в рамке, громкость динамика и повторите.";
                    case QR -> "Время вышло. Поместите весь QR-код в рамку и попросите снова показать кадры.";
                }, true);
            }
        }, mode == Channel.FLASH ? 75_000 : 180_000);
    }

    PreviewView listenScreen() {
        endSession();
        screen(Page.LISTEN, "Приём", mode);
        receiveStarted = SystemClock.uptimeMillis();
        didHaptic = false;
        hybridQrCount = hybridSoundCount = hybridRecoveredCount = hybridTotal = 0;
        if (mode == Channel.SOUND) {
            heading("Слушаем сигнал", "Приём определяет звуковой профиль автоматически. Держите телефоны рядом.");
            audioPanel(true);
            progressCard("Звуковые блоки");
        } else if (mode == Channel.HYBRID) {
            heading("Принимаем QR и звук", "Держите QR в рамке и микрофон рядом с динамиком.");
        } else {
            heading(mode == Channel.QR ? "Держите QR в рамке" : "Держите свет в метке",
                    mode == Channel.QR ? "Коснитесь изображения для фокусировки." :
                            "Сначала попросите отправителя дать пробный импульс.");
        }
        PreviewView camera = null;
        if (mode != Channel.SOUND) {
            boolean flash = mode == Channel.FLASH;
            FrameLayout view = new FrameLayout(this);
            view.setBackground(ui.surface(flash ? 0xff294551 : 0xff243733, NIGHT,
                    flash ? 0xff436372 : 0xff465b52, 19));
            view.setClipToOutline(true);
            camera = new PreviewView(this);
            camera.setImplementationMode(PreviewView.ImplementationMode.COMPATIBLE);
            camera.setScaleType(PreviewView.ScaleType.FIT_CENTER);
            camera.setContentDescription(flash ? "Камера для считывания вспышек" : "Камера для считывания QR-кода");
            view.addView(camera, new FrameLayout.LayoutParams(-1, -1));
            reticle = new Design.Reticle(this, flash);
            view.addView(reticle, new FrameLayout.LayoutParams(-1, -1));
            if (flash) {
                LinearLayout info = ui.tile(OPTICAL_PANEL, 0xff476776, 16);
                info.setBackground(ui.surface(0xff233b47, OPTICAL_PANEL, 0xff476776, 18));
                opticalStatus = ui.text("Ждём пробный импульс", 14, mode.color, true);
                opticalBits = new SignalArtwork.Bits(this, true);
                ui.add(info, opticalStatus, 0);
                ui.addFixed(info, view, 198, 10);
                ui.addFixed(info, opticalBits, 38, 10);
                ui.add(body, info, 13);
            } else {
                ui.addFixed(body, view, mode == Channel.HYBRID ? 212 : 236, 13);
                if (mode == Channel.HYBRID) hybridPanel(true);
                progressCard(mode == Channel.HYBRID ? getString(R.string.hybrid_waiting) : "Собираем файл");
            }
        }
        footer("Отменить приём", PANEL, () -> {
            recordFailure("Приём отменён");
            receivePicker();
        }, null, null);
        return camera;
    }

    private void progressCard(String label) {
        LinearLayout p = ui.tile(GOOD_PANEL, 0xff39534a, 15);
        progressText = ui.text(label, 14, INK, true);
        packetBar = new Design.Meter(this, MINT, false);
        packetBar.segments(0, 12);
        ui.add(p, progressText, 0);
        ui.addFixed(p, packetBar, 9, 8);
        if (mode == Channel.HYBRID) hybridDetails(p);
        ui.add(body, p, 11);
    }

    private void hybridDetails(LinearLayout card) {
        LinearLayout detailPanel = ui.tile(PANEL, LINE, 12);
        hybridQrDetail = ui.text("", 12, INK, false);
        hybridSoundDetail = ui.text("", 12, INK, false);
        hybridRecoveredDetail = ui.text("", 12, Channel.SOUND.color, true);
        ui.add(detailPanel, hybridQrDetail, 0);
        ui.add(detailPanel, hybridSoundDetail, 4);
        detailPanel.setVisibility(View.GONE);
        hybridBlocks = ui.button("", INK, Color.TRANSPARENT, () -> {
            boolean open = detailPanel.getVisibility() != View.VISIBLE;
            if (ValueAnimator.areAnimatorsEnabled() && card.isLaidOut()) {
                TransitionManager.beginDelayedTransition(card,
                        new AutoTransition().setOrdering(TransitionSet.ORDERING_TOGETHER).setDuration(185));
            }
            detailPanel.setVisibility(open ? View.VISIBLE : View.GONE);
            hybridBlocks.setSelected(open);
            ViewCompat.setStateDescription(hybridBlocks, getString(open ? R.string.details_open : R.string.details_closed));
            updateHybridSummary(page == Page.RESULT ? hybridSoundCount : hybridSoundCount - hybridRecoveredCount);
        });
        hybridBlocks.setTextSize(12);
        hybridBlocks.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        ViewCompat.setStateDescription(hybridBlocks, getString(R.string.details_closed));
        ui.add(card, hybridRecoveredDetail, 5);
        ui.add(card, hybridBlocks, 3);
        ui.add(card, detailPanel, 3);
        renderHybridCounts(page == Page.RESULT, false);
    }

    private void updateHybridSummary(int sound) {
        String summary = getString(R.string.hybrid_blocks, hybridQrCount, sound);
        hybridBlocks.setText(getString(hybridBlocks.isSelected()
                ? R.string.hybrid_details_summary_open : R.string.hybrid_details_summary_closed, summary));
        hybridBlocks.setContentDescription(getString(R.string.hybrid_details_label, summary));
    }

    private void renderHybridCounts(boolean confirmed, boolean animate) {
        int recovered = confirmed ? hybridRecoveredCount : 0;
        int directSound = hybridSoundCount - hybridRecoveredCount;
        packetBar.hybrid(hybridQrCount, directSound + recovered, recovered, hybridTotal, animate);
        updateHybridSummary(directSound + recovered);
        hybridQrDetail.setText(getString(R.string.hybrid_qr_detail, hybridQrCount));
        hybridSoundDetail.setText(getString(R.string.hybrid_sound_detail, directSound));
        hybridRecoveredDetail.setVisibility(recovered == 0 ? View.GONE : View.VISIBLE);
        if (recovered > 0) hybridRecoveredDetail.setText(recoveredText());
    }

    private String recoveredText() {
        return getResources().getQuantityString(R.plurals.hybrid_recovered, hybridRecoveredCount, hybridRecoveredCount);
    }

    private void hybridPanel(boolean receive) {
        LinearLayout panel = ui.tile(AUDIO_PANEL, 0xff514764, 18);
        if (receive) {
            hybridCamera = ui.text("QR · Включаем камеру…", 12, GOLD, true);
            ui.add(panel, hybridCamera, 0);
        }
        hybridSound = ui.text(receive ? "Звук · Включаем микрофон…" : "Звук · Готовим сигнал…",
                12, Channel.SOUND.color, true);
        ui.add(panel, hybridSound, receive ? 7 : 0);
        wave = new Design.Meter(this, Channel.SOUND.color, true);
        wave.setBackground(ui.card(0xff1c202d, 0, 10));
        wave.setClipToOutline(true);
        ui.addFixed(panel, wave, 46, 8);
        ui.add(body, panel, 10);
    }

    private void audioPanel(boolean receive) {
        LinearLayout audio = ui.tile(AUDIO_PANEL, 0xff514764, 18);
        audio.setBackground(ui.surface(0xff2a2940, 0xff1b202c, 0xff514764, 18));
        stageStatus = ui.label(receive ? "Включаем микрофон…" : "Готовим сигнал…", Channel.SOUND.color);
        ui.add(audio, stageStatus, 0);
        wave = new Design.Meter(this, Channel.SOUND.color, true);
        wave.setBackground(ui.card(0xff1c202d, 0, 10));
        wave.setClipToOutline(true);
        ui.addFixed(audio, wave, receive ? 105 : 127, 10);
        if (receive) {
            micStatus = ui.text("Вход микрофона", 11, MUTED, false);
            micBar = new Design.Meter(this, Channel.SOUND.color, false);
            noiseStatus = ui.text("Фоновый уровень", 11, MUTED, false);
            noiseBar = new Design.Meter(this, ERROR, false);
            dataStatus = ui.text("Тоны передачи · ждём блок", 11, MUTED, false);
            ui.add(audio, micStatus, 8);
            ui.addFixed(audio, micBar, 7, 4);
            ui.add(audio, dataStatus, 8);
            ui.add(audio, noiseStatus, 8);
            ui.addFixed(audio, noiseBar, 7, 4);
        } else {
            ui.add(audio, ui.text("Сигнал на выходе динамика", 11, MUTED, false), 7);
        }
        ui.add(body, audio, 13);
    }

    private void startSession() {
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        session = new HardwareSession(this, sessionEvents(SystemClock.uptimeMillis()));
    }

    HardwareSession.Events sessionEvents(long started) {
        return new HardwareSession.Events() {
            @Override public void qr(Bitmap bitmap) { if (qrImage != null) qrImage.setImageBitmap(bitmap); }
            @Override public void lane(Protocol.Carrier carrier, boolean available, String message) {
                TextView status = carrier == Protocol.Carrier.QR ?
                        (page == Page.TRANSMIT ? stageStatus : hybridCamera) : hybridSound;
                if (status == null) return;
                status.setText(getString(R.string.hybrid_lane_status, carrier == Protocol.Carrier.QR ? "QR" : Channel.SOUND.label, message));
                status.setTextColor(available ? (carrier == Protocol.Carrier.QR ? GOLD : Channel.SOUND.color) : ERROR);
            }
            @Override public void hybridProgress(int qr, int sound, int total, int recovered) {
                if (page != Page.LISTEN || mode != Channel.HYBRID || hybridBlocks == null) return;
                boolean firstQr = hybridQrCount == 0 && qr > 0;
                hybridQrCount = qr;
                hybridSoundCount = sound;
                hybridTotal = total;
                hybridRecoveredCount = recovered;
                int direct = qr + sound - recovered;
                progressText.setText(getString(R.string.hybrid_collecting, direct, total));
                renderHybridCounts(false, true);
                if (firstQr && reticle != null) reticle.pulse();
                if (direct > 0) firstHaptic();
            }
            @Override public void progress(int current, int total, String label) {
                if (stageStatus != null) stageStatus.setText(label);
                if (progressText != null) progressText.setText(total > 0 ? label + " · " + current + " из " + total : label);
                if (opticalStatus != null && total == 0) opticalStatus.setText(label);
                if (packetBar != null) packetBar.segments(current, total == 0 ? 12 : total);
                if (opticalBits != null && page == Page.TRANSMIT) {
                    opticalBits.update(current, (outgoing.bytes[0] & 0xff) >>> (8 - current));
                }
                if (dataStatus != null && current > 0) dataStatus.setText("Тоны передачи · блок распознан");
                if (page == Page.LISTEN && current > 0 && !didHaptic) {
                    if (mode == Channel.QR && reticle != null) reticle.pulse();
                    firstHaptic();
                }
            }
            @Override public void audio(float[] levels, float volume, float noise) {
                if (wave != null) wave.wave(levels);
                if (micBar != null) micBar.segments(Math.round(volume * 12), 12);
                if (noiseBar != null) noiseBar.segments(Math.round(noise * 12), 12);
                if (micStatus != null) micStatus.setText("Вход микрофона · " + (volume < .025f ? "тихо" : "есть звук"));
                if (noiseStatus != null) noiseStatus.setText("Фоновый уровень · " + (noise < .2f ? "низкий" : "повышенный"));
                if (timer != null) timer.setText(Measures.time(SystemClock.uptimeMillis() - started));
            }
            @Override public void optical(float contrast, boolean pulse, int count, int prefix, boolean corrupted) {
                if (opticalStatus != null) opticalStatus.setText(corrupted ? "Код повреждён · повторите передачу" :
                        count == 8 ? "Проверяем контрольную сумму" :
                                count > 0 ? "Распознано " + count + " из 8 бит" : pulse ? "Источник обнаружен" :
                                contrast > 180 ? "Яркий фон · измените угол" : "Ждём пробный импульс");
                if (opticalBits != null) opticalBits.update(count, prefix);
                if (pulse && !didHaptic) {
                    if (reticle != null) reticle.pulse();
                    firstHaptic();
                }
            }
            @Override public void conversation(boolean sending, String status) {
                if (page != Page.CHAT) return;
                chatListening = !sending;
                chat.connection(status, !sending, sending);
                refreshChatSend();
            }
            @Override public void conversationSent(Protocol.Payload payload) {
                conversationSent(payload,0);
            }
            @Override public void spectrum(ChatSpectrum.Frame frame) {
                if(page==Page.CHAT && chat!=null) chat.spectrum.frame(frame);
            }
            @Override public void playbackPosition(ChatPlayback.Position pos) {
                if(page==Page.CHAT && chat!=null) chat.position(pos);
            }
            @Override public void service(String label) {
                if(page==Page.CHAT && chat!=null) chat.service(label);
            }
            @Override public void peerFrame(ChatLink.Control frame) { handlePeer(frame); }
            @Override public int chatReceiptStage(long id) {
                for (ChatEntry entry : chatLog) {
                    if (entry.received() && entry.id() == id) return entry.receipt();
                }
                return 0;
            }
            @Override public void chatReceived(Protocol.Payload payload,long id) {
                if(page!=Page.CHAT) return;
                int previous = chatReceiptStage(id);
                if (id != 0 && ChatLink.confirms(previous)) {
                    chatLink.receipt(id, previous, SystemClock.uptimeMillis());
                    return;
                }
                chatLine(payload,true,id);
            }
            @Override public void conversationSent(Protocol.Payload payload,long id) {
                if (page != Page.CHAT) return;
                chatLine(payload,false,id);
                ChatSend completed = chatSending;
                if (completed != null && completed.payload() == payload) {
                    chatSending = null;
                    if (chatAttachment == payload) chatAttachment = null;
                    if (payload.kind == Protocol.Kind.TEXT && chatDraft.equals(completed.draft())
                            && chatQuote.equals(completed.quote())) {
                        chatQuote = "";
                        chat.input.setText("");
                    }
                    refreshChatAccessory(false);
                }
                chat.played();
            }
            @Override public void conversationSendError(String message) {
                if (page != Page.CHAT) return;
                chatSending = null;
                chat.connection(message, false, false);
                refreshChatSend();
                Toast.makeText(MainActivity.this, message, Toast.LENGTH_LONG).show();
            }
            @Override public void received(Protocol.Payload payload, long millis) {
                if (page == Page.CHAT) chatLine(payload, true);
                else accept(payload, millis);
            }
            @Override public void finished() {
                if (page == Page.TRANSMIT && mode == Channel.FLASH && probeInFlight) {
                    probeInFlight = false;
                    probeShown = true;
                    prepare();
                } else transmitDone();
            }
            @Override public void error(String message) {
                if (page == Page.CHAT) chatUnavailable(message);
                else failScreen(message, page == Page.LISTEN);
            }
        };
    }

    private void firstHaptic() {
        if (didHaptic) return;
        didHaptic = true;
        root.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
    }

    private void endSession() {
        if (session == null) return;
        session.close();
        session = null;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        WindowManager.LayoutParams attributes = getWindow().getAttributes();
        attributes.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        getWindow().setAttributes(attributes);
    }

    private void transmitDone() {
        endSession();
        screen(Page.PREPARE, "Отправка", mode);
        heading("Передача завершена", "Проверьте результат на телефоне получателя.");
        footer("На главную", mode.color, this::home, "Подготовить повтор", this::prepare);
    }

    private void accept(Protocol.Payload payload, long millis) {
        endSession();
        receiveStarted = 0;
        incoming = payload;
        savedUri = null;
        saving = false;
        errorMessage = "";
        receiveMs = millis;
        String name = payload.kind == Protocol.Kind.CODE ? "Код " + payload.preview() : payload.name;
        try {
            receiveId = journal.add(mode, name, payload.bytes.length, millis, true,
                    mode == Channel.FLASH ? "CRC-8 совпал" : "SHA-256 совпал");
        } catch (RuntimeException failure) {
            receiveId = 0;
            errorMessage = "Данные приняты. Журнал недоступен.";
        }
        result(true);
    }

    private void result() { result(false); }

    private void result(boolean freshReceipt) {
        if (incoming == null) { home(); return; }
        screen(Page.RESULT, "Результат", mode);
        Protocol.Payload payload = incoming;
        boolean isFile = payload.kind == Protocol.Kind.FILE;
        LinearLayout confirmation = ui.col();
        confirmation.setGravity(Gravity.CENTER_HORIZONTAL);
        Design.ReceiptSeal seal = new Design.ReceiptSeal(this);
        LinearLayout.LayoutParams sealSize = new LinearLayout.LayoutParams(ui.dp(103), ui.dp(103));
        sealSize.topMargin = ui.dp(8);
        confirmation.addView(seal, sealSize);
        TextView title = ui.text(isFile ? savedUri != null ? "Файл сохранён" : "Файл принят" :
                payload.kind == Protocol.Kind.CODE ? "Код принят" : "Сообщение принято", 29, INK, true);
        title.setGravity(Gravity.CENTER);
        title.setLetterSpacing(-.034f);
        ViewCompat.setAccessibilityHeading(title, true);
        ui.add(confirmation, title, 8);
        TextView subtitle = ui.text(Measures.size(payload.bytes.length) + " · " + Measures.time(receiveMs) +
                " · " + Measures.rate(payload.bytes.length, receiveMs), 13, MUTED, false);
        subtitle.setGravity(Gravity.CENTER);
        ui.add(confirmation, subtitle, 6);
        ui.add(body, confirmation, 0);
        if (freshReceipt) seal.play();
        ui.add(body, payloadCard(payload), 17);
        ui.add(body, info("Целостность подтверждена", mode == Channel.FLASH ? "CRC-8 совпал" :
                "SHA-256 совпал · " + Protocol.hashLabel(payload), MINT, GOOD_PANEL, 0xff39534a), 11);
        if (mode == Channel.HYBRID && hybridTotal > 0) {
            progressCard(getString(R.string.hybrid_complete));
            if (freshReceipt && hybridRecoveredCount > 0) {
                packetBar.hybrid(hybridQrCount, hybridSoundCount - hybridRecoveredCount, 0, hybridTotal, false);
                packetBar.hybrid(hybridQrCount, hybridSoundCount, hybridRecoveredCount, hybridTotal, true);
            }
        }
        if (!errorMessage.isEmpty()) ui.add(body, info("Сохранение и журнал", errorMessage, ERROR, BAD_PANEL, BAD_LINE), 10);
        if (isFile) {
            if (savedUri != null) {
                String location = savedUri.getLastPathSegment();
                ui.add(body, info("Копия сохранена", location != null && location.startsWith("primary:Download/") ?
                        "Папка «Загрузки»" : "В расположении, выбранном при сохранении", MINT, GOOD_PANEL, 0xff39534a), 10);
            }
            footer(saving ? "Сохраняем…" : savedUri == null ? "Сохранить файл" : "Открыть файл", MINT,
                    () -> {
                        if (saving) return;
                        if (savedUri == null) saveDocument(payload); else openDocument(payload);
                    }, "В историю", () -> history(false));
        } else {
            footer(payload.kind == Protocol.Kind.CODE ? "Скопировать код" : "Скопировать текст", MINT,
                    () -> {
                        getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText(payload.name, payload.preview()));
                        Toast.makeText(this, "Скопировано", Toast.LENGTH_SHORT).show();
                    }, "В историю", () -> history(false));
        }
    }

    private void saveDocument(Protocol.Payload payload) {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(Documents.mime(payload));
        intent.putExtra(Intent.EXTRA_TITLE, payload.name);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        try { createDocument.launch(intent); }
        catch (android.content.ActivityNotFoundException noPicker) {
            errorMessage = "Системное приложение для сохранения файлов недоступно.";
            result();
        }
    }

    private void openDocument(Protocol.Payload payload) {
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(savedUri, Documents.mime(payload));
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try { startActivity(intent); }
        catch (android.content.ActivityNotFoundException unsupported) {
            if (Documents.mime(payload).startsWith("text/")) {
                new android.app.AlertDialog.Builder(this).setTitle(payload.name)
                        .setMessage(new String(payload.bytes, StandardCharsets.UTF_8)).setPositiveButton("Готово", null).show();
            } else {
                errorMessage = "На телефоне нет приложения для открытия этого типа файла.";
                result();
            }
        }
    }

    private void recordFailure(String reason) {
        if (receiveStarted == 0) return;
        try {
            journal.add(mode, "Попытка приёма", 0, SystemClock.uptimeMillis() - receiveStarted, false, reason);
        } catch (RuntimeException ignored) {
            Toast.makeText(this, "Не удалось сохранить запись в журнале", Toast.LENGTH_SHORT).show();
        }
        receiveStarted = 0;
    }

    private void failScreen(String message, boolean receiving) {
        if (receiving) recordFailure(message);
        endSession();
        errorReceiving = receiving;
        errorMessage = message;
        screen(Page.ERROR, receiving ? "Приём" : "Отправка", mode);
        boolean permission = message.startsWith("Нет доступа");
        LinearLayout issue = ui.tile(BAD_PANEL, BAD_LINE, 19);
        issue.setBackground(ui.surface(0xff422d2b, BAD_PANEL, BAD_LINE, 19));
        issue.addView(insetIcon(SignalArtwork.Mark.ERROR, ERROR, 0xff573b34, 23),
                new LinearLayout.LayoutParams(ui.dp(37), ui.dp(37)));
        TextView title = ui.text(receiving ? "Не удалось принять данные" : "Не удалось передать данные", 23, INK, true);
        ViewCompat.setAccessibilityHeading(title, true);
        ui.add(issue, title, 10);
        ui.add(issue, ui.text(message, 13, MUTED, false), 8);
        ui.add(body, issue, 4);
        footer(permission ? "Открыть настройки" : "Повторить", mode.color,
                permission ? () -> startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", getPackageName(), null))) : receiving ? this::beginListening : this::prepare,
                "Выбрать другой способ", receiving ? this::receivePicker : this::compose);
    }

    private void history(boolean metrics) {
        endSession();
        screen(metrics ? Page.METRICS : Page.HISTORY, metrics ? "Метрики" : "История", null);
        heading(metrics ? "Скорость по каналам" : "Попытки приёма", metrics ?
                "Полезные данные ÷ время от запуска приёмника до проверки." : "Журнал хранится на этом телефоне.");
        ui.add(body, segments(new String[]{"На устройстве", "Учебные"}, samples ? 1 : 0, i -> {
            samples = i == 1;
            history(metrics);
        }), 12);
        if (!samples && !metrics && (getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            ui.add(body, ui.button("Проверка ДЗ №3", INK, PANEL, this::receiptStudy), 8);
        }
        List<Journal.Attempt> rows;
        try { rows = samples ? example() : journal.list(metrics ? 0 : 100); }
        catch (RuntimeException failure) {
            ui.add(body, info("Журнал недоступен", "Повторно откройте экран. Передача останется доступна.",
                    ERROR, BAD_PANEL, BAD_LINE), 12);
            return;
        }
        if (rows.isEmpty()) {
            ui.add(body, info("Здесь появятся попытки", "Примите данные на этом телефоне. Журнал сохранится после закрытия приложения.",
                    MINT, GOOD_PANEL, 0xff39534a), 13);
            return;
        }
        if (metrics) metricRows(rows); else attemptRows(rows);
    }

    private void attemptRows(List<Journal.Attempt> rows) {
        String[] labels = {"Все", "QR", "Звук", "Вспышки", "QR+звук"};
        ui.add(body, segments(labels, historyFilter == null ? 0 : historyFilter.ordinal() + 1, i -> {
            historyFilter = i == 0 ? null : Channel.values()[i - 1];
            history(false);
        }), 8);
        boolean shown = false;
        for (Journal.Attempt row : rows) {
            if (historyFilter != null && row.channel() != historyFilter) continue;
            shown = true;
            String when = samples ? "Учебный пример" : new SimpleDateFormat("dd.MM HH:mm", RU).format(row.date());
            LinearLayout tile = channelRow(row.channel(), row.name(),
                    row.channel().label + (row.bytes() > 0 ? " · " + Measures.size(row.bytes()) : "") +
                            (samples ? "" : " · " + when),
                    row.success() ? Measures.time(row.duration()) : "Сбой", row.success() ? MINT : ERROR);
            tile.setBackground(ui.ripple(ui.card(PANEL, LINE, 14), 14));
            tile.setContentDescription(row.name() + ". " + row.channel().label + ". " + when +
                    (row.success() ? ". " + Measures.time(row.duration()) : ". Сбой или отмена."));
            tile.setFocusable(true);
            tile.setOnClickListener(view -> attemptDetails(row, !samples && row.success() && row.bytes() > 0));
            ui.add(body, tile, 8);
        }
        if (!shown) ui.add(body, info("Попыток ещё нет", "Выберите все способы или запустите приём.", MUTED, PANEL, LINE), 12);
    }

    private void attemptDetails(Journal.Attempt row, boolean canRegister) {
        AlertDialog.Builder details = new AlertDialog.Builder(this).setTitle(row.name())
                .setMessage(row.channel().label + " · " + (row.bytes() > 0 ? Measures.size(row.bytes()) + " · " : "")
                        + Measures.time(row.duration()) + "\n" + row.detail())
                .setNegativeButton("Готово", null);
        if (canRegister) details.setPositiveButton("В онлайн-реестр", (dialog, which) -> registerReceipt(row, null, false));
        details.show();
    }

    private void receiptStudy() {
        if (receiptAccessKey.isEmpty()) {
            EditText key = new EditText(this);
            key.setHint("Код записи команды");
            key.setSingleLine(true);
            key.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
            key.setSaveEnabled(false);
            key.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
            new AlertDialog.Builder(this).setTitle("Доступ для проверки").setView(key)
                    .setNegativeButton("Закрыть", null).setPositiveButton("Продолжить", (d, w) -> {
                        String value = key.getText().toString().trim();
                        if (value.matches("[A-Za-z0-9_-]{16,128}")) {
                            receiptAccessKey = value;
                            receiptStudy();
                        } else Toast.makeText(this, "Введите код записи команды", Toast.LENGTH_SHORT).show();
                    }).show();
            return;
        }
        String[] tasks = {"Участник 1 · вручную", "Участник 1 · из журнала",
                "Участник 2 · из журнала", "Участник 2 · вручную"};
        new AlertDialog.Builder(this).setTitle("Четыре замера ДЗ №3")
                .setItems(tasks, (dialog, i) -> {
                    boolean manual = i == 0 || i == 3;
                    int person = i / 2 + 1;
                    int[] sizes = {2048, 3072, 3584, 2560};
                    int[] durations = {1460, 1540, 1620, 1390};
                    var row = new Journal.Attempt(-(i + 1), System.currentTimeMillis(), Channel.QR, "Учебная квитанция",
                            sizes[i], durations[i], true, "Сценарий ДЗ №3");
                    registerReceipt(row, person + (manual ? "-manual" : "-auto"), manual);
                }).setNegativeButton("Закрыть", null).show();
    }

    private void registerReceipt(Journal.Attempt row, String study, boolean manual) {
        long start = SystemClock.elapsedRealtime();
        String id = ReceiptRegistry.receiptId(this, row);
        LinearLayout contents = ui.col();
        ui.inset(contents, 22, 8);
        TextView preview = ui.text(row.channel().label + " · " + row.bytes() + " Б · " + row.duration() + " мс", 16, INK, true);
        ui.add(contents, preview, 0);
        ui.add(contents, ui.text("Отправляются параметры этой записи. Файл и его имя остаются на телефоне.", 13, MUTED, false), 5);
        EditText access = new EditText(this);
        access.setHint("Код записи команды");
        access.setSingleLine(true);
        access.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        access.setSaveEnabled(false);
        access.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        access.setFilters(new InputFilter[]{new InputFilter.LengthFilter(128)});
        access.setText(receiptAccessKey);
        ui.add(contents, access, 10);
        TextView status = ui.text("", 13, MUTED, false);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.add(contents, status, 7);
        EditText size = new EditText(this);
        size.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        size.setHint("Размер в байтах");
        EditText duration = new EditText(this);
        duration.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        duration.setHint("Длительность в мс");
        if (manual) {
            ui.add(contents, size, 4);
            ui.add(contents, duration, 4);
        }
        access.setVisibility(study == null ? View.VISIBLE : View.GONE);
        int[] attempts = {0};
        boolean[] counted = {false};

        var dialog = new AlertDialog.Builder(this).setTitle("Квитанция в реестр").setView(contents)
                .setNegativeButton("Закрыть", null).setPositiveButton("Сохранить", null)
                .setNeutralButton("Открыть", null).create();
        dialog.setOnShowListener(ignored -> {
            var send = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            var open = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
            open.setVisibility(View.GONE);
            send.setOnClickListener(view -> {
                String key = access.getText().toString().trim();
                if (key.isEmpty() || !key.matches("[A-Za-z0-9_\\-]{16,128}")) {
                    access.setError("Введите код записи из настроек реестра");
                    return;
                }
                attempts[0]++;
                if (manual && (!size.getText().toString().equals(Integer.toString(row.bytes()))
                        || !duration.getText().toString().equals(Long.toString(row.duration())))) {
                    status.setTextColor(ERROR);
                    status.setText("Сверьте размер и время с квитанцией выше.");
                    return;
                }
                open.setVisibility(View.GONE);
                status.setTextColor(MUTED);
                status.setText("Проверяем запись в реестре…");
                send.setEnabled(false);
                access.setEnabled(false);
                io.execute(() -> {
                    var reply = ReceiptRegistry.publish(id, row, key);
                    handler.post(() -> {
                        if (isDestroyed() || !dialog.isShowing()) return;
                        access.setEnabled(true);
                        send.setEnabled(true);
                        status.setTextColor(reply.saved() ? MINT : ERROR);
                        status.setText(reply.message());
                        if (reply.saved()) {
                            receiptAccessKey = key;
                            if (study != null && !counted[0]) {
                                counted[0] = true;
                                long elapsed = SystemClock.elapsedRealtime() - start;
                                status.setText(reply.message() + " · " + String.format(RU, "%.1f с", elapsed / 1000.0)
                                        + " · попыток " + attempts[0]);
                                android.util.Log.i("MayakStudy", study + " " + elapsed + " " + attempts[0] + " " + id);
                            }
                            send.setText("Проверить повтор");
                            open.setVisibility(View.VISIBLE);
                            open.setOnClickListener(button -> {
                                try {
                                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(reply.link())));
                                } catch (android.content.ActivityNotFoundException missing) {
                                    copyChat(reply.link());
                                }
                            });
                        }
                    });
                });
            });
        });
        dialog.show();
    }

    private void metricRows(List<Journal.Attempt> rows) {
        int success = 0;
        for (Journal.Attempt row : rows) if (row.success()) success++;
        ui.add(body, info(String.format(RU, "%.0f%% · успешные приёмы", 100.0 * success / rows.size()),
                success + " из " + rows.size() + " попыток", MINT, GOOD_PANEL, 0xff39534a), 12);
        LinearLayout compare = ui.tile(PANEL, LINE, 14);
        ui.add(compare, ui.text("Один и тот же байт A5", 14, INK, true), 0);
        ui.add(compare, comparisonRow("Канал", "Время", "бит/с", true), 9);
        for (Channel channel : Channel.values()) {
            List<Long> times = new ArrayList<>();
            long bytes = 0;
            long duration = 0;
            for (Journal.Attempt row : rows) {
                if (row.channel() != channel || !row.success()) continue;
                times.add(row.duration());
                bytes += row.bytes();
                duration += row.duration();
            }
            if (times.isEmpty()) ui.add(body, channelRow(channel, channel.label, "Замеров приёма пока нет",
                    "—", MUTED), 8);
            else {
                long median = Math.round(Measures.median(times.stream().mapToLong(v -> v).toArray()));
                // Use the ratio of totals, rather than averaging throughput from unequal files.
                String rate = Measures.rate(bytes, duration);
                ui.add(body, channelRow(channel, channel.label, times.size() + " усп. · медиана " + Measures.time(median),
                        rate, channel.color), 8);
            }
            long[] paired = rows.stream().filter(r -> r.channel() == channel && r.success() && r.name().equals("Код A5"))
                    .mapToLong(Journal.Attempt::duration).toArray();
            long pairMedian = Math.round(Measures.median(paired));
            View divider = new View(this);
            divider.setBackgroundColor(LINE);
            ui.addFixed(compare, divider, 1, 6);
            ui.add(compare, comparisonRow(channel.label, paired.length == 0 ? "—" : Measures.time(pairMedian),
                    paired.length == 0 ? "—" : String.format(RU, "%.2f", 8000.0 / pairMedian), false), 6);
        }
        ui.add(body, compare, 10);
        ui.add(body, ui.text("Скорость канала — сумма полезных данных ÷ суммарное время успешных приёмов. " +
                "Успех — проверено содержимое. Тайм-ауты и отмены входят в общее число попыток.", 12, MUTED, false), 10);
    }

    private LinearLayout channelRow(Channel channel, String title, String detail, String value, int tone) {
        LinearLayout row = ui.row();
        row.setBackground(ui.card(PANEL, LINE, 14));
        ui.inset(row, 10, 9);
        row.addView(insetIcon(SignalArtwork.mark(channel), channel.color, SignalArtwork.tint(channel.color, 26), 17),
                new LinearLayout.LayoutParams(ui.dp(34), ui.dp(34)));
        LinearLayout copy = ui.col();
        TextView name = ui.text(title, 14, INK, true);
        name.setMaxLines(2);
        name.setEllipsize(TextUtils.TruncateAt.END);
        ui.add(copy, name, 0);
        ui.add(copy, ui.text(detail, 11, MUTED, false), 4);
        LinearLayout.LayoutParams position = new LinearLayout.LayoutParams(0, -2, 1);
        position.setMargins(ui.dp(9), 0, ui.dp(6), 0);
        row.addView(copy, position);
        TextView tag = ui.text(value, 11, tone, true);
        tag.setBackground(ui.card(SignalArtwork.tint(tone, 25), 0, 7));
        ui.inset(tag, 6, 4);
        row.addView(tag);
        return row;
    }

    private LinearLayout comparisonRow(String label, String time, String rate, boolean header) {
        LinearLayout row = ui.row();
        int tone = header ? MUTED : INK;
        row.addView(ui.text(label, 12, tone, header), new LinearLayout.LayoutParams(0, -2, 2));
        TextView timeCell = ui.text(time, 12, tone, header);
        timeCell.setGravity(Gravity.END);
        row.addView(timeCell, new LinearLayout.LayoutParams(0, -2, 1));
        TextView rateCell = ui.text(rate, 12, tone, header);
        rateCell.setGravity(Gravity.END);
        row.addView(rateCell, new LinearLayout.LayoutParams(0, -2, 1));
        return row;
    }

    private static List<Journal.Attempt> example() {
        return java.util.Arrays.asList(
                new Journal.Attempt(1, 0, Channel.QR, "маршрут.txt", 4096, 3200, true, "Учебный пример SHA-256"),
                new Journal.Attempt(2, 0, Channel.SOUND, "Сообщение", 46, 5750, true, "Учебный пример SHA-256"),
                new Journal.Attempt(3, 0, Channel.FLASH, "Код A5", 1, 16000, true, "Учебный пример CRC-8"),
                new Journal.Attempt(4, 0, Channel.SOUND, "Попытка приёма", 0, 180000, false, "Учебный тайм-аут"),
                new Journal.Attempt(5, 0, Channel.QR, "Код A5", 1, 800, true, "Учебный прогон одного байта"),
                new Journal.Attempt(6, 0, Channel.SOUND, "Код A5", 1, 2000, true, "Учебный прогон одного байта"));
    }

    private void hideKeyboard() {
        getSystemService(android.view.inputmethod.InputMethodManager.class).hideSoftInputFromWindow(root.getWindowToken(), 0);
    }

    private void back() {
        switch (page) {
            case HOME -> finish();
            case COMPOSE, RECEIVE, CHAT, RESULT, HISTORY, METRICS, PRIVACY -> home();
            case PREPARE -> compose();
            case TRANSMIT -> prepare();
            case LISTEN -> {
                recordFailure("Приём отменён");
                receivePicker();
            }
            case ERROR -> { if (errorReceiving) receivePicker(); else compose(); }
        }
    }

    @Override protected void onStop() {
        super.onStop();
        if (page == Page.CHAT) {
            endSession();
            chatListening = false;
            chatSending = null;
            chat.closeMenu();
            chat.connection("Прослушивание приостановлено", false, false);
            refreshChatSend();
            return;
        }
        if (session == null) return;
        boolean waiting = page == Page.LISTEN;
        if (waiting) recordFailure("Приём остановлен при сворачивании");
        endSession();
        if (waiting) receivePicker(); else prepare();
    }

    @Override protected void onResume() {
        super.onResume();
        if (page == Page.CHAT) {
            startChat();
            return;
        }
        if (page != Page.ERROR || !errorMessage.startsWith("Нет доступа")) return;
        String permission = mode == Channel.SOUND ? Manifest.permission.RECORD_AUDIO : Manifest.permission.CAMERA;
        if (mode == Channel.HYBRID ? hasHybridPermissions() : checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) {
            if (errorReceiving) receivePicker(); else prepare();
        }
    }

    @Override protected void onDestroy() {
        if (tuningDialog != null) tuningDialog.dismiss();
        endSession();
        handler.removeCallbacksAndMessages(null);
        io.execute(journal::close);
        io.shutdown();
        super.onDestroy();
    }
}
