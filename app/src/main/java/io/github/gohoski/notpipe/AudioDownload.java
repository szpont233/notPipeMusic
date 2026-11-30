package io.github.gohoski.notpipe;

import android.annotation.TargetApi;
import android.content.Context;
import android.media.MediaScannerConnection;
import android.os.AsyncTask;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;

import io.github.gohoski.notpipe.api.AudioSource;
import io.github.gohoski.notpipe.api.Manager;
import io.github.gohoski.notpipe.http.HttpClient;

/**
 * Created by realkanio with Codex on 30.11.2026.
 * Saves a complete audio track before adding it to the offline library.
 */
@TargetApi(10)
final class AudioDownload extends AsyncTask<Void, Void, File> {
    final AudioTrack track;
    private final Context context;
    private final AudioStore store;
    private final String host;
    private volatile boolean cancelled;
    private Thread worker;
    private boolean committed;
    private volatile int percent = -1;
    private long expectedLength;

    AudioDownload(Context context, AudioStore store, AudioTrack track, String host) {
        this.context = context;
        this.store = store;
        this.track = track;
        this.host = host;
    }

    synchronized void cancelDownload() {
        if (committed) return;
        cancelled = true;
        if (worker != null) worker.interrupt();
    }

    boolean isCancelling() {
        return cancelled;
    }

    int getPercent() {
        return percent;
    }

    @Override
    protected File doInBackground(Void... unused) {
        synchronized (this) {
            if (cancelled) return null;
            worker = Thread.currentThread();
        }
        File partial = null;
        try {
            Manager manager = Manager.getInstance();
            AudioSource source = manager.getAudioSource(track.id, manager.findAudioVideoInstance(host));
            if (cancelled) return null;

            File directory = AudioStore.getSaveDirectory(context);
            partial = File.createTempFile("notpipe-audio-", ".part", directory);
            HttpClient.downloadToFile(source.url, partial.getAbsolutePath(), new HttpClient.DownloadProgressListener() {
                public boolean onProgress(long bytes, long total) {
                    if (total > 0) {
                        expectedLength = total;
                        percent = (int) Math.min(100, bytes * 100L / total);
                    }
                    return !cancelled;
                }
            });
            if (cancelled) return null;
            if (expectedLength > 0 && partial.length() != expectedLength) {
                throw new IOException("Incomplete audio download");
            }
            verifyContainer(partial);

            File destination = commitDownload(partial, directory, track.withSource(source));
            if (destination != null && directory.equals(AudioStore.getSharedDirectory())) {
                try {
                    MediaScannerConnection.scanFile(context, new String[] { destination.getAbsolutePath() },
                            new String[] { "audio/mp4" }, null);
                } catch (RuntimeException e) {
                    e.printStackTrace();
                }
            }
            return destination;
        } catch (IOException e) {
            if (!cancelled) e.printStackTrace();
            return null;
        } catch (SecurityException e) {
            if (!cancelled) e.printStackTrace();
            return null;
        } finally {
            if (partial != null && partial.exists()) partial.delete();
            synchronized (this) {
                worker = null;
                if (cancelled) Thread.interrupted();
            }
        }
    }

    private void verifyContainer(File file) throws IOException {
        FileInputStream input = new FileInputStream(file);
        try {
            if (input.skip(4) != 4 || input.read() != 'f' || input.read() != 't'
                    || input.read() != 'y' || input.read() != 'p') {
                throw new IOException("Audio response is not an MPEG-4 file");
            }
        } finally {
            input.close();
        }
    }

    private synchronized File commitDownload(File partial, File directory, AudioTrack saved) throws IOException {
        if (cancelled) return null;
        String name = saved.displayTitle().replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        String id = saved.id.replaceAll("[^a-zA-Z0-9_-]", "_");
        String stem = String.format("%s [%s]", name.substring(0, Math.min(name.length(), 50)), id);
        File destination = new File(directory, stem + ".m4a");
        for (int suffix = 2; destination.exists(); suffix++) {
            destination = new File(directory, String.format("%s (%d).m4a", stem, suffix));
        }
        if (!partial.renameTo(destination)) throw new IOException("Could not finalize saved audio");
        try {
            store.recordDownload(saved, destination);
        } catch (IOException e) {
            destination.delete();
            throw e;
        }
        committed = true;
        return destination;
    }

    @Override
    protected void onPostExecute(File file) {
        if (cancelled) return;
        if (file == null) {
            Toast.makeText(context, R.string.audio_save_failed, Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(context, context.getString(R.string.audio_saved_to, file.getAbsolutePath()),
                    Toast.LENGTH_LONG).show();
        }
    }

}
