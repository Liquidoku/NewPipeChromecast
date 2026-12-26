package org.schabi.newpipe.player.cast;

import androidx.annotation.NonNull;

import java.util.concurrent.TimeUnit;

/**
 * An immutable snapshot of what a Cast device is doing.
 */
public final class CastStatus {
    public enum State {
        /** Connecting to the device or loading the media. */
        CONNECTING,
        BUFFERING,
        PLAYING,
        PAUSED,
        /** The media was played until its end. */
        FINISHED,
        /** The session was ended, either by us or because something else is being cast. */
        STOPPED,
        /** The device could not be reached (anymore). */
        CONNECTION_FAILED,
        /** The device is reachable, but can't play the media. */
        PLAYBACK_FAILED;

        /** @return whether nothing will happen anymore in the session after this state */
        public boolean isTerminal() {
            return this == FINISHED || this == STOPPED
                    || this == CONNECTION_FAILED || this == PLAYBACK_FAILED;
        }
    }

    @NonNull
    public final State state;
    /** The duration in milliseconds, or 0 if unknown. */
    public final long durationMs;
    /** The volume of the device, from 0 to 1. */
    public final double volume;

    private final long positionMs;
    private final long positionNanoTime;

    CastStatus(@NonNull final State state,
               final long positionMs,
               final long durationMs,
               final double volume) {
        this.state = state;
        this.positionMs = positionMs;
        this.positionNanoTime = System.nanoTime();
        this.durationMs = durationMs;
        this.volume = volume;
    }

    /**
     * Cast devices only report their position when something changes, so it has to be extrapolated.
     *
     * @return the current playback position in milliseconds
     */
    public long getPositionMs() {
        long position = positionMs;
        if (state == State.PLAYING) {
            position += TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - positionNanoTime);
        }
        return durationMs > 0 ? Math.min(position, durationMs) : position;
    }

    @NonNull
    CastStatus withVolume(final double newVolume) {
        return new CastStatus(state, getPositionMs(), durationMs, newVolume);
    }

    @NonNull
    CastStatus withState(@NonNull final State newState) {
        return new CastStatus(newState, getPositionMs(), durationMs, volume);
    }
}
