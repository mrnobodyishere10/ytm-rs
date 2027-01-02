package rs.ytm.android;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.ProxyInfo;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityManager;
import android.webkit.CookieManager;
import android.webkit.WebStorage;
import android.widget.Toast;

import androidx.core.content.FileProvider;
import androidx.documentfile.provider.DocumentFile;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * The Java half of the Android port. Rust (src/android_bridge.rs) calls these static
 * methods over JNI; anything that happens on the Java side (media buttons, audio
 * focus, deep links, the Back button) is queued as a text event for Rust to poll.
 *
 * Blocking calls (file picker, sign-in, Turnstile) hand back a request id at once;
 * Rust then waits in {@link #awaitResult(int, int)} on its own thread while the
 * activity-result / WebView activity runs on the Java main thread.
 */
public final class AndroidBridge {
    private AndroidBridge() {}

    /** SharedPreferences file for the Android-only settings kept on this side. */
    static final String PREFS = "aeri-android";
    /** "Open when you sign in": BootReceiver reads this, off by default. */
    static final String KEY_BOOT_START = "boot_start";
    /** Intent extra BootReceiver sets, so Rust knows boot started this launch. */
    static final String EXTRA_AUTOSTART = "autostart";

    static final int REQ_PICK_FILE = 4101;
    static final int REQ_PICK_FILES = 4102;
    static final int REQ_CREATE_DOC = 4103;
    static final int REQ_PICK_FOLDER = 4104;
    static final int REQ_RECORD_AUDIO = 4203;

    private static WeakReference<Activity> activityRef = new WeakReference<>(null);
    private static final ConcurrentLinkedQueue<String> EVENTS = new ConcurrentLinkedQueue<>();
    private static final Map<Integer, String> RESULTS = new HashMap<>();
    private static final AtomicInteger NEXT_ID = new AtomicInteger(1);
    private static final Map<Integer,Integer> PENDING = new HashMap<>();
    private static Context appContext;
    private static WifiManager.MulticastLock multicastLock;
    static volatile boolean videoPlaying = false;
    /**
     * Rust has run in this process (it polls the event queue every frame).
     * A process the car started by binding the MediaBrowserService has no
     * Rust yet, so a play picked there must open the activity first; the
     * queued event is drained on its first frame. Process death resets it.
     */
    private static volatile boolean rustAlive = false;

    static boolean rustAlive() {
        return rustAlive;
    }
    private static volatile boolean bootLaunched = false;

    static void init(Activity activity) {
        activityRef = new WeakReference<>(activity);
        appContext = activity.getApplicationContext();
    }

    static Activity activity() {
        return activityRef.get();
    }

    static Context context() {
        if (appContext != null) return appContext;
        Activity a = activity();
        return a != null ? a.getApplicationContext() : null;
    }

    // ---- events (Java -> Rust) ----

    static void enqueue(String event) {
        if (event.equals("back")) android.util.Log.i("ytm-rs", "back pressed, queued for Rust");
        EVENTS.add(event);
        // Rust polls the queue once a frame, and an idle app draws no frames:
        // without this wake a Back press (or a media button, a deep link)
        // would sit queued until the next touch happened to draw one.
        try {
            nativeWake();
        } catch (UnsatisfiedLinkError ignored) {
            // The Rust library is not loaded yet (an event from before
            // MainActivity's static block): the first frame polls anyway.
        }
    }

    /** Asks Rust for a frame now, so queued events are handled at once. */
    private static native void nativeWake();

    /** All queued events, newline-joined, and the queue cleared. Called from Rust. */
    public static String pollEvents() {
        rustAlive = true;
        StringBuilder sb = new StringBuilder();
        String e;
        while ((e = EVENTS.poll()) != null) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(e);
        }
        return sb.toString();
    }

    // ---- blocking request results ----

    private static int newRequest() {
        return NEXT_ID.getAndIncrement();
    }

    static void complete(int id, String result) {
        synchronized (RESULTS) {
            RESULTS.put(id, result == null ? "" : result);
            RESULTS.notifyAll();
        }
    }

    /** Wait for a request's result; "" on timeout. Called from a Rust thread. */
    public static String awaitResult(int id, int timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        synchronized (RESULTS) {
            while (!RESULTS.containsKey(id)) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) { RESULTS.remove(id); return ""; }
                try {
                    RESULTS.wait(left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return "";
                }
            }
            return RESULTS.remove(id);
        }
    }

    // ---- small helpers Rust calls ----

    public static boolean openUrl(String url) {
        Context ctx = context();
        if (ctx == null || url == null || url.isEmpty()) return false;
        Uri uri = Uri.parse(url);
        String scheme = uri.getScheme();
        if (!("https".equals(scheme) || "http".equals(scheme)
                || "mailto".equals(scheme) || "tel".equals(scheme))) return false;
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, uri);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if ("https".equals(scheme) || "http".equals(scheme)) {
                Intent browser = new Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com"));
                browser.addCategory(Intent.CATEGORY_BROWSABLE);
                intent.setSelector(browser);
            }
            ctx.startActivity(intent);
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            return false;
        }
    }

    public static boolean shareText(String text) {
        Activity a = activity();
        if (a == null) return false;
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_TEXT, text);
        a.runOnUiThread(() -> {
            try {
                a.startActivity(Intent.createChooser(send, null));
            } catch (ActivityNotFoundException ignored) {
            }
        });
        return true;
    }

    /**
     * Share what's playing through the system share sheet. Desktop Discord
     * Rich Presence talks to Discord over a local IPC pipe, which Android
     * apps cannot do to each other, so the honest equivalent is this: the
     * listener picks Discord (or anything else) in the sheet and the song
     * goes out as "Title — Artist" with its link under it.
     */
    public static boolean shareNowPlaying(String title, String artist, String url) {
        Activity a = activity();
        if (a == null) return false;
        String t = title == null ? "" : title.trim();
        String by = artist == null ? "" : artist.trim();
        String link = url == null ? "" : url.trim();
        StringBuilder text = new StringBuilder();
        if (!t.isEmpty()) text.append(t);
        if (!by.isEmpty()) {
            if (text.length() > 0) text.append(" \u2014 ");
            text.append(by);
        }
        if (!link.isEmpty()) {
            if (text.length() > 0) text.append('\n');
            text.append(link);
        }
        if (text.length() == 0) return false;
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_TEXT, text.toString());
        if (!t.isEmpty()) send.putExtra(Intent.EXTRA_SUBJECT, t);
        a.runOnUiThread(() -> {
            try {
                a.startActivity(Intent.createChooser(send, null));
            } catch (ActivityNotFoundException ignored) {
            }
        });
        return true;
    }

    public static void toast(String message) {
        Activity a = activity();
        if (a == null) return;
        a.runOnUiThread(() -> Toast.makeText(a, message == null ? "" : message, Toast.LENGTH_LONG).show());
    }

    public static void moveToBack() {
        Activity a = activity();
        if (a != null) a.runOnUiThread(() -> a.moveTaskToBack(true));
    }

    public static void finishActivity() {
        Activity a = activity();
        if (a != null) a.runOnUiThread(a::finish);
    }

    public static void setKeepScreenOn(boolean on) {
        Activity a = activity();
        if (a == null) return;
        a.runOnUiThread(() -> {
            if (on) a.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            else a.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        });
    }

    public static void setVideoPlaying(boolean playing) {
        videoPlaying = playing;
        refreshPipParams();
    }

    /**
     * Picture-in-picture the way the best music apps do it: the window
     * follows what is on screen (16:9 for a music video, square for the
     * cover of a song), carries previous / play-pause / next right in the
     * floating window, and on Android 12+ enters by itself when the user
     * leaves while a video is playing. Actions go to PlaybackService, the
     * same path as the notification, so they work with the activity in PiP.
     */
    private static android.app.PictureInPictureParams pipParams(Activity a) {
        android.app.PictureInPictureParams.Builder builder =
                new android.app.PictureInPictureParams.Builder()
                .setAspectRatio(videoPlaying
                        ? new android.util.Rational(16, 9)
                        : new android.util.Rational(1, 1));
        PlaybackService.State state = PlaybackService.latestState();
        boolean playing = state != null && state.playing;
        java.util.List<android.app.RemoteAction> actions = new java.util.ArrayList<>();
        actions.add(pipAction(a, R.drawable.ic_widget_previous,
                R.string.widget_previous, PlaybackService.ACTION_PREV, 11));
        actions.add(pipAction(a,
                playing ? R.drawable.ic_widget_pause : R.drawable.ic_widget_play,
                playing ? R.string.widget_pause : R.string.widget_play,
                playing ? PlaybackService.ACTION_PAUSE : PlaybackService.ACTION_PLAY, 12));
        actions.add(pipAction(a, R.drawable.ic_widget_next,
                R.string.widget_next, PlaybackService.ACTION_NEXT, 13));
        builder.setActions(actions);
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setAutoEnterEnabled(videoPlaying);
            builder.setSeamlessResizeEnabled(true);
        }
        return builder.build();
    }

    private static android.app.RemoteAction pipAction(Activity a, int icon, int title,
                                                      String action, int requestCode) {
        android.content.Intent intent = new android.content.Intent(a, PlaybackService.class)
                .setAction(action);
        android.app.PendingIntent pending = android.app.PendingIntent.getService(
                a, requestCode, intent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT
                        | android.app.PendingIntent.FLAG_IMMUTABLE);
        String label = a.getString(title);
        return new android.app.RemoteAction(
                android.graphics.drawable.Icon.createWithResource(a, icon),
                label, label, pending);
    }

    private static volatile String pipSignature = "";

    /** Keep the floating window honest when play state or video changes. */
    static void refreshPipParams() {
        PlaybackService.State state = PlaybackService.latestState();
        String signature = videoPlaying + "/" + (state != null && state.playing);
        if (!signature.equals(pipSignature)) {
            pipSignature = signature;
            android.util.Log.i("ytm-rs", "pip: params video=" + videoPlaying
                    + " playing=" + (state != null && state.playing));
        }
        Activity a = activity();
        if (a == null || Build.VERSION.SDK_INT < 26) return;
        a.runOnUiThread(() -> {
            try {
                a.setPictureInPictureParams(pipParams(a));
            } catch (IllegalStateException | IllegalArgumentException ignored) {
                // Not in PiP yet on some OEM builds; entering sets fresh params.
            }
        });
    }

    public static boolean enterPip() {
        Activity a = activity();
        if (a == null || Build.VERSION.SDK_INT < 26) return false;
        boolean[] ok = {false};
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        a.runOnUiThread(() -> {
            try {
                ok[0] = a.enterPictureInPictureMode(pipParams(a));
                if (ok[0]) {
                    android.util.Log.i("ytm-rs", "pip: entered video=" + videoPlaying);
                }
            } catch (IllegalStateException ignored) {
            } finally {
                latch.countDown();
            }
        });
        try { latch.await(2, java.util.concurrent.TimeUnit.SECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        return ok[0];
    }

    // ---- open on boot ("open when you sign in") ----

    /**
     * Store the boot-start choice for BootReceiver. Committed rather than
     * applied, so a reboot straight after toggling cannot lose it.
     * Returns false when there is no context yet or the write fails.
     */
    public static boolean setBootStart(boolean on) {
        Context ctx = context();
        if (ctx == null) return false;
        return prefs(ctx).edit().putBoolean(KEY_BOOT_START, on).commit();
    }

    /** The stored boot-start choice; false until the user turns it on. */
    public static boolean bootStart() {
        Context ctx = context();
        return ctx != null && prefs(ctx).getBoolean(KEY_BOOT_START, false);
    }

    /** MainActivity saw the autostart extra: boot started this launch. */
    static void noteBootLaunch() {
        bootLaunched = true;
        enqueue("autostart:boot");
    }

    /**
     * Whether boot started this launch. Also reads the activity's intent
     * directly, so the answer is right even if Rust asks before MainActivity
     * has forwarded the extra.
     */
    public static boolean wasBootLaunched() {
        if (bootLaunched) return true;
        Activity a = activity();
        return a != null && a.getIntent() != null
                && a.getIntent().getBooleanExtra(EXTRA_AUTOSTART, false);
    }

    // ---- launcher icon choice (activity-aliases in the manifest) ----

    /** Icon names Rust may ask for, and the alias each one enables. */
    private static final String[] ICON_NAMES = {"default", "light", "accent"};
    private static final String[] ICON_ALIASES = {
            "rs.ytm.android.MainActivityDefault",
            "rs.ytm.android.MainActivityLight",
            "rs.ytm.android.MainActivityAccent",
    };

    /**
     * Show the named launcher icon ("default", "light" or "accent") by
     * enabling its activity-alias and disabling the others. The new alias is
     * enabled first so the launcher never has no entry to show, and
     * DONT_KILL_APP keeps the running app (and playback) alive through the
     * switch. Returns false for an unknown name or a refused switch.
     */
    public static boolean setAppIcon(String name) {
        Context ctx = context();
        if (ctx == null || name == null) return false;
        int chosen = -1;
        for (int i = 0; i < ICON_NAMES.length; i++) {
            if (ICON_NAMES[i].equals(name)) chosen = i;
        }
        if (chosen < 0) return false;
        try {
            PackageManager pm = ctx.getPackageManager();
            pm.setComponentEnabledSetting(
                    new ComponentName(ctx, ICON_ALIASES[chosen]),
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP);
            for (int i = 0; i < ICON_ALIASES.length; i++) {
                if (i == chosen) continue;
                pm.setComponentEnabledSetting(
                        new ComponentName(ctx, ICON_ALIASES[i]),
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        PackageManager.DONT_KILL_APP);
            }
        } catch (RuntimeException e) {
            return false;
        }
        prefs(ctx).edit().putString("app_icon", name).apply();
        return true;
    }

    /**
     * The launcher icon now showing: "default", "light" or "accent". Read
     * from PackageManager, so it stays true if the state was changed outside
     * the app; an untouched alias reports DEFAULT, which means whatever the
     * manifest says (only the default alias starts enabled).
     */
    public static String getAppIcon() {
        Context ctx = context();
        if (ctx == null) return "default";
        try {
            PackageManager pm = ctx.getPackageManager();
            for (int i = 0; i < ICON_ALIASES.length; i++) {
                int state = pm.getComponentEnabledSetting(new ComponentName(ctx, ICON_ALIASES[i]));
                boolean enabled = state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                        || (state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && i == 0);
                if (enabled) return ICON_NAMES[i];
            }
        } catch (RuntimeException ignored) {
        }
        String stored = prefs(ctx).getString("app_icon", "default");
        for (String name : ICON_NAMES) {
            if (name.equals(stored)) return name;
        }
        return "default";
    }

    public static void requestNotificationPermission() {
        Activity a = activity();
        if (a == null || Build.VERSION.SDK_INT < 33) return;
        if (a.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            a.runOnUiThread(() -> a.requestPermissions(
                    new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 4201));
        }
    }

    /** The system HTTP proxy as "host:port", or "" when there is none. */
    public static String systemProxy() {
        Context ctx = context();
        if (ctx != null && Build.VERSION.SDK_INT >= 23) {
            try {
                ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null && cm.getActiveNetwork() != null) {
                    LinkProperties lp = cm.getLinkProperties(cm.getActiveNetwork());
                    ProxyInfo proxy = lp != null ? lp.getHttpProxy() : null;
                    if (proxy != null && proxy.getHost() != null && !proxy.getHost().isEmpty()) {
                        String host = proxy.getHost();
                        if (host.contains(":") && !host.startsWith("[")) host = "[" + host + "]";
                        return host + ":" + proxy.getPort();
                    }
                }
            } catch (RuntimeException ignored) {
            }
        }
        String host = System.getProperty("http.proxyHost");
        String port = System.getProperty("http.proxyPort");
        if (host != null && !host.isEmpty()) return host + ":" + (port == null ? "8080" : port);
        return "";
    }

    /**
     * The phone's accessibility settings as "fontScale;animatorScale;touchExploration",
     * so the native UI can honor them like a native app: text zoom from the system
     * font size, animations off when the animator duration scale is 0, and knowing
     * when TalkBack-style touch exploration is on. Empty when unavailable.
     */
    /**
     * Whether the connection in use is metered — mobile data, or a hotspot the
     * user marked metered — so streaming can take the quality picked for it
     * (Settings › Sound). The system says so itself (NET_CAPABILITY_NOT_METERED);
     * no network, or no answer, counts as unmetered, the quality Wi-Fi gets.
     */
    public static boolean networkMetered() {
        Context ctx = context();
        if (ctx == null || Build.VERSION.SDK_INT < 23) return false;
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null || cm.getActiveNetwork() == null) return false;
            android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(cm.getActiveNetwork());
            return caps != null && !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    public static String accessibilityInfo() {
        Context ctx = context();
        if (ctx == null) return "";
        try {
            float fontScale = ctx.getResources().getConfiguration().fontScale;
            float animator = Settings.Global.getFloat(ctx.getContentResolver(),
                    Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
            AccessibilityManager am = (AccessibilityManager)
                    ctx.getSystemService(Context.ACCESSIBILITY_SERVICE);
            boolean touch = am != null && am.isTouchExplorationEnabled();
            return fontScale + ";" + animator + ";" + (touch ? "1" : "0");
        } catch (RuntimeException ignored) {
            return "";
        }
    }

    // ---- microphone sample for Recognize ----

    private static final AtomicBoolean MIC_BUSY = new AtomicBoolean(false);
    private static final Object MIC_LOCK = new Object();
    private static int pendingMicId = -1;
    private static int pendingMicSeconds = 0;

    /**
     * Record {@code seconds} (clamped to 1..30) from the microphone for
     * Recognize; returns a request id for {@link #awaitResult(int, int)}.
     * The result is the path of a WAV file in cacheDir/recognize: 16 kHz,
     * mono, 16-bit little-endian PCM behind a plain 44-byte RIFF header —
     * the rate the fingerprint already works at, so no resampling. The
     * caller owns the file and should delete it when done; leftovers older
     * than an hour are pruned on the next capture.
     *
     * The RECORD_AUDIO permission is asked for here, on first use. A refusal
     * (or any other failure) completes the request with an "ERROR:..." string
     * instead of a path: permission-denied, busy (a capture is already
     * running), no-activity, unsupported, record-init, record-start,
     * record-read, no-audio, cache-unavailable or capture-failed.
     */
    public static int startMicCapture(int seconds) {
        int id = newRequest();
        int secs = Math.max(1, Math.min(30, seconds));
        Activity a = activity();
        if (a == null || context() == null) {
            complete(id, "ERROR:no-activity");
            return id;
        }
        if (!MIC_BUSY.compareAndSet(false, true)) {
            complete(id, "ERROR:busy");
            return id;
        }
        if (a.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED) {
            startMicThread(id, secs);
        } else {
            synchronized (MIC_LOCK) {
                pendingMicId = id;
                pendingMicSeconds = secs;
            }
            a.runOnUiThread(() -> {
                try {
                    a.requestPermissions(
                            new String[]{android.Manifest.permission.RECORD_AUDIO},
                            REQ_RECORD_AUDIO);
                } catch (RuntimeException e) {
                    synchronized (MIC_LOCK) {
                        pendingMicId = -1;
                        pendingMicSeconds = 0;
                    }
                    MIC_BUSY.set(false);
                    complete(id, "ERROR:permission-denied");
                }
            });
        }
        return id;
    }

    /** MainActivity forwards the permission answer here. */
    static void onRequestPermissionsResult(int requestCode, int[] grantResults) {
        if (requestCode != REQ_RECORD_AUDIO) return;
        int id;
        int secs;
        synchronized (MIC_LOCK) {
            id = pendingMicId;
            secs = pendingMicSeconds;
            pendingMicId = -1;
            pendingMicSeconds = 0;
        }
        if (id < 0) return;
        if (grantResults != null && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startMicThread(id, secs);
        } else {
            MIC_BUSY.set(false);
            complete(id, "ERROR:permission-denied");
        }
    }

    private static void startMicThread(int id, int seconds) {
        new Thread(() -> captureMic(id, seconds), "aeri-mic").start();
    }

    // Permission is checked in startMicCapture and again below, right before
    // the recorder is built; lint cannot see across the thread hop.
    @SuppressLint("MissingPermission")
    private static void captureMic(int id, int seconds) {
        File out = null;
        boolean ok = false;
        AudioRecord recorder = null;
        boolean recording = false;
        try {
            Context ctx = context();
            Activity a = activity();
            if (ctx == null) {
                complete(id, "ERROR:no-activity");
                return;
            }
            if (a == null || a.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) {
                complete(id, "ERROR:permission-denied");
                return;
            }
            int rate = 16000;
            int minBuffer = AudioRecord.getMinBufferSize(rate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minBuffer <= 0) {
                complete(id, "ERROR:unsupported");
                return;
            }
            recorder = new AudioRecord(MediaRecorder.AudioSource.MIC, rate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(minBuffer, rate));
            if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
                complete(id, "ERROR:record-init");
                return;
            }
            File dir = new File(ctx.getCacheDir(), "recognize");
            if (!dir.exists() && !dir.mkdirs()) {
                complete(id, "ERROR:cache-unavailable");
                return;
            }
            pruneOldSamples(dir);
            out = new File(dir, "mic-" + System.nanoTime() + ".wav");
            long totalSamples = (long) rate * seconds;
            long written = 0;
            String error = null;
            short[] chunk = new short[1600];
            byte[] bytes = new byte[chunk.length * 2];
            try (RandomAccessFile file = new RandomAccessFile(out, "rw")) {
                file.setLength(0);
                file.write(new byte[44]);
                recorder.startRecording();
                recording = true;
                if (recorder.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                    error = "ERROR:record-start";
                } else {
                    long deadline = System.currentTimeMillis() + (seconds + 5) * 1000L;
                    while (written < totalSamples
                            && System.currentTimeMillis() < deadline) {
                        int want = (int) Math.min(chunk.length, totalSamples - written);
                        int read = recorder.read(chunk, 0, want);
                        if (read < 0) {
                            error = "ERROR:record-read";
                            break;
                        }
                        if (read == 0) continue;
                        for (int i = 0; i < read; i++) {
                            bytes[i * 2] = (byte) (chunk[i] & 0xff);
                            bytes[i * 2 + 1] = (byte) ((chunk[i] >> 8) & 0xff);
                        }
                        file.write(bytes, 0, read * 2);
                        written += read;
                    }
                }
                if (error == null && written == 0) error = "ERROR:no-audio";
                if (error == null) writeWavHeader(file, written, rate);
            }
            if (error != null) {
                complete(id, error);
                return;
            }
            ok = true;
            complete(id, out.getAbsolutePath());
        } catch (Exception e) {
            complete(id, "ERROR:capture-failed");
        } finally {
            if (recorder != null) {
                if (recording) {
                    try {
                        recorder.stop();
                    } catch (IllegalStateException ignored) {
                    }
                }
                recorder.release();
            }
            if (!ok && out != null) out.delete();
            MIC_BUSY.set(false);
        }
    }

    private static void pruneOldSamples(File dir) {
        File[] files = dir.listFiles();
        if (files == null) return;
        long cutoff = System.currentTimeMillis() - 60 * 60 * 1000L;
        for (File f : files) {
            if (f.getName().startsWith("mic-") && f.lastModified() < cutoff) f.delete();
        }
    }

    /** The plain 44-byte RIFF header for mono 16-bit PCM. */
    private static void writeWavHeader(RandomAccessFile file, long samples, int rate)
            throws IOException {
        long dataBytes = samples * 2;
        file.seek(0);
        file.writeBytes("RIFF");
        writeLeInt(file, 36 + dataBytes);
        file.writeBytes("WAVE");
        file.writeBytes("fmt ");
        writeLeInt(file, 16);
        writeLeShort(file, 1); // PCM
        writeLeShort(file, 1); // mono
        writeLeInt(file, rate);
        writeLeInt(file, rate * 2L); // byte rate
        writeLeShort(file, 2); // block align
        writeLeShort(file, 16); // bits per sample
        file.writeBytes("data");
        writeLeInt(file, dataBytes);
    }

    private static void writeLeInt(RandomAccessFile file, long value) throws IOException {
        file.write((int) (value & 0xff));
        file.write((int) ((value >> 8) & 0xff));
        file.write((int) ((value >> 16) & 0xff));
        file.write((int) ((value >> 24) & 0xff));
    }

    private static void writeLeShort(RandomAccessFile file, int value) throws IOException {
        file.write(value & 0xff);
        file.write((value >> 8) & 0xff);
    }

    // ---- playback service ----

    /** Encoded state: title, artist, album, cover, playing(0/1), position ms, duration ms. */
    public static void setPlayback(String encoded) {
        rustAlive = true;
        Context ctx = context();
        if (ctx == null) return;
        String[] p = encoded.split("\u001f", -1);
        if (p.length < 7) return;
        PlaybackService.State state = new PlaybackService.State(
                p[0], p[1], p[2], p[3], "1".equals(p[4]),
                parseLong(p[5]), parseLong(p[6]));
        PlaybackService.update(ctx, state);
        refreshPipParams();
    }

    /**
     * The Android Auto browse catalog (see BrowseCatalog for the encoding),
     * pushed by Rust at launch and whenever the song changes. Stored so the
     * car can browse before the app itself has run; a car already browsing
     * is told to reload.
     */
    public static void setBrowseCatalog(String encoded) {
        rustAlive = true;
        Context ctx = context();
        if (ctx == null) return;
        BrowseCatalog.store(ctx, encoded);
        int songs = encoded.isEmpty() ? 0 : encoded.split("\n", -1).length;
        android.util.Log.i("ytm-rs", "browse catalog stored: " + songs + " songs");
        PlaybackService.catalogChanged();
    }

    public static void stopPlayback() {
        Context ctx = context();
        if (ctx != null) PlaybackService.stop(ctx);
    }

    private static long parseLong(String s) {
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    // ---- multicast (AirPlay/Chromecast discovery) ----

    public static boolean acquireMulticast() {
        Activity a = activity();
        if (a != null && Build.VERSION.SDK_INT >= 33
                && a.checkSelfPermission(android.Manifest.permission.NEARBY_WIFI_DEVICES)
                != PackageManager.PERMISSION_GRANTED) {
            a.runOnUiThread(() -> a.requestPermissions(
                    new String[]{android.Manifest.permission.NEARBY_WIFI_DEVICES}, 4202));
        }
        Context ctx = context();
        if (ctx == null) return false;
        try {
            if (multicastLock == null) {
                WifiManager wifi = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
                if (wifi == null) return false;
                multicastLock = wifi.createMulticastLock("aeri-discovery");
                multicastLock.setReferenceCounted(false);
            }
            if (!multicastLock.isHeld()) multicastLock.acquire();
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    public static void releaseMulticast() {
        try {
            if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        } catch (RuntimeException ignored) {
        }
    }


    // ---- Hardware video decoding (MediaCodec) ----
    //
    // The music-video picture is decoded by the device's H.264 decoder where
    // it has one, instead of OpenH264 on the CPU: same Annex B samples in,
    // packed I420 frames out, each prefixed with its length, width, height
    // and presentation time so Rust keeps its own clock and colours. One
    // decoder at a time (the one video on screen); every call is from the
    // video thread, and the lock only guards against a stop racing a decode.

    private static final Object VIDEO_LOCK = new Object();
    private static MediaCodec videoCodec;
    private static ImageReader videoReader;
    private static String videoCodecName = "";

    /** The H.264 decoder this device would use: "name (hardware|software)", or "". */
    public static String videoCodecName() {
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            for (MediaCodecInfo info : list.getCodecInfos()) {
                if (info.isEncoder()) continue;
                for (String type : info.getSupportedTypes()) {
                    if (!type.equalsIgnoreCase(MediaFormat.MIMETYPE_VIDEO_AVC)) continue;
                    boolean hardware = Build.VERSION.SDK_INT >= 29 && info.isHardwareAccelerated();
                    return info.getName() + (hardware ? " (hardware)" : " (software)");
                }
            }
        } catch (RuntimeException ignored) {
        }
        return "";
    }

    /** Start decoding H.264 at width x height; csd is SPS/PPS in Annex B, or empty. */
    public static boolean videoCodecStart(int width, int height, byte[] csd) {
        synchronized (VIDEO_LOCK) {
            videoCodecStopLocked();
            try {
                MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
                if (csd != null && csd.length > 0) {
                    format.setByteBuffer("csd-0", ByteBuffer.wrap(csd));
                }
                videoReader = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, 4);
                videoCodec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                videoCodecName = videoCodec.getName();
                videoCodec.configure(format, videoReader.getSurface(), null, 0);
                videoCodec.start();
                return true;
            } catch (Exception e) {
                videoCodecStopLocked();
                return false;
            }
        }
    }

    public static void videoCodecStop() {
        synchronized (VIDEO_LOCK) {
            videoCodecStopLocked();
        }
    }

    private static void videoCodecStopLocked() {
        if (videoCodec != null) {
            try { videoCodec.stop(); } catch (RuntimeException ignored) {}
            try { videoCodec.release(); } catch (RuntimeException ignored) {}
            videoCodec = null;
        }
        if (videoReader != null) {
            videoReader.close();
            videoReader = null;
        }
    }

    /**
     * Feed one Annex B sample at ptsUs and take every frame it frees, as
     * length-prefixed records: int32 length, int32 width, int32 height,
     * int64 ptsUs, then packed I420 (Y, then U, then V at half size).
     * Null when the decoder is gone or refuses the sample.
     */
    public static byte[] videoCodecDecode(byte[] annexB, long ptsUs) {
        synchronized (VIDEO_LOCK) {
            if (videoCodec == null) return null;
            try {
                int in = videoCodec.dequeueInputBuffer(20_000);
                if (in >= 0) {
                    ByteBuffer input = videoCodec.getInputBuffer(in);
                    if (input == null || annexB.length > input.capacity()) return null;
                    input.clear();
                    input.put(annexB);
                    videoCodec.queueInputBuffer(in, 0, annexB.length, ptsUs, 0);
                }
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                for (;;) {
                    int index = videoCodec.dequeueOutputBuffer(info, 20_000);
                    if (index == MediaCodec.INFO_TRY_AGAIN_LATER) break;
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
                    if (index < 0) continue;
                    boolean render = info.size > 0;
                    videoCodec.releaseOutputBuffer(index, render);
                    if (!render) continue;
                    Image image = videoReader.acquireLatestImage();
                    if (image == null) continue;
                    try {
                        byte[] frame = packI420(image);
                        ByteBuffer header = ByteBuffer.allocate(20);
                        header.putInt(frame.length + 16);
                        header.putInt(image.getCropRect().width());
                        header.putInt(image.getCropRect().height());
                        header.putLong(info.presentationTimeUs);
                        out.write(header.array());
                        out.write(frame);
                    } finally {
                        image.close();
                    }
                }
                return out.toByteArray();
            } catch (Exception e) {
                videoCodecStopLocked();
                return null;
            }
        }
    }

    /** An Image's YUV_420_888 planes as packed I420 over its crop rectangle. */
    private static byte[] packI420(Image image) {
        Rect crop = image.getCropRect();
        int w = crop.width(), h = crop.height();
        byte[] out = new byte[w * h * 3 / 2];
        Image.Plane[] planes = image.getPlanes();
        int at = 0;
        for (int plane = 0; plane < 3; plane++) {
            int pw = plane == 0 ? w : w / 2;
            int ph = plane == 0 ? h : h / 2;
            int left = plane == 0 ? crop.left : crop.left / 2;
            int top = plane == 0 ? crop.top : crop.top / 2;
            ByteBuffer buffer = planes[plane].getBuffer();
            int rowStride = planes[plane].getRowStride();
            int pixelStride = planes[plane].getPixelStride();
            for (int row = 0; row < ph; row++) {
                int base = (top + row) * rowStride + left * pixelStride;
                if (pixelStride == 1) {
                    buffer.position(base);
                    buffer.get(out, at, pw);
                    at += pw;
                } else {
                    for (int col = 0; col < pw; col++) {
                        out[at++] = buffer.get(base + col * pixelStride);
                    }
                }
            }
        }
        return out;
    }

    // ---- Keystore vault (AES-GCM; input/output Base64) ----

    private static SecretKey vaultKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias("ytm-rs-vault")) {
            return ((KeyStore.SecretKeyEntry) ks.getEntry("ytm-rs-vault", null)).getSecretKey();
        }
        KeyGenerator gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        gen.init(new KeyGenParameterSpec.Builder("ytm-rs-vault",
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return gen.generateKey();
    }

    /** Base64(plain) -> Base64(iv || ciphertext), or "" on failure. */
    public static String keystoreEncrypt(String plainBase64) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, vaultKey());
            byte[] iv = cipher.getIV();
            byte[] ct = cipher.doFinal(Base64.decode(plainBase64, Base64.NO_WRAP));
            byte[] out = new byte[iv.length + ct.length];
            System.arraycopy(iv, 0, out, 0, iv.length);
            System.arraycopy(ct, 0, out, iv.length, ct.length);
            return Base64.encodeToString(out, Base64.NO_WRAP);
        } catch (Exception e) {
            return "";
        }
    }

    /** Base64(iv || ciphertext) -> Base64(plain), or "" on failure. */
    public static String keystoreDecrypt(String sealedBase64) {
        try {
            byte[] sealed = Base64.decode(sealedBase64, Base64.NO_WRAP);
            if (sealed.length <= 12) return "";
            byte[] iv = new byte[12];
            System.arraycopy(sealed, 0, iv, 0, 12);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, vaultKey(), new GCMParameterSpec(128, iv));
            byte[] plain = cipher.doFinal(sealed, 12, sealed.length - 12);
            return Base64.encodeToString(plain, Base64.NO_WRAP);
        } catch (Exception e) {
            return "";
        }
    }

    // ---- WebView sign-in / Turnstile ----

    /** Start the sign-in WebView; returns a request id for awaitResult. */
    public static int startLogin(String site) {
        return startWeb("login", site, "");
    }

    /** Start the Turnstile WebView for the challenge URL; returns a request id. */
    public static int startTurnstile(String url) {
        return startWeb("turnstile", "", url);
    }

    private static int startWeb(String mode, String site, String url) {
        Activity a = activity();
        int id = newRequest();
        if (a == null) {
            complete(id, "ERROR:no activity");
            return id;
        }
        a.runOnUiThread(() -> {
            Intent intent = new Intent(a, WebLoginActivity.class);
            intent.putExtra("mode", mode);
            intent.putExtra("site", site);
            intent.putExtra("url", url);
            intent.putExtra("request", id);
            a.startActivity(intent);
        });
        return id;
    }

    public static void clearWebData() {
        Activity a = activity();
        if (a == null) return;
        a.runOnUiThread(() -> {
            CookieManager.getInstance().removeAllCookies(
                    value -> CookieManager.getInstance().flush());
            WebStorage.getInstance().deleteAllData();
        });
    }

    // ---- SAF file picker / create document / folder ----

    private static String[] mimeTypes(String extensionsCsv) {
        List<String> mimes = new ArrayList<>();
        if (extensionsCsv != null) {
            for (String ext : extensionsCsv.split(",")) {
                String e = ext.trim().toLowerCase();
                if (e.isEmpty()) continue;
                String mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(e);
                if (mime == null) {
                    switch (e) {
                        case "json": mime = "application/json"; break;
                        case "jsonl": mime = "application/json"; break;
                        case "lrc": mime = "text/plain"; break;
                        case "csv": mime = "text/csv"; break;
                        case "flac": mime = "audio/flac"; break;
                        case "wma": mime = "audio/x-ms-wma"; break;
                        default: mime = "*/*"; break;
                    }
                }
                if (!mimes.contains(mime)) mimes.add(mime);
            }
        }
        if (mimes.isEmpty()) mimes.add("*/*");
        return mimes.toArray(new String[0]);
    }

    /** ACTION_OPEN_DOCUMENT; result is newline-joined cache file paths ("" = cancelled). */
    public static int pickFiles(String extensionsCsv, boolean multiple) {
        Activity a = activity();
        int id = newRequest();
        if (a == null) {
            complete(id, "");
            return id;
        }
        synchronized (PENDING) { PENDING.put(multiple ? REQ_PICK_FILES : REQ_PICK_FILE, id); }
        a.runOnUiThread(() -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            String[] mimes = mimeTypes(extensionsCsv);
            intent.setType(mimes.length == 1 ? mimes[0] : "*/*");
            if (mimes.length > 1) intent.putExtra(Intent.EXTRA_MIME_TYPES, mimes);
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple);
            try {
                a.startActivityForResult(intent, multiple ? REQ_PICK_FILES : REQ_PICK_FILE);
            } catch (ActivityNotFoundException e) {
                complete(id, "");
            }
        });
        return id;
    }

    /** ACTION_CREATE_DOCUMENT; result is the chosen Uri string ("" = cancelled). */
    public static int createDocument(String fileName, String mime) {
        Activity a = activity();
        int id = newRequest();
        if (a == null) {
            complete(id, "");
            return id;
        }
        synchronized (PENDING) { PENDING.put(REQ_CREATE_DOC, id); }
        a.runOnUiThread(() -> {
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType(mime == null || mime.isEmpty() ? "*/*" : mime);
            intent.putExtra(Intent.EXTRA_TITLE, fileName);
            try {
                a.startActivityForResult(intent, REQ_CREATE_DOC);
            } catch (ActivityNotFoundException e) {
                complete(id, "");
            }
        });
        return id;
    }

    /** ACTION_OPEN_DOCUMENT_TREE; result is the persisted tree Uri ("" = cancelled). */
    public static int pickFolder() {
        Activity a = activity();
        int id = newRequest();
        if (a == null) {
            complete(id, "");
            return id;
        }
        synchronized (PENDING) { PENDING.put(REQ_PICK_FOLDER, id); }
        a.runOnUiThread(() -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            try {
                a.startActivityForResult(intent, REQ_PICK_FOLDER);
            } catch (ActivityNotFoundException e) {
                complete(id, "");
            }
        });
        return id;
    }

    static void onActivityResult(int requestCode, int resultCode, Intent data) {
        Integer boxed;
        synchronized (PENDING) { boxed = PENDING.remove(requestCode); }
        if (boxed == null) return;
        int id = boxed;
        Activity a = activity();
        if (resultCode != Activity.RESULT_OK || data == null || a == null) {
            complete(id, "");
            return;
        }
        // Copying picked files can be slow; keep it off the main thread.
        new Thread(() -> {
            try {
                switch (requestCode) {
                    case REQ_PICK_FILE: {
                        Uri uri = data.getData();
                        complete(id, uri == null ? "" : copyToCache(a, uri));
                        break;
                    }
                    case REQ_PICK_FILES: {
                        List<String> paths = new ArrayList<>();
                        if (data.getClipData() != null) {
                            for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                                String p = copyToCache(a, data.getClipData().getItemAt(i).getUri());
                                if (!p.isEmpty()) paths.add(p);
                            }
                        } else if (data.getData() != null) {
                            String p = copyToCache(a, data.getData());
                            if (!p.isEmpty()) paths.add(p);
                        }
                        complete(id, String.join("\n", paths));
                        break;
                    }
                    case REQ_CREATE_DOC: {
                        Uri uri = data.getData();
                        complete(id, uri == null ? "" : uri.toString());
                        break;
                    }
                    case REQ_PICK_FOLDER: {
                        Uri uri = data.getData();
                        if (uri == null) {
                            complete(id, "");
                            break;
                        }
                        int flags = data.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION
                                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                        try {
                            if (flags == (Intent.FLAG_GRANT_READ_URI_PERMISSION
                                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION)) {
                                a.getContentResolver().takePersistableUriPermission(uri,
                                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                                                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                            } else if (flags == Intent.FLAG_GRANT_READ_URI_PERMISSION) {
                                a.getContentResolver().takePersistableUriPermission(uri,
                                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            } else if (flags == Intent.FLAG_GRANT_WRITE_URI_PERMISSION) {
                                a.getContentResolver().takePersistableUriPermission(uri,
                                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                            }
                            prefs(a).edit().putString("downloads_tree", uri.toString()).apply();
                        } catch (SecurityException ignored) {
                        }
                        complete(id, uri.toString());
                        break;
                    }
                    default:
                        complete(id, "");
                }
            } catch (Exception e) {
                complete(id, "");
            }
        }, "aeri-saf").start();
    }

    static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String displayName(ContentResolver resolver, Uri uri) {
        try (Cursor c = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String name = c.getString(0);
                if (name != null && !name.isEmpty()) return new File(name).getName();
            }
        } catch (RuntimeException ignored) {
        }
        String seg = uri.getLastPathSegment();
        return seg == null ? "picked-file" : new File(seg).getName();
    }

    private static String copyToCache(Context ctx, Uri uri) {
        try {
            File dir = new File(ctx.getCacheDir(), "picked");
            if (!dir.exists() && !dir.mkdirs()) return "";
            File out = new File(dir, System.nanoTime() + "-" + displayName(ctx.getContentResolver(), uri));
            try (InputStream in = ctx.getContentResolver().openInputStream(uri);
                 OutputStream os = new FileOutputStream(out)) {
                if (in == null) return "";
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) != -1) os.write(buf, 0, n);
            }
            return out.getAbsolutePath();
        } catch (Exception e) {
            return "";
        }
    }

    /** Copy a local file into a document Uri chosen with createDocument. */
    public static boolean copyToUri(String uriString, String path) {
        Context ctx = context();
        if (ctx == null) return false;
        try (InputStream in = new FileInputStream(path);
             OutputStream out = ctx.getContentResolver().openOutputStream(Uri.parse(uriString), "wt")) {
            if (out == null) return false;
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ---- downloads visibility: MediaStore + chosen SAF tree ----

    /**
     * Publish a downloaded file to MediaStore Music/Aeri so other apps see it and it
     * survives uninstall. Returns the MediaStore Uri or "".
     */
    public static String publishToMediaStore(String path, String displayName, String mime) {
        Context ctx = context();
        if (ctx == null || Build.VERSION.SDK_INT < 29) return "";
        Uri inserted = null;
        try {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Audio.Media.DISPLAY_NAME, displayName);
            values.put(MediaStore.Audio.Media.MIME_TYPE, mime);
            values.put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/Aeri");
            values.put(MediaStore.Audio.Media.IS_PENDING, 1);
            ContentResolver resolver = ctx.getContentResolver();
            // Saving the same song again replaces its published copy instead of
            // leaving a second one beside it in Music/Aeri.
            deleteMediaStoreCopies(ctx, displayName);
            Uri uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values);
            inserted = uri;
            if (uri == null) return "";
            try (InputStream in = new FileInputStream(path);
                 OutputStream out = resolver.openOutputStream(uri)) {
                if (out == null) return "";
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            }
            values.clear();
            values.put(MediaStore.Audio.Media.IS_PENDING, 0);
            resolver.update(uri, values, null, null);
            return uri.toString();
        } catch (Exception e) {
            if (inserted != null) {
                try { ctx.getContentResolver().delete(inserted, null, null); }
                catch (Exception ignored) {}
            }
            return "";
        }
    }

    /**
     * Delete this app's MediaStore copies of one download from Music/Aeri.
     * Returns how many rows went; rows other apps own are never touched,
     * because the query only matches the folder this app publishes into and
     * Android only lets an app delete media it created without asking.
     */
    private static int deleteMediaStoreCopies(Context ctx, String displayName) {
        if (Build.VERSION.SDK_INT < 29) return 0;
        ContentResolver resolver = ctx.getContentResolver();
        int deleted = 0;
        try (Cursor cursor = resolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                new String[]{MediaStore.Audio.Media._ID},
                MediaStore.Audio.Media.DISPLAY_NAME + "=? AND "
                        + MediaStore.Audio.Media.RELATIVE_PATH + "=?",
                new String[]{displayName, Environment.DIRECTORY_MUSIC + "/Aeri/"},
                null)) {
            if (cursor == null) return 0;
            while (cursor.moveToNext()) {
                Uri row = android.content.ContentUris.withAppendedId(
                        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cursor.getLong(0));
                try {
                    deleted += resolver.delete(row, null, null);
                } catch (Exception ignored) {
                    // A row we cannot delete (not ours) stays; the rest still go.
                }
            }
        } catch (Exception e) {
            return deleted;
        }
        return deleted;
    }

    /**
     * Take a deleted download's published copies with it: the MediaStore copy
     * in Music/Aeri and the mirror in the user-chosen folder. True when no
     * copy remains (deleted now, or there never was one).
     */
    public static boolean deletePublishedDownload(String displayName) {
        Context ctx = context();
        if (ctx == null) return false;
        deleteMediaStoreCopies(ctx, displayName);
        String tree = prefs(ctx).getString("downloads_tree", "");
        if (tree != null && !tree.isEmpty()) {
            try {
                DocumentFile dir = DocumentFile.fromTreeUri(ctx, Uri.parse(tree));
                if (dir != null && dir.canWrite()) {
                    DocumentFile existing = dir.findFile(displayName);
                    if (existing != null) existing.delete();
                }
            } catch (Exception ignored) {
                // The chosen folder may be gone; the MediaStore copy still went.
            }
        }
        return true;
    }

    /** Mirror a downloaded file into the user-chosen SAF folder, if one was picked. */
    public static boolean mirrorToChosenFolder(String path, String displayName, String mime) {
        Context ctx = context();
        if (ctx == null) return false;
        String tree = prefs(ctx).getString("downloads_tree", "");
        if (tree == null || tree.isEmpty()) return false;
        try {
            DocumentFile dir = DocumentFile.fromTreeUri(ctx, Uri.parse(tree));
            if (dir == null || !dir.canWrite()) return false;
            DocumentFile existing = dir.findFile(displayName);
            if (existing != null) existing.delete();
            DocumentFile file = dir.createFile(mime, displayName);
            if (file == null) return false;
            try (InputStream in = new FileInputStream(path);
                 OutputStream out = ctx.getContentResolver().openOutputStream(file.getUri())) {
                if (out == null) return false;
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static String chosenFolder() {
        Context ctx = context();
        if (ctx == null) return "";
        String tree = prefs(ctx).getString("downloads_tree", "");
        return tree == null ? "" : tree;
    }

    /** Open the Music/Aeri folder (or the chosen SAF folder) in a file manager. */
    public static boolean openDownloadsFolder() {
        Activity a = activity();
        if (a == null) return false;
        String tree = chosenFolder();
        Uri uri;
        if (!tree.isEmpty()) {
            uri = DocumentsContract.buildDocumentUriUsingTree(Uri.parse(tree),
                    DocumentsContract.getTreeDocumentId(Uri.parse(tree)));
        } else {
            uri = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents",
                    "primary:" + Environment.DIRECTORY_MUSIC + "/Aeri");
        }
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            a.startActivity(intent);
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            toast("Downloads are in Music/Aeri");
            return false;
        }
    }

    /** External-files Music dir: a real path, visible in file managers, no permission. */
    public static String externalMusicDir() {
        Context ctx = context();
        if (ctx == null) return "";
        File dir = ctx.getExternalFilesDir(Environment.DIRECTORY_MUSIC);
        return dir == null ? "" : dir.getAbsolutePath();
    }

    public static String cacheDir() {
        Context ctx = context();
        return ctx == null ? "" : ctx.getCacheDir().getAbsolutePath();
    }

    /** This build's versionCode: the CI run number, matching the android-<n> release tags. */
    public static int appVersionCode() {
        Context ctx = context();
        if (ctx == null) return 0;
        try {
            android.content.pm.PackageInfo info =
                    ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return android.os.Build.VERSION.SDK_INT >= 28
                    ? (int) info.getLongVersionCode()
                    : info.versionCode;
        } catch (PackageManager.NameNotFoundException e) {
            return 0;
        }
    }

    /**
     * Hands a downloaded update APK to the system installer. The first time,
     * Android asks the listener to allow installs from this app; that settings
     * page is opened instead and the install starts on the next tap.
     */
    public static boolean installApk(String path) {
        Context ctx = context();
        if (ctx == null) return false;
        if (!ctx.getPackageManager().canRequestPackageInstalls()) {
            Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + ctx.getPackageName()));
            settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                ctx.startActivity(settings);
                toast("Allow installs from Aeri, then tap Install again");
                return true;
            } catch (ActivityNotFoundException | SecurityException e) {
                return false;
            }
        }
        File apk = new File(path);
        if (!apk.isFile()) return false;
        Uri uri = FileProvider.getUriForFile(ctx, ctx.getPackageName() + ".files", apk);
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(uri, "application/vnd.android.package-archive");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            ctx.startActivity(intent);
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            return false;
        }
    }
}
