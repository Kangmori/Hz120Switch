package com.dsh.hz120;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * Runs in a process started by Shizuku, with the same UID as the Shizuku
 * server (uid 2000 / shell when Shizuku was started over ADB, uid 0 when it
 * was started with root).
 *
 * Shizuku instantiates this class and uses it as the service binder directly,
 * so it must itself be an IBinder -- hence extending the AIDL Stub instead of
 * android.app.Service.
 *
 * <p>One command must never pin a Binder thread forever: stdout is drained on a
 * helper thread while the caller enforces a hard deadline, and the reply is
 * capped so a runaway {@code dumpsys} cannot blow the 1 MB transaction limit.
 */
public class UserService extends IUserService.Stub {

    private static final long TIMEOUT_MS = 12_000;
    private static final int MAX_OUTPUT_CHARS = 256 * 1024;

    /**
     * Exit status travelling with the output. {@link Shell} parses and strips
     * it; embedding it on the service side (instead of echoing {@code $?} in
     * the command) keeps the status independent of whether the reader thread
     * saw the last line of stdout in time.
     */
    static final String EXIT_TAG = "@@hzexit=";

    /** Same value as coreutils' timeout(1). */
    private static final int EXIT_TIMEOUT = 124;
    private static final int EXIT_ERROR = -1;

    @Override
    public String exec(String command) {
        return run(command);
    }

    @Override
    public int getUid() {
        return android.os.Process.myUid();
    }

    @Override
    public boolean vendorRate(String packageName, int rateId) {
        return VendorBridge.request(packageName, rateId);
    }

    @Override
    public boolean vendorAvailable() {
        return VendorBridge.available();
    }

    private static String run(String command) {
        final StringBuilder out = new StringBuilder();
        java.lang.Process process = null;
        Thread reader = null;
        int code = EXIT_ERROR;
        try {
            ProcessBuilder builder = new ProcessBuilder("/system/bin/sh", "-c", command);
            builder.redirectErrorStream(true);
            process = builder.start();

            final java.lang.Process target = process;
            reader = new Thread(() -> drain(target, out), "hz120-reader");
            reader.setDaemon(true);
            reader.start();

            if (!process.waitFor(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                synchronized (out) {
                    out.append("\n[timeout]\n");
                }
                code = EXIT_TIMEOUT;
            } else {
                code = process.exitValue();
            }
            // EOF follows process exit, so this returns almost immediately.
            reader.join(3_000);
        } catch (Throwable t) {
            synchronized (out) {
                out.append("[exec error] ").append(t).append('\n');
            }
            code = EXIT_ERROR;
            if (process != null) {
                process.destroyForcibly();
            }
            if (reader != null) {
                reader.interrupt();
            }
        }

        String text;
        synchronized (out) {
            text = out.toString();
        }
        if (text.length() > MAX_OUTPUT_CHARS) {
            text = text.substring(0, MAX_OUTPUT_CHARS) + "\n[truncated]\n";
        }
        return text + "\n" + EXIT_TAG + code + "\n";
    }

    private static void drain(java.lang.Process process, StringBuilder sink) {
        boolean truncated = false;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            char[] chunk = new char[4096];
            int read;
            while ((read = reader.read(chunk)) >= 0) {
                synchronized (sink) {
                    if (sink.length() >= MAX_OUTPUT_CHARS) {
                        truncated = true;
                        continue;
                    }
                    sink.append(chunk, 0, read);
                }
            }
        } catch (Throwable ignored) {
            // Process died or was killed; the caller sees the exit status.
            return;
        }
        if (truncated) {
            synchronized (sink) {
                sink.append("\n[truncated]\n");
            }
        }
    }
}
