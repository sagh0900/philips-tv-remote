package se.home.tvremote;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity implements AtvLink.Events {
    static final String DEFAULT_IP = "";   // found via mDNS or entered by the user
    static final String DEFAULT_MAC = "";  // optional, only used for Wake-on-LAN

    private static final int BG = 0xFF101014, KEY = 0xFF26262C, KEY_DOWN = 0xFF44444F,
            ACCENT = 0xFF2D6CDF, RED = 0xFFD32F2F, DIM = 0xFF9A9AA5;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final ExecutorService textIo = Executors.newSingleThreadExecutor();
    private SharedPreferences prefs;
    private Philips philips;
    private AtvLink atv;

    private TextView status;
    private View dot;
    private LinearLayout numPanel, kbdPanel, sourcesPanel;

    private void toggleSources(Button b) {
        boolean show = sourcesPanel.getVisibility() != View.VISIBLE;
        sourcesPanel.setVisibility(show ? View.VISIBLE : View.GONE);
        b.setText(show ? "⇄  Sources  ▴" : "⇄  Sources  ▾");
    }

    /** Run a source choice, then fold the source list away again. */
    private void pickSource(Button b, Runnable r) {
        r.run();
        ui.postDelayed(() -> { if (sourcesPanel.getVisibility() == View.VISIBLE) toggleSources(b); }, 250);
    }
    private EditText kbd;
    private TextView kbdHint;
    private ScrollView scroll;
    private boolean suppressWatcher;
    private volatile String sentText = "", wantedText = "";
    private volatile boolean syncQueued;

    // ------------------------------------------------------------------ lifecycle
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("tv", MODE_PRIVATE);
        philips = new Philips(prefs);
        atv = new AtvLink(prefs, this);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        setContentView(buildUi());
        if (!philips.paired()) ui.postDelayed(this::askPair, 400);
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (philips.paired() || atv.paired()) refresh();
    }

    @Override
    protected void onStop() {
        super.onStop();
        io.execute(atv::close);
    }

    private void refresh() {
        if (prefs.getString("ip", DEFAULT_IP).isEmpty()) { setStatus("Looking for your TV…", 1); discover(null); return; }
        setStatus("Connecting…", 1);
        io.execute(() -> {
            if (atv.ensure(2500)) { setStatus(atv.tvOn ? "Connected" : "TV in standby", atv.tvOn ? 0 : 1); return; }
            String p = philips.paired() ? philips.powerState() : null;
            if ("Standby".equals(p)) setStatus("TV is off – press ⏻", 1);
            else if (p != null && !atv.paired()) setStatus("Basic mode – tap to finish pairing", 1);
            else if (p != null) setStatus("Connected (basic mode)", 0);
            else { setStatus("TV not found – tap here", 2); discover(); }
        });
    }

    // ------------------------------------------------------------------ actions
    private void press(int code, String philipsKey) {
        io.execute(() -> {
            if (atv.key(code)) return;
            if (philipsKey != null && philips.paired() && philips.key(philipsKey)) return;
            setStatus("TV not reachable", 2);
        });
    }

    private void philipsKey(String k) {
        io.execute(() -> { if (!philips.key(k)) setStatus("TV not reachable", 2); });
    }

    private void openSettings() {
        io.execute(() -> {
            if (!philips.launch("org.droidtv.settings", "org.droidtv.settings.setupmenu.SetupMenuActivity"))
                setStatus("TV not reachable", 2);
        });
    }

    private void hdmi(int n) {
        String uri = "content://android.media.tv/passthrough/com.mediatek.tvinput%2F.hdmi.HDMIInputService%2FHW" + (4 + n);
        io.execute(() -> {
            if (atv.link(uri)) return;
            if (philips.paired() && philips.key("Source")) toast("Pick HDMI " + n + " on the TV (direct switch needs full pairing)");
            else setStatus("TV not reachable", 2);
        });
    }

    private void power() {
        setStatus("…", 1);
        io.execute(() -> {
            if (!philips.paired()) { if (!atv.key(26)) setStatus("TV not reachable", 2); return; }
            String st = philips.powerState();
            for (int i = 0; st == null && i < 8; i++) {
                setStatus("Waking TV…", 1);
                wol();
                sleep(1500);
                st = philips.powerState();
            }
            if (st == null) { setStatus("TV not reachable – is it on Wi-Fi?", 2); return; }
            if ("On".equals(st)) {
                philips.key("Standby");
                atv.close();
                setStatus("TV is off", 1);
            } else {
                philips.key("Standby");
                setStatus("Turning on…", 1);
                for (int i = 0; i < 8; i++) {
                    sleep(1000);
                    if (atv.ensure(1500)) { setStatus("Connected", 0); return; }
                }
                setStatus("TV is on", 0);
            }
        });
    }

    private void wol() {
        try {
            String[] p = prefs.getString("mac", DEFAULT_MAC).split("[:-]");
            if (p.length != 6 || prefs.getString("ip", DEFAULT_IP).isEmpty()) return;
            byte[] pkt = new byte[102];
            for (int i = 0; i < 6; i++) pkt[i] = (byte) 0xFF;
            for (int r = 0; r < 16; r++) for (int i = 0; i < 6; i++) pkt[6 + r * 6 + i] = (byte) Integer.parseInt(p[i], 16);
            String ip = prefs.getString("ip", DEFAULT_IP);
            String bc = ip.substring(0, ip.lastIndexOf('.')) + ".255";
            try (DatagramSocket s = new DatagramSocket()) {
                s.setBroadcast(true);
                for (String t : new String[]{"255.255.255.255", bc, ip})
                    for (int port : new int[]{9, 7})
                        s.send(new DatagramPacket(pkt, pkt.length, InetAddress.getByName(t), port));
            }
        } catch (Exception ignored) { }
    }

    private static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException ignored) { } }

    // ------------------------------------------------------------------ keyboard
    private void queueTextSync() {
        wantedText = kbd.getText().toString();
        if (syncQueued) return;
        syncQueued = true;
        textIo.execute(() -> {
            sleep(120);
            while (true) {
                syncQueued = false;
                String target = wantedText;
                if (target.equals(sentText)) break;
                if (atv.syncText(sentText, target)) sentText = target;
                else { setStatus("Keyboard needs full pairing – tap here", 2); break; }
            }
        });
    }

    @Override
    public void onTextField(boolean open, String value) {
        ui.post(() -> {
            if (open) {
                sentText = value; wantedText = value;
                suppressWatcher = true;
                kbd.setText(value);
                kbd.setSelection(value.length());
                suppressWatcher = false;
                kbdHint.setText("Typing into the TV's text box");
                kbdHint.setTextColor(0xFF7CD992);
                if (kbdPanel.getVisibility() != View.VISIBLE) showKeyboard(true);
            } else {
                kbdHint.setText("Select a text box on the TV first");
                kbdHint.setTextColor(DIM);
            }
        });
    }

    private void showKeyboard(boolean show) {
        numPanel.setVisibility(View.GONE);
        kbdPanel.setVisibility(show ? View.VISIBLE : View.GONE);
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (show) {
            kbd.requestFocus();
            imm.showSoftInput(kbd, InputMethodManager.SHOW_IMPLICIT);
            ui.postDelayed(() -> scroll.fullScroll(View.FOCUS_DOWN), 300);
        } else {
            imm.hideSoftInputFromWindow(kbd.getWindowToken(), 0);
        }
    }

    // ------------------------------------------------------------------ AtvLink events
    @Override
    public void onConnection(boolean connected, boolean tvOn) {
        if (connected) setStatus(tvOn ? "Connected" : "TV in standby", tvOn ? 0 : 1);
        else setStatus("Disconnected – press any button", 1);
    }

    @Override
    public void onPairCode() {
        ui.post(() -> askCode("Enter the 6-character code shown on the TV", 6, true, code -> atv.submitCode(code)));
    }

    // ------------------------------------------------------------------ pairing
    interface CodeCb { void got(String code); }

    private void askPair() {
        new AlertDialog.Builder(this)
                .setTitle("Pair with your TV")
                .setMessage("Turn the TV on and keep your phone on the home Wi-Fi.\n\n"
                        + "Two codes will appear on the TV, one after another:\n"
                        + "1. a 4-digit code at the bottom of the screen (it disappears after a few seconds)\n"
                        + "2. a 6-character code in a box")
                .setPositiveButton("Start", (d, w) -> pairPhilips())
                .setNeutralButton("Connection settings", (d, w) -> settingsDialog())
                .setNegativeButton("Later", null)
                .show();
    }

    private void pairPhilips() {
        if (philips.paired()) { pairAtv(); return; }
        if (prefs.getString("ip", DEFAULT_IP).isEmpty()) {
            setStatus("Looking for your TV…", 1);
            discover(this::pairPhilips);
            ui.postDelayed(() -> {
                if (prefs.getString("ip", DEFAULT_IP).isEmpty()) {
                    setStatus("TV not found", 2);
                    toast("Couldn't find the TV automatically. Enter its IP address (TV: Settings → Wireless and networks → View network settings).");
                    settingsDialog();
                }
            }, 9000);
            return;
        }
        setStatus("Pairing step 1 of 2…", 1);
        io.execute(() -> {
            String err;
            try { err = philips.pairRequest(); } catch (Exception e) { err = "TV not reachable at " + prefs.getString("ip", DEFAULT_IP); }
            final String e2 = err;
            ui.post(() -> {
                if (e2 != null) { setStatus(e2, 2); toast(e2 + (e2.contains("Another") ? " – wait a minute and try again" : "")); return; }
                askCode("Enter the 4-digit code shown at the bottom of the TV", 4, false, pin -> io.execute(() -> {
                    boolean ok;
                    try { ok = philips.pairGrant(pin); } catch (Exception ex) { ok = false; }
                    final boolean ok2 = ok;
                    ui.post(() -> {
                        if (ok2) { toast("Step 1 done"); pairAtv(); }
                        else { setStatus("Wrong code – tap here to retry", 2); toast("That code didn't work. Try again in a minute."); }
                    });
                }));
            });
        });
    }

    private void pairAtv() {
        if (atv.paired()) { refresh(); return; }
        setStatus("Pairing step 2 of 2…", 1);
        io.execute(() -> {
            String err = atv.pair();
            ui.post(() -> {
                if (err == null) { toast("Paired! Your phone is now the remote."); refresh(); return; }
                String msg = err.contains("ECONNREFUSED") || err.contains("refused")
                        ? "The TV's remote service isn't running right now. Unplug the TV for 10 seconds, plug it back in, then tap the status line to finish pairing. All buttons except the keyboard keep working meanwhile."
                        : err;
                setStatus("Basic mode – tap to finish pairing", 1);
                new AlertDialog.Builder(this).setTitle("Step 2 didn't finish").setMessage(msg)
                        .setPositiveButton("OK", null).show();
            });
        });
    }

    private void askCode(String msg, int len, boolean hex, CodeCb cb) {
        EditText e = new EditText(this);
        e.setInputType(hex ? (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
                : InputType.TYPE_CLASS_NUMBER);
        e.setFilters(new InputFilter[]{new InputFilter.LengthFilter(len), new InputFilter.AllCaps()});
        e.setTextSize(28);
        e.setGravity(Gravity.CENTER);
        e.setLetterSpacing(0.3f);
        FrameLayout f = new FrameLayout(this);
        f.setPadding(dp(24), dp(8), dp(24), 0);
        f.addView(e);
        AlertDialog d = new AlertDialog.Builder(this).setTitle(msg).setView(f)
                .setPositiveButton("OK", (x, w) -> cb.got(e.getText().toString().trim()))
                .setNegativeButton("Cancel", (x, w) -> cb.got(""))
                .setCancelable(false).create();
        d.setOnShowListener(x -> {
            e.requestFocus();
            ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE)).showSoftInput(e, InputMethodManager.SHOW_IMPLICIT);
        });
        d.show();
    }

    private void settingsDialog() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(24), dp(8), dp(24), 0);
        EditText ip = new EditText(this);
        ip.setHint("TV IP address");
        ip.setText(prefs.getString("ip", DEFAULT_IP));
        EditText mac = new EditText(this);
        mac.setHint("TV Wi-Fi MAC (for wake-up)");
        mac.setText(prefs.getString("mac", DEFAULT_MAC));
        l.addView(label("TV address"));
        l.addView(ip);
        l.addView(label("TV MAC address"));
        l.addView(mac);
        new AlertDialog.Builder(this).setTitle("TV connection").setView(l)
                .setPositiveButton("Save", (d, w) -> {
                    prefs.edit().putString("ip", ip.getText().toString().trim())
                            .putString("mac", mac.getText().toString().trim()).apply();
                    io.execute(atv::close);
                    refresh();
                })
                .setNeutralButton("Pair again", (d, w) -> {
                    prefs.edit().remove("js_user").remove("js_pass").remove("atv_paired").remove("atv_pin").apply();
                    io.execute(atv::close);
                    askPair();
                })
                .setNegativeButton("Find TV", (d, w) -> discover())
                .show();
    }

    private TextView label(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setPadding(0, dp(10), 0, 0);
        return t;
    }

    // ------------------------------------------------------------------ discovery (mDNS)
    private boolean discovering;

    private void discover() { discover(null); }

    /** Find the TV via mDNS; runs `then` (once) when a TV address is known. */
    private void discover(Runnable then) {
        final boolean[] done = {false};
        ui.post(() -> {
            if (discovering) return;
            discovering = true;
            NsdManager nsd = (NsdManager) getSystemService(NSD_SERVICE);
            NsdManager.DiscoveryListener dl = new NsdManager.DiscoveryListener() {
                public void onStartDiscoveryFailed(String t, int e) { discovering = false; }
                public void onStopDiscoveryFailed(String t, int e) { }
                public void onDiscoveryStarted(String t) { }
                public void onDiscoveryStopped(String t) { discovering = false; }
                public void onServiceLost(NsdServiceInfo s) { }
                public void onServiceFound(NsdServiceInfo s) {
                    nsd.resolveService(s, new NsdManager.ResolveListener() {
                        public void onResolveFailed(NsdServiceInfo s, int e) { }
                        public void onServiceResolved(NsdServiceInfo s) {
                            if (s.getHost() == null) return;
                            String ip = s.getHost().getHostAddress();
                            if (ip == null || ip.contains(":")) return;
                            ui.post(() -> {
                                if (done[0]) return;
                                done[0] = true;
                                if (!ip.equals(prefs.getString("ip", DEFAULT_IP))) {
                                    prefs.edit().putString("ip", ip).apply();
                                    toast("Found TV at " + ip);
                                    io.execute(atv::close);
                                }
                                if (then != null) then.run(); else refresh();
                            });
                        }
                    });
                }
            };
            try {
                nsd.discoverServices("_androidtvremote2._tcp", NsdManager.PROTOCOL_DNS_SD, dl);
                ui.postDelayed(() -> { try { nsd.stopServiceDiscovery(dl); } catch (Exception ignored) { } }, 8000);
            } catch (Exception e) { discovering = false; }
        });
    }

    // ------------------------------------------------------------------ status
    private void setStatus(String s, int kind) {
        ui.post(() -> {
            status.setText(s);
            ((GradientDrawable) dot.getBackground()).setColor(kind == 0 ? 0xFF43C463 : kind == 1 ? 0xFFF2B233 : 0xFFE5534B);
        });
    }

    private void toast(String s) { ui.post(() -> Toast.makeText(this, s, Toast.LENGTH_LONG).show()); }

    // ------------------------------------------------------------------ UI
    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private StateListDrawable bg(int color, boolean round, float radiusDp) {
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_pressed}, shape(blend(color), round, radiusDp));
        s.addState(new int[]{}, shape(color, round, radiusDp));
        return s;
    }

    private static int blend(int c) {
        if (c == KEY) return KEY_DOWN;
        int r = Math.min(255, Color.red(c) + 40), g = Math.min(255, Color.green(c) + 40), b = Math.min(255, Color.blue(c) + 40);
        return Color.rgb(r, g, b);
    }

    private GradientDrawable shape(int color, boolean round, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        if (round) g.setShape(GradientDrawable.OVAL);
        else g.setCornerRadius(dp(radiusDp));
        return g;
    }

    /** A remote button: haptic on press; optional auto-repeat while held. */
    private <T extends View> T wire(T v, Runnable action, boolean repeat) {
        v.setOnTouchListener((view, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    view.setPressed(true);
                    view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY, HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING);
                    action.run();
                    if (repeat) {
                        Runnable r = new Runnable() {
                            public void run() {
                                action.run();
                                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK, HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING);
                                ui.postDelayed(this, 140);
                            }
                        };
                        view.setTag(r);
                        ui.postDelayed(r, 450);
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    view.setPressed(false);
                    Object t = view.getTag();
                    if (t instanceof Runnable) ui.removeCallbacks((Runnable) t);
                    view.setTag(null);
                    return true;
                }
            }
            return true;
        });
        return v;
    }

    /**
     * Tap = short press. Hold for 0.5 s = the TV sees the key held down (long press,
     * e.g. an app's context menu) until the finger is lifted.
     */
    /**
     * Tap = OK. Hold 0.5 s = Menu key, which opens the focused app's menu
     * (e.g. Move / App info on the home screen, Options in live TV).
     */
    private void wireHold(View v, int code, String philipsKey) {
        final boolean[] fired = {false};
        final Runnable hold = () -> {
            fired[0] = true;
            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS, HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING);
            press(82, "Options");
        };
        v.setOnTouchListener((view, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    view.setPressed(true);
                    view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY, HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING);
                    fired[0] = false;
                    ui.postDelayed(hold, 500);
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    view.setPressed(false);
                    ui.removeCallbacks(hold);
                    if (!fired[0] && e.getActionMasked() == MotionEvent.ACTION_UP) press(code, philipsKey);
                    return true;
            }
            return true;
        });
    }

    private Button btn(String text, float sp, int color, Runnable action, boolean repeat) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(sp);
        b.setPadding(0, 0, 0, 0);
        b.setMinWidth(0);
        b.setMinHeight(0);
        b.setStateListAnimator(null);
        b.setBackground(bg(color, false, 16));
        return wire(b, action, repeat);
    }

    private LinearLayout row(int heightDp, View... vs) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        for (View v : vs) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(heightDp), 1f);
            lp.setMargins(dp(5), dp(5), dp(5), dp(5));
            r.addView(v, lp);
        }
        return r;
    }

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(14), dp(10), dp(14), dp(18));

        // --- top: power | status | settings
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        ImageButton pw = new ImageButton(this);
        pw.setImageResource(getResources().getIdentifier("ic_power", "drawable", getPackageName()));
        pw.setBackground(bg(RED, true, 0));
        pw.setContentDescription("Power");
        wire(pw, this::power, false);
        top.addView(pw, new LinearLayout.LayoutParams(dp(68), dp(68)));

        LinearLayout mid = new LinearLayout(this);
        mid.setOrientation(LinearLayout.VERTICAL);
        mid.setGravity(Gravity.CENTER);
        TextView title = new TextView(this);
        title.setText("Philips TV");
        title.setTextColor(Color.WHITE);
        title.setTextSize(17);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout st = new LinearLayout(this);
        st.setGravity(Gravity.CENTER);
        dot = new View(this);
        dot.setBackground(shape(0xFFF2B233, true, 0));
        st.addView(dot, new LinearLayout.LayoutParams(dp(9), dp(9)));
        status = new TextView(this);
        status.setTextColor(DIM);
        status.setTextSize(13);
        status.setPadding(dp(6), 0, 0, 0);
        status.setText("Not paired");
        st.addView(status);
        mid.addView(title);
        mid.addView(st);
        mid.setOnClickListener(v -> { if (!philips.paired() || !atv.paired()) askPair(); else settingsDialog(); });
        top.addView(mid, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button set = btn("⚙", 26, KEY, this::openSettings, false);
        set.setBackground(bg(KEY, true, 0));
        set.setContentDescription("Settings");
        top.addView(set, new LinearLayout.LayoutParams(dp(68), dp(68)));
        root.addView(top);
        root.addView(space(10));

        // --- sources
        Button[] srcBtn = new Button[1];
        srcBtn[0] = btn("⇄  Sources  ▾", 16, ACCENT, () -> toggleSources(srcBtn[0]), false);
        root.addView(row(50,
                srcBtn[0],
                btn("Quick settings", 14, KEY, () -> philipsKey("Adjust"), false),
                btn("📺  TV", 16, KEY, () -> press(170, "WatchTV"), false)));
        sourcesPanel = new LinearLayout(this);
        sourcesPanel.setOrientation(LinearLayout.VERTICAL);
        sourcesPanel.setVisibility(View.GONE);
        sourcesPanel.addView(row(46,
                btn("HDMI 1", 14, KEY, () -> pickSource(srcBtn[0], () -> hdmi(1)), false),
                btn("HDMI 2", 14, KEY, () -> pickSource(srcBtn[0], () -> hdmi(2)), false),
                btn("HDMI 3", 14, KEY, () -> pickSource(srcBtn[0], () -> hdmi(3)), false),
                btn("HDMI 4", 14, KEY, () -> pickSource(srcBtn[0], () -> hdmi(4)), false)));
        sourcesPanel.addView(row(42,
                btn("All sources on TV…", 14, KEY, () -> pickSource(srcBtn[0], () -> philipsKey("Source")), false)));
        root.addView(sourcesPanel);
        root.addView(space(12));

        // --- d-pad
        int size = Math.min(getResources().getDisplayMetrics().widthPixels - dp(60), dp(300));
        FrameLayout pad = new FrameLayout(this);
        View ring = new View(this);
        ring.setBackground(shape(0xFF1C1C22, true, 0));
        pad.addView(ring, new FrameLayout.LayoutParams(size, size));
        int arm = (int) (size * 0.30f), ok = (int) (size * 0.38f);
        pad.addView(arrow("▲", () -> press(19, "CursorUp")), lp(arm, arm, Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        pad.addView(arrow("▼", () -> press(20, "CursorDown")), lp(arm, arm, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));
        pad.addView(arrow("◀", () -> press(21, "CursorLeft")), lp(arm, arm, Gravity.START | Gravity.CENTER_VERTICAL));
        pad.addView(arrow("▶", () -> press(22, "CursorRight")), lp(arm, arm, Gravity.END | Gravity.CENTER_VERTICAL));
        Button okb = btn("OK", 20, ACCENT, () -> { }, false);
        wireHold(okb, 23, "Confirm");
        okb.setBackground(bg(ACCENT, true, 0));
        okb.setTypeface(Typeface.DEFAULT_BOLD);
        pad.addView(okb, lp(ok, ok, Gravity.CENTER));
        LinearLayout padRow = new LinearLayout(this);
        padRow.setGravity(Gravity.CENTER);
        padRow.addView(pad, new LinearLayout.LayoutParams(size, size));
        root.addView(padRow);
        root.addView(space(10));

        // --- back / home / options
        root.addView(row(54,
                btn("↩  Back", 16, KEY, () -> press(4, "Back"), false),
                btn("⌂  Home", 16, KEY, () -> press(3, "Home"), false),
                btn("☰  Options", 16, KEY, () -> press(82, "Options"), false)));
        root.addView(space(6));

        // --- volume | middle | channel
        LinearLayout rock = new LinearLayout(this);
        rock.setOrientation(LinearLayout.HORIZONTAL);
        rock.addView(rocker("VOL", () -> press(24, "VolumeUp"), () -> press(25, "VolumeDown")), colLp());
        LinearLayout midc = new LinearLayout(this);
        midc.setOrientation(LinearLayout.VERTICAL);
        midc.addView(btn("🔇  Mute", 15, KEY, () -> press(164, "Mute"), false), cellLp());
        midc.addView(btn("123", 17, KEY, () -> {
            boolean show = numPanel.getVisibility() != View.VISIBLE;
            showKeyboard(false);
            numPanel.setVisibility(show ? View.VISIBLE : View.GONE);
            if (show) ui.postDelayed(() -> scroll.fullScroll(View.FOCUS_DOWN), 100);
        }, false), cellLp());
        midc.addView(btn("⌨  ABC", 16, KEY, () -> showKeyboard(kbdPanel.getVisibility() != View.VISIBLE), false), cellLp());
        rock.addView(midc, colLp());
        rock.addView(rocker("CH", () -> press(166, "ChannelStepUp"), () -> press(167, "ChannelStepDown")), colLp());
        root.addView(rock);

        // --- number pad
        numPanel = new LinearLayout(this);
        numPanel.setOrientation(LinearLayout.VERTICAL);
        numPanel.setVisibility(View.GONE);
        String[][] rows = {{"1", "2", "3"}, {"4", "5", "6"}, {"7", "8", "9"}, {"ⓘ", "0", "⌫"}};
        for (String[] r : rows) {
            View[] cells = new View[3];
            for (int i = 0; i < 3; i++) {
                String s = r[i];
                Runnable a;
                if (s.equals("ⓘ")) a = () -> press(165, "Info");
                else if (s.equals("⌫")) a = () -> press(67, "Back");
                else { int d = Integer.parseInt(s); a = () -> press(7 + d, "Digit" + d); }
                cells[i] = btn(s, 22, KEY, a, false);
            }
            numPanel.addView(row(52, cells));
        }
        root.addView(numPanel);

        // --- keyboard
        kbdPanel = new LinearLayout(this);
        kbdPanel.setOrientation(LinearLayout.VERTICAL);
        kbdPanel.setVisibility(View.GONE);
        kbdHint = new TextView(this);
        kbdHint.setText("Select a text box on the TV first");
        kbdHint.setTextColor(DIM);
        kbdHint.setPadding(dp(6), dp(10), 0, dp(4));
        kbdPanel.addView(kbdHint);
        kbd = new EditText(this);
        kbd.setTextColor(Color.WHITE);
        kbd.setHintTextColor(0xFF6A6A75);
        kbd.setHint("Type here – it appears on the TV");
        kbd.setSingleLine(true);
        kbd.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        kbd.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        kbd.setBackground(shape(0xFF1C1C22, false, 12));
        kbd.setPadding(dp(14), dp(12), dp(14), dp(12));
        kbd.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            public void onTextChanged(CharSequence s, int a, int b, int c) { }
            public void afterTextChanged(Editable e) { if (!suppressWatcher) queueTextSync(); }
        });
        kbd.setOnEditorActionListener((v, id, e) -> { press(66, "Confirm"); return true; });
        kbdPanel.addView(kbd, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        kbdPanel.addView(row(48,
                btn("Clear", 15, KEY, () -> kbd.setText(""), false),
                btn("⏎  Enter / Search", 15, ACCENT, () -> press(66, "Confirm"), false),
                btn("Hide", 15, KEY, () -> showKeyboard(false), false)));
        root.addView(kbdPanel);

        scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.setFillViewport(true);
        scroll.addView(root);
        return scroll;
    }

    private Button arrow(String s, Runnable a) {
        Button b = btn(s, 22, 0x00000000, a, true);
        b.setBackground(bg(0x00000000, true, 0));
        b.setTextColor(0xFFDADAE0);
        return b;
    }

    private View rocker(String label, Runnable up, Runnable down) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(shape(0xFF1C1C22, false, 30));
        c.setPadding(dp(6), dp(6), dp(6), dp(6));
        Button u = btn("+", 28, KEY, up, true);
        u.setBackground(bg(KEY, false, 26));
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextColor(DIM);
        t.setTextSize(13);
        t.setGravity(Gravity.CENTER);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        Button d = btn("−", 28, KEY, down, true);
        d.setBackground(bg(KEY, false, 26));
        c.addView(u, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(64)));
        c.addView(t, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(34)));
        c.addView(d, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(64)));
        return c;
    }

    private LinearLayout.LayoutParams colLp() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        p.setMargins(dp(5), dp(5), dp(5), dp(5));
        return p;
    }

    private LinearLayout.LayoutParams cellLp() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50));
        p.setMargins(0, dp(3), 0, dp(4));
        return p;
    }

    private static FrameLayout.LayoutParams lp(int w, int h, int g) {
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(w, h);
        p.gravity = g;
        return p;
    }

    private View space(int h) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, dp(h)));
        return v;
    }
}
