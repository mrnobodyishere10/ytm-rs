package rs.ytm.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaDescription;
import android.media.MediaMetadata;
import android.media.browse.MediaBrowser;
import android.service.media.MediaBrowserService;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.KeyEvent;

import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

/**
 * Foreground service that keeps playback alive with the screen off and owns the
 * MediaSession, the media notification, audio focus and the wake lock. It is
 * also the MediaBrowserService Android Auto binds to: the car gets the same
 * session (transport, metadata) plus a browse tree of recently played, liked
 * and downloaded songs ({@link BrowseCatalog}), and picking one queues an
 * "auto:play:..." event for Rust, which starts that section's queue at the
 * song through the ordinary playback path.
 *
 * The Rust player stays the source of truth: it pushes state through
 * {@link AndroidBridge#setPlayback(String)} and receives commands back as queued
 * events ("media:play", "media:seek:12345", "focus:duck", ...).
 */
public class PlaybackService extends MediaBrowserService {
    static final String ACTION_UPDATE = "rs.ytm.android.UPDATE";
    static final String ACTION_PLAY = "rs.ytm.android.PLAY";
    static final String ACTION_PAUSE = "rs.ytm.android.PAUSE";
    static final String ACTION_NEXT = "rs.ytm.android.NEXT";
    static final String ACTION_PREV = "rs.ytm.android.PREV";
    static final String ACTION_STOP = "rs.ytm.android.STOP";
    private static final String CHANNEL = "playback";
    private static final int NOTIFICATION_ID = 1001;

    static final class State {
        final String title, artist, album, cover;
        final boolean playing;
        final long positionMs, durationMs;

        State(String title, String artist, String album, String cover,
              boolean playing, long positionMs, long durationMs) {
            this.title = title;
            this.artist = artist;
            this.album = album;
            this.cover = cover;
            this.playing = playing;
            this.positionMs = positionMs;
            this.durationMs = durationMs;
        }

        State withPlaying(boolean nowPlaying) {
            return new State(title, artist, album, cover, nowPlaying, positionMs, durationMs);
        }
    }

    private static volatile State latest;
    private static volatile boolean running = false;
    private static volatile PlaybackService instance;
    private int boundClients = 0;

    /** Rust pushed a fresh browse catalog: tell any browsing car to reload. */
    static void catalogChanged() {
        PlaybackService service = instance;
        if (service != null) {
            service.notifyChildrenChanged("root");
            for (String section : BrowseCatalog.SECTIONS) {
                service.notifyChildrenChanged("section:" + section);
            }
        }
    }

    static boolean isRunning() { return running; }
    static State latestState() { return latest; }

    private MediaSession session;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private PowerManager.WakeLock wakeLock;
    private BroadcastReceiver noisyReceiver;
    private Bitmap coverBitmap;
    private String coverSource = "";
    private boolean focusHeld = false;

