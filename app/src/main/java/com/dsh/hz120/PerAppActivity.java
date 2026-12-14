package com.dsh.hz120;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import rikka.shizuku.Shizuku;

/**
 * Per-app refresh-rate pinning.
 *
 * <p>ColourOS decides the panel rate per window, and the vendor service
 * ({@code oplusscreenmode}) lets one package ask for a specific profile. This
 * screen lists the launchable apps and lets the user pin each of them.
 *
 * <p>Two hard constraints measured on ColorOS 17:
 * <ul>
 *   <li>Per-app pins only take effect while the <b>global settings pin is off</b>;
 *       with {@code peak_refresh_rate=1} the panel stays at the maximum no
 *       matter what the vendor map says.</li>
 *   <li>A pin only applies to the app's own window: the panel follows whichever
 *       app is in the foreground.</li>
 * </ul>
 */
public class PerAppActivity extends Activity {

    private final List<Row> rows = new ArrayList<>();
    private Map<String, Integer> overrides = Collections.emptyMap();

    private TextView tvBanner;
    private Button btnClearAll;
    private Button btnBatch;
    private ListView list;
    private Adapter adapter;

    /** Batch mode: tapping a row selects it instead of opening the rate dialog. */
    private boolean batchMode;
    private final java.util.LinkedHashSet<String> selected = new java.util.LinkedHashSet<>();

    private int accent;
    private int onAccent;
    private int cardBg;
    private int outline;
    private int textPrimary;
    private int textSecondary;
    private boolean busy;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private static final class Row {
        final String label;
        final String pkg;
        int rateId;

        Row(String label, String pkg, int rateId) {
            this.label = label;
            this.pkg = pkg;
            this.rateId = rateId;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Shell.init(this);
        resolveColors();
        setContentView(buildUi());
        reload();
    }

    @Override
    protected void onResume() {
        super.onResume();
        reload();
    }

    // ------------------------------------------------------------------ UI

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
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(dp(24), dp(24), dp(24), dp(12));

        TextView title = new TextView(this);
        title.setText(R.string.perapp_title);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setTextColor(textPrimary);
        header.addView(title);

        TextView hint = new TextView(this);
        hint.setText(R.string.perapp_hint);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        hint.setTextColor(textSecondary);
        hint.setPadding(0, dp(8), 0, 0);
        header.addView(hint);

        tvBanner = new TextView(this);
        tvBanner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tvBanner.setTextColor(textPrimary);
        tvBanner.setPadding(dp(14), dp(10), dp(14), dp(10));
        GradientDrawable banner = new GradientDrawable();
        banner.setColor(cardBg);
        banner.setCornerRadius(dp(16));
        banner.setStroke(dp(1), (outline & 0x00FFFFFF) | 0x33000000);
        tvBanner.setBackground(banner);
        LinearLayout.LayoutParams bannerParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bannerParams.topMargin = dp(14);
        tvBanner.setVisibility(View.GONE);
        header.addView(tvBanner, bannerParams);

        btnClearAll = new Button(this);
        btnClearAll.setText(R.string.perapp_clear_all);
        btnClearAll.setAllCaps(false);
        btnClearAll.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        btnClearAll.setTextColor(textPrimary);
        GradientDrawable pill = new GradientDrawable();
        pill.setColor(0x00000000);
        pill.setCornerRadius(dp(30));
        pill.setStroke(dp(1), outline);
        btnClearAll.setBackground(pill);
        btnClearAll.setOnClickListener(v -> clearAll());
        LinearLayout.LayoutParams clearParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        clearParams.topMargin = dp(12);
        header.addView(btnClearAll, clearParams);

        btnBatch = new Button(this);
        btnBatch.setText(R.string.perapp_batch);
        btnBatch.setAllCaps(false);
        btnBatch.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        btnBatch.setTextColor(onAccent);
        GradientDrawable filled = new GradientDrawable();
        filled.setColor(accent);
        filled.setCornerRadius(dp(30));
        btnBatch.setBackground(filled);
        btnBatch.setOnClickListener(v -> onBatchAction());
        LinearLayout.LayoutParams batchParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        batchParams.topMargin = dp(10);
        header.addView(btnBatch, batchParams);

        root.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        adapter = new Adapter();
        list = new ListView(this);
        list.setAdapter(adapter);
        list.setDivider(null);
        list.setOnItemClickListener((parent, view, position, id) -> {
            Row row = rows.get(position);
            if (batchMode) {
                if (!selected.remove(row.pkg)) {
                    selected.add(row.pkg);
                }
                updateBatchButton();
                adapter.notifyDataSetChanged();
                return;
            }
            showRateDialog(row);
        });
        root.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        return root;
    }

