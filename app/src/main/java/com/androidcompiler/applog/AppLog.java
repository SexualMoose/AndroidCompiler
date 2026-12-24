package com.androidcompiler.applog;

import android.annotation.TargetApi;
import android.app.ActivityManager;
import android.app.Application;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * AppLog 1.0: a small crash and error log that stays on the device, with an on/off switch in the app.
 * Copy-in: this file and AppLogActivity.java. No dependencies, no permissions, no network, no timers, no service.
 * Canonical copy and how to add it: docs/app-log/README.md in the FleetGuardian repo. Don't edit the copies.
 *
 *   AppLog.install(this);                       // first line of Application.onCreate
 *   AppLog.install(this, AppLog.STRICT);        // apps that handle health, speech, message, location or secret data
 *   AppLog.event("Sync", "started");            // a key state change; constant words, never user content
 *   AppLog.error("Sync", "upload failed", e);   // a handled error
 *
 * What it keeps: uncaught crashes with their stack trace, handled errors, a few state changes, and the freezes,
 * native crashes and resource kills Android recorded for earlier runs (Android 11+).
 * Where: noBackupFilesDir/applog, two files of at most 128 KB each; the older one is dropped when the newer is full.
 * Switch: AppLogActivity, or setOn(). Off means nothing is written, crashes included. No public call throws.
 */
public final class AppLog {
    public static final String VERSION = "1.0";

    /** Keep exception messages (after redaction). */
    public static final int NORMAL = 0;
    /** Keep only the messages the platform itself writes (null pointers, bounds, missing classes): never data. */
    public static final int STRICT = 1;

    static final long FILE_MAX_BYTES = 128 * 1024;
    static final int ENTRY_MAX_CHARS = 16 * 1024;
    static final int MESSAGE_MAX_CHARS = 300;
    static final int FRAMES_MAX = 40;
    static final long REPEAT_WINDOW_MS = 60_000L;

    private static final Object FILE_LOCK = new Object();
    private static volatile Context app;
    private static volatile int mode = NORMAL;

