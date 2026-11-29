package io.github.gohoski.notpipe;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.text.TextUtils;
import android.view.View;
import android.widget.ImageButton;
import android.widget.SeekBar;
import android.widget.TextView;

/**
 * Created by Codex on 29.11.2026.
 * Displays and controls the foreground audio playback session.
 */
public class AudioPlayerActivity extends Activity {
    private static final int PROGRESS_INTERVAL_MS = 500;

    private final Handler handler = new Handler();
    private AudioPlaybackService playback;
    private boolean bound;
    private boolean dragging;
    private int dragTrackVersion;
    private boolean showingPause;
    private TextView title;
    private TextView status;
    private TextView elapsed;
    private TextView duration;
    private SeekBar seek;
    private ImageButton previous;
    private ImageButton playPause;
    private ImageButton next;
    private View stop;

    private final Runnable progressUpdate = new Runnable() {
        public void run() {
            updateControls();
            handler.postDelayed(this, PROGRESS_INTERVAL_MS);
        }
    };

    private final ServiceConnection connection = new ServiceConnection() {
        public void onServiceConnected(ComponentName name, IBinder binder) {
            if (!bound) return;
            playback = ((AudioPlaybackService.PlaybackBinder) binder).getService();
            updateControls();
        }

        public void onServiceDisconnected(ComponentName name) {
            playback = null;
            updateControls();
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (NotPipe.SDK < 10) {
            finish();
            return;
        }

        setContentView(R.layout.activity_audio_player);
        setVolumeControlStream(android.media.AudioManager.STREAM_MUSIC);
        title = (TextView) findViewById(R.id.audio_title);
        status = (TextView) findViewById(R.id.audio_status);
        elapsed = (TextView) findViewById(R.id.audio_elapsed);
        duration = (TextView) findViewById(R.id.audio_duration);
        seek = (SeekBar) findViewById(R.id.audio_seek);
        previous = (ImageButton) findViewById(R.id.audio_previous);
        playPause = (ImageButton) findViewById(R.id.audio_play_pause);
        next = (ImageButton) findViewById(R.id.audio_next);
        stop = findViewById(R.id.audio_stop);

        View.OnClickListener transport = new View.OnClickListener() {
            public void onClick(View view) {
                if (playback == null) return;
                if (view == previous) {
                    playback.previous();
                } else if (view == next) {
                    playback.next();
                } else if (view == playPause) {
                    playback.togglePlayback();
                } else if (view == stop) {
                    playback.stopPlayback();
                    finish();
                    return;
                }
                updateControls();
            }
        };
        previous.setOnClickListener(transport);
        playPause.setOnClickListener(transport);
        next.setOnClickListener(transport);
        stop.setOnClickListener(transport);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onStartTrackingTouch(SeekBar seekBar) {
                if (playback == null) return;
                dragging = true;
                dragTrackVersion = playback.getTrackVersion();
            }

            public void onProgressChanged(SeekBar seekBar, int position, boolean fromUser) {
                if (!fromUser || playback == null) return;
                if (dragging) {
                    if (dragTrackVersion == playback.getTrackVersion()) setText(elapsed, formatTime(position));
                } else {
                    playback.seekTo(position);
                    updateControls();
                }
            }

            public void onStopTrackingTouch(SeekBar seekBar) {
                if (dragging && playback != null && dragTrackVersion == playback.getTrackVersion()) {
                    playback.seekTo(seekBar.getProgress());
                }
                dragging = false;
                updateControls();
            }
        });
        updateControls();
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (NotPipe.SDK < 10) return;
        bound = bindService(new Intent(this, AudioPlaybackService.class), connection, 0);
        handler.post(progressUpdate);
    }

    @Override
    protected void onStop() {
        handler.removeCallbacks(progressUpdate);
        if (bound) {
            bound = false;
            unbindService(connection);
        }
        playback = null;
        dragging = false;
        super.onStop();
    }

    private void updateControls() {
        AudioPlaybackService service = playback;
        boolean active = service != null && service.hasSession();
        boolean playing = active && service.willPlay();
        setText(title, active ? service.getTrackTitle() : getText(R.string.audio_no_track));
        int message = active ? service.getErrorMessage() : 0;
        if (message == 0 && active && service.isLoading()) message = R.string.loading_audio_stream;
        status.setVisibility(message == 0 ? View.GONE : View.VISIBLE);
        if (message != 0) setText(status, getText(message));

        if (showingPause != playing) {
            showingPause = playing;
            playPause.setImageResource(playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play);
            playPause.setContentDescription(getText(playing ? R.string.audio_pause : R.string.audio_test_play));
        }
        playPause.setEnabled(active);
        previous.setEnabled(active && service.hasPrevious());
        next.setEnabled(active && service.hasNext());
        stop.setEnabled(active);

        int total = active ? service.getDuration() : 0;
        seek.setEnabled(total > 0);
        if (!dragging || !active || dragTrackVersion != service.getTrackVersion()) {
            int position = active ? service.getPosition() : 0;
            seek.setMax(total);
            seek.setProgress(position);
            setText(elapsed, formatTime(position));
        }
        setText(duration, formatTime(total));
    }

    private void setText(TextView view, CharSequence value) {
        if (!TextUtils.equals(view.getText(), value)) view.setText(value);
    }

    private String formatTime(int milliseconds) {
        int seconds = milliseconds / 1000;
        return seconds == 0 ? getString(R.string.audio_zero_time) : Utils.formatDuration(seconds);
    }
}
