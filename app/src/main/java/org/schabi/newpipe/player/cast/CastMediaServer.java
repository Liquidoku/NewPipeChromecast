package org.schabi.newpipe.player.cast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.MalformedURLException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A minimal HTTP server from which a Cast device gets the media.
 *
 * <p>
 * The device can't be told to fetch the streams directly from the services: many streams, such as
 * those of YouTube, only work with specific headers and from the IP address they were requested
 * from, and playing DASH and HLS requires CORS headers. Also, YouTube only offers high resolutions
 * as separate files for video and audio, so a DASH manifest which joins them has to be served.
 * </p>
 *
 * <p>
 * The server is only bound to the network interface which is used to talk to the Cast device, and
 * every path contains a random secret, so that it can't be (ab)used by others in the network.
 * </p>
 */
final class CastMediaServer implements Closeable {
    /** Opens connections to the services on behalf of the Cast device. */
    interface Upstream {
        /**
         * @param url   the URL to request
         * @param range the value of the {@code Range} header, or {@code null} to not send it
         * @return a connection from which the response can be read
         */
        @NonNull
        HttpURLConnection open(@NonNull String url, @Nullable String range) throws IOException;
    }

    static final String DASH_CONTENT_TYPE = "application/dash+xml";
    static final String HLS_CONTENT_TYPE = "application/x-mpegurl";

    private static final int CLIENT_TIMEOUT_MS = 60_000;
    private static final int MAX_HEADER_LINES = 100;
    private static final int MAX_PLAYLIST_BYTES = 16 * 1024 * 1024;
    private static final Pattern HLS_URI_ATTRIBUTE = Pattern.compile("URI=\"([^\"]*)\"");

    private final Upstream upstream;
    private final ServerSocket serverSocket;
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    private final String secret = new BigInteger(128, new SecureRandom()).toString(16);
    private final CastMedia media;

    /**
     * Starts the server.
     *
     * @param address  the address to listen on, which has to be reachable by the Cast device
     * @param media    the media to serve
     * @param upstream used to fetch the media
     */
    CastMediaServer(@NonNull final InetAddress address,
                    @NonNull final CastMedia media,
                    @NonNull final Upstream upstream) throws IOException {
        this.media = media;
        this.upstream = upstream;
        serverSocket = new ServerSocket(0, 50, address);
        executor.execute(this::acceptClients);
    }

    /**
     * @return the URL which has to be loaded by the Cast device
     */
    @NonNull
    String getMediaUrl() {
        final InetAddress address = serverSocket.getInetAddress();
        String host = address.getHostAddress();
        if (address instanceof Inet6Address) {
            // the scope is only meaningful on this device
            host = "[" + host.replaceFirst("%.*", "") + "]";
        }
        final String base = "http://" + host + ":" + serverSocket.getLocalPort();
        switch (media.type) {
            case DASH:
                return base + "/" + secret + "/manifest.mpd";
            case HLS:
                return base + proxyPath('p', media.url);
            default:
                return base + proxyPath('f', media.url);
        }
    }

    @Override
    public void close() {
        closeQuietly(serverSocket);
        clients.forEach(CastMediaServer::closeQuietly);
        executor.shutdownNow();
    }

    private void acceptClients() {
        while (!serverSocket.isClosed()) {
            try {
                final Socket client = serverSocket.accept();
                clients.add(client);
                executor.execute(() -> handleClient(client));
            } catch (final IOException | RuntimeException e) {
                // either the server was closed, or a single client failed
            }
        }
    }

    private void handleClient(final Socket client) {
        try (client) {
            client.setSoTimeout(CLIENT_TIMEOUT_MS);
            final BufferedReader reader = new BufferedReader(new InputStreamReader(
                    client.getInputStream(), StandardCharsets.ISO_8859_1));
            final String requestLine = reader.readLine();
            if (requestLine == null) {
                return;
            }

            String range = null;
            for (int i = 0; i < MAX_HEADER_LINES; i++) {
                final String line = reader.readLine();
                if (line == null || line.isEmpty()) {
                    break;
                }
                if (line.regionMatches(true, 0, "Range:", 0, 6)) {
                    range = line.substring(6).trim();
                }
            }

            final String[] parts = requestLine.split(" ");
            if (parts.length >= 2) {
                respond(client.getOutputStream(), parts[0], parts[1], range);
            }
        } catch (final IOException | RuntimeException e) {
            // Devices abort requests all the time, e.g. when seeking. If something is really wrong
            // the device will notice and report that the playback failed.
        } finally {
            clients.remove(client);
        }
    }

