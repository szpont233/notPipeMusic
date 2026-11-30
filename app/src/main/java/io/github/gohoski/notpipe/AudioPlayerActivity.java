package io.github.gohoski.notpipe;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.List;

import io.github.gohoski.notpipe.util.ImageLoader;

/**
 * Created by realkanio with Codex on 29.11.2026.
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
    private AudioStore store;
    private AudioStore.Session lastSession;
    private String showingArtwork = "";
    private AudioTrack shownTrack;
    private AudioDownload shownDownload;
    private File savedFile;
    private AlertDialog queueDialog;
    private AlertDialog auxiliaryDialog;
    private TrackAdapter queueAdapter;
    private int shownQueueVersion = -1;
    private int shownQueueIndex = -1;
    private ImageView artwork;
    private TextView title;
    private TextView artist;
    private TextView downloadProgress;
    private TextView status;
    private TextView elapsed;
    private TextView duration;
    private SeekBar seek;
    private ImageButton previous;
    private ImageButton playPause;
    private ImageButton next;
    private View stop;
    private View queueButton;
    private View resume;
    private Button save;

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
            lastSession = store.readSession();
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
        store = new AudioStore(this);
        setVolumeControlStream(android.media.AudioManager.STREAM_MUSIC);
        artwork = (ImageView) findViewById(R.id.audio_artwork);
        title = (TextView) findViewById(R.id.audio_title);
        artist = (TextView) findViewById(R.id.audio_artist);
        downloadProgress = (TextView) findViewById(R.id.audio_download_progress);
        status = (TextView) findViewById(R.id.audio_status);
        elapsed = (TextView) findViewById(R.id.audio_elapsed);
        duration = (TextView) findViewById(R.id.audio_duration);
        seek = (SeekBar) findViewById(R.id.audio_seek);
        previous = (ImageButton) findViewById(R.id.audio_previous);
        playPause = (ImageButton) findViewById(R.id.audio_play_pause);
        next = (ImageButton) findViewById(R.id.audio_next);
        stop = findViewById(R.id.audio_stop);
        queueButton = findViewById(R.id.audio_queue_button);
        resume = findViewById(R.id.audio_resume);
        save = (Button) findViewById(R.id.audio_save);
        CheckBox preferMusic = (CheckBox) findViewById(R.id.audio_prefer_music);
        preferMusic.setChecked(store.prefersMusic());
        preferMusic.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(CompoundButton button, boolean checked) {
                store.setPrefersMusic(checked);
            }
        });
        View.OnClickListener actions = new View.OnClickListener() {
            public void onClick(View view) {
                int id = view.getId();
                if (id == R.id.audio_resume) {
                    startService(new Intent(AudioPlayerActivity.this, AudioPlaybackService.class)
                            .setAction(AudioPlaybackService.ACTION_RESUME));
                } else if (id == R.id.audio_library) {
                    showLibrary();
                } else if (id == R.id.audio_queue_button) {
                    showQueue();
                } else if (id == R.id.audio_save && playback != null) {
                    if (playback.getDownload() != null) {
                        playback.cancelDownload();
                    } else if (savedFile != null) {
                        Toast.makeText(AudioPlayerActivity.this,
                                getString(R.string.audio_saved_to, savedFile.getAbsolutePath()), Toast.LENGTH_LONG)
                                .show();
                    } else {
                        playback.downloadCurrent();
                    }
                }
                updateControls();
            }
        };
        resume.setOnClickListener(actions);
        save.setOnClickListener(actions);
        queueButton.setOnClickListener(actions);
        findViewById(R.id.audio_library).setOnClickListener(actions);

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
        lastSession = store.readSession();
        bound = bindService(new Intent(this, AudioPlaybackService.class), connection, BIND_AUTO_CREATE);
        handler.post(progressUpdate);
    }

    @Override
    protected void onStop() {
        handler.removeCallbacks(progressUpdate);
        if (auxiliaryDialog != null) {
            auxiliaryDialog.dismiss();
            auxiliaryDialog = null;
        }
        if (queueDialog != null) queueDialog.dismiss();
        if (artwork != null) ImageLoader.releaseView(artwork);
        showingArtwork = null;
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
        AudioTrack track = active ? service.getCurrentTrack() : null;
        boolean canResume = !active && lastSession != null;
        setText(title, active ? service.getTrackTitle() : canResume
                ? lastSession.tracks.get(lastSession.index).displayTitle() : getText(R.string.audio_no_track));
        updateTrackDetails(track != null ? track : canResume ? lastSession.tracks.get(lastSession.index) : null);
        resume.setVisibility(canResume ? View.VISIBLE : View.GONE);
        queueButton.setEnabled(track != null);
        updateDownload(track, service == null ? null : service.getDownload());
        updateQueue();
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

    private void updateTrackDetails(AudioTrack track) {
        String byline = track == null ? "" : track.byline();
        artist.setVisibility(byline.length() > 0 ? View.VISIBLE : View.GONE);
        setText(artist, byline);
        artwork.setVisibility(track == null ? View.GONE : View.VISIBLE);
        String thumbnail = track == null ? "" : track.thumbnail;
        if (thumbnail.equals(showingArtwork)) return;
        showingArtwork = thumbnail;
        ImageLoader.cancelLoad(artwork);
        artwork.setImageResource(android.R.drawable.ic_media_play);
        if (thumbnail.length() > 0) ImageLoader.loadImage(thumbnail, artwork);
    }

    private void updateDownload(AudioTrack track, AudioDownload download) {
        if (shownTrack != track || shownDownload != download) {
            shownTrack = track;
            shownDownload = download;
            savedFile = track == null ? null : store.findFile(track.id);
        }
        save.setVisibility(track != null || download != null ? View.VISIBLE : View.GONE);
        save.setEnabled(download == null || !download.isCancelling());
        setText(save, getText(download != null ? R.string.audio_cancel_save
                : savedFile != null ? R.string.audio_saved : R.string.audio_save));
        downloadProgress.setVisibility(download == null ? View.GONE : View.VISIBLE);
        if (download != null) {
            int percent = download.getPercent();
            String name = download.track.displayTitle();
            setText(downloadProgress, download.isCancelling() ? getText(R.string.audio_save_cancelling)
                    : percent < 0 ? getString(R.string.audio_save_progress, name)
                    : getString(R.string.audio_save_percent, name, Integer.valueOf(percent)));
        }
    }

    private void showLibrary() {
        final List<AudioTrack> tracks = store.getSavedTracks();
        if (tracks.isEmpty()) {
            auxiliaryDialog = new AlertDialog.Builder(this).setTitle(R.string.audio_saved_library)
                    .setMessage(R.string.audio_saved_empty).setPositiveButton(android.R.string.ok, null).show();
            return;
        }
        auxiliaryDialog = new AlertDialog.Builder(this).setTitle(R.string.audio_saved_library)
                .setAdapter(new TrackAdapter(tracks, -1), new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface dialog, int index) {
                        AudioTrack track = tracks.get(index);
                        startService(new Intent(AudioPlayerActivity.this, AudioPlaybackService.class)
                                .putExtra(AudioPlaybackService.EXTRA_SAVED_TRACK, track.id));
                    }
                }).setNegativeButton(android.R.string.cancel, null).show();
    }

    private void showQueue() {
        if (playback == null || playback.getCurrentTrack() == null) return;
        LinearLayout contents = new LinearLayout(this);
        contents.setOrientation(LinearLayout.VERTICAL);
        TextView hint = new TextView(this);
        hint.setText(R.string.audio_queue_hint);
        hint.setPadding(16, 8, 16, 8);
        contents.addView(hint);
        ListView list = new ListView(this);
        int maxHeight = (int) (320 * getResources().getDisplayMetrics().density);
        int height = Math.min(maxHeight, getResources().getDisplayMetrics().heightPixels / 2);
        contents.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.FILL_PARENT, height));
        queueAdapter = new TrackAdapter(playback.copyQueue(), playback.getCurrentIndex());
        shownQueueVersion = playback.getQueueVersion();
        shownQueueIndex = playback.getCurrentIndex();
        list.setAdapter(queueAdapter);
        list.setSelection(shownQueueIndex);
        list.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                if (playback != null) playback.playFromQueue(queueAdapter.getItem(position).id);
                queueDialog.dismiss();
                updateControls();
            }
        });
        list.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
            public boolean onItemLongClick(AdapterView<?> parent, View view, int position, long id) {
                if (position == shownQueueIndex) return true;
                showQueueOptions(queueAdapter.getItem(position));
                return true;
            }
        });
        queueDialog = new AlertDialog.Builder(this).setTitle(R.string.audio_up_next).setView(contents)
                .setPositiveButton(android.R.string.ok, null).create();
        queueDialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            public void onDismiss(DialogInterface dialog) {
                queueDialog = null;
                queueAdapter = null;
            }
        });
        queueDialog.show();
    }

    private void showQueueOptions(final AudioTrack track) {
        CharSequence[] actions = { getText(R.string.audio_play_next), getText(R.string.audio_remove_from_queue) };
        auxiliaryDialog = new AlertDialog.Builder(this).setTitle(track.displayTitle()).setItems(actions,
                new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface dialog, int index) {
                        if (playback == null) return;
                        if (index == 0) playback.playNext(track.id);
                        else playback.removeFromQueue(track.id);
                        updateControls();
                    }
                }).show();
    }

    private void updateQueue() {
        if (queueDialog == null || playback == null) return;
        int index = playback.getCurrentIndex();
        int version = playback.getQueueVersion();
        if (index == shownQueueIndex && version == shownQueueVersion) return;
        shownQueueIndex = index;
        shownQueueVersion = version;
        queueAdapter.replace(playback.copyQueue(), index);
    }

    private final class TrackAdapter extends ArrayAdapter<AudioTrack> {
        private int current;

        TrackAdapter(List<AudioTrack> tracks, int current) {
            super(AudioPlayerActivity.this, android.R.layout.simple_list_item_2, tracks);
            this.current = current;
        }

        void replace(List<AudioTrack> tracks, int index) {
            setNotifyOnChange(false);
            clear();
            for (AudioTrack track : tracks) add(track);
            current = index;
            notifyDataSetChanged();
        }

        @Override
        public View getView(int position, View recycled, ViewGroup parent) {
            View row = recycled == null
                    ? getLayoutInflater().inflate(android.R.layout.simple_list_item_2, parent, false) : recycled;
            AudioTrack track = getItem(position);
            TextView trackTitle = (TextView) row.findViewById(android.R.id.text1);
            TextView trackArtist = (TextView) row.findViewById(android.R.id.text2);
            trackTitle.setText(track.displayTitle());
            trackTitle.setTypeface(null, position == current ? android.graphics.Typeface.BOLD
                    : android.graphics.Typeface.NORMAL);
            String credit = position == current ? getString(R.string.audio_now_playing) : track.byline();
            trackArtist.setText(credit);
            return row;
        }
    }

    private void setText(TextView view, CharSequence value) {
        if (!TextUtils.equals(view.getText(), value)) view.setText(value);
    }

    private String formatTime(int milliseconds) {
        int seconds = milliseconds / 1000;
        return seconds == 0 ? getString(R.string.audio_zero_time) : Utils.formatDuration(seconds);
    }
}
