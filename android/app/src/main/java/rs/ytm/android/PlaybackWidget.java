package rs.ytm.android;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Build;
import android.widget.RemoteViews;

import java.io.File;

/**
 * Home-screen now-playing widget. PlaybackService persists the last state and
 * asks for a refresh on every change, so the widget stays truthful after the
 * process dies; pressing play then reopens the app on the resume shortcut,
 * which picks the last session's song back up in Rust.
 */
public class PlaybackWidget extends AppWidgetProvider {
    static final String ACTION_WIDGET_PLAY_PAUSE = "rs.ytm.android.WIDGET_PLAY_PAUSE";
    static final String ACTION_WIDGET_NEXT = "rs.ytm.android.WIDGET_NEXT";
    static final String ACTION_WIDGET_PREV = "rs.ytm.android.WIDGET_PREV";
    static final String PREFS = "widget_state";

    static void persistAndRefresh(Context ctx, PlaybackService.State state) {
        // State pushes arrive about once a second while playing; rebuilding
        // RemoteViews (and decoding the cover) that often would waste battery
        // for a widget that only shows title/artist/playing.
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (state != null
                && state.title.equals(prefs.getString("title", null))
                && state.artist.equals(prefs.getString("artist", null))
                && state.cover.equals(prefs.getString("cover", null))
                && state.playing == prefs.getBoolean("playing", false)) {
            return;
        }
        SharedPreferences.Editor e = prefs.edit();
        if (state == null) {
            e.putBoolean("playing", false);
        } else {
            e.putString("title", state.title)
             .putString("artist", state.artist)
             .putString("cover", state.cover)
             .putBoolean("playing", state.playing);
        }
        e.apply();
        refresh(ctx);
    }

    static void refresh(Context ctx) {
        AppWidgetManager manager = AppWidgetManager.getInstance(ctx);
        int[] ids = manager.getAppWidgetIds(new ComponentName(ctx, PlaybackWidget.class));
        for (int id : ids) manager.updateAppWidget(id, buildViews(ctx));
    }

    private static RemoteViews buildViews(Context ctx) {
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String title = prefs.getString("title", "");
        String artist = prefs.getString("artist", "");
        String cover = prefs.getString("cover", "");
        boolean playing = prefs.getBoolean("playing", false)
                && PlaybackService.isRunning();
        RemoteViews views = new RemoteViews(ctx.getPackageName(), R.layout.widget_playback);
        views.setTextViewText(R.id.widget_title,
                title == null || title.isEmpty() ? ctx.getString(R.string.widget_idle_title) : title);
        views.setTextViewText(R.id.widget_artist,
                artist == null || artist.isEmpty() ? ctx.getString(R.string.widget_idle_artist) : artist);
        views.setImageViewResource(R.id.widget_play_pause,
                playing ? R.drawable.ic_widget_pause : R.drawable.ic_widget_play);
        views.setContentDescription(R.id.widget_play_pause,
                ctx.getString(playing ? R.string.widget_pause : R.string.widget_play));
        Bitmap bitmap = null;
        if (cover != null && !cover.isEmpty() && new File(cover).isFile()) {
            bitmap = BitmapFactory.decodeFile(cover);
        }
        if (bitmap != null) views.setImageViewBitmap(R.id.widget_cover, bitmap);
        else views.setImageViewResource(R.id.widget_cover, R.drawable.ic_stat_music);

        Intent open = new Intent(ctx, MainActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        views.setOnClickPendingIntent(R.id.widget_root, PendingIntent.getActivity(
                ctx, 10, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        views.setOnClickPendingIntent(R.id.widget_play_pause,
                broadcast(ctx, ACTION_WIDGET_PLAY_PAUSE, 11));
        views.setOnClickPendingIntent(R.id.widget_next,
                broadcast(ctx, ACTION_WIDGET_NEXT, 12));
        views.setOnClickPendingIntent(R.id.widget_prev,
                broadcast(ctx, ACTION_WIDGET_PREV, 13));
        return views;
    }

    private static PendingIntent broadcast(Context ctx, String action, int code) {
        Intent intent = new Intent(ctx, PlaybackWidget.class).setAction(action);
        return PendingIntent.getBroadcast(ctx, code, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    @Override
    public void onUpdate(Context context, AppWidgetManager manager, int[] appWidgetIds) {
        for (int id : appWidgetIds) manager.updateAppWidget(id, buildViews(context));
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        super.onReceive(context, intent);
        String action = intent.getAction();
        if (action == null) return;
        switch (action) {
            case ACTION_WIDGET_PLAY_PAUSE:
                if (PlaybackService.isRunning() && PlaybackService.latestState() != null) {
                    boolean playing = PlaybackService.latestState().playing;
                    startService(context, playing
                            ? PlaybackService.ACTION_PAUSE : PlaybackService.ACTION_PLAY);
                } else {
                    // Process was gone: reopen on the resume shortcut so Rust
                    // picks the last session's song up instead of doing nothing.
                    Intent open = new Intent(context, MainActivity.class)
                            .setAction(Intent.ACTION_VIEW)
                            .setData(android.net.Uri.parse("aeri://shortcut/resume"))
                            .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                                    | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                    context.startActivity(open);
                }
                break;
            case ACTION_WIDGET_NEXT:
                if (PlaybackService.isRunning()) startService(context, PlaybackService.ACTION_NEXT);
                break;
            case ACTION_WIDGET_PREV:
                if (PlaybackService.isRunning()) startService(context, PlaybackService.ACTION_PREV);
                break;
            default:
                break;
        }
    }

    private static void startService(Context ctx, String action) {
        Intent intent = new Intent(ctx, PlaybackService.class).setAction(action);
        try {
            if (Build.VERSION.SDK_INT >= 26
                    && !PlaybackService.ACTION_PAUSE.equals(action)) {
                ctx.startForegroundService(intent);
            } else {
                ctx.startService(intent);
            }
        } catch (IllegalStateException | SecurityException ignored) {
            // Background start refused: the next foreground state push retries.
        }
    }
}
