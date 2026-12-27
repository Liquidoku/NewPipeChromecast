package org.schabi.newpipe.player.cast;

import android.content.Context;
import android.media.VolumeProvider;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import androidx.annotation.NonNull;

import java.util.function.Consumer;

/**
 * Tells the system that media is being played on another device, so that the volume keys change the
 * volume of that device, even if the screen is off. Has to be used on the main thread.
 */
final class CastMediaSession {
    private static final int VOLUME_STEPS = 20;
    /**
     * The device reports the volume after every change. This has to be ignored while a key is being
     * pressed repeatedly, since the reported volume is then already outdated.
     */
    private static final int IGNORE_REPORTED_VOLUME_MS = 1_000;

    private final MediaSession session;
    private final VolumeProvider volumeProvider =
            new VolumeProvider(VolumeProvider.VOLUME_CONTROL_ABSOLUTE, VOLUME_STEPS, 0) {
                @Override
                public void onSetVolumeTo(final int volume) {
                    changeVolume(volume);
                }

                @Override
                public void onAdjustVolume(final int direction) {
                    if (direction != 0) { // 0 is sent when the key is released
                        changeVolume(getCurrentVolume() + Integer.signum(direction));
                    }
                }
            };
    private long lastVolumeChange = -IGNORE_REPORTED_VOLUME_MS;

    CastMediaSession(@NonNull final Context context) {
        session = new MediaSession(context, "NewPipe:cast");
        // Without a callback the volume provider would not be called either
        session.setCallback(new MediaSession.Callback() {
            @Override
            public void onPlay() {
                withCast(cast -> cast.session.play());
            }

            @Override
            public void onPause() {
                withCast(cast -> cast.session.pause());
            }

            @Override
            public void onStop() {
                withCast(cast -> cast.session.close());
            }

            @Override
            public void onRewind() {
                withCast(cast -> cast.session.seekBy(-CastService.SEEK_OFFSET_MS));
            }

            @Override
            public void onFastForward() {
                withCast(cast -> cast.session.seekBy(CastService.SEEK_OFFSET_MS));
            }

            @Override
            public void onSeekTo(final long position) {
                withCast(cast -> cast.session.seekTo(position));
            }
        }, new Handler(Looper.getMainLooper()));
        session.setPlaybackToRemote(volumeProvider);
    }

    @NonNull
    MediaController getController() {
        return session.getController();
    }

    void update(@NonNull final CastService.Cast cast) {
        final CastStatus status = cast.status;
        final int state;
        switch (status.state) {
            case PLAYING:
                state = PlaybackState.STATE_PLAYING;
                break;
            case PAUSED:
                state = PlaybackState.STATE_PAUSED;
                break;
            default:
                state = PlaybackState.STATE_BUFFERING;
                break;
        }
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_STOP
                        | PlaybackState.ACTION_REWIND | PlaybackState.ACTION_FAST_FORWARD
                        | PlaybackState.ACTION_SEEK_TO)
                .setState(state, status.getPositionMs(), 1)
                .build());
        session.setActive(true);

        final int volume = (int) Math.round(status.volume * VOLUME_STEPS);
        if (volume != volumeProvider.getCurrentVolume() && SystemClock.elapsedRealtime()
                - lastVolumeChange >= IGNORE_REPORTED_VOLUME_MS) {
            volumeProvider.setCurrentVolume(volume);
        }
    }

    void release() {
        session.release();
    }

    private void changeVolume(final int volume) {
        withCast(cast -> {
            if (cast.status.state == CastStatus.State.CONNECTING) {
                return; // the current volume is not known yet
            }
            final int newVolume = Math.max(0, Math.min(VOLUME_STEPS, volume));
            lastVolumeChange = SystemClock.elapsedRealtime();
            volumeProvider.setCurrentVolume(newVolume);
            cast.session.setVolume((double) newVolume / VOLUME_STEPS);
        });
    }

    private static void withCast(final Consumer<CastService.Cast> consumer) {
        final CastService.Cast cast = CastService.getCurrent().getValue();
        if (cast != null) {
            consumer.accept(cast);
        }
    }
}