    private void respond(final OutputStream out,
                         final String method,
                         final String path,
                         @Nullable final String range) throws IOException {
        final String prefix = "/" + secret + "/";
        if (!path.startsWith(prefix)) {
            sendHeaders(out, 404, null, 0, null);
            return;
        }
        if (method.equals("OPTIONS")) {
            sendHeaders(out, 204, null, -1, null);
            return;
        }
        final boolean head = method.equals("HEAD");
        if (!head && !method.equals("GET")) {
            sendHeaders(out, 405, null, 0, null);
            return;
        }

        final String resource = path.substring(prefix.length());
        if (resource.equals("manifest.mpd")) {
            sendText(out, createDashManifest(), DASH_CONTENT_TYPE, head);
        } else if (resource.startsWith("f/") || resource.startsWith("p/")) {
            final String url = decodeUrl(resource.substring(2));
            try {
                if (resource.charAt(0) == 'p') {
                    proxyHlsPlaylist(out, url, head);
                } else {
                    proxyFile(out, url, range, head);
                }
            } catch (final UpstreamException e) {
                sendHeaders(out, 502, null, 0, null);
            }
        } else {
            sendHeaders(out, 404, null, 0, null);
        }
    }

    private void proxyFile(final OutputStream out,
                           final String url,
                           @Nullable final String range,
                           final boolean head) throws IOException, UpstreamException {
        final HttpURLConnection connection = connect(url, range);
        try {
            final int code = connection.getResponseCode();
            if (code >= 400) {
                sendHeaders(out, code, null, 0, null);
                return;
            }

            // the services sometimes report generic types, so trust the extracted type instead
            final String type = media.type == CastMedia.Type.PROGRESSIVE
                    ? media.contentType : connection.getContentType();
            final String length = connection.getHeaderField("Content-Length");
            sendHeaders(out, code, type, length == null ? -1 : Long.parseLong(length),
                    connection.getHeaderField("Content-Range"));
            if (!head) {
                try (InputStream in = connection.getInputStream()) {
                    copy(in, out, Long.MAX_VALUE);
                }
            }
        } finally {
            connection.disconnect();
        }
    }

    private void proxyHlsPlaylist(final OutputStream out,
                                  final String url,
                                  final boolean head) throws IOException, UpstreamException {
        final HttpURLConnection connection = connect(url, null);
        try {
            final int code = connection.getResponseCode();
            if (code >= 400) {
                sendHeaders(out, code, null, 0, null);
                return;
            }
            final ByteArrayOutputStream playlist = new ByteArrayOutputStream();
            try (InputStream in = connection.getInputStream()) {
                copy(in, playlist, MAX_PLAYLIST_BYTES);
            }
            // relative URLs are relative to the URL after redirects
            sendText(out, rewriteHlsPlaylist(playlist.toString("UTF-8"),
                    connection.getURL()), HLS_CONTENT_TYPE, head);
        } finally {
            connection.disconnect();
        }
    }

    private HttpURLConnection connect(final String url, @Nullable final String range)
            throws UpstreamException {
        HttpURLConnection connection = null;
        try {
            connection = upstream.open(url, range);
            connection.getResponseCode(); // make sure that the connection was really established
            return connection;
        } catch (final IOException e) {
            if (connection != null) {
                connection.disconnect();
            }
            throw new UpstreamException(e);
        }
    }

    /**
     * Makes everything that is referenced by a playlist go through this server.
     *
     * @param playlist the content of the playlist
     * @param base     the URL of the playlist
     * @return the content of the playlist to send to the device
     */
    @NonNull
    String rewriteHlsPlaylist(@NonNull final String playlist, @NonNull final URL base) {
        final StringBuilder result = new StringBuilder(playlist.length() * 2);
        // the URL of a variant playlist is in the line after the tag that describes it
        boolean nextIsPlaylist = false;
        for (final String line : playlist.split("\r?\n")) {
            if (line.startsWith("#")) {
                if (line.startsWith("#EXT-X-STREAM-INF")) {
                    nextIsPlaylist = true;
                }
                final char kind = line.startsWith("#EXT-X-MEDIA:")
                        || line.startsWith("#EXT-X-I-FRAME-STREAM-INF") ? 'p' : 'f';
                final Matcher matcher = HLS_URI_ATTRIBUTE.matcher(line);
                final StringBuffer rewritten = new StringBuffer();
                while (matcher.find()) {
                    final String path = proxyUri(kind, base, matcher.group(1));
                    matcher.appendReplacement(rewritten,
                            Matcher.quoteReplacement("URI=\"" + path + "\""));
                }
                result.append(matcher.appendTail(rewritten));
            } else if (!line.trim().isEmpty()) {
                result.append(proxyUri(nextIsPlaylist ? 'p' : 'f', base, line.trim()));
                nextIsPlaylist = false;
            }
            result.append('\n');
        }
        return result.toString();
    }

    private String proxyUri(final char kind, final URL base, final String uri) {
        try {
            final String resolved = new URL(base, uri).toString();
            if (resolved.startsWith("http")) {
                return proxyPath(kind, resolved);
            }
        } catch (final MalformedURLException e) {
            // e.g. "data:" URIs and keys of DRM systems, which have to be kept as they are
        }
        return uri;
    }

