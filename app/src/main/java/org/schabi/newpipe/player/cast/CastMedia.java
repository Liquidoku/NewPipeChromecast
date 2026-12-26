package org.schabi.newpipe.player.cast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.List;

/**
 * Something that can be played on a Cast device.
 */
public final class CastMedia {
    public enum Type {
        /** A single file, {@link #url} points to it. */
        PROGRESSIVE,
        /** An HLS stream, {@link #url} points to the playlist. */
        HLS,
        /** Separate files for video and audio, which are described by {@link #tracks}. */
        DASH
    }

    /**
     * A fragmented MP4 file containing just video or just audio. All positions are in bytes and
     * inclusive.
     */
    public static final class Track {
        @NonNull final String url;
        final boolean video;
        @NonNull final String codec;
        final int bitrate;
        final int width;
        final int height;
        final int initStart;
        final int initEnd;
        final int indexStart;
        final int indexEnd;

        @SuppressWarnings("checkstyle:ParameterNumber")
        public Track(@NonNull final String url,
                     final boolean video,
                     @NonNull final String codec,
                     final int bitrate,
                     final int width,
                     final int height,
                     final int initStart,
                     final int initEnd,
                     final int indexStart,
                     final int indexEnd) {
            this.url = url;
            this.video = video;
            this.codec = codec;
            this.bitrate = bitrate;
            this.width = width;
            this.height = height;
            this.initStart = initStart;
            this.initEnd = initEnd;
            this.indexStart = indexStart;
            this.indexEnd = indexEnd;
        }
    }

    @NonNull final Type type;
    @NonNull final String contentType;
    @Nullable final String url;
    @NonNull final List<Track> tracks;
    @NonNull final String title;
    @NonNull final String subtitle;
    @Nullable final String thumbnailUrl;
    final long durationMs;
    final boolean live;

    @SuppressWarnings("checkstyle:ParameterNumber")
    public CastMedia(@NonNull final Type type,
                     @NonNull final String contentType,
                     @Nullable final String url,
                     @NonNull final List<Track> tracks,
                     @NonNull final String title,
                     @NonNull final String subtitle,
                     @Nullable final String thumbnailUrl,
                     final long durationMs,
                     final boolean live) {
        this.type = type;
        this.contentType = contentType;
        this.url = url;
        this.tracks = tracks;
        this.title = title;
        this.subtitle = subtitle;
        this.thumbnailUrl = thumbnailUrl;
        this.durationMs = durationMs;
        this.live = live;
    }
}
