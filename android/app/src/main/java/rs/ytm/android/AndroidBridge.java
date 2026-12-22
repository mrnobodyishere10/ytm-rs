package rs.ytm.android;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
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
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.WebStorage;
import android.widget.Toast;

import androidx.documentfile.provider.DocumentFile;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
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

    static final int REQ_PICK_FILE = 4101;
    static final int REQ_PICK_FILES = 4102;
    static final int REQ_CREATE_DOC = 4103;
    static final int REQ_PICK_FOLDER = 4104;

    private static WeakReference<Activity> activityRef = new WeakReference<>(null);
    private static final ConcurrentLinkedQueue<String> EVENTS = new ConcurrentLinkedQueue<>();
    private static final Map<Integer, String> RESULTS = new HashMap<>();
    private static final AtomicInteger NEXT_ID = new AtomicInteger(1);
    private static final Map<Integer,Integer> PENDING = new HashMap<>();
    private static Context appContext;
    private static WifiManager.MulticastLock multicastLock;
    static volatile boolean videoPlaying = false;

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
        EVENTS.add(event);
    }

    /** All queued events, newline-joined, and the queue cleared. Called from Rust. */
    public static String pollEvents() {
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
    }

    public static boolean enterPip() {
        Activity a = activity();
        if (a == null || Build.VERSION.SDK_INT < 26) return false;
        boolean[] ok = {false};
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        a.runOnUiThread(() -> {
            try {
                android.app.PictureInPictureParams.Builder builder =
                        new android.app.PictureInPictureParams.Builder()
                        .setAspectRatio(new android.util.Rational(16, 9));
                if (Build.VERSION.SDK_INT >= 31) builder.setAutoEnterEnabled(false);
                ok[0] = a.enterPictureInPictureMode(builder.build());
            } catch (IllegalStateException ignored) {
            } finally {
                latch.countDown();
            }
        });
        try { latch.await(2, java.util.concurrent.TimeUnit.SECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        return ok[0];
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

    // ---- playback service ----

    /** Encoded state: title, artist, album, cover, playing(0/1), position ms, duration ms. */
    public static void setPlayback(String encoded) {
        Context ctx = context();
        if (ctx == null) return;
        String[] p = encoded.split("\u001f", -1);
        if (p.length < 7) return;
        PlaybackService.State state = new PlaybackService.State(
                p[0], p[1], p[2], p[3], "1".equals(p[4]),
                parseLong(p[5]), parseLong(p[6]));
        PlaybackService.update(ctx, state);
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

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences("aeri-android", Context.MODE_PRIVATE);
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
}
