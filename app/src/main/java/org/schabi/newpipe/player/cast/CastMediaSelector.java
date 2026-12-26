package org.schabi.newpipe.player.cast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.schabi.newpipe.extractor.MediaFormat;
import org.schabi.newpipe.extractor.services.youtube.ItagItem;
import org.schabi.newpipe.extractor.stream.AudioStream;
import org.schabi.newpipe.extractor.stream.DeliveryMethod;
import org.schabi.newpipe.extractor.stream.Stream;
import org.schabi.newpipe.extractor.stream.StreamInfo;
import org.schabi.newpipe.extractor.stream.VideoStream;
import org.schabi.newpipe.util.StreamTypeUtil;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.ToIntFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Chooses which of the available streams are played on a Cast device. Only what is supported by
 * every device is considered, since it is not possible to find out what a specific device supports.
 *
 * @see <a href="https://developers.google.com/cast/docs/media">supported media</a>
 */
final class CastMediaSelector {
    private static final int MAX_HEIGHT = 1080;
    /** The first generations of Chromecasts only support high frame rates up to this height. */
    private static final int MAX_HEIGHT_HIGH_FPS = 720;
    private static final int HIGH_FPS = 31;

    private static final Set<MediaFormat> VIDEO_FORMATS =
            EnumSet.of(MediaFormat.MPEG_4, MediaFormat.WEBM);
    private static final Set<MediaFormat> AUDIO_FORMATS =
            EnumSet.of(MediaFormat.M4A, MediaFormat.MP3, MediaFormat.WEBMA, MediaFormat.WEBMA_OPUS,
                    MediaFormat.OGG, MediaFormat.OPUS, MediaFormat.FLAC, MediaFormat.WAV);

    private static final Pattern NUMBER = Pattern.compile("\\d+");

    private final StreamInfo info;
    @Nullable
    private final String thumbnailUrl;
    private final ToIntFunction<List<AudioStream>> audioChooser;

    /**
     * @param info         where to get the streams from
     * @param thumbnailUrl the image to show while loading or while playing audio
     * @param audioChooser returns the index of the preferred audio stream in a non-empty list
     */
    CastMediaSelector(@NonNull final StreamInfo info,
                      @Nullable final String thumbnailUrl,
                      @NonNull final ToIntFunction<List<AudioStream>> audioChooser) {
        this.info = info;
        this.thumbnailUrl = thumbnailUrl;
        this.audioChooser = audioChooser;
    }

    /**
     * @return the media to play, or {@code null} if there is nothing that can be played
     */
    @Nullable
    CastMedia select() {
        final String hlsUrl = info.getHlsUrl();
        final boolean hasHls = hlsUrl != null && !hlsUrl.isEmpty();
        if (StreamTypeUtil.isLiveStream(info.getStreamType())) {
            return hasHls ? hls(hlsUrl) : null;
        }

        final CastMedia dash = selectDash();
        if (dash != null) {
            return dash;
        }

        final VideoStream video = nonNull(info.getVideoStreams()).stream()
                .filter(stream -> isProgressive(stream) && VIDEO_FORMATS.contains(
                        stream.getFormat()) && heightOf(stream) <= MAX_HEIGHT)
                .max(Comparator.comparingInt(CastMediaSelector::heightOf))
                .orElse(null);
        if (video != null) {
            return progressive(video);
        }
        if (hasHls) {
            return hls(hlsUrl);
        }
        for (final VideoStream stream : nonNull(info.getVideoStreams())) {
            if (isHls(stream)) {
                return hls(stream.getContent());
            }
        }

        final AudioStream audio = choose(nonNull(info.getAudioStreams()).stream()
                .filter(stream -> isProgressive(stream)
                        && AUDIO_FORMATS.contains(stream.getFormat()))
                .collect(Collectors.toList()));
        if (audio != null) {
            return progressive(audio);
        }
        final AudioStream hlsAudio = choose(nonNull(info.getAudioStreams()).stream()
                .filter(CastMediaSelector::isHls)
                .collect(Collectors.toList()));
        return hlsAudio == null ? null : hls(hlsAudio.getContent());
    }

