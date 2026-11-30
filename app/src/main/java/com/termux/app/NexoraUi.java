package com.termux.app;

import android.app.ActivityManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;

import com.termux.BuildConfig;
import com.termux.R;
import com.termux.app.activities.HelpActivity;
import com.termux.app.activities.SettingsActivity;
import com.termux.shared.interact.TextInputDialogUtils;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.shell.TermuxSession;
import com.termux.terminal.TerminalSession;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Tampilan NEXORA: tab bar, panel info real-time, dan status bar real-time.
 * Semua nilai dibaca langsung dari sistem setiap detik (waktu/uptime) atau saat berubah
 * (baterai, jaringan, RAM).
 */
public class NexoraUi {

    private static final int GRAY = 0xFF1FD18A;
    private static final int WHITE = 0xFF00FF9C;
    private static final int DIM = 0xFF2E7D5B;
    private static final int RED = 0xFFFF1744;

    private final TermuxActivity mActivity;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat mClockFormat = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());

    private final LinearLayout mTabs;
    private final View mInfoPanel;
    private final TextView mRowOs, mRowKernel, mRowShell, mRowUser, mRowUptime;
    private final TextView mStatusMid, mStatusNet;

    private volatile String mShellVersion = null;
    private boolean mShellProbeStarted = false;
    private int mBatteryPct = -1;
    private boolean mCharging = false;
    private boolean mOnline = true;
    private boolean mRunning = false;
    private boolean mUserCollapsed = false;
    private boolean mAutoHidden = false;
    private int mPanelHeightBeforeHide = 0;
    private int mTick = 0;

    private ConnectivityManager mConnectivity;
    private ConnectivityManager.NetworkCallback mNetCallback;

    private final BroadcastReceiver mBatteryReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            readBattery(intent);
            updateStatus();
        }
    };

    private final Runnable mTicker = new Runnable() {
        @Override
        public void run() {
            if (!mRunning) return;
            updateInfo();
            if (mTick % 3 == 0) updateStatus();
            if (mTick % 11 == 5) glitchLogo();
            mTick++;
            mHandler.postDelayed(this, 1000);
        }
    };

    public NexoraUi(TermuxActivity activity) {
        mActivity = activity;
        mTabs = activity.findViewById(R.id.nexora_tabs);
        mInfoPanel = activity.findViewById(R.id.nexora_info_panel);
        mRowOs = activity.findViewById(R.id.nx_row_os);
        mRowKernel = activity.findViewById(R.id.nx_row_kernel);
        mRowShell = activity.findViewById(R.id.nx_row_shell);
        mRowUser = activity.findViewById(R.id.nx_row_user);
        mRowUptime = activity.findViewById(R.id.nx_row_uptime);
        mStatusMid = activity.findViewById(R.id.nx_status_mid);
        mStatusNet = activity.findViewById(R.id.nx_status_net);

        setRowIcon(mRowOs, R.drawable.ic_nx_android);
        setRowIcon(mRowKernel, R.drawable.ic_settings);
        setRowIcon(mRowShell, R.drawable.ic_nx_terminal);
        setRowIcon(mRowUser, R.drawable.ic_nx_user);
        setRowIcon(mRowUptime, R.drawable.ic_nx_clock);

        ((ImageButton) activity.findViewById(R.id.nexora_btn_more)).setColorFilter(WHITE);
        activity.findViewById(R.id.nexora_btn_more).setOnClickListener(this::showMenu);
        // Sesi dikelola lewat tab bar (menu sesi swipe/drawer sudah dihapus).
        final TextView statusLeft = activity.findViewById(R.id.nx_status_left);
        if (statusLeft != null) {
            statusLeft.setText("NEXORA v2.1" + (BuildConfig.NEXORA_BUILD > 0 ? " #" + BuildConfig.NEXORA_BUILD : ""));
        }
        // Ketuk logo = tampil/sembunyikan panel info.
        activity.findViewById(R.id.nexora_logo).setOnClickListener(v -> {
            mUserCollapsed = !mUserCollapsed;
            applyPanelVisibility();
        });

        // Sembunyikan panel otomatis kalau ruang terminal terlalu sempit (mis. keyboard terbuka).
        final View terminal = activity.findViewById(R.id.terminal_view);
        terminal.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
            float d = mActivity.getResources().getDisplayMetrics().density;
            int h = terminal.getHeight();
            if (!mAutoHidden && h > 0 && h < 200 * d && mInfoPanel.getVisibility() == View.VISIBLE) {
                mPanelHeightBeforeHide = mInfoPanel.getHeight();
                mAutoHidden = true;
                applyPanelVisibility();
            } else if (mAutoHidden && h - mPanelHeightBeforeHide >= 200 * d) {
                mAutoHidden = false;
                applyPanelVisibility();
            }
        });

        mConnectivity = (ConnectivityManager) activity.getSystemService(Context.CONNECTIVITY_SERVICE);
        updateInfo();
        updateStatus();
        refreshTabs();
    }

    // ------------------------------------------------------------------ lifecycle

    public void start() {
        if (mRunning) return;
        mRunning = true;
        mActivity.registerReceiver(mBatteryReceiver, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        Intent sticky = mActivity.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (sticky != null) readBattery(sticky);
        registerNetworkCallback();
        probeShell();
        mHandler.post(mTicker);
        startFx();
        // Cek rilis GitHub terbaru (maks. 1x per jam) dan tawarkan update langsung.
        NexoraUpdater.autoCheck(mActivity);
    }

    public void stop() {
        mRunning = false;
        mHandler.removeCallbacks(mTicker);
        stopFx();
        try { mActivity.unregisterReceiver(mBatteryReceiver); } catch (Exception ignored) { }
        try {
            if (mConnectivity != null && mNetCallback != null)
                mConnectivity.unregisterNetworkCallback(mNetCallback);
        } catch (Exception ignored) { }
        mNetCallback = null;
    }

    // ------------------------------------------------------------------ efek cyber

    private android.animation.ObjectAnimator mLogoPulse;

    private void startFx() {
        View logo = mActivity.findViewById(R.id.nexora_logo);
        if (logo == null || mLogoPulse != null) return;
        mLogoPulse = android.animation.ObjectAnimator.ofFloat(logo, "alpha", 1f, 0.7f);
        mLogoPulse.setDuration(1300);
        mLogoPulse.setRepeatMode(android.animation.ValueAnimator.REVERSE);
        mLogoPulse.setRepeatCount(android.animation.ValueAnimator.INFINITE);
        mLogoPulse.start();
    }

    private void stopFx() {
        if (mLogoPulse != null) {
            mLogoPulse.cancel();
            mLogoPulse = null;
        }
        View logo = mActivity.findViewById(R.id.nexora_logo);
        if (logo != null) {
            logo.setAlpha(1f);
            logo.setTranslationX(0f);
        }
    }

    /** Getar singkat pada logo, seperti glitch layar. */
    private void glitchLogo() {
        final View logo = mActivity.findViewById(R.id.nexora_logo);
        if (logo == null) return;
        float d = mActivity.getResources().getDisplayMetrics().density;
        logo.setTranslationX((Math.random() < 0.5 ? -1 : 1) * (4 + 6 * (float) Math.random()) * d);
        logo.postDelayed(() -> logo.setTranslationX(0f), 90);
    }

    // ------------------------------------------------------------------ info panel

    private void setRowIcon(TextView row, int resId) {
        float d = mActivity.getResources().getDisplayMetrics().density;
        android.graphics.drawable.Drawable dr = mActivity.getResources().getDrawable(resId, null).mutate();
        dr.setTint(GRAY);
        int s = Math.round(13 * d);
        dr.setBounds(0, 0, s, s);
        row.setCompoundDrawables(dr, null, null, null);
    }

    private static CharSequence row(String label, String value) {
        android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder();
        String l = String.format(Locale.US, "%-7s: ", label);
        sb.append(l);
        sb.setSpan(new android.text.style.ForegroundColorSpan(0xFF00FF9C), 0, l.length(),
            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.append(value);
        return sb;
    }

    private void updateInfo() {
        mRowOs.setText(row("OS", "Android " + Build.VERSION.RELEASE));
        String k = System.getProperty("os.version");
        if (k != null && k.indexOf('-') > 0) k = k.substring(0, k.indexOf('-'));
        mRowKernel.setText(row("Kernel", "Linux " + (k == null ? "?" : k)));
        String sh = mShellVersion;
        mRowShell.setText(row("Shell", sh == null ? "bash" : sh));
        int uid = android.os.Process.myUid() % 100000;
        mRowUser.setText(row("User", "u0_a" + (uid - 10000)));
        mRowUptime.setText(row("Uptime", mClockFormat.format(new Date()) + " " + formatUptime()));
    }

    private static String formatUptime() {
        long mins = SystemClock.elapsedRealtime() / 60000L;
        long days = mins / 1440, hrs = (mins % 1440) / 60, m = mins % 60;
        if (days > 0) return "up " + days + " day, " + hrs + " hr";
        if (hrs > 0) return "up " + hrs + " hr, " + m + " min";
        return "up " + m + " min";
    }

    private void probeShell() {
        if (mShellVersion != null || mShellProbeStarted) return;
        mShellProbeStarted = true;
        new Thread(() -> {
            try {
                File bash = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "bash");
                if (!bash.exists()) { mShellProbeStarted = false; return; }
                java.lang.Process p = new ProcessBuilder(bash.getAbsolutePath(), "--version").redirectErrorStream(true).start();
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                    String line = r.readLine(); // GNU bash, version 5.2.37(1)-release (...)
                    if (line != null) {
                        int i = line.indexOf("version ");
                        if (i >= 0) {
                            String v = line.substring(i + 8).trim();
                            int sp = v.indexOf('(');
                            if (sp > 0) v = v.substring(0, sp);
                            mShellVersion = "bash " + v;
                        }
                    }
                }
            } catch (Exception e) {
                mShellProbeStarted = false;
            }
        }, "nexora-shell-probe").start();
    }

    private void applyPanelVisibility() {
        mInfoPanel.setVisibility((mUserCollapsed || mAutoHidden) ? View.GONE : View.VISIBLE);
    }

    // ------------------------------------------------------------------ status bar

    private void readBattery(Intent i) {
        int level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        if (level >= 0 && scale > 0) mBatteryPct = Math.round(level * 100f / scale);
        int st = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        mCharging = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL;
    }

    private void registerNetworkCallback() {
        if (mConnectivity == null) return;
        mOnline = isOnlineNow();
        try {
            mNetCallback = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network n) { post(); }
                @Override public void onLost(Network n) { post(); }
                @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities c) { post(); }
                private void post() { mHandler.post(() -> { mOnline = isOnlineNow(); updateStatus(); }); }
            };
            mConnectivity.registerDefaultNetworkCallback(mNetCallback);
        } catch (Exception e) {
            mNetCallback = null;
        }
    }

    private boolean isOnlineNow() {
        try {
            Network n = mConnectivity.getActiveNetwork();
            if (n == null) return false;
            NetworkCapabilities c = mConnectivity.getNetworkCapabilities(n);
            return c != null && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Exception e) {
            return false;
        }
    }

    private void updateStatus() {
        if (mConnectivity != null) mOnline = isOnlineNow();
        StringBuilder sb = new StringBuilder();
        if (mBatteryPct >= 0) sb.append("BAT ").append(mBatteryPct).append('%').append(mCharging ? "+" : "");
        try {
            ActivityManager am = (ActivityManager) mActivity.getSystemService(Context.ACTIVITY_SERVICE);
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            double used = (mi.totalMem - mi.availMem) / 1073741824.0;
            double tot = mi.totalMem / 1073741824.0;
            if (sb.length() > 0) sb.append("  ");
            sb.append(String.format(Locale.US, "RAM %.1f/%.1fG", used, tot));
        } catch (Exception ignored) { }
        mStatusMid.setText(sb);

        mStatusNet.setText(mOnline ? "SECURE LINK" : "NO SIGNAL");
        mStatusNet.setTextColor(mOnline ? WHITE : RED);
        android.graphics.drawable.Drawable dot = mStatusNet.getCompoundDrawables()[2];
        if (dot != null) dot.mutate().setTint(mOnline ? WHITE : RED);
    }

    // ------------------------------------------------------------------ tabs

    public void refreshTabs() {
        if (mTabs == null) return;
        probeShell();
        mTabs.removeAllViews();
        float d = mActivity.getResources().getDisplayMetrics().density;
        TermuxService service = mActivity.getTermuxService();
        if (service != null) {
            List<TermuxSession> sessions = service.getTermuxSessions();
            TerminalSession current = mActivity.getCurrentSession();
            for (int i = 0; i < sessions.size(); i++) {
                final TerminalSession ts = sessions.get(i).getTerminalSession();
                if (ts == null) continue;
                mTabs.addView(makeTab(i + 1, ts, ts == current, d));
            }
        }
        ImageButton plus = new ImageButton(mActivity);
        plus.setImageResource(R.drawable.ic_nx_plus);
        plus.setColorFilter(RED);
        plus.setPadding(Math.round(9 * d), Math.round(9 * d), Math.round(9 * d), Math.round(9 * d));
        plus.setBackground(outline(RED, 0x66000000, 4, d));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(Math.round(40 * d), Math.round(34 * d));
        lp.setMargins(Math.round(4 * d), 0, Math.round(4 * d), 0);
        plus.setLayoutParams(lp);
        plus.setContentDescription("New session");
        plus.setOnClickListener(v -> mActivity.getTermuxTerminalSessionClient().addNewSession(false, null));
        plus.setOnLongClickListener(v -> {
            TextInputDialogUtils.textInput(mActivity, R.string.title_create_named_session, null,
                R.string.action_create_named_session_confirm,
                text -> mActivity.getTermuxTerminalSessionClient().addNewSession(false, text),
                R.string.action_new_session_failsafe,
                text -> mActivity.getTermuxTerminalSessionClient().addNewSession(true, text),
                -1, null, null);
            return true;
        });
        mTabs.addView(plus);
    }

    private View makeTab(int number, TerminalSession ts, boolean selected, float d) {
        LinearLayout tab = new LinearLayout(mActivity);
        tab.setOrientation(LinearLayout.HORIZONTAL);
        tab.setGravity(Gravity.CENTER_VERTICAL);
        tab.setPadding(Math.round(12 * d), 0, Math.round(4 * d), 0);
        tab.setBackground(selected ? outline(WHITE, 0xB3002A14, 4, d) : outline(0x552E7D5B, 0x66000000, 4, d));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, Math.round(34 * d));
        lp.setMargins(Math.round(4 * d), 0, Math.round(4 * d), 0);
        tab.setLayoutParams(lp);

        String name = ts.mSessionName;
        String label = "[" + number + "] " + (TextUtils.isEmpty(name) ? "root" : name);
        TextView tv = new TextView(mActivity);
        tv.setText(label);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextSize(13);
        tv.setSingleLine(true);
        tv.setMaxWidth(Math.round(150 * d));
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setTextColor(selected ? WHITE : DIM);
        if (!ts.isRunning()) tv.setPaintFlags(tv.getPaintFlags() | android.graphics.Paint.STRIKE_THRU_TEXT_FLAG);
        tab.addView(tv);

        ImageView close = new ImageView(mActivity);
        close.setImageResource(R.drawable.ic_nx_close);
        close.setColorFilter(selected ? WHITE : DIM);
        int p = Math.round(8 * d);
        close.setPadding(p, p, p, p);
        close.setLayoutParams(new LinearLayout.LayoutParams(Math.round(30 * d), Math.round(30 * d)));
        close.setOnClickListener(v -> {
            if (ts.isRunning()) ts.finishIfRunning();
            else mActivity.getTermuxTerminalSessionClient().removeFinishedSession(ts);
        });
        tab.addView(close);

        tab.setOnClickListener(v -> mActivity.getTermuxTerminalSessionClient().setCurrentSession(ts));
        tab.setOnLongClickListener(v -> {
            mActivity.getTermuxTerminalSessionClient().renameSession(ts);
            return true;
        });
        return tab;
    }

    private static GradientDrawable outline(int stroke, int fill, int radiusDp, float d) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setCornerRadius(radiusDp * d);
        g.setColor(fill);
        g.setStroke(Math.max(1, Math.round(1.2f * d)), stroke);
        return g;
    }

    // ------------------------------------------------------------------ buttons

    private void showMenu(View anchor) {
        PopupMenu m = new PopupMenu(mActivity, anchor);
        m.getMenu().add(0, 2, 1, "Pengaturan");
        m.getMenu().add(0, 3, 2, (mUserCollapsed ? "Tampilkan" : "Sembunyikan") + " panel info");
        m.getMenu().add(0, 4, 3, "Keyboard");
        m.getMenu().add(0, 5, 4, "Tombol ekstra");
        m.getMenu().add(0, 6, 5, "Ganti nama sesi");
        m.getMenu().add(0, 7, 6, "Reset terminal");
        m.getMenu().add(0, 8, 7, "Bantuan");
        m.getMenu().add(0, 9, 8, "Cek update NEXORA");
        m.setOnMenuItemClickListener(item -> {
            TerminalSession cur = mActivity.getCurrentSession();
            switch (item.getItemId()) {
                case 2: mActivity.startActivity(new Intent(mActivity, SettingsActivity.class)); return true;
                case 3: mUserCollapsed = !mUserCollapsed; applyPanelVisibility(); return true;
                case 4: mActivity.getTermuxTerminalViewClient().onToggleSoftKeyboardRequest(); return true;
                case 5: mActivity.toggleTerminalToolbar(); return true;
                case 6: if (cur != null) mActivity.getTermuxTerminalSessionClient().renameSession(cur); return true;
                case 7: mActivity.resetTerminalSession(cur); return true;
                case 8: mActivity.startActivity(new Intent(mActivity, HelpActivity.class)); return true;
                case 9: NexoraUpdater.check(mActivity, true); return true;
            }
            return false;
        });
        m.show();
    }
}
