package org.schabi.newpipe.player.cast;

import static org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper.getVisionOsUserAgent;
import static org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper.isVisionOsStreamingUrl;
import static org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper.isWebStreamingUrl;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.schabi.newpipe.DownloaderImpl;
import org.schabi.newpipe.player.datasource.YoutubeHttpDataSource;

import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Requests streams for {@link CastMediaServer} in the same way as they are requested by the player.
 * For YouTube this has to be kept in sync with {@link YoutubeHttpDataSource}.
 */
final class StreamUpstream implements CastMediaServer.Upstream {
    private static final int TIMEOUT_MS = 20_000;
    private static final String YOUTUBE_BASE_URL = "https://www.youtube.com";
    private static final byte[] YOUTUBE_POST_BODY = {0x78, 0};

    @NonNull
    @Override
    public HttpURLConnection open(@NonNull final String url, @Nullable final String range)
            throws IOException {
        final URL parsedUrl = new URL(url);
        final HttpURLConnection connection = (HttpURLConnection) parsedUrl.openConnection();
        connection.setConnectTimeout(TIMEOUT_MS);
        connection.setReadTimeout(TIMEOUT_MS);
        // positions in the file would be meaningless if it was compressed
        connection.setRequestProperty("Accept-Encoding", "identity");
        connection.setRequestProperty("User-Agent", DownloaderImpl.USER_AGENT);
        if (range != null) {
            connection.setRequestProperty("Range", range);
        }

        if (parsedUrl.getHost().endsWith(".googlevideo.com")
                && parsedUrl.getPath().startsWith("/videoplayback")) {
            prepareYoutubeRequest(connection, url);
        }
        return connection;
    }

    private static void prepareYoutubeRequest(final HttpURLConnection connection,
                                              final String url) throws IOException {
        if (isWebStreamingUrl(url)) {
            connection.setRequestProperty("Origin", YOUTUBE_BASE_URL);
            connection.setRequestProperty("Referer", YOUTUBE_BASE_URL);
            connection.setRequestProperty("Sec-Fetch-Dest", "empty");
            connection.setRequestProperty("Sec-Fetch-Mode", "cors");
            connection.setRequestProperty("Sec-Fetch-Site", "cross-site");
        }
        connection.setRequestProperty("TE", "trailers");
        if (isVisionOsStreamingUrl(url)) {
            connection.setRequestProperty("User-Agent", getVisionOsUserAgent(null));
        }

        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setFixedLengthStreamingMode(YOUTUBE_POST_BODY.length);
        try (OutputStream out = connection.getOutputStream()) {
            out.write(YOUTUBE_POST_BODY);
        }
    }
}