    private final class Adapter extends BaseAdapter {
        @Override
        public int getCount() {
            return rows.size();
        }

        @Override
        public Object getItem(int position) {
            return rows.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout row;
            TextView name;
            TextView value;
            if (convertView == null) {
                row = new LinearLayout(PerAppActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(24), dp(14), dp(24), dp(14));

                name = new TextView(PerAppActivity.this);
                name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                name.setTextColor(textPrimary);
                row.addView(name, new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                value = new TextView(PerAppActivity.this);
                value.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                value.setTypeface(Typeface.MONOSPACE);
                value.setGravity(Gravity.END);
                row.addView(value, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                row.setTag(new Object[]{name, value});
            } else {
                row = (LinearLayout) convertView;
                Object[] holder = (Object[]) row.getTag();
                name = (TextView) holder[0];
                value = (TextView) holder[1];
            }

            Row item = rows.get(position);
            name.setText(item.label);
            if (batchMode) {
                name.setText((selected.contains(item.pkg) ? "✓ " : "○ ") + item.label);
            }
            int hz = VendorRefresh.hzOfRateId(item.rateId);
            if (hz > 0) {
                value.setText(getString(R.string.rate_chip, hz));
                value.setTextColor(accent);
            } else {
                value.setText(R.string.perapp_auto);
                value.setTextColor(textSecondary);
            }
            return row;
        }
    }

    // -------------------------------------------------------------- actions

    private void reload() {
        if (!Shizuku.pingBinder()) {
            tvBanner.setText(R.string.shizuku_not_running);
            tvBanner.setVisibility(View.VISIBLE);
            return;
        }
        if (!Shell.hasPermission()) {
            tvBanner.setText(R.string.not_authorized_sub);
            tvBanner.setVisibility(View.VISIBLE);
            return;
        }
        Shell.ensure(ready -> {
            if (!ready) {
                runOnUiThread(() -> {
                    tvBanner.setText(R.string.shizuku_not_running);
                    tvBanner.setVisibility(View.VISIBLE);
                });
                return;
            }
            new Thread(() -> {
                Map<String, Integer> live = VendorRefresh.readOverrides();
                DisplayConfig.Snapshot snapshot = DisplayConfig.read();
                int globalHz = snapshot != null && snapshot.isLocked()
                        ? RateCatalog.max(this)
                        : DisplayConfig.activeHz(this, snapshot);
                List<Row> loaded = loadApps(live);
                runOnUiThread(() -> {
                    overrides = live;
                    rows.clear();
                    rows.addAll(loaded);
                    adapter.notifyDataSetChanged();
                    if (globalHz > 0) {
                        tvBanner.setText(getString(R.string.perapp_global_on, globalHz));
                        tvBanner.setVisibility(View.VISIBLE);
                    } else {
                        tvBanner.setVisibility(View.GONE);
                    }
                });
            }).start();
        });
    }

    private List<Row> loadApps(Map<String, Integer> live) {
        List<Row> result = new ArrayList<>();
        PackageManager manager = getPackageManager();
        Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> resolved;
        try {
            resolved = manager.queryIntentActivities(intent, 0);
        } catch (Throwable t) {
            return result;
        }
        for (ResolveInfo info : resolved) {
            if (info.activityInfo == null || info.activityInfo.packageName == null) {
                continue;
            }
            String pkg = info.activityInfo.packageName;
            CharSequence label = info.loadLabel(manager);
            int rateId = live.containsKey(pkg) ? live.get(pkg) : 0;
            result.add(new Row(label == null ? pkg : label.toString(), pkg, rateId));
        }
        final Collator collator = Collator.getInstance(Locale.CHINA);
        Collections.sort(result, Comparator.comparing(row -> row.label, collator));
        return result;
    }

    private void showRateDialog(Row row) {
        List<Integer> rates = RateCatalog.supported(this);
        String[] options = new String[rates.size() + 1];
        options[0] = getString(R.string.perapp_auto);
        for (int i = 0; i < rates.size(); i++) {
            options[i + 1] = getString(R.string.rate_chip, rates.get(i));
        }

        new AlertDialog.Builder(this)
                .setTitle(row.label)
                .setItems(options, (dialog, which) -> {
                    int hz = which == 0 ? 0 : rates.get(which - 1);
                    pin(row, hz);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    // ------------------------------------------------------------- batch mode

    private void onBatchAction() {
        if (!batchMode) {
            batchMode = true;
            selected.clear();
            updateBatchButton();
            adapter.notifyDataSetChanged();
            toast(getString(R.string.perapp_batch_hint));
            return;
        }
        if (selected.isEmpty()) {
            toast(getString(R.string.perapp_batch_empty));
            return;
        }
        showBatchRateDialog();
    }

    private void exitBatchMode() {
        batchMode = false;
        selected.clear();
        updateBatchButton();
        adapter.notifyDataSetChanged();
    }

    private void updateBatchButton() {
        btnBatch.setText(batchMode
                ? getString(R.string.perapp_batch_apply, selected.size())
                : getString(R.string.perapp_batch));
    }

    private void showBatchRateDialog() {
        List<Integer> rates = RateCatalog.supported(this);
        String[] options = new String[rates.size() + 1];
        options[0] = getString(R.string.perapp_auto);
        for (int i = 0; i < rates.size(); i++) {
            options[i + 1] = getString(R.string.rate_chip, rates.get(i));
        }
        new AlertDialog.Builder(this)
                .setTitle(getString(R.string.perapp_batch_title, selected.size()))
                .setItems(options, (dialog, which) -> {
                    int hz = which == 0 ? 0 : rates.get(which - 1);
                    applyBatch(hz);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void applyBatch(int hz) {
        if (busy) {
            return;
        }
        busy = true;
        final List<String> targets = new ArrayList<>(selected);
        new Thread(() -> {
            int ok = 0;
            Map<String, Integer> pins = VendorRefresh.stored(this);
            for (String pkg : targets) {
                if (VendorRefresh.pinOne(pkg, hz)) {
                    ok++;
                    if (hz > 0) {
                        pins.put(pkg, hz);
                    } else {
                        pins.remove(pkg);
                    }
                }
            }
            VendorRefresh.store(this, pins);
            busy = false;
            final int done = ok;
            runOnUiThread(() -> {
                toast(getString(R.string.perapp_batch_done, done, targets.size()));
                exitBatchMode();
                reload();
            });
        }).start();
    }

    private void pin(Row row, int hz) {
        if (busy) {
            return;
        }
        busy = true;
        new Thread(() -> {
            boolean ok = VendorRefresh.pinOne(row.pkg, hz);
            if (ok) {
                Map<String, Integer> pins = VendorRefresh.stored(this);
                if (hz > 0) {
                    pins.put(row.pkg, hz);
                } else {
                    pins.remove(row.pkg);
                }
                VendorRefresh.store(this, pins);
            }
            busy = false;
            runOnUiThread(() -> {
                if (!ok) {
                    toast(getString(R.string.perapp_failed));
                    return;
                }
                row.rateId = hz <= 0 ? 0 : VendorRefresh.rateIdFor(hz);
                adapter.notifyDataSetChanged();
                toast(hz > 0
                        ? getString(R.string.perapp_pinned, row.label, hz)
                        : getString(R.string.perapp_cleared, row.label));
            });
        }).start();
    }

    private void clearAll() {
        if (busy) {
            return;
        }
        busy = true;
        new Thread(() -> {
            int cleared = VendorRefresh.clearAll(this);
            busy = false;
            runOnUiThread(() -> {
                toast(getString(R.string.perapp_cleared_all, cleared));
                reload();
            });
        }).start();
    }

    // ---------------------------------------------------------------- utils

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private int dp(int value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }
}
