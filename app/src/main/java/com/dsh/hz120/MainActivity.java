package com.dsh.hz120;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import rikka.shizuku.Shizuku;

/**
 * Single screen: current state, a rate picker, one big action, and a small
 * vendor-service card for troubleshooting.
 *
 * <p>The app pins the panel to a rate the user picks from what the device
 * actually supports. The maximum is done with the settings keys (global and
 * cheap); anything lower needs the ColorOS vendor service
 * ({@link VendorRefresh}), because the keys only understand "highest".
 */
public class MainActivity extends Activity {

    private static final int REQ_PERMISSION = 1001;
    private static final Pattern ACTIVE_MODE = Pattern.compile("mActiveModeId=(\\d+)");

    private TextView tvStatus;
    private TextView tvSub;
    private TextView tvTarget;
    private TextView tvPeak;
    private TextView tvMin;
    private TextView tvUser;
    private TextView tvMode;
    private TextView tvUid;
    private TextView tvVendor;
    private TextView tvApplied;
    private Button btnToggle;
    private Button btnShortcut;
    private Button btnPerApp;
    private Button btnCleanup;
    private LinearLayout chipRow;

    private int accent;
    private int onAccent;
    private int cardBg;
    private int outline;
    private int textPrimary;
    private int textSecondary;

    private final List<Integer> rates = new ArrayList<>();
    private int selectedHz;
    private volatile boolean busy;
    private volatile boolean vendorOk;
    private volatile int appliedCount;

    /** What the primary button does while the screen is offline. */
    private static final int MODE_TOGGLE = 0;
    private static final int MODE_RETRY = 1;
    private static final int MODE_AUTHORIZE = 2;
    private volatile int buttonMode = MODE_TOGGLE;

    /** Guards against out-of-order refresh results overwriting newer state. */
    private final AtomicInteger refreshSeq = new AtomicInteger();
    /** Identifies the operation that owns the busy flag. */
    private final AtomicInteger opTicket = new AtomicInteger();

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    /** Nothing should hold the "busy" flag longer than this. */
    private static final long OP_TIMEOUT_MS = 40_000;

    private final Shizuku.OnRequestPermissionResultListener permissionListener =
            (requestCode, grantResult) -> runOnUiThread(() -> {
                if (grantResult == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    toast(getString(R.string.permission_granted));
                    refreshUi();
                } else {
                    toast(getString(R.string.permission_denied));
                }
            });

