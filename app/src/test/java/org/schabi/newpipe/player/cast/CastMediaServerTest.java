package org.schabi.newpipe.player.cast;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

public class CastMediaServerTest {
    private static final byte[] FILE = "0123456789".getBytes(StandardCharsets.UTF_8);
    private static final String PLAYLIST = "#EXTM3U\n"
            + "#EXT-X-MEDIA:TYPE=AUDIO,URI=\"audio.m3u8\",NAME=\"a\"\n"
            + "#EXT-X-STREAM-INF:BANDWIDTH=1,AUDIO=\"a\"\n"
            + "variant.m3u8?x=1&y=2\n"
            + "#EXTINF:5,\n"
            + "https://cdn.example/segment.ts\n";

    private CastMediaServer server;
    private volatile String lastUrl;
    private volatile String lastRange;

    @Before
    public void setUp() {
        lastUrl = null;
        lastRange = null;
    }

    @After
    public void tearDown() {
        if (server != null) {
            server.close();
        }
    }

    private void start(final CastMedia.Type type, final String url, final CastMedia.Track... tracks)
            throws IOException {
        server = new CastMediaServer(InetAddress.getLoopbackAddress(),
                new CastMedia(type, "video/mp4", url, List.of(tracks), "", "", null, 12_345, false),
                (requestedUrl, range) -> {
                    lastUrl = requestedUrl;
                    lastRange = range;
                    if (requestedUrl.contains("unreachable")) {
                        throw new IOException();
                    }
                    return new FakeConnection(requestedUrl, range);
                });
    }

    private static HttpURLConnection request(final String url, final String range)
            throws IOException {
        final HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        if (range != null) {
            connection.setRequestProperty("Range", range);
        }
        return connection;
    }

    @Test
    public void passesRangesThrough() throws IOException {
        start(CastMedia.Type.PROGRESSIVE, "https://example.com/ä?a=b&c=d");
        final HttpURLConnection connection = request(server.getMediaUrl(), "bytes=2-4");
        assertEquals(206, connection.getResponseCode());
        assertEquals("bytes 2-4/10", connection.getHeaderField("Content-Range"));
        assertEquals("video/mp4", connection.getContentType());
        assertEquals("*", connection.getHeaderField("Access-Control-Allow-Origin"));
        assertArrayEquals("234".getBytes(StandardCharsets.UTF_8),
                connection.getInputStream().readAllBytes());
        assertEquals("https://example.com/ä?a=b&c=d", lastUrl);
        assertEquals("bytes=2-4", lastRange);
    }

    @Test
    public void requiresSecretInPath() throws IOException {
        start(CastMedia.Type.PROGRESSIVE, "https://example.com/");
        final URL url = new URL(server.getMediaUrl());
        final String guess = url.getPath().replaceFirst("^/[^/]+", "/secret");
        assertEquals(404, request("http://" + url.getAuthority() + guess, null).getResponseCode());
        assertEquals(404, request("http://" + url.getAuthority() + "/", null).getResponseCode());
        assertNull(lastUrl);
    }

    @Test
    public void reportsUnreachableUpstream() throws IOException {
        start(CastMedia.Type.PROGRESSIVE, "https://unreachable.example/");
        assertEquals(502, request(server.getMediaUrl(), null).getResponseCode());
    }

    @Test
    public void rewritesHlsPlaylists() throws IOException {
        start(CastMedia.Type.HLS, "https://example.com/dir/master.m3u8");
        final HttpURLConnection connection = request(server.getMediaUrl(), null);
        assertEquals(CastMediaServer.HLS_CONTENT_TYPE, connection.getContentType());
        final String[] lines = new String(connection.getInputStream().readAllBytes(),
                StandardCharsets.UTF_8).split("\n");

        assertEquals("#EXTM3U", lines[0]);
        assertTrue(lines[1].endsWith("\",NAME=\"a\""));
        assertEquals("#EXTINF:5,", lines[4]);

        final URI base = URI.create(server.getMediaUrl());
        final String audio = lines[1].replaceAll(".*URI=\"([^\"]*)\".*", "$1");
        assertProxies("https://example.com/dir/audio.m3u8", true, base.resolve(audio));
        assertProxies("https://example.com/dir/variant.m3u8?x=1&y=2", true, base.resolve(lines[3]));
        assertProxies("https://cdn.example/segment.ts", false, base.resolve(lines[5]));
    }

