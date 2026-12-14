package com.dsh.hz120;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import rikka.shizuku.Shizuku;

/**
 * Invisible activity behind the home-screen shortcut: flips the switch and
 * finishes. If Shizuku is missing or not authorized it opens the main screen
 * instead of failing silently.
 *
 * <p>It always finishes: an invisible activity that waits on a dead binder
 * would swallow every tap on the shortcut.
 */
public class ToggleActivity extends Activity {

    /** Matches the intent declared in res/xml/shortcuts.xml. */
    static final String ACTION_TOGGLE = "com.dsh.hz120.action.TOGGLE";

    private static final long DEADLINE_MS = 20_000;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private volatile boolean done;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Shell.init(this);

        handler.postDelayed(this::finishOnce, DEADLINE_MS);

        if (!Shizuku.pingBinder() || !Shell.hasPermission()) {
            openMain();
            return;
        }

        Shell.ensure(ready -> {
            android.util.Log.d("Hz120Perf", "toggle ensure ready=" + ready
                    + " ping=" + Shizuku.pingBinder()
                    + " permission=" + Shell.hasPermission());
            if (!ready) {
                toast(getString(R.string.shizuku_not_running));
                finishOnce();
                return;
            }
            new Thread(() -> {
                android.util.Log.d("Hz120Perf", "toggle worker start");
                int active = DisplayConfig.activeHz(this);
                android.util.Log.d("Hz120Perf", "toggle active=" + active);
                // One-tap entries always mean "maximum"; the picker only drives
                // the button inside the app.
                DisplayConfig.ApplyResult result = active > 0
                        ? DisplayConfig.clear(this)
                        : DisplayConfig.applyTarget(this, RateCatalog.oneTapRate(this));
                runOnUiThread(() -> {
                    if (result == null || !result.ok()) {
                        toast(getString(R.string.action_failed));
                    } else if (active > 0) {
                        toast(getString(R.string.toast_off));
                    } else {
                        toast(getString(R.string.toast_on, result.hz));
                    }
                    // Short enough to feel instant, long enough for the toast.
                    handler.postDelayed(this::finishOnce, 400);
                });
            }).start();
        });
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private void openMain() {
        startActivity(new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        finishOnce();
    }

    private void finishOnce() {
        if (done) {
            return;
        }
        done = true;
        finish();
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }
}
