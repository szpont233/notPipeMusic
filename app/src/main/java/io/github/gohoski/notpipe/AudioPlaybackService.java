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
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;
import android.widget.RemoteViews;
import android.widget.Toast;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import io.github.gohoski.notpipe.api.Manager;
import io.github.gohoski.notpipe.api.VideoStream;
import io.github.gohoski.notpipe.data.VideoInfo;

/**
 * Created by Codex on 29.11.2026.
 * Owns the audio queue and player independently of the activity lifecycle.
 */
@TargetApi(10)
public class AudioPlaybackService extends Service implements MediaPlayer.OnPreparedListener,
        MediaPlayer.OnCompletionListener, MediaPlayer.OnErrorListener, MediaPlayer.OnSeekCompleteListener {
    static final String EXTRA_TRACK_IDS = "audio_track_ids";
    static final String EXTRA_TRACK_TITLES = "audio_track_titles";
    static final String EXTRA_PREFERRED_HOST = "audio_preferred_host";
    private static final int NO_SEEK = -1;
    private static final String TAG = "AudioPlaybackService";
    private static final int NOTIFICATION_ID = 1;

    private final PlaybackBinder binder = new PlaybackBinder();
    private final ArrayList<String> trackIds = new ArrayList<String>();
    private final ArrayList<String> trackTitles = new ArrayList<String>();
    private int trackIndex = -1;
    private int trackVersion;
    private String preferredHost;
    private Uri directUrl;
    private MediaPlayer player;
    private AudioManager audioManager;
    private AudioManager.OnAudioFocusChangeListener audioFocusListener;
    private WifiManager.WifiLock wifiLock;
    private AsyncTask<Void, Void, Uri> streamLookup;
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

        ArrayList<String> ids = intent.getStringArrayListExtra(EXTRA_TRACK_IDS);
        ArrayList<String> titles = intent.getStringArrayListExtra(EXTRA_TRACK_TITLES);
        Uri url = intent.getData();
        boolean hasQueue = ids != null && titles != null && !ids.isEmpty() && ids.size() == titles.size();
        if (!hasQueue && !isRemoteUrl(url)) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }

        cancelRelatedLookup();
        trackIds.clear();
        trackTitles.clear();
        directUrl = hasQueue ? null : url;
        preferredHost = intent.getStringExtra(EXTRA_PREFERRED_HOST);
        if (hasQueue) {
            trackIds.addAll(ids);
            trackTitles.addAll(titles);
        }
        selectTrack(0);
        return START_NOT_STICKY;
    }

    /** Registers for headphone and other audio-route disconnections. */
    @Override
    public void onCreate() {
        super.onCreate();
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        registerReceiver(audioBecomingNoisy, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY));
    }

    private void selectTrack(int index) {
        cancelStreamLookup();
        releasePlayback();
        trackIndex = index;
        trackVersion++;
        errorMessage = 0;
        playWhenReady = true;
        startForeground(NOTIFICATION_ID, createNotification());
        if (directUrl != null) {
            preparePlayer(directUrl);
        } else {
            resolveTrack(trackIds.get(index));
        }
    }

    private void resolveTrack(final String videoId) {
        final String host = preferredHost;
        streamLookup = new AsyncTask<Void, Void, Uri>() {
            @Override
            protected Uri doInBackground(Void... ignored) {
                try {
                    Manager manager = Manager.getInstance();
                    VideoStream preferred = manager.findAudioVideoInstance(host);
                    return Uri.parse(manager.getAudioUrl(videoId, preferred));
                } catch (IOException e) {
                    if (!isCancelled()) e.printStackTrace();
                    return null;
                }
            }

            @Override
            protected void onPostExecute(Uri url) {
                if (streamLookup != this) return;
                streamLookup = null;
                if (isRemoteUrl(url)) {
                    preparePlayer(url);
                } else {
                    showPlaybackError(R.string.audio_stream_unavailable);
                }
            }
        };
        streamLookup.execute();
    }

    private void loadRelatedIfNeeded() {
        if (trackIds.size() != 1 || relatedLookup != null) return;
        final String videoId = trackIds.get(0);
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
                for (VideoInfo item : related) {
                    if (item.id != null && item.id.length() > 0 && !trackIds.contains(item.id)) {
                        trackIds.add(item.id);
                        trackTitles.add(item.title);
                    }
                }
            }
        };
        relatedLookup.execute();
    }

    private void preparePlayer(Uri url) {
        try {
            keepWifiAwake();
            player = new MediaPlayer();
            player.setAudioStreamType(AudioManager.STREAM_MUSIC);
            player.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK);
            player.setOnPreparedListener(this);
            player.setOnCompletionListener(this);
            player.setOnErrorListener(this);
            player.setOnSeekCompleteListener(this);
            player.setDataSource(url.toString());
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
        } else if (playWhenReady && hasNext()) {
            next();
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
        errorMessage = message;
        playWhenReady = false;
        releasePlayback();
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
        if (directUrl != null) {
            stopPlayback();
        } else {
            loadRelatedIfNeeded();
        }
    }

    void stopPlayback() {
        cancelStreamLookup();
        cancelRelatedLookup();
        releasePlayback();
        trackIds.clear();
        trackTitles.clear();
        trackIndex = -1;
        directUrl = null;
        playWhenReady = false;
        errorMessage = 0;
        stopForeground(true);
        stopSelf();
    }

    private void keepWifiAwake() {
        if (wifiLock != null) return;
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

    int getTrackVersion() {
        return trackVersion;
    }

    String getTrackTitle() {
        if (trackIndex >= 0 && trackIndex < trackTitles.size()) {
            String title = trackTitles.get(trackIndex);
            if (title != null && title.length() > 0) return title;
        }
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
        return trackIndex >= 0 && trackIndex + 1 < trackIds.size();
    }

    void previous() {
        if (hasPrevious()) selectTrack(trackIndex - 1);
    }

    void next() {
        if (hasNext()) selectTrack(trackIndex + 1);
    }

    void togglePlayback() {
        if (!hasSession()) return;
        if (playWhenReady) {
            pausePlayback();
        } else if (errorMessage != 0) {
            selectTrack(trackIndex);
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
        }
    }

    int getDuration() {
        return duration;
    }

    int getPosition() {
        if (requestedSeek != NO_SEEK) return requestedSeek;
        if (seeking) return activeSeek;
        if (completed) return getDuration();
        if (!prepared) return 0;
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
}