    private void assertProxies(final String url, final boolean playlist, final URI proxied)
            throws IOException {
        assertEquals(playlist, proxied.getPath().contains("/p/"));
        assertEquals(200, request(proxied.toString(), null).getResponseCode());
        assertEquals(url, lastUrl);
    }

    @Test
    public void keepsNonHttpUris() throws IOException {
        start(CastMedia.Type.HLS, "https://example.com/master.m3u8");
        final String key = "#EXT-X-KEY:METHOD=AES-128,URI=\"data:text/plain;base64,AA==\"\n";
        assertEquals(key, server.rewriteHlsPlaylist(key, new URL("https://example.com/")));
    }

    @Test
    public void joinsVideoAndAudioInDashManifest() throws IOException {
        start(CastMedia.Type.DASH, null,
                new CastMedia.Track("https://example.com/v?a&b", true, "avc1.640028", 4_000_000,
                        1920, 1080, 0, 740, 741, 2000),
                new CastMedia.Track("https://example.com/a", false, "mp4a.40.2", 128_000,
                        0, 0, 0, 722, 723, 1000));
        final HttpURLConnection connection = request(server.getMediaUrl(), null);
        assertEquals(CastMediaServer.DASH_CONTENT_TYPE, connection.getContentType());
        final String mpd = new String(connection.getInputStream().readAllBytes(),
                StandardCharsets.UTF_8);

        assertTrue(mpd.contains("mediaPresentationDuration=\"PT12.345S\""));
        assertTrue(mpd.contains("codecs=\"avc1.640028\" width=\"1920\" height=\"1080\""));
        assertTrue(mpd.contains("<SegmentBase indexRange=\"741-2000\">"
                + "<Initialization range=\"0-740\"/></SegmentBase>"));
        assertTrue(mpd.contains("indexRange=\"723-1000\""));
        // the URLs contain characters that have a special meaning in XML
        assertFalse(mpd.contains("example.com"));
    }

    /** Behaves like a server which has {@link #PLAYLIST} at *.m3u8 and otherwise {@link #FILE}. */
    private static final class FakeConnection extends HttpURLConnection {
        private final byte[] content;
        private final String contentRange;

        FakeConnection(final String url, final String range) throws IOException {
            super(new URL(url));
            if (url.contains(".m3u8")) {
                content = PLAYLIST.getBytes(StandardCharsets.UTF_8);
                contentRange = null;
            } else if (range != null) {
                final String[] bounds = range.replace("bytes=", "").split("-");
                final int start = Integer.parseInt(bounds[0]);
                final int end = Integer.parseInt(bounds[1]);
                content = Arrays.copyOfRange(FILE, start, end + 1);
                contentRange = "bytes " + start + "-" + end + "/" + FILE.length;
            } else {
                content = FILE;
                contentRange = null;
            }
        }

        @Override
        public int getResponseCode() {
            return contentRange == null ? 200 : 206;
        }

        @Override
        public String getHeaderField(final String name) {
            switch (name) {
                case "Content-Length":
                    return Integer.toString(content.length);
                case "Content-Range":
                    return contentRange;
                default:
                    return null;
            }
        }

        @Override
        public String getContentType() {
            return "application/octet-stream";
        }

        @Override
        public InputStream getInputStream() {
            return new ByteArrayInputStream(content);
        }

        @Override
        public void connect() {
        }

        @Override
        public void disconnect() {
        }

        @Override
        public boolean usingProxy() {
            return false;
        }
    }
}