    static void update(Context ctx, State state) {
        latest = state;
        Intent intent = new Intent(ctx, PlaybackService.class).setAction(ACTION_UPDATE);
        try {
            if (state.playing && Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(intent);
            else ctx.startService(intent);
        } catch (IllegalStateException | SecurityException e) {
            // Background start refused (should not happen while the app is in use):
            // the next state push from the foreground will retry.
        }
    }

    static void stop(Context ctx) {
        latest = null;
        try {
            ctx.stopService(new Intent(ctx, PlaybackService.class));
        } catch (IllegalStateException | SecurityException ignored) {
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        boundClients++;
        return super.onBind(intent);
    }

    @Override
    public boolean onUnbind(Intent intent) {
        boundClients = Math.max(0, boundClients - 1);
        return true;
    }

    // ---- Android Auto browse tree ----

    @Override
    public BrowserRoot onGetRoot(String clientPackageName, int clientUid, Bundle rootHints) {
        Bundle extras = new Bundle();
        // Content-style hints (MediaConstants keys, spelled out so no
        // androidx.media dependency is needed for two integers): sections
        // and songs both read best as lists in the car.
        extras.putInt("android.media.browse.CONTENT_STYLE_BROWSABLE_HINT", 1);
        extras.putInt("android.media.browse.CONTENT_STYLE_PLAYABLE_HINT", 1);
        return new BrowserRoot("root", extras);
    }

    @Override
    public void onLoadChildren(String parentId, Result<List<MediaBrowser.MediaItem>> result) {
        List<BrowseCatalog.Song> songs = BrowseCatalog.load(this);
        List<MediaBrowser.MediaItem> items = new ArrayList<>();
        if ("root".equals(parentId)) {
            for (String section : BrowseCatalog.SECTIONS) {
                int count = BrowseCatalog.inSection(songs, section).size();
                MediaDescription description = new MediaDescription.Builder()
                        .setMediaId("section:" + section)
                        .setTitle(getString(sectionTitle(section)))
                        .setSubtitle(count > 0
                                ? getString(R.string.auto_song_count, count)
                                : getString(R.string.auto_section_empty))
                        .build();
                items.add(new MediaBrowser.MediaItem(description,
                        MediaBrowser.MediaItem.FLAG_BROWSABLE));
            }
        } else if (parentId != null && parentId.startsWith("section:")) {
            String section = parentId.substring("section:".length());
            for (BrowseCatalog.Song song : BrowseCatalog.inSection(songs, section)) {
                items.add(playableItem(song));
            }
        }
        result.sendResult(items);
    }

    @Override
    public void onSearch(String query, Bundle extras,
                         Result<List<MediaBrowser.MediaItem>> result) {
        List<MediaBrowser.MediaItem> items = new ArrayList<>();
        for (BrowseCatalog.Song song
                : BrowseCatalog.search(BrowseCatalog.load(this), query)) {
            items.add(playableItem(song));
        }
        result.sendResult(items);
    }

    private MediaBrowser.MediaItem playableItem(BrowseCatalog.Song song) {
        Bundle itemExtras = new Bundle();
        if (song.durationMs > 0) {
            itemExtras.putLong(MediaMetadata.METADATA_KEY_DURATION, song.durationMs);
        }
        MediaDescription.Builder description = new MediaDescription.Builder()
                .setMediaId(song.mediaId())
                .setTitle(song.title)
                .setSubtitle(song.artist)
                .setDescription(song.album)
                .setExtras(itemExtras);
        if (song.art != null && (song.art.startsWith("https://")
                || song.art.startsWith("http://"))) {
            description.setIconUri(Uri.parse(song.art));
        }
        return new MediaBrowser.MediaItem(description.build(),
                MediaBrowser.MediaItem.FLAG_PLAYABLE);
    }

    private int sectionTitle(String section) {
        switch (section) {
            case "liked": return R.string.auto_liked;
            case "downloads": return R.string.auto_downloads;
            default: return R.string.auto_recent;
        }
    }

    /**
     * A song picked in the car. The event is queued for Rust first; if the
     * app process was started by the car binding alone, Rust is not running
     * yet (the player lives in the activity's native library), so the
     * activity is opened too and its first frame drains the queued event
     * and starts the song. When the app is already alive this is headless:
     * no activity is started and playback just begins.
     */
    private void playFromCar(String event) {
        AndroidBridge.enqueue(event);
        if (!AndroidBridge.rustAlive()) {
            try {
                Intent open = new Intent(this, MainActivity.class)
                        .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                startActivity(open);
            } catch (RuntimeException e) {
                // Background activity start refused: the event stays queued
                // and plays when the listener next opens Aeri.
                android.util.Log.w("ytm-rs", "auto: could not open the app", e);
            }
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        running = true;
        instance = this;
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "aeri:playback");
            wakeLock.setReferenceCounted(false);
        }
        createChannel();
        session = new MediaSession(this, "Aeri");
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { command("media:play", true); }
            @Override public void onPause() { command("media:pause", false); }
            @Override public void onStop() { AndroidBridge.enqueue("media:stop"); shutdown(); }
            @Override public void onSkipToNext() { command("media:next", latest != null && latest.playing); }
            @Override public void onSkipToPrevious() { command("media:prev", latest != null && latest.playing); }
            @Override public void onSeekTo(long pos) { AndroidBridge.enqueue("media:seek:" + pos); }
            @Override public void onPlayFromMediaId(String mediaId, Bundle extras) {
                if (mediaId != null && !mediaId.isEmpty()) {
                    playFromCar("auto:play:" + mediaId);
                }
            }
            @Override public void onPlayFromSearch(String query, Bundle extras) {
                playFromCar("auto:search:" + (query == null ? "" : query));
            }
            @Override public void onFastForward() { seekBy(15000); }
            @Override public void onRewind() { seekBy(-15000); }
            @Override public boolean onMediaButtonEvent(Intent mediaButtonIntent) {
                // Wired/Bluetooth headset buttons. The system usually maps
                // these onto the transport callbacks above, but some headsets
                // deliver raw key events only; taking them here (ACTION_DOWN
                // once) keeps a single press from toggling twice.
                KeyEvent event = mediaButtonIntent != null
                        ? mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT) : null;
                if (event == null || event.getAction() != KeyEvent.ACTION_DOWN) {
                    return super.onMediaButtonEvent(mediaButtonIntent);
                }
                State state = latest;
                boolean playing = state != null && state.playing;
                switch (event.getKeyCode()) {
                    case KeyEvent.KEYCODE_HEADSETHOOK:
                    case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                        command(playing ? "media:pause" : "media:play", !playing);
                        return true;
                    case KeyEvent.KEYCODE_MEDIA_PLAY:
                        command("media:play", true);
                        return true;
                    case KeyEvent.KEYCODE_MEDIA_PAUSE:
                        command("media:pause", false);
                        return true;
                    case KeyEvent.KEYCODE_MEDIA_NEXT:
                        command("media:next", playing);
                        return true;
                    case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                        command("media:prev", playing);
                        return true;
                    case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                        seekBy(15000);
                        return true;
                    case KeyEvent.KEYCODE_MEDIA_REWIND:
                        seekBy(-15000);
                        return true;
                    case KeyEvent.KEYCODE_MEDIA_STOP:
                        AndroidBridge.enqueue("media:stop");
                        shutdown();
                        return true;
                    default:
                        return super.onMediaButtonEvent(mediaButtonIntent);
                }
            }
        });
        session.setActive(true);
        // The car (and the system media controls) open the app from here.
        Intent openApp = new Intent(this, MainActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        session.setSessionActivity(PendingIntent.getActivity(this, 6, openApp,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        setSessionToken(session.getSessionToken());
        // Before Rust pushes anything (the car bound a fresh process), the
        // session still answers: last session's song from the widget state,
        // paused, with the transport actions a car offers.
        if (latest == null) {
            android.content.SharedPreferences prefs =
                    getSharedPreferences(PlaybackWidget.PREFS, Context.MODE_PRIVATE);
            String title = prefs.getString("title", "");
            if (title != null && !title.isEmpty()) {
                session.setMetadata(new MediaMetadata.Builder()
                        .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                        .putString(MediaMetadata.METADATA_KEY_ARTIST,
                                prefs.getString("artist", ""))
                        .build());
            }
            session.setPlaybackState(new PlaybackState.Builder()
                    .setActions(transportActions())
                    .setState(PlaybackState.STATE_PAUSED, 0, 0.0f,
                            SystemClock.elapsedRealtime())
                    .build());
        }
        noisyReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                    AndroidBridge.enqueue("media:noisy");
                }
            }
        };
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(noisyReceiver, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(noisyReceiver, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY));
        }
        AndroidBridge.enqueue("service:started");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        // Satisfy startForegroundService promptly even if state was cleared or
        // applying it fails; applyState/shutdown demotes or stops right after.
        try {
            State known = latest;
            Notification placeholder = buildNotification(known != null ? known
                    : new State("Aeri", "", "", "", false, 0, 0));
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, placeholder,
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIFICATION_ID, placeholder);
            }
        } catch (Exception ignored) {
        }
        if (action != null) {
            switch (action) {
                case ACTION_PLAY: command("media:play", true); return START_STICKY;
                case ACTION_PAUSE: command("media:pause", false); return START_STICKY;
                case ACTION_NEXT: command("media:next", latest != null && latest.playing); return START_STICKY;
                case ACTION_PREV: command("media:prev", latest != null && latest.playing); return START_STICKY;
                case ACTION_STOP:
                    AndroidBridge.enqueue("media:stop");
                    shutdown();
                    return START_NOT_STICKY;
                default:
                    break;
            }
        }
        State state = latest;
        if (state == null) {
            shutdown();
            return START_NOT_STICKY;
        }
        applyState(state);
        return START_STICKY;
    }

    /**
     * A transport command from the notification/session. The Rust UI may not
     * run a frame while backgrounded, so reflect play/pause here at once:
     * playing must (re)enter the foreground state promptly, both for the
     * startForegroundService contract and to keep the process alive. Rust
     * remains the source of truth and overwrites this on its next push.
     */
    private void command(String event, boolean nowPlaying) {
        AndroidBridge.enqueue(event);
        State state = latest;
        if (state != null) {
            latest = state.withPlaying(nowPlaying);
            applyState(latest);
        }
    }

    private void seekBy(long deltaMs) {
        State state = latest;
        if (state == null) return;
        long target = Math.max(0, Math.min(state.durationMs, state.positionMs + deltaMs));
        AndroidBridge.enqueue("media:seek:" + target);
    }

    private void applyState(State state) {
        if (session != null && !session.isActive()) session.setActive(true);
        PlaybackWidget.persistAndRefresh(this, state);
        if (state.playing) {
            requestFocus();
            if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire();
        } else {
            abandonFocus();
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        }
        loadCover(state.cover);
        updateSession(state);
        Notification notification = buildNotification(state);
        if (state.playing) {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification,
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } else {
            // Paused: leave the foreground state but keep the notification so the
            // user can resume from the shade / lock screen.
            stopForeground(STOP_FOREGROUND_DETACH);
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && (Build.VERSION.SDK_INT < 33
                    || checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED)) {
                nm.notify(NOTIFICATION_ID, notification);
            }
        }
    }

    private void updateSession(State state) {
        MediaMetadata.Builder meta = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, state.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, state.artist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, state.album)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, state.durationMs);
        if (coverBitmap != null) {
            meta.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, coverBitmap);
            meta.putBitmap(MediaMetadata.METADATA_KEY_ART, coverBitmap);
        }
        session.setMetadata(meta.build());
        long actions = transportActions();
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(actions)
                .setState(state.playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                        state.positionMs, state.playing ? 1.0f : 0.0f, SystemClock.elapsedRealtime())
                .build());
    }

    private static long transportActions() {
        return PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_SKIP_TO_NEXT
                | PlaybackState.ACTION_SKIP_TO_PREVIOUS | PlaybackState.ACTION_SEEK_TO
                | PlaybackState.ACTION_FAST_FORWARD | PlaybackState.ACTION_REWIND
                | PlaybackState.ACTION_STOP
                | PlaybackState.ACTION_PLAY_FROM_MEDIA_ID
                | PlaybackState.ACTION_PLAY_FROM_SEARCH;
    }

    private Notification buildNotification(State state) {
        Intent open = new Intent(this, MainActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent content = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        builder.setSmallIcon(R.drawable.ic_stat_music)
                .setContentTitle(state.title.isEmpty() ? "Aeri" : state.title)
                .setContentText(state.artist)
                .setSubText(state.album)
                .setContentIntent(content)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOnlyAlertOnce(true)
                .setOngoing(state.playing)
                .setDeleteIntent(actionIntent(ACTION_STOP, 5));
        if (coverBitmap != null) builder.setLargeIcon(coverBitmap);
        builder.addAction(action(android.R.drawable.ic_media_previous, "Previous", ACTION_PREV, 1));
        if (state.playing) {
            builder.addAction(action(android.R.drawable.ic_media_pause, "Pause", ACTION_PAUSE, 2));
        } else {
            builder.addAction(action(android.R.drawable.ic_media_play, "Play", ACTION_PLAY, 2));
        }
        builder.addAction(action(android.R.drawable.ic_media_next, "Next", ACTION_NEXT, 3));
        builder.setStyle(new Notification.MediaStyle()
                .setMediaSession(session.getSessionToken())
                .setShowActionsInCompactView(0, 1, 2));
        return builder.build();
    }

    private Notification.Action action(int icon, String title, String action, int code) {
        return new Notification.Action.Builder(icon, title, actionIntent(action, code)).build();
    }

    private PendingIntent actionIntent(String action, int code) {
        Intent intent = new Intent(this, PlaybackService.class).setAction(action);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        // Play/next/previous must be able to bring the service back to the
        // foreground from the shade; pause/stop only talk to a running service.
        if (Build.VERSION.SDK_INT >= 26
                && (ACTION_PLAY.equals(action) || ACTION_NEXT.equals(action) || ACTION_PREV.equals(action))) {
            return PendingIntent.getForegroundService(this, code, intent, flags);
        }
        return PendingIntent.getService(this, code, intent, flags);
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null || nm.getNotificationChannel(CHANNEL) != null) return;
        NotificationChannel channel = new NotificationChannel(
                CHANNEL, "Playback", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Music playback controls");
        channel.setShowBadge(false);
        nm.createNotificationChannel(channel);
    }

    // ---- audio focus ----

    private final AudioManager.OnAudioFocusChangeListener focusListener = change -> {
        switch (change) {
            case AudioManager.AUDIOFOCUS_GAIN:
                focusHeld = true;
                AndroidBridge.enqueue("focus:gain");
                break;
            case AudioManager.AUDIOFOCUS_LOSS:
                focusHeld = false;
                AndroidBridge.enqueue("focus:loss");
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                AndroidBridge.enqueue("focus:transient");
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                AndroidBridge.enqueue("focus:duck");
                break;
            default:
                break;
        }
    };

    private void requestFocus() {
        if (audioManager == null || focusHeld) return;
        int result;
        if (Build.VERSION.SDK_INT >= 26) {
            if (focusRequest == null) {
                focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build())
                        .setOnAudioFocusChangeListener(focusListener)
                        .setWillPauseWhenDucked(false)
                        .build();
            }
            result = audioManager.requestAudioFocus(focusRequest);
        } else {
            result = audioManager.requestAudioFocus(focusListener,
                    AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
        }
        focusHeld = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        if (!focusHeld) {
            // Another app holds focus and won't share: pause rather than play
            // over it. Rust pausing stops further requests until play resumes.
            AndroidBridge.enqueue("focus:loss");
        }
    }

    private void abandonFocus() {
        if (audioManager == null) return;
        if (Build.VERSION.SDK_INT >= 26 && focusRequest != null) {
            audioManager.abandonAudioFocusRequest(focusRequest);
        } else {
            audioManager.abandonAudioFocus(focusListener);
        }
        focusHeld = false;
    }

    // ---- cover art ----

    private void loadCover(String cover) {
        if (cover == null || cover.isEmpty()) {
            coverSource = "";
            coverBitmap = null;
            return;
        }
        if (cover.equals(coverSource)) return;
        coverSource = cover;
        coverBitmap = null;
        new Thread(() -> {
            Bitmap bitmap = null;
            try {
                if (cover.startsWith("http://") || cover.startsWith("https://")) {
                    HttpURLConnection conn = (HttpURLConnection) new URL(cover).openConnection();
                    conn.setConnectTimeout(5000);
                    conn.setReadTimeout(5000);
                    try (InputStream in = conn.getInputStream()) {
                        bitmap = BitmapFactory.decodeStream(in);
                    }
                } else if (new File(cover).isFile()) {
                    bitmap = BitmapFactory.decodeFile(cover);
                }
            } catch (Exception ignored) {
            }
            if (bitmap != null && cover.equals(coverSource)) {
                coverBitmap = bitmap;
                State state = latest;
                if (state != null) {
                    // Refresh metadata + notification with the art, on the main thread.
                    new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                        State s = latest;
                        if (s != null && running) applyState(s);
                    });
                }
            }
        }, "aeri-cover").start();
    }

    private void shutdown() {
        PlaybackWidget.persistAndRefresh(this, null);
        latest = null;
        abandonFocus();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        stopForeground(true);
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(NOTIFICATION_ID);
        if (boundClients > 0) {
            // A car is still browsing: stop the music, keep the session and
            // the browse tree alive under it.
            if (session != null) {
                session.setPlaybackState(new PlaybackState.Builder()
                        .setActions(transportActions())
                        .setState(PlaybackState.STATE_STOPPED, 0, 0.0f,
                                SystemClock.elapsedRealtime())
                        .build());
            }
            return;
        }
        running = false;
        if (session != null) session.setActive(false);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        running = false;
        if (instance == this) instance = null;
        abandonFocus();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        if (noisyReceiver != null) {
            try {
                unregisterReceiver(noisyReceiver);
            } catch (IllegalArgumentException ignored) {
            }
        }
        if (session != null) session.release();
        AndroidBridge.enqueue("service:stopped");
        super.onDestroy();
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // Swiped away from recents while paused: don't linger.
        State state = latest;
        if (state == null || !state.playing) shutdown();
        super.onTaskRemoved(rootIntent);
    }
}