    /**
     * YouTube only provides more than 360p as separate files for video and audio. Of these,
     * only H.264 and AAC are supported by all devices.
     *
     * @return the media, or {@code null} if there are no suitable streams
     */
    @Nullable
    private CastMedia selectDash() {
        final AudioStream audio = choose(nonNull(info.getAudioStreams()).stream()
                .filter(stream -> isDashTrack(stream, stream.getCodec(), "mp4a"))
                .collect(Collectors.toList()));
        if (audio == null) {
            return null;
        }

        final List<CastMedia.Track> tracks = new ArrayList<>();
        long durationMs = info.getDuration() * 1000;
        for (final VideoStream video : nonNull(info.getVideoOnlyStreams())) {
            if (!isDashTrack(video, video.getCodec(), "avc1")
                    || heightOf(video) > (video.getFps() >= HIGH_FPS
                            ? MAX_HEIGHT_HIGH_FPS : MAX_HEIGHT)) {
                continue;
            }
            final ItagItem itag = Objects.requireNonNull(video.getItagItem());
            durationMs = Math.max(durationMs, itag.getApproxDurationMs());
            tracks.add(new CastMedia.Track(video.getContent(), true, video.getCodec(),
                    video.getBitrate(), video.getWidth(), video.getHeight(),
                    video.getInitStart(), video.getInitEnd(),
                    video.getIndexStart(), video.getIndexEnd()));
        }
        if (tracks.isEmpty()) {
            return null;
        }

        tracks.add(new CastMedia.Track(audio.getContent(), false, audio.getCodec(),
                audio.getBitrate(), 0, 0,
                audio.getInitStart(), audio.getInitEnd(),
                audio.getIndexStart(), audio.getIndexEnd()));
        return media(CastMedia.Type.DASH, CastMediaServer.DASH_CONTENT_TYPE, null, tracks,
                durationMs);
    }

    private static boolean isDashTrack(final Stream stream,
                                       @Nullable final String codec,
                                       final String codecPrefix) {
        final ItagItem itag = stream.getItagItem();
        return isProgressive(stream) && codec != null && codec.startsWith(codecPrefix)
                && itag != null && itag.getIndexEnd() > 0 && itag.getInitEnd() > 0;
    }

    private static boolean isProgressive(final Stream stream) {
        return stream.isUrl() && stream.getDeliveryMethod() == DeliveryMethod.PROGRESSIVE_HTTP;
    }

    private static boolean isHls(final Stream stream) {
        return stream.isUrl() && stream.getDeliveryMethod() == DeliveryMethod.HLS;
    }

    private static int heightOf(final VideoStream stream) {
        if (stream.getHeight() > 0) {
            return stream.getHeight();
        }
        // e.g. "720p60"
        final Matcher matcher = NUMBER.matcher(stream.getResolution());
        return matcher.find() ? Integer.parseInt(matcher.group()) : 0;
    }

    @Nullable
    private AudioStream choose(final List<AudioStream> streams) {
        if (streams.isEmpty()) {
            return null;
        }
        return streams.get(Math.max(0, audioChooser.applyAsInt(streams)));
    }

    private static <T> List<T> nonNull(@Nullable final List<T> list) {
        return list == null ? List.of() : list;
    }

    private CastMedia progressive(final Stream stream) {
        return media(CastMedia.Type.PROGRESSIVE,
                Objects.requireNonNull(stream.getFormat()).getMimeType(),
                stream.getContent(), List.of(), info.getDuration() * 1000);
    }

    private CastMedia hls(final String url) {
        return media(CastMedia.Type.HLS, CastMediaServer.HLS_CONTENT_TYPE, url, List.of(),
                info.getDuration() * 1000);
    }

    private CastMedia media(final CastMedia.Type type,
                            final String contentType,
                            @Nullable final String url,
                            final List<CastMedia.Track> tracks,
                            final long durationMs) {
        return new CastMedia(type, contentType, url, tracks,
                Objects.requireNonNullElse(info.getName(), ""),
                Objects.requireNonNullElse(info.getUploaderName(), ""),
                thumbnailUrl, Math.max(0, durationMs),
                StreamTypeUtil.isLiveStream(info.getStreamType()));
    }
}
