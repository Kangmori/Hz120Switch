package com.dsh.hz120;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The ColorOS settings that decide the panel refresh rate, handled as one
 * snapshot instead of a single key.
 *
 * <p>Verified behaviour on ColorOS 16 / 17:
 * <ul>
 *   <li>{@code peak_refresh_rate=1} pins the panel to the <b>highest</b> mode;
 *       the string {@code 1} is a ColorOS special case -- {@code 120} /
 *       {@code 120.0} do nothing.</li>
 *   <li>Any rate below the maximum is expressed with plain numbers:
 *       {@code peak = N} caps, {@code min = N} floors.</li>
 *   <li>The original values are worth keeping: {@code settings delete} loses
 *       whatever the system or the user had configured.</li>
 * </ul>
 *
 * <p>Contract for every read: {@code null} means "the channel cannot be trusted
 * right now", never "the setting is unset". Callers must not write state based
 * on a {@code null} read -- that is what would silently persist a bogus backup.
 *
 * <p>Latency budget: every {@code settings} invocation costs tens of
 * milliseconds, and before v1.3.1 a single toggle fired 8-10 of them (~1 s).
 * Now it is 3-4:
 * one read to decide, one chained write, one attached read-back.
 */
final class DisplayConfig {

    static final String NS_SYSTEM = "system";
    static final String NS_SECURE = "secure";

    static final String KEY_PEAK = "peak_refresh_rate";
    static final String KEY_MIN = "min_refresh_rate";
    static final String KEY_USER = "user_refresh_rate";
    static final String KEY_OPLUS = "oplus_customize_screen_refresh_rate";

    /** The only value ColorOS honours as "highest mode". */
    static final String LOCK_VALUE = "1";

    private static final String PREFS = "hz120_state";
    private static final String P_SAVED = "backup_saved";
    private static final String P_PEAK = "original_peak_refresh_rate";
    private static final String P_MIN = "original_min_refresh_rate";
    private static final String P_USER = "original_user_refresh_rate";
    private static final String P_OPLUS = "original_oplus_customize_screen_refresh_rate";
    /** Legacy flag: v1.1/v1.2 wrote the secure OPPO counter; restore it once. */
    private static final String P_OPLUS_OWNED = "oplus_counter_owned";

    /** Serialises read-decide-write across the activity, tile and shortcut. */
    private static final AtomicBoolean IN_FLIGHT = new AtomicBoolean();

    private DisplayConfig() {
    }

    /** One read of the four keys; a {@code null} field means "not set". */
    static final class Snapshot {
        final String peak;
        final String min;
        final String user;
        final String oplus;

        Snapshot(String peak, String min, String user, String oplus) {
            this.peak = peak;
            this.min = min;
            this.user = user;
            this.oplus = oplus;
        }

        /** The settings-key route is active (pinned to the highest mode). */
        boolean isLocked() {
            return LOCK_VALUE.equals(peak);
        }
    }

    /** Result of an apply/clear: {@code ok == false} means "did not complete". */
    static final class ApplyResult {
        static final int OK = 0;
        static final int BUSY = 1;
        static final int UNREADABLE = 2;
        static final int WRITE_FAILED = 3;

        final int reason;
        final int hz;
        /** Panel rate reported by the display, 0 when unknown. */
        final float observed;
        /** State known right after the write, so the UI can render at once. */
        final Snapshot after;

        ApplyResult(int reason, int hz, float observed, Snapshot after) {
            this.reason = reason;
            this.hz = hz;
            this.observed = observed;
            this.after = after;
        }

        boolean ok() {
            return reason == OK;
        }
    }

    /** A single-key read that keeps "unset" apart from "unreachable". */
    private static final class Peak {
        final String value;
        final boolean reachable;

        Peak(String value, boolean reachable) {
            this.value = value;
            this.reachable = reachable;
        }
    }

    // ------------------------------------------------------------------ read

    /** All four keys in one round trip, for the UI. */
    private static final String READ_ALL =
            "echo P=$(settings get system " + KEY_PEAK + ")"
                    + " M=$(settings get system " + KEY_MIN + ")"
                    + " U=$(settings get system " + KEY_USER + ")"
                    + " O=$(settings get secure " + KEY_OPLUS + ")";

    /** The decision path only needs this one. */
    private static final String READ_PEAK = "echo P=$(settings get system " + KEY_PEAK + ")";

