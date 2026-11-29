package io.github.gohoski.notpipe.api;

import java.io.IOException;

/**
 * Created by Codex on 29.11.2026.
 * Capability for proxying a standalone audio track.
 */
interface AudioStream {
    /**
     * @param videoId the YouTube video ID
     * @return the proxied URL of an audio-only track compatible with legacy Android
     * @throws IOException if no compatible stream can be resolved
     */
    String getAudioUrl(String videoId) throws IOException;
}