    /** The binder often arrives after onResume, so re-read when it shows up. */
    private final Shizuku.OnBinderReceivedListener binderListener =
            () -> runOnUiThread(this::refreshUi);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Shell.init(this);
        rates.addAll(RateCatalog.supported(this));
        selectedHz = RateCatalog.selected(this);
        resolveColors();
        setContentView(buildUi());
        Shizuku.addRequestPermissionResultListener(permissionListener);
        Shizuku.addBinderReceivedListenerSticky(binderListener);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshUi();
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacksAndMessages(null);
        Shizuku.removeRequestPermissionResultListener(permissionListener);
        Shizuku.removeBinderReceivedListener(binderListener);
        super.onDestroy();
    }

    // ---------------------------------------------------------------- UI

    private void resolveColors() {
        accent = resolveColor(android.R.attr.colorAccent, 0xFF6750A4);
        onAccent = contrastOn(accent);
        cardBg = resolveColor(android.R.attr.colorBackgroundFloating, 0xFF1C1B1F);
        outline = resolveColor(android.R.attr.colorControlNormal, 0xFF8E8E93);
        textPrimary = resolveColor(android.R.attr.textColorPrimary, 0xFFFFFFFF);
        textSecondary = resolveColor(android.R.attr.textColorSecondary, 0xFFAAAAAA);
    }

    private static int contrastOn(int color) {
        double luminance = (0.299 * ((color >> 16) & 0xFF)
                + 0.587 * ((color >> 8) & 0xFF)
                + 0.114 * (color & 0xFF)) / 255.0;
        return luminance > 0.6 ? 0xFF1B1B1F : 0xFFFFFFFF;
    }

    private int resolveColor(int attr, int fallback) {
        TypedValue value = new TypedValue();
        if (getTheme().resolveAttribute(attr, value, true)) {
            if (value.resourceId != 0) {
                return getResources().getColor(value.resourceId, getTheme());
            }
            return value.data;
        }
        return fallback;
    }

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(24), dp(28), dp(24), dp(32));
        scroll.addView(root, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Android 15+ is edge-to-edge; keep content below the status bar.
        scroll.setFitsSystemWindows(true);
        scroll.setOnApplyWindowInsetsListener(this::applySystemBarInsets);

        TextView label = new TextView(this);
        label.setText(R.string.screen_label);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        label.setLetterSpacing(0.16f);
        label.setTextColor(textSecondary);
        root.addView(label, matchWrap());

        tvStatus = new TextView(this);
        tvStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 44);
        tvStatus.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tvStatus.setLetterSpacing(-0.02f);
        tvStatus.setTextColor(textPrimary);
        tvStatus.setPadding(0, dp(6), 0, 0);
        root.addView(tvStatus, matchWrap());

        tvSub = new TextView(this);
        tvSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tvSub.setTextColor(textSecondary);
        tvSub.setPadding(0, dp(6), 0, 0);
        root.addView(tvSub, matchWrap());

        // ---- rate picker
        chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        chipRow.setPadding(0, dp(18), 0, 0);
        root.addView(chipRow, matchWrap());
        rebuildChips();

        // ---- status card
        LinearLayout card = card();
        LinearLayout.LayoutParams cardParams = matchWrap();
        cardParams.topMargin = dp(20);
        root.addView(card, cardParams);
        card.addView(cardTitle(R.string.card_title), matchWrap());

        tvTarget = addRow(card, getString(R.string.row_target), dp(14));
        tvPeak = addRow(card, getString(R.string.row_peak), dp(10));
        tvMin = addRow(card, getString(R.string.row_min), dp(10));
        tvUser = addRow(card, getString(R.string.row_user), dp(10));
        tvMode = addRow(card, getString(R.string.row_mode), dp(10));
        tvUid = addRow(card, getString(R.string.row_shell), dp(10));

        btnToggle = new Button(this);
        btnToggle.setAllCaps(false);
        btnToggle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        btnToggle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        btnToggle.setTextColor(onAccent);
        btnToggle.setBackground(pillDrawable(accent, 0));
        btnToggle.setOnClickListener(v -> onPrimaryAction());
        LinearLayout.LayoutParams toggleParams =
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(72));
        toggleParams.topMargin = dp(24);
        root.addView(btnToggle, toggleParams);

        btnShortcut = outlinedButton(R.string.add_shortcut, v -> pinShortcut());
        LinearLayout.LayoutParams shortcutParams =
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56));
        shortcutParams.topMargin = dp(12);
        root.addView(btnShortcut, shortcutParams);

        // ---- vendor card
        LinearLayout vendorCard = card();
        LinearLayout.LayoutParams vendorParams = matchWrap();
        vendorParams.topMargin = dp(20);
        root.addView(vendorCard, vendorParams);
        vendorCard.addView(cardTitle(R.string.vendor_title), matchWrap());

        tvVendor = addRow(vendorCard, getString(R.string.row_vendor), dp(14));
        tvVendor.setText(R.string.unknown_value);
        tvApplied = addRow(vendorCard, getString(R.string.row_applied), dp(10));
        tvApplied.setText(R.string.unknown_value);

        TextView labNote = new TextView(this);
        labNote.setText(R.string.lab_note);
        labNote.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        labNote.setTextColor(textSecondary);
        labNote.setPadding(0, dp(10), 0, 0);
        vendorCard.addView(labNote, matchWrap());

        btnPerApp = outlinedButton(R.string.main_perapp,
                v -> startActivity(new Intent(this, PerAppActivity.class)));
        LinearLayout.LayoutParams perAppParams =
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        perAppParams.topMargin = dp(14);
        vendorCard.addView(btnPerApp, perAppParams);

        btnCleanup = outlinedButton(R.string.vendor_cleanup, v -> confirmCleanup());
        btnCleanup.setEnabled(false);
        LinearLayout.LayoutParams cleanupParams =
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        cleanupParams.topMargin = dp(14);
        vendorCard.addView(btnCleanup, cleanupParams);

        TextView hint = new TextView(this);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        hint.setTextColor(textSecondary);
        hint.setPadding(0, dp(20), 0, 0);
        hint.setText(R.string.tile_hint);
        root.addView(hint, matchWrap());

        return scroll;
    }

    /** Rebuilds the rate chips; called on create and whenever selection changes. */
    private void rebuildChips() {
        chipRow.removeAllViews();
        for (final Integer hz : rates) {
            TextView chip = new TextView(this);
            chip.setText(getString(R.string.rate_chip, hz));
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            chip.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(dp(16), dp(10), dp(16), dp(10));
            boolean active = hz == selectedHz;
            chip.setTextColor(active ? onAccent : textPrimary);
            chip.setBackground(pillDrawable(active ? accent : 0x00000000, active ? 0 : outline));
            chip.setOnClickListener(v -> onRatePicked(hz));
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            params.rightMargin = dp(10);
            chipRow.addView(chip, params);
        }
    }

    private LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(20), dp(18), dp(20), dp(18));
        card.setBackground(cardDrawable());
        return card;
    }

    private TextView cardTitle(int textRes) {
        TextView title = new TextView(this);
        title.setText(textRes);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        title.setLetterSpacing(0.12f);
        title.setTextColor(textSecondary);
        return title;
    }

    private Button outlinedButton(int textRes, View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(textRes);
        button.setAllCaps(false);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        button.setTextColor(textPrimary);
        button.setBackground(pillDrawable(0x00000000, outline));
        button.setOnClickListener(listener);
        return button;
    }

    private TextView addRow(LinearLayout parent, String label, int topMarginDp) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams params = matchWrap();
        params.topMargin = topMarginDp;
        parent.addView(row, params);

        TextView name = new TextView(this);
        name.setText(label);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        name.setTextColor(textSecondary);
        row.addView(name, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView value = new TextView(this);
        value.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        value.setTypeface(Typeface.MONOSPACE);
        value.setTextColor(textPrimary);
        value.setGravity(Gravity.END);
        row.addView(value, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return value;
    }

    private GradientDrawable cardDrawable() {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(cardBg);
        drawable.setCornerRadius(dp(28));
        drawable.setStroke(dp(1), (outline & 0x00FFFFFF) | 0x22000000);
        return drawable;
    }

    private GradientDrawable pillDrawable(int fill, int strokeColor) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(dp(36));
        if (strokeColor != 0) {
            drawable.setStroke(dp(1), strokeColor);
        }
        return drawable;
    }

    /**
     * {@code WindowInsets.Type} is API 30 and {@code android.graphics.Insets} is
     * API 29, while minSdk is 26: the old accessors must stay for 8/9/10.
     */
    @SuppressWarnings("deprecation")
    private WindowInsets applySystemBarInsets(View view, WindowInsets insets) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
            view.setPadding(0, bars.top, 0, bars.bottom);
        } else {
            view.setPadding(0, insets.getSystemWindowInsetTop(), 0,
                    insets.getSystemWindowInsetBottom());
        }
        return insets;
    }

    // ------------------------------------------------------------ actions

    private void onRatePicked(int hz) {
        if (busy || hz == selectedHz) {
            return;
        }
        selectedHz = hz;
        RateCatalog.select(this, hz);
        rebuildChips();
        tvTarget.setText(getString(R.string.rate_value, hz));
        // Re-applying while already running is only meaningful for the vendor
        // route; asking again keeps the UI honest either way.
        if (activeHzNow > 0) {
            applyRate(hz);
        }
    }

    private void onPrimaryAction() {
        if (busy) {
            return;
        }
        switch (buttonMode) {
            case MODE_RETRY:
                refreshUi();
                return;
            case MODE_AUTHORIZE:
                requestPermission();
                return;
            default:
                if (activeHzNow > 0) {
                    clearRate();
                } else {
                    applyRate(selectedHz);
                }
        }
    }

    private volatile int activeHzNow;
    /** Last values shown, so an optimistic update can render before the refresh. */
    private volatile String lastMode = "-";
    private volatile String lastUid = "-1";

    private void applyRate(int hz) {
        if (!Shell.hasPermission()) {
            requestPermission();
            return;
        }
        final int op = beginOp();
        btnToggle.setEnabled(false);
        final int seq = refreshSeq.incrementAndGet();
        Shell.ensure(ready -> {
            if (!ready) {
                endOp(op);
                runOnUiThread(() -> {
                    btnToggle.setEnabled(true);
                    refreshUi();
                });
                return;
            }
            new Thread(() -> {
                DisplayConfig.ApplyResult result = DisplayConfig.applyTarget(this, hz);
                endOp(op);
                runOnUiThread(() -> {
                    btnToggle.setEnabled(true);
                    report(result, seq);
                    if (result != null && result.after != null) {
                        // Render from the state we just read back instead of
                        // waiting for the full refresh (which also costs two
                        // dumpsys round trips).
                        applyState(result.after, lastMode, lastUid,
                                DisplayConfig.activeHz(this, result.after));
                    }
                    refreshUi();
                });
            }).start();
        });
    }

    private void clearRate() {
        if (!Shell.hasPermission()) {
            requestPermission();
            return;
        }
        final int op = beginOp();
        btnToggle.setEnabled(false);
        final int seq = refreshSeq.incrementAndGet();
        Shell.ensure(ready -> {
            if (!ready) {
                endOp(op);
                runOnUiThread(() -> {
                    btnToggle.setEnabled(true);
                    refreshUi();
                });
                return;
            }
            new Thread(() -> {
                DisplayConfig.ApplyResult result = DisplayConfig.clear(this);
                endOp(op);
                runOnUiThread(() -> {
                    btnToggle.setEnabled(true);
                    if (result.ok() && seq == refreshSeq.get()) {
                        toast(getString(R.string.toast_off));
                    } else {
                        report(result, seq);
                    }
                    if (result != null && result.after != null) {
                        applyState(result.after, lastMode, lastUid, 0);
                    }
                    refreshUi();
                });
            }).start();
        });
    }

    private void report(DisplayConfig.ApplyResult result, int seq) {
        if (result == null) {
            toast(getString(R.string.action_failed));
            return;
        }
        switch (result.reason) {
            case DisplayConfig.ApplyResult.OK:
                if (result.observed > 0 && Math.round(result.observed) != result.hz) {
                    toast(getString(R.string.toast_applied_observed,
                            result.hz, Math.round(result.observed)));
                } else {
                    toast(getString(R.string.toast_on, result.hz));
                }
                break;
            case DisplayConfig.ApplyResult.BUSY:
                toast(getString(R.string.action_busy));
                break;
            default:
                toast(getString(R.string.action_failed));
        }
    }

    private void confirmCleanup() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.vendor_cleanup)
                .setMessage(R.string.vendor_cleanup_confirm)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    VendorRefresh.restoreAll(this);
                    refreshUi();
                })
                .show();
    }

    private void refreshUi() {
        if (!Shizuku.pingBinder()) {
            applyOffline(getString(R.string.shizuku_not_running),
                    getString(R.string.shizuku_not_running_sub), R.string.action_authorize);
            return;
        }
        if (!Shell.hasPermission()) {
            applyOffline(getString(R.string.not_authorized),
                    getString(R.string.not_authorized_sub), R.string.action_authorize);
            return;
        }
        final int seq = refreshSeq.incrementAndGet();
        Shell.ensure(ready -> {
            if (!ready) {
                runOnUiThread(() -> {
                    if (seq == refreshSeq.get()) {
                        applyOffline(getString(R.string.shizuku_not_running),
                                getString(R.string.shizuku_not_running_sub),
                                R.string.action_retry);
                    }
                });
                return;
            }
            new Thread(() -> {
                DisplayConfig.Snapshot snapshot = DisplayConfig.read();
                String mode = readMode();
                String uid = String.valueOf(Shell.uid());
                boolean vendor = Shell.vendorAvailable();
                int applied = VendorRefresh.readOverrides().size();
                int active = DisplayConfig.activeHz(this, snapshot);
                lastMode = mode == null ? "-" : mode;
                lastUid = uid;
                runOnUiThread(() -> {
                    if (seq != refreshSeq.get()) {
                        return;
                    }
                    vendorOk = vendor;
                    appliedCount = applied;
                    activeHzNow = active;
                    tvVendor.setText(vendor
                            ? R.string.vendor_available
                            : R.string.vendor_unavailable);
                    tvApplied.setText(getString(R.string.row_applied_value, applied));
                    btnCleanup.setEnabled(vendor && applied > 0);
                    if (snapshot == null) {
                        applyOffline(getString(R.string.channel_lost),
                                getString(R.string.channel_lost_sub), R.string.action_retry);
                        return;
                    }
                    applyState(snapshot, mode, uid, active);
                });
            }).start();
        });
    }

    private String readMode() {
        // Grep on the device: sending the whole dumpsys over Binder can exceed
        // the transaction limit and kill the channel. -o keeps the reply tiny.
        String line = Shell.exec("dumpsys display | grep -m1 -o 'mActiveModeId=[0-9]*'");
        if (line == null) {
            return "-";
        }
        Matcher matcher = ACTIVE_MODE.matcher(line);
        return matcher.find() ? matcher.group(1) : "-";
    }

    private void applyState(DisplayConfig.Snapshot snapshot, String mode, String uid, int active) {
        boolean on = active > 0;
        tvStatus.setText(on ? getString(R.string.state_on, active) : getString(R.string.state_off));
        tvStatus.setTextColor(on ? accent : textPrimary);
        tvSub.setText(on
                ? (RateCatalog.isMax(this, active)
                        ? getString(R.string.state_on_sub)
                        : getString(R.string.state_on_sub_vendor))
                : getString(R.string.state_off_sub));

        tvTarget.setText(getString(R.string.rate_value, selectedHz));
        tvPeak.setText(valueOf(snapshot.peak));
        tvMin.setText(valueOf(snapshot.min));
        tvUser.setText(valueOf(snapshot.user));
        tvMode.setText(mode == null ? getString(R.string.unknown_value) : mode);
        tvUid.setText("-1".equals(uid) ? getString(R.string.unknown_value) : uid);

        btnToggle.setText(on ? R.string.action_off : R.string.action_on);
        btnToggle.setBackground(pillDrawable(accent, 0));
        buttonMode = MODE_TOGGLE;
        if (!busy) {
            btnToggle.setEnabled(true);
        }
    }

    private String valueOf(String raw) {
        return raw == null ? getString(R.string.unknown_value) : raw;
    }

    private void applyOffline(String status, String sub, int actionLabel) {
        tvStatus.setText(status);
        tvStatus.setTextColor(textPrimary);
        tvSub.setText(sub);
        tvTarget.setText(getString(R.string.rate_value, selectedHz));
        tvPeak.setText(R.string.unknown_value);
        tvMin.setText(R.string.unknown_value);
        tvUser.setText(R.string.unknown_value);
        tvMode.setText(R.string.unknown_value);
        tvUid.setText(R.string.unknown_value);
        tvVendor.setText(R.string.unknown_value);
        tvApplied.setText(R.string.unknown_value);
        vendorOk = false;
        activeHzNow = 0;
        btnToggle.setText(actionLabel);
        buttonMode = actionLabel == R.string.action_retry ? MODE_RETRY : MODE_AUTHORIZE;
        btnToggle.setEnabled(true);
        btnCleanup.setEnabled(false);
    }

    private void requestPermission() {
        if (!Shizuku.pingBinder()) {
            toast(getString(R.string.shizuku_not_running));
            return;
        }
        try {
            if (Shell.hasPermission()) {
                refreshUi();
                return;
            }
            if (Shizuku.shouldShowRequestPermissionRationale()) {
                toast(getString(R.string.authorize_in_shizuku));
                return;
            }
            Shizuku.requestPermission(REQ_PERMISSION);
        } catch (Throwable t) {
            toast(getString(R.string.permission_failed, t.toString()));
        }
    }

    private void pinShortcut() {
        ShortcutManager manager = getSystemService(ShortcutManager.class);
        if (manager == null || !manager.isRequestPinShortcutSupported()) {
            toast(getString(R.string.pin_unsupported));
            return;
        }
        ShortcutInfo info = new ShortcutInfo.Builder(this, "toggle")
                .setShortLabel(getString(R.string.shortcut_short))
                .setLongLabel(getString(R.string.shortcut_long))
                .setIcon(Icon.createWithResource(this, R.drawable.ic_hz))
                .setIntent(new Intent(this, ToggleActivity.class)
                        .setAction(ToggleActivity.ACTION_TOGGLE))
                .build();
        boolean requested = manager.requestPinShortcut(info, null);
        toast(requested ? getString(R.string.pin_requested) : getString(R.string.pin_failed));
    }

    // -------------------------------------------------------------- utils

    /**
     * Busy flag with an owner: only the operation that set it can clear it, and
     * an overdue one releases itself so a hung Binder call cannot grey the UI
     * forever. Tickets also stop one operation's completion from cancelling
     * another's watchdog.
     */
    private int beginOp() {
        final int ticket = opTicket.incrementAndGet();
        busy = true;
        mainHandler.postDelayed(() -> endOp(ticket), OP_TIMEOUT_MS);
        return ticket;
    }

    private void endOp(int ticket) {
        Runnable release = () -> {
            if (opTicket.get() != ticket) {
                // A newer operation owns the flag now; leave its state alone.
                return;
            }
            busy = false;
            if (btnToggle != null) {
                btnToggle.setEnabled(true);
            }
            btnCleanup.setEnabled(vendorOk && appliedCount > 0);
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            release.run();
        } else {
            mainHandler.post(release);
        }
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private int dp(int value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }
}