    /** Reads the whole snapshot; {@code null} when the read cannot be trusted. */
    static Snapshot read() {
        Shell.Result result = Shell.run(READ_ALL);
        if (!result.ok()) {
            return null;
        }
        String[] markers = {"P=", "M=", "U=", "O="};
        String[] values = new String[markers.length];
        for (int i = 0; i < markers.length; i++) {
            String value = valueOf(result.out, markers[i]);
            if (value == null) {
                return null;
            }
            // `settings get` prints the literal "null" for an unset key; that is
            // an unset value, not the string "null".
            values[i] = normalize(value);
        }
        return new Snapshot(values[0], values[1], values[2], values[3]);
    }

    private static Peak readPeak() {
        Shell.Result result = Shell.run(READ_PEAK);
        if (!result.ok()) {
            return new Peak(null, false);
        }
        String value = valueOf(result.out, "P=");
        if (value == null) {
            return new Peak(null, false);
        }
        return new Peak(normalize(value), true);
    }

    /**
     * Value after {@code marker} in a single-line echo. Empty string means the
     * key is unset; {@code null} means the marker itself is missing.
     */
    private static String valueOf(String out, String marker) {
        int at = out.indexOf(marker);
        if (at < 0) {
            return null;
        }
        int start = at + marker.length();
        int end = start;
        while (end < out.length() && !Character.isWhitespace(out.charAt(end))) {
            end++;
        }
        return out.substring(start, end);
    }

    /** Strips the {@code null} / empty / quoted-whitespace noise of {@code settings get}. */
    static String normalize(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim();
        while (value.length() > 1 && value.startsWith("\"") && value.endsWith("\"")) {
            value = value.substring(1, value.length() - 1).trim();
        }
        if (value.isEmpty() || "null".equalsIgnoreCase(value)) {
            return null;
        }
        return value;
    }

