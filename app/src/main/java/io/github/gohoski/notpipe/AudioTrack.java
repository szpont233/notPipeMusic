package io.github.gohoski.notpipe;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import cc.nnproject.json.JSON;
import cc.nnproject.json.JSONArray;
import cc.nnproject.json.JSONException;
import cc.nnproject.json.JSONObject;

import io.github.gohoski.notpipe.api.AudioSource;
import io.github.gohoski.notpipe.data.VideoInfo;

/**
 * Created by realkanio with Codex on 30.11.2026.
 * Metadata for an item in the audio queue or saved library.
 */
final class AudioTrack {
    final String id;
    final String title;
    final String channel;
    final String thumbnail;
    final String artist;
    final int music;

    AudioTrack(VideoInfo video) {
        this(video.id, video.title, video.channel, video.thumbnail, "", AudioSource.UNKNOWN);
    }

    private AudioTrack(String id, String title, String channel, String thumbnail, String artist, int music) {
        this.id = value(id);
        this.title = value(title);
        this.channel = value(channel);
        this.thumbnail = value(thumbnail);
        this.artist = value(artist);
        this.music = music;
    }

    AudioTrack withSource(AudioSource source) {
        String creditedArtist = source.artist == null ? artist : source.artist;
        int category = source.music == AudioSource.UNKNOWN ? music : source.music;
        if (artist.equals(creditedArtist) && music == category) return this;
        return new AudioTrack(id, title, channel, thumbnail, creditedArtist, category);
    }

    String displayTitle() {
        return title.length() == 0 ? id : title;
    }

    String byline() {
        return artist.length() == 0 ? channel : artist;
    }

    boolean looksLikeMusic() {
        if (music != AudioSource.UNKNOWN) return music == AudioSource.MUSIC;
        String name = title.toLowerCase(Locale.US);
        return channel.toLowerCase(Locale.US).endsWith(" - topic")
                || name.indexOf("official audio") >= 0 || name.indexOf("official music video") >= 0
                || name.indexOf("lyric video") >= 0;
    }

    boolean looksLikeSpokenContent() {
        String name = title.toLowerCase(Locale.US);
        return name.startsWith("how to ") || name.startsWith("tutorial:")
                || name.startsWith("podcast:") || name.startsWith("interview:")
                || name.indexOf("[podcast]") >= 0;
    }

    static void addVideos(List<AudioTrack> queue, List<VideoInfo> videos) {
        if (videos == null) return;
        for (VideoInfo video : videos) {
            if (video != null && video.id != null && video.id.length() > 0 && indexOf(queue, video.id) < 0) {
                queue.add(new AudioTrack(video));
            }
        }
    }

    static int indexOf(List<AudioTrack> tracks, String id) {
        for (int i = 0; i < tracks.size(); i++) {
            if (tracks.get(i).id.equals(id)) return i;
        }
        return -1;
    }

    JSONObject toJson() {
        JSONObject json = new JSONObject();
        json.put("id", id);
        json.put("title", title);
        json.put("channel", channel);
        json.put("thumbnail", thumbnail);
        json.put("artist", artist);
        json.put("music", music);
        return json;
    }

    static AudioTrack fromJson(JSONObject json) {
        return new AudioTrack(json.getString("id"), json.getString("title", ""), json.getString("channel", ""),
                json.getString("thumbnail", ""), json.getString("artist", ""), json.getInt("music", 0));
    }

    static String encodeQueue(List<AudioTrack> tracks) {
        JSONArray json = new JSONArray();
        for (AudioTrack track : tracks) json.add(track.toJson());
        return json.toString();
    }

    static ArrayList<AudioTrack> decodeQueue(String encoded) {
        ArrayList<AudioTrack> tracks = new ArrayList<AudioTrack>();
        if (encoded == null) return tracks;
        try {
            JSONArray json = JSON.getArray(encoded);
            for (int i = 0; i < json.size(); i++) {
                AudioTrack track = fromJson(json.getObject(i));
                if (track.id.length() > 0) tracks.add(track);
            }
        } catch (JSONException e) {
            tracks.clear();
        }
        return tracks;
    }

    private static String value(String text) {
        return text == null ? "" : text;
    }
}
