package io.github.gohoski.notpipe.api;

/**
 * Created by realkanio with Codex on 30.11.2026.
 * A proxied audio track and any music metadata supplied with it.
 */
public final class AudioSource {
    public static final int NOT_MUSIC = -1;
    public static final int UNKNOWN = 0;
    public static final int MUSIC = 1;

    public final String url;
    public final String artist;
    public final int music;

    AudioSource(String url, String artist, int music) {
        this.url = url;
        this.artist = artist;
        this.music = music;
    }
}