    private static int parseRate(String raw) {
        if (raw == null) {
            return 0;
        }
        try {
            int value = Math.round(Float.parseFloat(raw));
            return value >= 30 && value <= 240 ? value : 0;
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /**
     * Rate the app is currently pinning, 0 when off.
     * <ul>
     *   <li>settings keys pinned → the panel maximum</li>
     *   <li>numeric peak → that rate</li>
     *   <li>vendor overrides present → the recorded target</li>
     * </ul>
     */
    static int activeHz(Context context) {
        return activeHz(context, read());
    }

    /** Same, for an already-taken snapshot. */
    static int activeHz(Context context, Snapshot snapshot) {
        if (snapshot == null) {
            return 0;
        }
        if (snapshot.isLocked()) {
            return RateCatalog.max(context);
        }
        int numeric = parseRate(snapshot.peak);
        if (numeric > 0) {
            return numeric;
        }
        if (VendorRefresh.isApplied(context)) {
            return VendorRefresh.targetHz(context);
        }
        return 0;
    }

    // ----------------------------------------------------------------- apply

    /**
     * Pins the panel to the user's target rate.
     *
     * <p>Two routes, because they are not equivalent:
     * <ul>
     *   <li><b>target == device maximum</b>: {@code peak/min = 1}.</li>
     *   <li><b>target &lt; maximum</b>: {@code peak/min = N} (the maximum itself
     *       cannot be written as a number -- E20).</li>
     * </ul>
     * Both are global and take effect immediately; no per-package work needed.
     */
    static ApplyResult applyTarget(Context context, int hz) {
        long startedAt = System.nanoTime();
        if (!IN_FLIGHT.compareAndSet(false, true)) {
            return new ApplyResult(ApplyResult.BUSY, hz, 0f, null);
        }
        try {
            // Any global target wins over per-app pins, so drop whatever the
            // per-app screen left behind first. Without this a previous "pin
            // these apps" run keeps dragging the panel to its own rates and the
            // global 90 looks like it "sometimes" works.
            if (VendorRefresh.hasAny(context)) {
                VendorRefresh.restoreAll(context);
            }
            Snapshot now;
            if (RateCatalog.isMax(context, hz)) {
                now = lockInternal(context);
            } else {
                // Below the maximum the settings keys are not enough: ColorOS
                // lets vendor-controlled sub-pages (e.g. the file manager's
                // "all files" view) climb back to 120 even with peak/min = 90.
                // Pin every app through the vendor service instead.
                Snapshot current = read();
                if (current == null) {
                    return new ApplyResult(ApplyResult.UNREADABLE, hz, 0f, null);
                }
                if (current.isLocked() || parseRate(current.peak) > 0 || hasBackup(context)) {
                    if (unlockInternal(context) == null) {
                        return new ApplyResult(ApplyResult.WRITE_FAILED, hz, 0f, null);
                    }
                }
                VendorRefresh.Outcome outcome = VendorRefresh.applyAll(context, hz);
                if (outcome.accepted == 0) {
                    return new ApplyResult(ApplyResult.WRITE_FAILED, hz, outcome.observed, null);
                }
                now = read();
            }

            ApplyResult result = now == null
                    ? new ApplyResult(ApplyResult.UNREADABLE, hz, 0f, null)
                    : new ApplyResult(ApplyResult.OK, hz,
                            RateCatalog.currentPanelRate(context), now);
            if (result.ok()) {
                RateCatalog.select(context, hz);
            }
            android.util.Log.d("Hz120Perf", "applyTarget " + hz + "Hz -> reason=" + result.reason
                    + " in " + (System.nanoTime() - startedAt) / 1_000_000 + "ms");
            return result;
        } finally {
            IN_FLIGHT.set(false);
        }
    }

    /** Turns the pin off: restore the snapshot and drop vendor overrides. */
    static ApplyResult clear(Context context) {
        long startedAt = System.nanoTime();
        if (!IN_FLIGHT.compareAndSet(false, true)) {
            return new ApplyResult(ApplyResult.BUSY, 0, 0f, null);
        }
        try {
            Peak peak = readPeak();
            if (!peak.reachable) {
                android.util.Log.d("Hz120Perf", "clear -> unreadable");
                return new ApplyResult(ApplyResult.UNREADABLE, 0, 0f, null);
            }
            boolean pinned = hasBackup(context) || LOCK_VALUE.equals(peak.value)
                    || parseRate(peak.value) > 0;

            Snapshot after = null;
            if (pinned) {
                after = unlockInternal(context);
                if (after == null) {
                    android.util.Log.d("Hz120Perf", "clear -> unlock failed");
                    return new ApplyResult(ApplyResult.WRITE_FAILED, 0, 0f, null);
                }
            }
            VendorRefresh.Outcome outcome = VendorRefresh.restoreAll(context);
            android.util.Log.d("Hz120Perf", "clear -> pinned=" + pinned + " in "
                    + (System.nanoTime() - startedAt) / 1_000_000 + "ms");
            return new ApplyResult(ApplyResult.OK, 0, outcome.observed, after);
        } finally {
            IN_FLIGHT.set(false);
        }
    }

    /**
     * Pins the highest mode. Callers must hold {@link #IN_FLIGHT}.
     *
     * @return the state as read back, or {@code null} when it did not take
     */
    private static Snapshot lockInternal(Context context) {
        Peak before = readPeak();
        if (!before.reachable) {
            return null;
        }
        // Never overwrite a good backup: a second lock (from the tile, or while
        // another tool already pinned peak=1) would otherwise record "1/1/1" as
        // the user's original and make the switch impossible to turn off again.
        if (!hasBackup(context) && !LOCK_VALUE.equals(before.value)) {
            Snapshot original = read();
            if (original == null || !saveBackup(context, original)) {
                return null;
            }
        }

        // `min` is what stops secondary pages from dropping below the target.
        // `user` / `oplus` are left alone: they were inherited from other
        // ColorOS tools, their effect could never be isolated, and each write
        // costs tens of milliseconds.
        Peak after = writeThenReadPeak(
                putCommand(NS_SYSTEM, KEY_PEAK, LOCK_VALUE),
                putCommand(NS_SYSTEM, KEY_MIN, LOCK_VALUE));

        if (!after.reachable || !LOCK_VALUE.equals(after.value)) {
            applyRestore(context, savedBackup(context));
            return null;
        }
        return new Snapshot(after.value, LOCK_VALUE, null, null);
    }

    /**
     * Restores the saved snapshot. Without a backup it only deletes the keys
     * this app writes. Callers must hold {@link #IN_FLIGHT}.
     *
     * @return the state read back afterwards, or {@code null} when the restore
     *         could not be confirmed (the backup is kept for the next attempt)
     */
    private static Snapshot unlockInternal(Context context) {
        Snapshot backup = savedBackup(context);
        if (backup == null) {
            Peak after = writeThenReadPeak(
                    putCommand(NS_SYSTEM, KEY_PEAK, null),
                    putCommand(NS_SYSTEM, KEY_MIN, null),
                    putCommand(NS_SYSTEM, KEY_USER, null));
            if (!after.reachable || LOCK_VALUE.equals(after.value)) {
                return null;
            }
            return new Snapshot(after.value, null, null, null);
        }

        Peak after = writeThenReadPeak(restoreCommands(context, backup));
        if (!after.reachable || LOCK_VALUE.equals(after.value)) {
            android.util.Log.d("Hz120Perf", "unlock after restore: reachable=" + after.reachable
                    + " peak=" + after.value + " backupPeak=" + backup.peak
                    + " cmds=" + java.util.Arrays.toString(restoreCommands(context, backup)));
            // Still pinned: keep the backup so the next attempt can retry.
            return null;
        }
        clearBackup(context);
        return new Snapshot(after.value, backup.min, backup.user, backup.oplus);
    }

    private static String[] restoreCommands(Context context, Snapshot snapshot) {
        if (prefs(context).getBoolean(P_OPLUS_OWNED, false)) {
            return new String[]{
                    putCommand(NS_SECURE, KEY_OPLUS, snapshot.oplus),
                    putCommand(NS_SYSTEM, KEY_PEAK, snapshot.peak),
                    putCommand(NS_SYSTEM, KEY_MIN, snapshot.min),
                    putCommand(NS_SYSTEM, KEY_USER, snapshot.user)};
        }
        return new String[]{
                putCommand(NS_SYSTEM, KEY_PEAK, snapshot.peak),
                putCommand(NS_SYSTEM, KEY_MIN, snapshot.min),
                putCommand(NS_SYSTEM, KEY_USER, snapshot.user)};
    }

    /** Rollback / best-effort restore; returns false when the channel died. */
    private static boolean applyRestore(Context context, Snapshot snapshot) {
        if (snapshot == null) {
            return false;
        }
        return Shell.run(chain(restoreCommands(context, snapshot))).ok();
    }

    // ----------------------------------------------------------------- write

    /** One {@code settings put}/{@code delete} invocation, for chaining. */
    private static String putCommand(String namespace, String key, String value) {
        // Defensive: a backup written by an older build may hold the literal
        // string "null" instead of a null reference. Treat it as "delete".
        boolean unset = value == null || value.isEmpty() || "null".equalsIgnoreCase(value);
        return unset
                ? "settings delete " + namespace + " " + key
                : "settings put " + namespace + " " + key + " " + shellQuote(value);
    }

    private static String chain(String... commands) {
        StringBuilder sb = new StringBuilder();
        for (String command : commands) {
            if (sb.length() > 0) {
                sb.append(" && ");
            }
            sb.append(command);
        }
        return sb.toString();
    }

    /**
     * Runs the writes and reads {@code peak} back in the same shell trip.
     * One {@code settings get} instead of four keeps the verify step at ~60 ms.
     */
    private static Peak writeThenReadPeak(String... commands) {
        String command = chain(commands) + " ; " + READ_PEAK;
        Shell.Result result = Shell.run(command);
        if (!result.ok()) {
            android.util.Log.d("Hz120Perf", "writeThenReadPeak failed code=" + result.code
                    + " out=" + result.out + " cmd=" + command);
            return new Peak(null, false);
        }
        String value = valueOf(result.out, "P=");
        if (value == null) {
            return new Peak(null, false);
        }
        return new Peak(normalize(value), true);
    }

    // ---------------------------------------------------------------- backup

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static boolean hasBackup(Context context) {
        return prefs(context).getBoolean(P_SAVED, false);
    }

    /** Written synchronously: the process can be killed right after locking. */
    static boolean saveBackup(Context context, Snapshot snapshot) {
        return prefs(context).edit()
                .putBoolean(P_SAVED, true)
                .putString(P_PEAK, snapshot.peak)
                .putString(P_MIN, snapshot.min)
                .putString(P_USER, snapshot.user)
                .putString(P_OPLUS, snapshot.oplus)
                .commit();
    }

    static Snapshot savedBackup(Context context) {
        SharedPreferences store = prefs(context);
        if (!store.getBoolean(P_SAVED, false)) {
            return null;
        }
        return new Snapshot(
                normalize(store.getString(P_PEAK, null)),
                normalize(store.getString(P_MIN, null)),
                normalize(store.getString(P_USER, null)),
                normalize(store.getString(P_OPLUS, null)));
    }

    static void clearBackup(Context context) {
        prefs(context).edit()
                .remove(P_SAVED)
                .remove(P_PEAK)
                .remove(P_MIN)
                .remove(P_USER)
                .remove(P_OPLUS)
                .remove(P_OPLUS_OWNED)
                .commit();
    }

    // ----------------------------------------------------------------- utils

    /** POSIX-safe single quoting, so no shell metacharacter survives. */
    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
