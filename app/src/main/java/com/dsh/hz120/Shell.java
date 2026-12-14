package com.dsh.hz120;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import java.util.ArrayList;
import java.util.List;

import rikka.shizuku.Shizuku;

/**
 * Process-wide Shizuku shell channel.
 *
 * All components (activity, tile, shortcut activity) share one bound user
 * service, so the tile and the shortcut do not each pay for a new connection.
 *
 * Rules learned the hard way:
 * <ul>
 *   <li>Every wait has a deadline. Shizuku can accept a user-service bind and
 *       never deliver the binder (mid-upgrade, class load error); without a
 *       deadline every caller waits forever and the UI stays grey.</li>
 *   <li>Never report success when the channel is down. {@link Result#code} is
 *       -1 unless the service actually reported an exit status.</li>
 *   <li>Only drop the cached binder when it is really gone. A single
 *       {@code TransactionTooLargeException} or {@code SecurityException} must
 *       not send the whole app into "offline" for a full rebind cycle.</li>
 * </ul>
 */
public final class Shell {

    public interface Callback {
        void onReady(boolean ready);
    }

    /** Result of one shell command: merged stdout/stderr plus the exit status. */
    public static final class Result {
        public final String out;
        public final int code;

        Result(String out, int code) {
            this.out = out;
            this.code = code;
        }

        public boolean ok() {
            return code == 0;
        }

        /** True when the command never ran (channel down / timeout / no trailer). */
        public boolean unreachable() {
            return code == -1;
        }
    }

    /** How long a caller waits for the user service to come up. */
    private static final long BIND_TIMEOUT_MS = 6_000;

    private static final Object LOCK = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static final class Waiter {
        final Callback callback;
        boolean delivered;

        Waiter(Callback callback) {
            this.callback = callback;
        }
    }

    private static IUserService service;
    private static boolean binding;
    private static boolean initialized;
    private static long bindStartedAt;
    private static String packageName;
    private static final List<Waiter> WAITERS = new ArrayList<>();

    private Shell() {
    }

    public static void init(Context context) {
        synchronized (LOCK) {
            if (initialized) {
                return;
            }
            packageName = context.getPackageName();
            try {
                Shizuku.addBinderReceivedListenerSticky(Shell::onBinderReceived);
                Shizuku.addBinderDeadListener(Shell::onBinderDead);
                initialized = true;
            } catch (Throwable ignored) {
                // Shizuku not installed / too old; the next call retries.
            }
        }
    }

    private static void onBinderReceived() {
        if (hasPermission()) {
            bind();
        } else {
            flush(false);
        }
    }

    private static void onBinderDead() {
        resetChannel();
        flush(false);
    }

