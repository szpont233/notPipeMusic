package io.github.gohoski.notpipe;

import android.annotation.TargetApi;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import cc.nnproject.json.JSON;
import cc.nnproject.json.JSONException;
import cc.nnproject.json.JSONObject;

/**
 * Created by realkanio with Codex on 30.11.2026.
 * Persists the audio session checkpoint and indexes completed downloads.
 */
@TargetApi(10)
final class AudioStore {
    private static final String PREFS = "audio_player";
    private static final String SAVED_PREFIX = "saved:";
    private final SharedPreferences prefs;

    AudioStore(Context context) {
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    boolean prefersMusic() {
        return prefs.getBoolean("prefer_music", false);
    }

    void setPrefersMusic(boolean enabled) {
        prefs.edit().putBoolean("prefer_music", enabled).apply();
    }

    void saveSession(List<AudioTrack> tracks, AudioTrack current, String host, String playNext,
                     boolean offline, int position) {
        prefs.edit().putString("queue", AudioTrack.encodeQueue(tracks)).putString("current", current.id)
                .putString("host", host).putString("play_next", playNext).putBoolean("offline", offline)
                .putInt("position", position).apply();
    }

    void savePosition(int position) {
        if (prefs.getInt("position", 0) != position) prefs.edit().putInt("position", position).apply();
    }

    Session readSession() {
        ArrayList<AudioTrack> tracks = AudioTrack.decodeQueue(prefs.getString("queue", null));
        int index = AudioTrack.indexOf(tracks, prefs.getString("current", null));
        if (index < 0) return null;
        return new Session(tracks, index, prefs.getString("host", null), prefs.getString("play_next", null),
                prefs.getBoolean("offline", false), prefs.getInt("position", 0));
    }

    File findFile(String id) {
        JSONObject saved = readEntry(prefs.getString(SAVED_PREFIX + id, null));
        return saved == null ? null : getExistingFile(saved);
    }

    List<AudioTrack> getSavedTracks() {
        TreeMap<String, AudioTrack> tracks = new TreeMap<String, AudioTrack>();
        for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
            Object value = entry.getValue();
            if (!entry.getKey().startsWith(SAVED_PREFIX) || !(value instanceof String)) continue;
            JSONObject saved = readEntry((String) value);
            if (saved == null || getExistingFile(saved) == null) continue;
            try {
                AudioTrack track = AudioTrack.fromJson(saved);
                tracks.put(track.displayTitle().toLowerCase(Locale.getDefault()) + "\n" + track.id, track);
            } catch (JSONException ignored) {
            }
        }
        return new ArrayList<AudioTrack>(tracks.values());
    }

    void recordDownload(AudioTrack track, File file) throws IOException {
        JSONObject entry = track.toJson();
        entry.put("path", file.getAbsolutePath());
        if (!prefs.edit().putString(SAVED_PREFIX + track.id, entry.toString()).commit()) {
            throw new IOException("Could not index saved audio");
        }
    }

    static File getSharedDirectory() {
        return new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "notPipe");
    }

    static File getSaveDirectory(Context context) throws IOException {
        if (Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState())) {
            File shared = getSharedDirectory();
            if ((shared.isDirectory() || shared.mkdirs()) && shared.canWrite()) return shared;
        }
        File internal = new File(context.getFilesDir(), "saved-audio");
        if (internal.isDirectory() || internal.mkdirs()) return internal;
        throw new IOException("No writable audio directory");
    }

    private static JSONObject readEntry(String encoded) {
        if (encoded == null) return null;
        try {
            return JSON.getObject(encoded);
        } catch (JSONException e) {
            return null;
        }
    }

    private static File getExistingFile(JSONObject entry) {
        String path = entry.getString("path", null);
        if (path == null || path.length() == 0) return null;
        File file = new File(path);
        return file.isFile() && file.canRead() && file.length() > 0 ? file : null;
    }

    static final class Session {
        final ArrayList<AudioTrack> tracks;
        final int index;
        final String host;
        final String playNext;
        final boolean offline;
        final int position;

        Session(ArrayList<AudioTrack> tracks, int index, String host, String playNext, boolean offline, int position) {
            this.tracks = tracks;
            this.index = index;
            this.host = host;
            this.playNext = playNext;
            this.offline = offline;
            this.position = position;
        }
    }
}