    /**
     * Describes the tracks of {@link #media} such that the device can choose between all video
     * tracks depending on the quality of its connection.
     *
     * @return the content of the manifest
     */
    @NonNull
    String createDashManifest() {
        final StringBuilder mpd = new StringBuilder();
        mpd.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
                .append("<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\"")
                .append(" profiles=\"urn:mpeg:dash:profile:isoff-on-demand:2011\"")
                .append(" type=\"static\" minBufferTime=\"PT2S\" mediaPresentationDuration=\"PT")
                .append(String.format(Locale.ROOT, "%.3f", media.durationMs / 1000.0))
                .append("S\">\n<Period>\n");
        appendAdaptationSet(mpd, true);
        appendAdaptationSet(mpd, false);
        return mpd.append("</Period>\n</MPD>\n").toString();
    }

    private void appendAdaptationSet(final StringBuilder mpd, final boolean video) {
        final String contentType = video ? "video" : "audio";
        mpd.append("<AdaptationSet contentType=\"").append(contentType)
                .append("\" mimeType=\"").append(contentType).append("/mp4\"")
                .append(" subsegmentAlignment=\"true\" subsegmentStartsWithSAP=\"1\">\n");
        for (int i = 0; i < media.tracks.size(); i++) {
            final CastMedia.Track track = media.tracks.get(i);
            if (track.video != video) {
                continue;
            }
            mpd.append("<Representation id=\"").append(i)
                    .append("\" bandwidth=\"").append(track.bitrate)
                    .append("\" codecs=\"").append(track.codec).append('"');
            if (video) {
                mpd.append(" width=\"").append(track.width)
                        .append("\" height=\"").append(track.height).append('"');
            }
            mpd.append("><BaseURL>").append(proxyPath('f', track.url)).append("</BaseURL>")
                    .append("<SegmentBase indexRange=\"").append(track.indexStart)
                    .append('-').append(track.indexEnd)
                    .append("\"><Initialization range=\"").append(track.initStart)
                    .append('-').append(track.initEnd)
                    .append("\"/></SegmentBase></Representation>\n");
        }
        mpd.append("</AdaptationSet>\n");
    }

    /**
     * The original URL is encoded in the path, so that nothing has to be remembered about the
     * possibly endless amount of segments of a livestream.
     *
     * @param kind 'p' for HLS playlists, 'f' for all other files
     * @param url  the original URL
     * @return the absolute path on this server
     */
    private String proxyPath(final char kind, final String url) {
        // java.util.Base64 is not available on all supported Android versions
        final String hex = String.format("%x",
                new BigInteger(1, url.getBytes(StandardCharsets.UTF_8)));
        return "/" + secret + "/" + kind + "/" + hex;
    }

    private static String decodeUrl(final String hex) {
        return new String(new BigInteger(hex, 16).toByteArray(), StandardCharsets.UTF_8);
    }

    private static void sendText(final OutputStream out,
                                 final String text,
                                 final String contentType,
                                 final boolean head) throws IOException {
        final byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        sendHeaders(out, 200, contentType, bytes.length, null);
        if (!head) {
            out.write(bytes);
            out.flush();
        }
    }

    private static void sendHeaders(final OutputStream out,
                                    final int code,
                                    @Nullable final String contentType,
                                    final long contentLength,
                                    @Nullable final String contentRange) throws IOException {
        final StringBuilder headers = new StringBuilder("HTTP/1.1 ").append(code).append(" -\r\n")
                .append("Connection: close\r\n")
                .append("Accept-Ranges: bytes\r\n")
                .append("Cache-Control: no-store\r\n")
                .append("Access-Control-Allow-Origin: *\r\n")
                .append("Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n")
                .append("Access-Control-Allow-Headers: *, Range, Content-Type\r\n")
                .append("Access-Control-Expose-Headers: Content-Length, Content-Range\r\n")
                // needed by Chromium when a public website accesses a device in the local network
                .append("Access-Control-Allow-Private-Network: true\r\n");
        if (contentType != null) {
            headers.append("Content-Type: ").append(contentType).append("\r\n");
        }
        if (contentLength >= 0) {
            headers.append("Content-Length: ").append(contentLength).append("\r\n");
        }
        if (contentRange != null) {
            headers.append("Content-Range: ").append(contentRange).append("\r\n");
        }
        out.write(headers.append("\r\n").toString().getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    private static void copy(final InputStream in, final OutputStream out, final long limit)
            throws IOException {
        final byte[] buffer = new byte[64 * 1024];
        long total = 0;
        int read = in.read(buffer);
        while (read != -1) {
            total += read;
            if (total > limit) {
                throw new IOException("Response is too big");
            }
            out.write(buffer, 0, read);
            read = in.read(buffer);
        }
        out.flush();
    }

    private static void closeQuietly(final Closeable closeable) {
        try {
            closeable.close();
        } catch (final IOException e) {
            // there is nothing left to do
        }
    }

    /** The service could not be reached, as opposed to the Cast device closing its connection. */
    private static final class UpstreamException extends Exception {
        UpstreamException(final Throwable cause) {
            super(cause);
        }
    }
}
