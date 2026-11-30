package io.github.gohoski.notpipe;

import android.annotation.TargetApi;
import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.AsyncTask;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;
import android.widget.RemoteViews;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import io.github.gohoski.notpipe.api.AudioSource;
import io.github.gohoski.notpipe.api.Manager;
import io.github.gohoski.notpipe.api.VideoStream;
import io.github.gohoski.notpipe.data.VideoInfo;

/**
 * Created by realkanio with Codex on 29.11.2026.
 * Owns the audio queue and player independently of the activity lifecycle.
 */
@TargetApi(10)
public class AudioPlaybackService extends Service implements MediaPlayer.OnPreparedListener,
        MediaPlayer.OnCompletionListener, MediaPlayer.OnErrorListener, MediaPlayer.OnSeekCompleteListener {
    static final String EXTRA_QUEUE = "audio_queue";
    static final String EXTRA_SAVED_TRACK = "audio_saved_track";
    static final String ACTION_RESUME = "io.github.gohoski.notpipe.RESUME_AUDIO";
    static final String EXTRA_PREFERRED_HOST = "audio_preferred_host";
    private static final int NO_SEEK = -1;
    private static final String TAG = "AudioPlaybackService";
    private static final int NOTIFICATION_ID = 1;

    private final PlaybackBinder binder = new PlaybackBinder();
    private final ArrayList<AudioTrack> queue = new ArrayList<AudioTrack>();
    private final Handler handler = new Handler();
    private AudioStore store;
    private AudioDownload download;
    private int trackIndex = -1;
    private int trackVersion;
    private int queueVersion;
    private int resumeOffset;
    private int attemptedPosition;
    private String playNextId;
    private boolean offlineQueue;
    private boolean localSource;
    private boolean loadRelated;
    private String preferredHost;
    private Uri directUrl;
    private MediaPlayer player;
    private AudioManager audioManager;
    private AudioManager.OnAudioFocusChangeListener audioFocusListener;
    private WifiManager.WifiLock wifiLock;
    private AsyncTask<Void, Void, AudioSource> streamLookup;
    private AsyncTask<Void, Void, List<VideoInfo>> relatedLookup;
    private boolean prepared;
    private boolean playWhenReady;
    private boolean started;
    private boolean completed;
    private boolean seeking;
    private int requestedSeek = NO_SEEK;
    private int activeSeek = NO_SEEK;
    private int errorMessage;
    private int duration;

    private final Runnable checkpoint = new Runnable() {
        public void run() {
            savePosition();
            handler.postDelayed(this, 5000);
        }
    };

    private final BroadcastReceiver audioBecomingNoisy = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) pausePlayback();
        }
    };

    final class PlaybackBinder extends Binder {
        AudioPlaybackService getService() {
            return AudioPlaybackService.this;
        }
    }

    static boolean isRemoteUrl(Uri url) {
        return url != null && url.getHost() != null && url.getHost().length() > 0
                && ("http".equalsIgnoreCase(url.getScheme()) || "https".equalsIgnoreCase(url.getScheme()));
    }

    /**
     * Starts a new audio session from a queue or a direct test URL.
     *
     * @param intent the request containing the audio queue or test URL
     * @param flags the framework's start flags
     * @param startId the ID of the start request
     * @return START_NOT_STICKY so playback requires an explicit request
     */
    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (NotPipe.SDK < 10 || intent == null) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }

        if (ACTION_RESUME.equals(intent.getAction())) {
            if (!hasSession()) {
                AudioStore.Session session = store.readSession();
                if (session != null) {
                    startQueue(session.tracks, session.index, session.position, session.host, session.playNext,
                            session.offline, false);
                } else {
                    stopSelf(startId);
                }
            }
            return START_NOT_STICKY;
        }

        String savedId = intent.getStringExtra(EXTRA_SAVED_TRACK);
        if (savedId != null) {
            List<AudioTrack> saved = store.getSavedTracks();
            int index = AudioTrack.indexOf(saved, savedId);
            if (index >= 0) {
                startQueue(saved, index, 0, null, null, true, false);
            } else {
                Toast.makeText(this, R.string.audio_saved_missing, Toast.LENGTH_SHORT).show();
                if (!hasSession()) stopSelf(startId);
            }
            return START_NOT_STICKY;
        }

        ArrayList<AudioTrack> tracks = AudioTrack.decodeQueue(intent.getStringExtra(EXTRA_QUEUE));
        if (!tracks.isEmpty()) {
            startQueue(tracks, 0, 0, intent.getStringExtra(EXTRA_PREFERRED_HOST), null, false, tracks.size() == 1);
        } else if (isRemoteUrl(intent.getData())) {
            savePosition();
            cancelRelatedLookup();
            queue.clear();
            queueVersion++;
            preferredHost = null;
            directUrl = intent.getData();
            offlineQueue = false;
            loadRelated = false;
            selectTrack(0, 0, false);
        } else if (!hasSession()) {
            stopSelf(startId);
        }
        return START_NOT_STICKY;
    }

    private void startQueue(List<AudioTrack> tracks, int index, int offset, String host, String playNext,
                            boolean offline, boolean fetchRelated) {
        cancelRelatedLookup();
        queue.clear();
        queue.addAll(tracks);
        queueVersion++;
        directUrl = null;
        playNextId = playNext;
        preferredHost = host;
        offlineQueue = offline;
        loadRelated = fetchRelated;
        selectTrack(index, offset, false);
    }

    /** Registers for headphone and other audio-route disconnections. */
    @Override
    public void onCreate() {
        super.onCreate();
        store = new AudioStore(this);
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        registerReceiver(audioBecomingNoisy, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY));
        handler.postDelayed(checkpoint, 5000);
    }

    private void selectTrack(int index, int offset, boolean automatic) {
        cancelStreamLookup();
        releasePlayback();
        trackIndex = index;
        trackVersion++;
        AudioTrack current = getCurrentTrack();
        if (current != null && current.id.equals(playNextId)) playNextId = null;
        resumeOffset = Math.max(0, offset);
        attemptedPosition = resumeOffset;
        errorMessage = 0;
        playWhenReady = true;
        startForeground(NOTIFICATION_ID, createNotification());
        saveQueue();
        if (directUrl != null) {
            preparePlayer(directUrl, null);
        } else {
            AudioTrack track = queue.get(index);
            File saved = store.findFile(track.id);
            if (saved != null) {
                preparePlayer(null, saved);
            } else if (offlineQueue) {
                showPlaybackError(R.string.audio_saved_missing);
            } else {
                resolveTrack(track, automatic);
            }
        }
    }

    private void resolveTrack(final AudioTrack track, final boolean automatic) {
        final String host = preferredHost;
        streamLookup = new AsyncTask<Void, Void, AudioSource>() {
            @Override
            protected AudioSource doInBackground(Void... ignored) {
                try {
                    Manager manager = Manager.getInstance();
                    VideoStream preferred = manager.findAudioVideoInstance(host);
                    return manager.getAudioSource(track.id, preferred);
                } catch (IOException e) {
                    if (!isCancelled()) e.printStackTrace();
                    return null;
                }
            }

            @Override
            protected void onPostExecute(AudioSource source) {
                if (streamLookup != this) return;
                streamLookup = null;
                Uri url = source == null ? null : Uri.parse(source.url);
                if (!isRemoteUrl(url)) {
                    showPlaybackError(R.string.audio_stream_unavailable);
                    return;
                }
                AudioTrack updated = track.withSource(source);
                if (updated != track) {
                    queue.set(trackIndex, updated);
                    queueVersion++;
                    saveQueue();
                }
                if (automatic && playWhenReady && shouldSkip(updated)) {
                    if (!advanceAutomatically()) showPlaybackError(R.string.audio_music_skipped);
                } else {
                    preparePlayer(url, null);
                }
            }
        };
        executeAudioTask(streamLookup);
    }

    private void loadRelatedIfNeeded() {
        if (!loadRelated || queue.isEmpty() || relatedLookup != null) return;
        loadRelated = false;
        final String videoId = queue.get(0).id;
        relatedLookup = new AsyncTask<Void, Void, List<VideoInfo>>() {
            @Override
            protected List<VideoInfo> doInBackground(Void... ignored) {
                try {
                    return Manager.getInstance().getMetadata().getRelated(videoId);
                } catch (Exception e) {
                    if (!isCancelled()) e.printStackTrace();
                    return null;
                }
            }

            @Override
            protected void onPostExecute(List<VideoInfo> related) {
                if (relatedLookup != this) return;
                relatedLookup = null;
                if (related == null) return;
                AudioTrack.addVideos(queue, related);
                queueVersion++;
                saveQueue();
            }
        };
        executeAudioTask(relatedLookup);
    }

    private void preparePlayer(Uri url, File file) {
        try {
            localSource = file != null;
            keepWifiAwake();
            player = new MediaPlayer();
            player.setAudioStreamType(AudioManager.STREAM_MUSIC);
            player.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK);
            player.setOnPreparedListener(this);
            player.setOnCompletionListener(this);
            player.setOnErrorListener(this);
            player.setOnSeekCompleteListener(this);
            if (file == null) {
                player.setDataSource(url.toString());
            } else {
                FileInputStream input = new FileInputStream(file);
                try {
                    player.setDataSource(input.getFD());
                } finally {
                    input.close();
                }
            }
            player.prepareAsync();
        } catch (IOException e) {
            playbackFailed(e);
        } catch (RuntimeException e) {
            playbackFailed(e);
        }
    }

    /**
     * @param preparedPlayer the player that has finished buffering enough to start
     */
    public void onPrepared(MediaPlayer preparedPlayer) {
        if (preparedPlayer != player) return;
        try {
            duration = Math.max(0, player.getDuration());
        } catch (IllegalStateException e) {
            playbackFailed(e);
            return;
        }
        prepared = true;
        if (resumeOffset > 0 && duration > 0) seekTo(Math.min(resumeOffset, duration - 1));
        resumeOffset = 0;
        if (playWhenReady) {
            startPlayer();
        } else {
            releaseWifiLock();
        }
        loadRelatedIfNeeded();
    }

    private void startPlayer() {
        AudioManager.OnAudioFocusChangeListener listener = new AudioManager.OnAudioFocusChangeListener() {
            public void onAudioFocusChange(int focusChange) {
                if (audioFocusListener == this && focusChange < 0) pausePlayback();
            }
        };
        if (audioManager.requestAudioFocus(listener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
                != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            Toast.makeText(this, R.string.audio_test_focus_denied, Toast.LENGTH_SHORT).show();
            pausePlayback();
            return;
        }
        audioFocusListener = listener;
        try {
            keepWifiAwake();
            player.start();
            started = true;
            completed = false;
            if (requestedSeek != NO_SEEK && !seeking) applySeek();
        } catch (RuntimeException e) {
            playbackFailed(e);
        }
    }

    /**
     * @param completedPlayer the player that reached the end of the file
     */
    public void onCompletion(MediaPlayer completedPlayer) {
        if (completedPlayer != player) return;
        started = false;
        if (directUrl != null) {
            stopPlayback();
        } else if (playWhenReady && advanceAutomatically()) {
            return;
        } else {
            completed = true;
            seeking = false;
            pausePlayback();
        }
    }

    /**
     * @param failedPlayer the player reporting the failure
     * @param what the error type
     * @param extra the platform-specific error detail
     * @return true to indicate that the service handled the error
     */
    public boolean onError(MediaPlayer failedPlayer, int what, int extra) {
        if (failedPlayer == player) {
            Log.e(TAG, "MediaPlayer error " + what + " (" + extra + ")");
            showPlaybackError(R.string.audio_test_failed);
        }
        return true;
    }

    /**
     * @param intent the binding request
     * @return the local binder used by the audio player screen
     */
    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    /** Releases playback resources and removes the foreground notification. */
    @Override
    public void onDestroy() {
        unregisterReceiver(audioBecomingNoisy);
        handler.removeCallbacks(checkpoint);
        savePosition();
        cancelDownload();
        cancelStreamLookup();
        cancelRelatedLookup();
        releasePlayback();
        stopForeground(true);
        super.onDestroy();
    }

    private void playbackFailed(Exception error) {
        error.printStackTrace();
        showPlaybackError(R.string.audio_test_failed);
    }

    private void showPlaybackError(int message) {
        attemptedPosition = getPosition();
        errorMessage = message;
        playWhenReady = false;
        releasePlayback();
        resumeOffset = attemptedPosition;
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
        if (directUrl != null) {
            stopPlayback();
        } else {
            loadRelatedIfNeeded();
        }
    }

    void stopPlayback() {
        savePosition();
        cancelStreamLookup();
        cancelRelatedLookup();
        releasePlayback();
        queue.clear();
        queueVersion++;
        trackIndex = -1;
        directUrl = null;
        playNextId = null;
        playWhenReady = false;
        errorMessage = 0;
        stopForeground(true);
        stopSelf();
    }

    private void keepWifiAwake() {
        if (localSource || wifiLock != null) return;
        ConnectivityManager connectivity = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        NetworkInfo network = connectivity.getActiveNetworkInfo();
        if (network == null || network.getType() != ConnectivityManager.TYPE_WIFI) return;
        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL, TAG);
        wifiLock.acquire();
    }

    private void releasePlayback() {
        prepared = false;
        started = false;
        completed = false;
        duration = 0;
        seeking = false;
        localSource = false;
        requestedSeek = NO_SEEK;
        activeSeek = NO_SEEK;
        if (player != null) {
            MediaPlayer activePlayer = player;
            player = null;
            activePlayer.release();
        }
        releaseAudioFocus();
        releaseWifiLock();
    }

    private void releaseAudioFocus() {
        if (audioFocusListener == null) return;
        AudioManager.OnAudioFocusChangeListener listener = audioFocusListener;
        audioFocusListener = null;
        audioManager.abandonAudioFocus(listener);
    }

    private void releaseWifiLock() {
        if (wifiLock != null) {
            if (wifiLock.isHeld()) wifiLock.release();
            wifiLock = null;
        }
    }

    boolean hasSession() {
        return trackIndex >= 0;
    }

    AudioTrack getCurrentTrack() {
        return trackIndex >= 0 && trackIndex < queue.size() ? queue.get(trackIndex) : null;
    }

    int getCurrentIndex() {
        return trackIndex;
    }

    int getQueueVersion() {
        return queueVersion;
    }

    List<AudioTrack> copyQueue() {
        return new ArrayList<AudioTrack>(queue);
    }

    void playFromQueue(String id) {
        int index = AudioTrack.indexOf(queue, id);
        if (index >= 0 && index != trackIndex) selectTrack(index, 0, false);
    }

    void playNext(String id) {
        int index = AudioTrack.indexOf(queue, id);
        if (index < 0 || index == trackIndex) return;
        AudioTrack selected = queue.remove(index);
        if (index < trackIndex) trackIndex--;
        queue.add(trackIndex + 1, selected);
        playNextId = id;
        queueVersion++;
        saveQueue();
    }

    void removeFromQueue(String id) {
        int index = AudioTrack.indexOf(queue, id);
        if (index < 0 || index == trackIndex) return;
        queue.remove(index);
        if (index < trackIndex) trackIndex--;
        if (id.equals(playNextId)) playNextId = null;
        queueVersion++;
        saveQueue();
    }

    private boolean advanceAutomatically() {
        for (int index = trackIndex + 1; index < queue.size(); index++) {
            AudioTrack track = queue.get(index);
            boolean requested = track.id.equals(playNextId);
            if (requested) playNextId = null;
            if (requested || !shouldSkip(track)) {
                selectTrack(index, 0, !requested);
                return true;
            }
        }
        return false;
    }

    private boolean shouldSkip(AudioTrack track) {
        return !offlineQueue && store.prefersMusic() && !track.looksLikeMusic()
                && (track.music == AudioSource.NOT_MUSIC || track.looksLikeSpokenContent());
    }

    AudioDownload getDownload() {
        if (download != null && download.getStatus() == AsyncTask.Status.FINISHED) download = null;
        return download;
    }

    void downloadCurrent() {
        AudioTrack track = getCurrentTrack();
        if (track == null || getDownload() != null || store.findFile(track.id) != null) return;
        download = new AudioDownload(getApplicationContext(), store, track, preferredHost);
        executeAudioTask(download);
    }

    void cancelDownload() {
        AudioDownload task = getDownload();
        if (task != null) task.cancelDownload();
    }

    private void saveQueue() {
        AudioTrack track = getCurrentTrack();
        if (track != null) {
            store.saveSession(queue, track, preferredHost, playNextId, offlineQueue, checkpointPosition());
        }
    }

    private void savePosition() {
        if (getCurrentTrack() != null) store.savePosition(checkpointPosition());
    }

    private int checkpointPosition() {
        return completed && requestedSeek == NO_SEEK ? 0 : getPosition();
    }

    private static void executeAudioTask(AsyncTask<Void, ?, ?> task) {
        if (NotPipe.SDK >= 11) {
            Parallel.execute(task);
        } else {
            task.execute();
        }
    }

    int getTrackVersion() {
        return trackVersion;
    }

    String getTrackTitle() {
        AudioTrack track = getCurrentTrack();
        if (track != null) return track.displayTitle();
        return getString(directUrl != null ? R.string.audio_test : R.string.audio_only);
    }

    int getErrorMessage() {
        return errorMessage;
    }

    boolean isLoading() {
        return streamLookup != null || (player != null && !prepared);
    }

    boolean willPlay() {
        return playWhenReady;
    }

    boolean hasPrevious() {
        return trackIndex > 0;
    }

    boolean hasNext() {
        return trackIndex >= 0 && trackIndex + 1 < queue.size();
    }

    void previous() {
        if (hasPrevious()) selectTrack(trackIndex - 1, 0, false);
    }

    void next() {
        if (hasNext()) selectTrack(trackIndex + 1, 0, false);
    }

    void togglePlayback() {
        if (!hasSession()) return;
        if (playWhenReady) {
            pausePlayback();
        } else if (errorMessage != 0) {
            selectTrack(trackIndex, attemptedPosition, false);
        } else {
            playWhenReady = true;
            if (prepared) startPlayer();
        }
    }

    private void pausePlayback() {
        playWhenReady = false;
        try {
            if (started) player.pause();
        } catch (IllegalStateException e) {
            playbackFailed(e);
        } finally {
            started = false;
            releaseAudioFocus();
            if (prepared) releaseWifiLock();
            savePosition();
        }
    }

    int getDuration() {
        return duration;
    }

    int getPosition() {
        if (requestedSeek != NO_SEEK) return requestedSeek;
        if (seeking) return activeSeek;
        if (completed) return getDuration();
        if (!prepared) return resumeOffset;
        try {
            return Math.max(0, player.getCurrentPosition());
        } catch (IllegalStateException e) {
            return 0;
        }
    }

    void seekTo(int position) {
        int duration = getDuration();
        if (duration <= 0) return;
        requestedSeek = Math.max(0, Math.min(duration - 1, position));
        if (!seeking && !completed) applySeek();
    }

    private void applySeek() {
        activeSeek = requestedSeek;
        requestedSeek = NO_SEEK;
        seeking = true;
        try {
            player.seekTo(activeSeek);
        } catch (IllegalStateException e) {
            playbackFailed(e);
        }
    }

    /** @param seekPlayer the player that completed the latest seek */
    public void onSeekComplete(MediaPlayer seekPlayer) {
        if (seekPlayer != player || completed) return;
        seeking = false;
        if (requestedSeek != NO_SEEK) applySeek();
        savePosition();
    }

    private void cancelStreamLookup() {
        if (streamLookup != null) {
            streamLookup.cancel(true);
            streamLookup = null;
        }
    }

    private void cancelRelatedLookup() {
        if (relatedLookup != null) {
            relatedLookup.cancel(true);
            relatedLookup = null;
        }
    }

    private Notification createNotification() {
        Intent openApp = new Intent(this, AudioPlayerActivity.class);
        openApp.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent openFromNotification = PendingIntent.getActivity(this, 0, openApp, 0);
        if (NotPipe.SDK >= 11) {
            return NotificationApi11.create(this, openFromNotification, getTrackTitle());
        }

        Notification notification = new Notification(android.R.drawable.ic_media_play, null,
                System.currentTimeMillis());
        notification.flags |= Notification.FLAG_ONGOING_EVENT;
        notification.contentIntent = openFromNotification;
        notification.contentView = new RemoteViews("android", android.R.layout.simple_list_item_1);
        notification.contentView.setTextViewText(android.R.id.text1, getTrackTitle());
        return notification;
    }

    @TargetApi(11)
    private static class NotificationApi11 {
        static Notification create(Service service, PendingIntent openApp, String title) {
            return new Notification.Builder(service)
                    .setSmallIcon(android.R.drawable.ic_media_play)
                    .setContentTitle(title)
                    .setContentIntent(openApp)
                    .setOngoing(true)
                    .getNotification();
        }
    }

    @TargetApi(11)
    private static class Parallel {
        static void execute(AsyncTask<Void, ?, ?> task) {
            task.executeOnExecutor(AsyncTask.THREAD_POOL_EXECUTOR);
        }
    }
}