    private static final ThreadPoolExecutor WORKER = new ThreadPoolExecutor(
            1, 1, 10L, TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>(64),
            r -> {
                Thread t = new Thread(r, "app-log");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.DiscardPolicy());

    static {
        WORKER.allowCoreThreadTimeOut(true);
    }

    private AppLog() {
    }

    // ------------------------------------------------------------------ public API

    public static void install(Context context) {
        install(context, NORMAL);
    }

    /** Call once, first thing in Application.onCreate. Handlers installed later hand their crashes on to this one. */
    public static void install(Context context, int messageMode) {
        try {
            synchronized (AppLog.class) {
                mode = messageMode;
                if (app != null) return;
                Context ctx = context.getApplicationContext();
                app = ctx != null ? ctx : context;
                Thread.setDefaultUncaughtExceptionHandler(new Handler(Thread.getDefaultUncaughtExceptionHandler()));
            }
            WORKER.execute(() -> {
                try {
                    Context ctx = app;
                    if (!isOn(ctx) || !isMainProcess(ctx)) return;
                    if (Build.VERSION.SDK_INT >= 30) readExitRecords(ctx);
                    write(ctx, 'I', "app", "start " + version(ctx) + ", Android " + Build.VERSION.RELEASE + " (" + Build.VERSION.SDK_INT + "), "
                            + Build.MODEL, System.currentTimeMillis());
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable ignored) {
        }
    }

    /** A key state change. Say what happened in constant words; never log what the user typed, said, read or measured. */
    public static void event(String tag, String message) {
        post('I', tag, message, null);
    }

    public static void warn(String tag, String message, Throwable t) {
        post('W', tag, message, t);
    }

    public static void warn(String tag, String message) {
        post('W', tag, message, null);
    }

    public static void error(String tag, String message, Throwable t) {
        post('E', tag, message, t);
    }

    public static void error(String tag, String message) {
        post('E', tag, message, null);
    }

    /** For FleetReporter's Options(onHandled = AppLog::handled): keeps what the app reports itself. */
    public static void handled(String kind, String tag, String note, Throwable t) {
        post("warning".equals(kind) ? 'W' : 'E', tag == null ? "app" : tag, note == null ? "handled" : note, t);
    }

    /** The switch. A marker file, so every process of the app sees a change at once and no app update is needed. */
    public static boolean isOn(Context context) {
        try {
            return !offFile(context).exists();
        } catch (Throwable t) {
            return false;
        }
    }

    public static void setOn(Context context, boolean on) {
        try {
            File off = offFile(context);
            if (on) {
                if (off.exists() && off.delete()) write(context, 'I', "app", "log switched on, " + version(context), System.currentTimeMillis());
            } else if (!off.exists()) {
                write(context, 'I', "app", "log switched off", System.currentTimeMillis());
                new FileOutputStream(off).close();
            }
        } catch (Throwable ignored) {
        }
    }

    /** The whole log, oldest entry first; "" when empty. */
    public static String read(Context context) {
        try {
            synchronized (FILE_LOCK) {
                return readFile(olderFile(context)) + readFile(logFile(context));
            }
        } catch (Throwable t) {
            return "";
        }
    }

    public static void clear(Context context) {
        try {
            synchronized (FILE_LOCK) {
                olderFile(context).delete();
                logFile(context).delete();
            }
        } catch (Throwable ignored) {
        }
    }

    public static long sizeBytes(Context context) {
        try {
            return olderFile(context).length() + logFile(context).length();
        } catch (Throwable t) {
            return 0L;
        }
    }

    // ------------------------------------------------------------------ crash handler

    private static final class Handler implements Thread.UncaughtExceptionHandler {
        private final Thread.UncaughtExceptionHandler previous;
        private final ThreadLocal<Boolean> busy = new ThreadLocal<>();

        Handler(Thread.UncaughtExceptionHandler previous) {
            this.previous = previous;
        }

        @Override
        public void uncaughtException(Thread thread, Throwable e) {
            final boolean first = busy.get() == null;
            busy.set(Boolean.TRUE);
            try {
                if (first) {
                    try {
                        Context ctx = app;
                        if (ctx != null && isOn(ctx)) {
                            write(ctx, 'C', "crash", "thread \"" + thread.getName() + "\", " + version(ctx) + "\n" + describe(e, mode),
                                    System.currentTimeMillis());
                        }
                    } catch (Throwable ignored) {
                    }
                }
                // Never swallow the crash: the previous handler (the platform's, in the end) finishes the job.
                if (previous != null) {
                    previous.uncaughtException(thread, e);
                } else {
                    android.os.Process.killProcess(android.os.Process.myPid());
                    System.exit(10);
                }
            } finally {
                if (first) busy.remove();
            }
        }
    }

    // ------------------------------------------------------------------ writing

    private static final Map<String, long[]> RECENT = new LinkedHashMap<String, long[]>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, long[]> eldest) {
            return size() > 64;
        }
    };

    private static void post(final char level, final String tag, final String message, final Throwable t) {
        try {
            final Context ctx = app;
            if (ctx == null) return;
            final long now = System.currentTimeMillis();
            final int held = admit(level + "|" + tag + "|" + message + "|" + (t == null ? "" : t.getClass().getName()), now);
            if (held < 0) return;
            WORKER.execute(() -> {
                try {
                    if (!isOn(ctx)) return;
                    StringBuilder sb = new StringBuilder(redact(cap(String.valueOf(message), MESSAGE_MAX_CHARS)));
                    if (held > 0) sb.append(" (and ").append(held).append(" more like it)");
                    if (t != null) sb.append('\n').append(describe(t, mode));
                    write(ctx, level, tag, sb.toString(), now);
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable ignored) {
        }
    }

    /** One entry per problem per minute. Returns how many were held back since the last one, or -1 to hold this one. */
    static int admit(String key, long now) {
        synchronized (RECENT) {
            long[] seen = RECENT.get(key);
            if (seen != null && now - seen[0] >= 0 && now - seen[0] < REPEAT_WINDOW_MS) {
                seen[1]++;
                return -1;
            }
            int held = seen == null ? 0 : (int) seen[1];
            RECENT.put(key, new long[]{now, 0});
            return held;
        }
    }

    private static void write(Context ctx, char level, String tag, String text, long when) throws Exception {
        String entry = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US).format(new Date(when))
                + ' ' + level + ' ' + tag + ": " + cap(text, ENTRY_MAX_CHARS) + '\n';
        byte[] bytes = entry.getBytes(StandardCharsets.UTF_8);
        synchronized (FILE_LOCK) {
            File f = logFile(ctx);
            if (f.length() + bytes.length > FILE_MAX_BYTES) {
                File older = olderFile(ctx);
                older.delete();
                if (!f.renameTo(older)) f.delete();
            }
            try (FileOutputStream out = new FileOutputStream(f, true)) {
                out.write(bytes);
            }
        }
    }

    // ------------------------------------------------------------------ text

    /** Class, message (as the mode allows), frames and causes of a throwable. */
    static String describe(Throwable e, int messageMode) {
        StringBuilder sb = new StringBuilder();
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        for (Throwable t = e; t != null && seen.add(t) && seen.size() <= 6; t = t.getCause()) {
            if (t != e) sb.append("Caused by: ");
            sb.append(t.getClass().getName());
            String m = t.getMessage();
            if (m != null) {
                sb.append(": ").append(messageMode == NORMAL || platformMessage(t)
                        ? redact(cap(m, MESSAGE_MAX_CHARS)).replace('\n', ' ')
                        : "[message left out]");
            }
            sb.append('\n');
            StackTraceElement[] frames = t.getStackTrace();
            for (int i = 0; i < frames.length && i < FRAMES_MAX; i++) sb.append("  at ").append(frames[i]).append('\n');
            if (frames.length > FRAMES_MAX) sb.append("  ... ").append(frames.length - FRAMES_MAX).append(" more\n");
        }
        int end = sb.length();
        while (end > 0 && sb.charAt(end - 1) == '\n') end--;
        return sb.substring(0, end);
    }

    /** Exceptions whose text comes from the runtime (names of classes, methods, sizes), never from the app's data. */
    static boolean platformMessage(Throwable t) {
        return t instanceof NullPointerException || t instanceof IndexOutOfBoundsException || t instanceof ClassCastException
                || t instanceof ArithmeticException || t instanceof LinkageError || t instanceof VirtualMachineError
                || t instanceof ReflectiveOperationException;
    }

    private static final Pattern[] FIND = {
            Pattern.compile("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}"),
            Pattern.compile("(?i)\\b(bearer|basic)\\s+\\S+"),
            Pattern.compile("(?i)([\\w\\-]*(?:password|passwd|pwd|token|secret|api_?key|auth|session|cookie|code)[\\w\\-]*\"?\\s*[=:]\\s*)\"?[^\\s\",;]+\"?"),
            Pattern.compile("((?:https?|content|file)://[^\\s?#\"]*)[?#][^\\s\"]*"),
            Pattern.compile("\\b[0-9A-Fa-f]{2}(?:[:\\-][0-9A-Fa-f]{2}){5}\\b"),
            Pattern.compile("-?\\b\\d{1,3}\\.\\d{4,}\\b"),
            Pattern.compile("\\b(?=[A-Za-z0-9+/_\\-]*\\d)[A-Za-z0-9+/_\\-]{24,}={0,2}"),
            Pattern.compile("\\+?\\b\\d[\\d ()\\-]{7,}\\d\\b"),
    };
    private static final String[] PUT = {"[email]", "$1 [token]", "$1[hidden]", "$1?[hidden]", "[mac]", "[number]", "[long id]", "[number]"};

    /** A net under the rule "log constant words only": takes out what looks like an address, secret, place or number. */
    static String redact(String s) {
        try {
            for (int i = 0; i < FIND.length; i++) s = FIND[i].matcher(s).replaceAll(PUT[i]);
            return s;
        } catch (Throwable t) {
            return "[text left out]";
        }
    }

    static String cap(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "... (cut)";
    }

    // ------------------------------------------------------------------ Android's own record of earlier runs

    @TargetApi(30)
    private static void readExitRecords(Context ctx) throws Exception {
        File seenFile = new File(dir(ctx), "exits-seen");
        long seen = -1L;
        try {
            seen = Long.parseLong(readFile(seenFile).trim());
        } catch (NumberFormatException first) {
            // The first run only notes where it stands.
        }
        ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
        List<ApplicationExitInfo> all = am.getHistoricalProcessExitReasons(ctx.getPackageName(), 0, 16);
        long newest = seen;
        List<ApplicationExitInfo> fresh = new ArrayList<>();
        for (ApplicationExitInfo x : all) {
            newest = Math.max(newest, x.getTimestamp());
            if (seen >= 0 && x.getTimestamp() > seen && exitName(x.getReason()) != null) fresh.add(x);
        }
        if (newest != seen || seen < 0) {
            try (FileOutputStream out = new FileOutputStream(seenFile)) {
                out.write(String.valueOf(Math.max(newest, 0L)).getBytes(StandardCharsets.UTF_8));
            }
        }
        for (int i = fresh.size() - 1; i >= 0; i--) {
            ApplicationExitInfo x = fresh.get(i);
            StringBuilder sb = new StringBuilder("an earlier run ended: ").append(exitName(x.getReason()))
                    .append(", importance ").append(x.getImportance())
                    .append(", memory ").append(x.getPss() / 1024).append(" MB");
            if (x.getDescription() != null) sb.append(", ").append(redact(cap(x.getDescription(), MESSAGE_MAX_CHARS)));
            if (x.getReason() == ApplicationExitInfo.REASON_ANR) {
                try (InputStream in = x.getTraceInputStream()) {
                    if (in != null) sb.append(mainThread(in));
                } catch (Throwable ignored) {
                }
            }
            write(ctx, 'E', "android", sb.toString(), x.getTimestamp());
        }
    }

    /** The exits worth an entry; null for the ordinary ones (updates, the user closing it, Android making room). */
    static String exitName(int reason) {
        switch (reason) {
            case 5: return "native crash";
            case 6: return "freeze (not responding)";
            case 7: return "failed to start";
            case 9: return "stopped by Android for using too much processor time or memory";
            default: return null;
        }
    }

    /** The "main" thread's frames from Android's thread dump. */
    static String mainThread(InputStream in) throws Exception {
        BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        boolean inMain = false;
        int lines = 0;
        for (String line; (line = r.readLine()) != null && lines < FRAMES_MAX; ) {
            if (line.startsWith("\"main\"")) {
                inMain = true;
            } else if (inMain && line.isEmpty()) {
                break;
            } else if (inMain && line.trim().startsWith("at ")) {
                sb.append("\n  ").append(line.trim());
                lines++;
            }
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ small helpers

    /** Tests only: forget the installed state. */
    static void reset() {
        app = null;
        mode = NORMAL;
        synchronized (RECENT) {
            RECENT.clear();
        }
    }

    private static boolean isMainProcess(Context ctx) {
        return Build.VERSION.SDK_INT < 28 || ctx.getPackageName().equals(Application.getProcessName());
    }

    private static String version(Context ctx) {
        try {
            PackageInfo p = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return p.versionName + " (" + (Build.VERSION.SDK_INT >= 28 ? p.getLongVersionCode() : p.versionCode) + ")";
        } catch (Throwable t) {
            return "?";
        }
    }

    private static File dir(Context ctx) {
        File d = new File(ctx.getNoBackupFilesDir(), "applog");
        d.mkdirs();
        return d;
    }

    private static File logFile(Context ctx) {
        return new File(dir(ctx), "log.txt");
    }

    private static File olderFile(Context ctx) {
        return new File(dir(ctx), "log.older.txt");
    }

    private static File offFile(Context ctx) {
        return new File(dir(ctx), "off");
    }

    private static String readFile(File f) throws Exception {
        if (!f.exists()) return "";
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            return out.toString("UTF-8");
        }
    }
}
