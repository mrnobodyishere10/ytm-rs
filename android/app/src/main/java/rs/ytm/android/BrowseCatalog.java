package rs.ytm.android;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The songs Android Auto can browse, pushed from Rust (recently played,
 * liked, downloaded) and kept in SharedPreferences so the browse tree is
 * there even when the car connects before the app itself has run: the
 * MediaBrowserService is bound in a fresh process with no Rust behind it
 * yet, and it still has to answer with the listener's own songs.
 *
 * One song per line, fields split by U+001F (the same encoding setPlayback
 * uses): section, video id, title, artist, album, duration ms, art URL.
 * Rust strips both separators out of the fields before sending them.
 */
final class BrowseCatalog {
    static final String[] SECTIONS = {"recent", "liked", "downloads"};
    private static final String PREFS = "browse_catalog";
    private static final String KEY = "catalog";

    static final class Song {
        final String section, id, title, artist, album, art;
        final long durationMs;

        Song(String[] p) {
            section = p[0];
            id = p[1];
            title = p[2];
            artist = p[3];
            album = p[4];
            long parsed = 0;
            try {
                parsed = Long.parseLong(p[5].trim());
            } catch (NumberFormatException ignored) {
            }
            durationMs = parsed;
            art = p.length > 6 ? p[6] : "";
        }

        /** The media id Android Auto hands back when this song is picked. */
        String mediaId() {
            return section + ":" + id;
        }
    }

    private BrowseCatalog() {}

    static void store(Context ctx, String encoded) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY, encoded).apply();
    }

    static List<Song> load(Context ctx) {
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String encoded = prefs.getString(KEY, "");
        List<Song> songs = new ArrayList<>();
        if (encoded == null || encoded.isEmpty()) return songs;
        for (String line : encoded.split("\n", -1)) {
            if (line.isEmpty()) continue;
            String[] p = line.split("\u001f", -1);
            if (p.length >= 6 && !p[1].isEmpty()) songs.add(new Song(p));
        }
        return songs;
    }

    static List<Song> inSection(List<Song> songs, String section) {
        List<Song> out = new ArrayList<>();
        for (Song song : songs) {
            if (song.section.equals(section)) out.add(song);
        }
        return out;
    }

    /** Title/artist/album matches for voice search, best section first. */
    static List<Song> search(List<Song> songs, String query) {
        String needle = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        List<Song> out = new ArrayList<>();
        if (needle.isEmpty()) return out;
        for (String section : SECTIONS) {
            for (Song song : songs) {
                if (!song.section.equals(section)) continue;
                String haystack = (song.title + " " + song.artist + " " + song.album)
                        .toLowerCase(Locale.ROOT);
                if (haystack.contains(needle)) out.add(song);
            }
        }
        return out;
    }
}
