package com.dsh.hz120;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Per-package refresh-rate pinning through the ColorOS vendor service
 * ({@code oplusscreenmode}) -- the same interface ColorOS uses for its own game
 * space, and the only way to ask for a rate that is <em>not</em> the panel
 * maximum (the settings keys only understand "pin to highest").
 *
 * <p>Rate ids were measured on ColorOS 17:
 * <pre>
 *   id 0 -> no override (system scheduling)      id 4 -> clamped to panel max
 *   id 1 -> 90 Hz                                id 5, 6 -> invalid (0)
 *   id 2 -> 60 Hz                                id 7, 8 -> clamped to panel max
 *   id 3 -> 120 Hz
 * </pre>
 * Some third-party tools map 60 to 1 and 90 to 2 -- inverted for this ROM,
 * which is why the table here is measured rather than copied.
 */
final class VendorRefresh {

    static final int RATE_DEFAULT = 0;

    private static final String PREFS = "hz120_vendor";
    private static final String P_HZ = "target_hz";
    private static final String P_PACKAGES = "applied_packages";
    /** Per-app pinning chosen by the user: {@code package=hz} entries. */
    private static final String P_PINS = "pin_map";

    private static final Pattern PICK_RATE = Pattern.compile("mCurrentPickRate=([0-9.]+)");
    private static final Pattern ENTRY = Pattern.compile("([A-Za-z0-9_.]+)=(\\d+)");

    private VendorRefresh() {
    }

    /** Measured id for a refresh rate, 0 when this ROM has no such id. */
    static int rateIdFor(int hz) {
        switch (hz) {
            case 60:
                return 2;
            case 90:
                return 1;
            case 120:
                return 3;
            case 144:
                return 4;
            case 165:
                return 7;
            case 185:
                return 8;
            default:
                return 0;
        }
    }

    /** Outcome of one batch operation. */
    static final class Outcome {
        final int total;
        final int accepted;
        /** What the panel reported afterwards, 0 when unreadable. */
        final float observed;

        Outcome(int total, int accepted, float observed) {
            this.total = total;
            this.accepted = accepted;
            this.observed = observed;
        }

        boolean any() {
            return accepted > 0;
        }
    }

    static int targetHz(Context context) {
        return prefs(context).getInt(P_HZ, 0);
    }

    static Set<String> applied(Context context) {
        Set<String> stored = prefs(context).getStringSet(P_PACKAGES, null);
        return stored == null ? new LinkedHashSet<>() : new LinkedHashSet<>(stored);
    }

    static boolean isApplied(Context context) {
        return !applied(context).isEmpty();
    }

    // ------------------------------------------------------------- per-app pins

    /**
     * What the vendor service currently holds, read from its dumpsys:
     * package name -> rate id. This is the authoritative view -- our own prefs
     * are only a convenience for the UI and can drift after a service restart.
     */
    static Map<String, Integer> readOverrides() {
        Map<String, Integer> result = new LinkedHashMap<>();
        String dump = Shell.exec("dumpsys oplusscreenmode | grep -m1 'mOifaceRequestedRates'");
        if (dump == null) {
            return result;
        }
        // Split by hand: Android's ICU regex rejects the unbalanced braces in
        // this dumpsys shape ("\{...}"), and a Pattern is not worth the risk.
        int start = dump.indexOf('{');
        int end = dump.indexOf('}', start + 1);
        if (start < 0 || end < 0) {
            return result;
        }
        String body = dump.substring(start + 1, end);
        try {
            Matcher entry = ENTRY.matcher(body);
            while (entry.find()) {
                result.put(entry.group(1), Integer.parseInt(entry.group(2)));
            }
        } catch (RuntimeException ignored) {
            // Malformed pairs are simply skipped.
        }
        return result;
    }

    /** Rate id -> Hz, for showing what a package is pinned to. */
    static int hzOfRateId(int rateId) {
        switch (rateId) {
            case 1:
                return 90;
            case 2:
                return 60;
            case 3:
                return 120;
            case 4:
                return 144;
            case 7:
                return 165;
            case 8:
                return 185;
            default:
                return 0;
        }
    }

    /** Pins one package; {@code hz <= 0} clears it. Blocking. */
    static boolean pinOne(String packageName, int hz) {
        return Shell.vendorRate(packageName, hz <= 0 ? RATE_DEFAULT : rateIdFor(hz));
    }

    /** User's saved per-app choices. */
    static Map<String, Integer> stored(Context context) {
        Map<String, Integer> result = new LinkedHashMap<>();
        Set<String> raw = prefs(context).getStringSet(P_PINS, null);
        if (raw == null) {
            return result;
        }
        for (String item : raw) {
            int at = item.lastIndexOf('=');
            if (at <= 0) {
                continue;
            }
            try {
                int hz = Integer.parseInt(item.substring(at + 1));
                if (hz > 0) {
                    result.put(item.substring(0, at), hz);
                }
            } catch (RuntimeException ignored) {
                // Skip malformed entries.
            }
        }
        return result;
    }

