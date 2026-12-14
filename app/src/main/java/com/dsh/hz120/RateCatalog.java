package com.dsh.hz120;

import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.display.DisplayManager;
import android.util.DisplayMetrics;
import android.view.Display;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Which refresh rates this device can actually be pinned to, and which one the
 * user picked.
 *
 * <p>Primary source of truth is {@link Display#getSupportedModes()}. Some
 * panels ship with extra high modes that the framework does not expose
 * (165 / 185 on some OnePlus 15 / 16 builds), so a small model whitelist tops
 * the list up -- it is a hint for the picker, and the apply path still verifies
 * what the panel really did.
 */
final class RateCatalog {

    private static final String PREFS = "hz120_state";
    private static final String P_TARGET = "target_hz";

    /** Markets where {@code getSupportedModes()} hides the highest modes. */
    private static final String[] MODELS_165 = {"PLK110", "CPH2747", "CPH2749", "CPH2767", "ONEPLUS 15"};
    private static final String[] MODELS_185 = {"PYB110", "OP64E1L1", "ONEPLUS 16"};

    private RateCatalog() {
    }

    /** Supported rates, ascending, deduplicated, only >= 60 Hz. */
    static List<Integer> supported(Context context) {
        Set<Integer> rates = new LinkedHashSet<>();
        try {
            DisplayManager manager = context.getSystemService(DisplayManager.class);
            Display display = manager == null ? null : manager.getDisplay(Display.DEFAULT_DISPLAY);
            if (display != null) {
                for (Display.Mode mode : display.getSupportedModes()) {
                    int hz = Math.round(mode.getRefreshRate());
                    if (hz >= 60) {
                        rates.add(hz);
                    }
                }
            }
        } catch (Throwable ignored) {
            // Fall through: an empty list still lets the max-rate path work.
        }

        String model = String.valueOf(android.os.Build.MODEL).toUpperCase(Locale.ROOT);
        for (String candidate : MODELS_165) {
            if (model.contains(candidate)) {
                rates.add(165);
            }
        }
        for (String candidate : MODELS_185) {
            if (model.contains(candidate)) {
                rates.add(165);
                rates.add(185);
            }
        }

        List<Integer> sorted = new ArrayList<>(rates);
        Collections.sort(sorted);
        // 60 Hz is deliberately not offered: on ColorOS a numeric 60 pin is
        // routinely overridden back to 120 by window requests and app-switch
        // boosts, so the switch would look broken. 90 and above hold.
        if (sorted.size() > 1) {
            sorted.remove(Integer.valueOf(60));
        }
        if (sorted.isEmpty()) {
            // A device that refuses to report modes still deserves a usable UI.
            sorted.add(120);
        }
        return sorted;
    }

    static int max(Context context) {
        List<Integer> rates = supported(context);
        return rates.get(rates.size() - 1);
    }

    /**
     * Rate used by the one-tap entries (home-screen shortcut, Quick Settings
     * tile, notification action). Those surfaces cannot show which chip is
     * selected, so they always mean "give me the fastest this panel can do" --
     * the in-app button is the one that follows the picker.
     */
    static int oneTapRate(Context context) {
        return max(context);
    }

    static boolean isMax(Context context, int hz) {
        return hz >= max(context);
    }

    /** The user's choice; defaults to the highest supported rate. */
    static int selected(Context context) {
        int stored = prefs(context).getInt(P_TARGET, 0);
        List<Integer> rates = supported(context);
        if (rates.contains(stored)) {
            return stored;
        }
        return rates.get(rates.size() - 1);
    }

    static void select(Context context, int hz) {
        prefs(context).edit().putInt(P_TARGET, hz).apply();
    }

    /** Rate reported by the panel right now, 0 when unknown. */
    static float currentPanelRate(Context context) {
        try {
            DisplayManager manager = context.getSystemService(DisplayManager.class);
            Display display = manager == null ? null : manager.getDisplay(Display.DEFAULT_DISPLAY);
            if (display == null) {
                return 0f;
            }
            DisplayMetrics metrics = new DisplayMetrics();
            display.getRealMetrics(metrics);
            return display.getRefreshRate();
        } catch (Throwable t) {
            return 0f;
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