    public static boolean hasPermission() {
        try {
            return !Shizuku.isPreV11()
                    && Shizuku.checkSelfPermission() == android.content.pm.PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean ready() {
        synchronized (LOCK) {
            return service != null;
        }
    }

    /**
     * Calls {@code callback} once: with {@code true} as soon as the user service
     * is usable, with {@code false} if that does not happen within
     * {@link #BIND_TIMEOUT_MS}. Safe from any thread.
     */
    public static void ensure(Callback callback) {
        IUserService current;
        synchronized (LOCK) {
            current = service;
        }
        if (current != null && !alive(current)) {
            // Shizuku can hand back a binder whose process already died (stale
            // record after force-stop or an APK update). Cheap liveness probe:
            // one getUid() binder call.
            resetChannel();
        }
        Waiter waiter = new Waiter(callback);
        boolean connected;
        synchronized (LOCK) {
            connected = service != null;
            if (!connected) {
                WAITERS.add(waiter);
            }
        }
        if (connected) {
            deliver(waiter, true);
            return;
        }

        Runnable timeout = () -> timeout(waiter);
        MAIN.postDelayed(timeout, BIND_TIMEOUT_MS);

        if (!Shizuku.pingBinder()) {
            MAIN.removeCallbacks(timeout);
            resetChannel();
            flush(false);
            return;
        }
        if (hasPermission()) {
            bind();
        } else {
            MAIN.removeCallbacks(timeout);
            flush(false);
        }
    }

    private static boolean alive(IUserService candidate) {
        try {
            return candidate.getUid() > 0;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void timeout(Waiter waiter) {
        boolean stillWaiting = false;
        synchronized (LOCK) {
            if (!waiter.delivered) {
                WAITERS.remove(waiter);
                stillWaiting = true;
                if (binding && System.currentTimeMillis() - bindStartedAt >= BIND_TIMEOUT_MS) {
                    binding = false;
                    bindStartedAt = 0;
                }
            }
        }
        if (stillWaiting) {
            deliver(waiter, false);
        }
    }

    private static void bind() {
        synchronized (LOCK) {
            if (service != null) {
                return;
            }
            if (binding && System.currentTimeMillis() - bindStartedAt <= BIND_TIMEOUT_MS) {
                return;
            }
            binding = true;
            bindStartedAt = System.currentTimeMillis();
        }
        try {
            Shizuku.bindUserService(userServiceArgs(), CONNECTION);
        } catch (Throwable t) {
            synchronized (LOCK) {
                binding = false;
                bindStartedAt = 0;
            }
            flush(false);
        }
    }

    private static Shizuku.UserServiceArgs userServiceArgs() {
        // Shizuku appends this suffix to the package name, so it must not contain ':'.
        // daemon(false) on purpose: with daemon(true) Shizuku keeps a service
        // record that survives an APK update, then hands back a dead binder --
        // every toggle after an upgrade fails as "channel lost" until the record
        // expires. Latency is won by batching shell commands instead.
        return new Shizuku.UserServiceArgs(
                new ComponentName(packageName, UserService.class.getName()))
                .daemon(false)
                .processNameSuffix("shell")
                .debuggable(false)
                // Bump when the user service changes shape: Shizuku restarts the
                // process on a version mismatch, which is also the clean way out
                // of a stale/daemon record left by an earlier APK.
                .version(3);
    }

    /** Blocking; call from a worker thread. Returns null when the channel is down. */
    public static String exec(String command) {
        IUserService current = holder();
        if (current == null) {
            return null;
        }
        try {
            return stripExit(current.exec(command)).out;
        } catch (Throwable t) {
            noteFailure(t);
            return null;
        }
    }

    /**
     * Blocking; call from a worker thread. Returns the command's merged output
     * plus its exit status, taken from the trailer {@code UserService} appends.
     * A silent {@code settings put} failure is exactly what makes a toggle look
     * like it worked, so every write goes through here.
     */
    public static Result run(String command) {
        IUserService current = holder();
        if (current == null) {
            return new Result("", -1);
        }
        try {
            return stripExit(current.exec(command));
        } catch (Throwable t) {
            android.util.Log.d("Hz120Perf", "run failed: " + t + " cmd=" + command);
            noteFailure(t);
            return new Result("", -1);
        }
    }

    /** Splits the {@code @@hzexit=<code>} trailer that {@code UserService} appends. */
    private static Result stripExit(String raw) {
        if (raw == null) {
            return new Result("", -1);
        }
        int at = raw.lastIndexOf(UserService.EXIT_TAG);
        if (at < 0) {
            // Old service version, killed mid-command, or a reply that lost its
            // tail: never claim success.
            android.util.Log.d("Hz120Perf", "no trailer in reply: " + raw);
            return new Result(raw.trim(), -1);
        }
        String out = raw.substring(0, at).trim();
        String tail = raw.substring(at + UserService.EXIT_TAG.length()).trim();
        if (!tail.matches("-?\\d+")) {
            // Something that merely looks like the trailer (a command echoing
            // it) -- do not trust the value.
            return new Result(raw.trim(), -1);
        }
        int code;
        try {
            code = Integer.parseInt(tail);
        } catch (RuntimeException e) {
            code = -1;
        }
        return new Result(out, code);
    }

    public static int uid() {
        IUserService current = holder();
        if (current == null) {
            return -1;
        }
        try {
            return current.getUid();
        } catch (Throwable t) {
            noteFailure(t);
            return -1;
        }
    }

    // ------------------------------------------------------ vendor refresh rate

    /** True when the ColorOS {@code oplusscreenmode} binder is reachable from shell. */
    public static boolean vendorAvailable() {
        IUserService current = holder();
        if (current == null) {
            return false;
        }
        try {
            return current.vendorAvailable();
        } catch (Throwable t) {
            noteFailure(t);
            return false;
        }
    }

    /**
     * Asks ColorOS to pin one package to a refresh-rate profile.
     *
     * @param rateId 0 = system default, otherwise the ColorOS rate id
     *               (60 -> 1, 90 -> 2, 120 -> 3, 144 -> 4, 165 -> 7, 185 -> 8)
     * @return true when the vendor service answered "accepted"
     */
    public static boolean vendorRate(String packageName, int rateId) {
        IUserService current = holder();
        if (current == null) {
            return false;
        }
        try {
            return current.vendorRate(packageName, rateId);
        } catch (Throwable t) {
            noteFailure(t);
            return false;
        }
    }

    // ---------------------------------------------------------------- plumbing

    private static IUserService holder() {
        synchronized (LOCK) {
            return service;
        }
    }

    /**
     * A call failed. Only drop the cached binder when it is really unusable:
     * tying the cache to "Shizuku is gone" or a dead object keeps transient
     * reply-size / permission errors from triggering a full rebind.
     */
    private static void noteFailure(Throwable t) {
        boolean gone = t instanceof android.os.DeadObjectException
                || !Shizuku.pingBinder();
        if (gone) {
            resetChannel();
        }
    }

    private static void resetChannel() {
        synchronized (LOCK) {
            service = null;
            binding = false;
            bindStartedAt = 0;
        }
    }

    private static void flush(boolean ready) {
        List<Waiter> copy;
        synchronized (LOCK) {
            copy = new ArrayList<>(WAITERS);
            WAITERS.clear();
        }
        for (Waiter waiter : copy) {
            deliver(waiter, ready);
        }
    }

    private static void deliver(Waiter waiter, boolean ready) {
        synchronized (LOCK) {
            if (waiter.delivered) {
                return;
            }
            waiter.delivered = true;
        }
        try {
            waiter.callback.onReady(ready);
        } catch (Throwable ignored) {
            // One bad callback must not starve the others.
        }
    }

    private static final ServiceConnection CONNECTION = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            IUserService bound;
            try {
                bound = IUserService.Stub.asInterface(binder);
            } catch (Throwable t) {
                bound = null;
            }
            synchronized (LOCK) {
                service = bound;
                binding = false;
                bindStartedAt = 0;
            }
            flush(bound != null);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            resetChannel();
            flush(false);
        }
    };
}