    static void store(Context context, Map<String, Integer> pins) {
        Set<String> raw = new LinkedHashSet<>();
        for (Map.Entry<String, Integer> entry : pins.entrySet()) {
            if (entry.getValue() != null && entry.getValue() > 0) {
                raw.add(entry.getKey() + "=" + entry.getValue());
            }
        }
        prefs(context).edit().putStringSet(P_PINS, raw).commit();
    }

    /** True when any per-app override is recorded or live. */
    static boolean hasAny(Context context) {
        return isApplied(context) || !stored(context).isEmpty()
                || !readOverrides().isEmpty();
    }

    /** Apps the user can actually launch; system components without a launcher are skipped. */
    static List<String> launchablePackages(Context context) {
        PackageManager manager = context.getPackageManager();
        Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        Set<String> packages = new LinkedHashSet<>();
        try {
            List<ResolveInfo> resolved = manager.queryIntentActivities(intent, 0);
            for (ResolveInfo info : resolved) {
                if (info.activityInfo != null && info.activityInfo.packageName != null) {
                    packages.add(info.activityInfo.packageName);
                }
            }
        } catch (Throwable ignored) {
            // Fall through with an empty set.
        }
        packages.remove(context.getPackageName());
        return new ArrayList<>(packages);
    }

    /**
     * Uniform "pin every app to {@code hz}" -- the vendor-service equivalent of
     * a global setting. Used for every target below the panel maximum, because
     * numeric settings keys do not hold on vendor-controlled sub-pages (a file
     * manager sub-page climbs back to 120 even with peak/min = 90).
     */
    static Outcome applyAll(Context context, int hz) {
        int rateId = rateIdFor(hz);
        if (rateId == 0) {
            return new Outcome(0, 0, observed(context));
        }
        List<String> packages = launchablePackages(context);
        if (packages.isEmpty()) {
            return new Outcome(0, 0, observed(context));
        }
        packages.add(context.getPackageName());
        Set<String> accepted = new LinkedHashSet<>();
        int successes = 0;
        for (String pkg : packages) {
            if (Shell.vendorRate(pkg, rateId)) {
                accepted.add(pkg);
                successes++;
            }
        }
        if (successes > 0) {
            saveApplied(context, accepted, hz);
        }
        return new Outcome(packages.size(), successes, observed(context));
    }

    /** Clears every override this app knows about (stored pins + live map). */
    static int clearAll(Context context) {
        return restoreAll(context).total;
    }

    private static void saveApplied(Context context, Set<String> packages, int hz) {
        prefs(context).edit()
                .putStringSet(P_PACKAGES, packages)
                .putInt(P_HZ, hz)
                .commit();
    }

    /**
     * Asks the vendor service to drop every tracked package back to its own
     * scheduling. Blocking; call from a worker thread.
     *
     * <p>v1.2 no longer applies per-package overrides in the normal flow (the
     * settings keys can pin any rate below the maximum), so this exists to clean
     * up overrides left by v1.1 / v1.2-rc runs or by a manual experiment.
     */
    static Outcome restoreAll(Context context) {
        // Three sources must be unioned, or overrides survive a "clear":
        // legacy uniform apply (P_PACKAGES), the per-app screen (P_PINS), and
        // whatever the service really holds right now (readOverrides).
        Set<String> packages = new LinkedHashSet<>(applied(context));
        packages.addAll(stored(context).keySet());
        packages.addAll(readOverrides().keySet());
        int total = packages.size();
        if (total == 0) {
            // Nothing to undo: do not pay for a dumpsys round trip.
            return new Outcome(0, 0, 0f);
        }
        if (total > 0) {
            packages.add(context.getPackageName());
            Set<String> stillPinned = new LinkedHashSet<>();
            int accepted = 0;
            for (String pkg : packages) {
                if (Shell.vendorRate(pkg, RATE_DEFAULT)) {
                    accepted++;
                } else {
                    // Keep it: the vendor refused, so it may still be pinned.
                    stillPinned.add(pkg);
                }
            }
            if (stillPinned.isEmpty()) {
                prefs(context).edit().remove(P_HZ).remove(P_PACKAGES).remove(P_PINS).commit();
            } else {
                saveApplied(context, stillPinned, targetHz(context));
                prefs(context).edit().remove(P_PINS).commit();
            }
        }
        return new Outcome(total, total, observed(context));
    }

    /** Panel rate the vendor service reports right now, 0 when unreadable. */
    static float observed(Context context) {
        String out = Shell.exec("dumpsys oplusscreenmode | grep -m1 -o 'mCurrentPickRate=[0-9.]*'");
        if (out == null) {
            return 0f;
        }
        Matcher matcher = PICK_RATE.matcher(out);
        if (!matcher.find()) {
            return 0f;
        }
        try {
            return Float.parseFloat(matcher.group(1));
        } catch (RuntimeException e) {
            return 0f;
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
