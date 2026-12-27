package org.schabi.newpipe.player.cast;

import android.annotation.SuppressLint;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.grack.nanojson.JsonArray;
import com.grack.nanojson.JsonObject;
import com.grack.nanojson.JsonParser;
import com.grack.nanojson.JsonParserException;
import com.grack.nanojson.JsonWriter;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Plays a single {@link CastMedia} on a Cast device, using the default media receiver app that is
 * available on every device. The session ends when {@link CastStatus.State#isTerminal()}.
 *
 * <p>
 * All methods return immediately. The status listener is called on background threads.
 * </p>
 */
final class CastSession implements Closeable {
    static final int DEFAULT_PORT = 8009;

    /** The app ID of Google's default media receiver. */
    private static final String APP_ID = "CC1AD845";

    private static final String SENDER = "sender-0";
    /** The destination for messages which are meant for the device rather than for an app. */
    private static final String PLATFORM = "receiver-0";

    private static final String NS_CONNECTION = "urn:x-cast:com.google.cast.tp.connection";
    private static final String NS_HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat";
    private static final String NS_RECEIVER = "urn:x-cast:com.google.cast.receiver";
    private static final String NS_MEDIA = "urn:x-cast:com.google.cast.media";

    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int HEARTBEAT_INTERVAL_MS = 5_000;
    /** The device answers every heartbeat, so it must be gone if nothing is received for long. */
    private static final int READ_TIMEOUT_MS = 4 * HEARTBEAT_INTERVAL_MS;

    private final InetAddress address;
    private final int port;
    private final CastMedia media;
    private final long startPositionMs;
    private final CastMediaServer.Upstream upstream;
    private final Consumer<CastStatus> listener;

    /** Everything is sent from here, since networking is not allowed on the main thread. */
    private final ScheduledExecutorService sender = Executors.newSingleThreadScheduledExecutor();

    // The fields below are guarded by "this"
    private CastStatus status;
    @Nullable
    private Socket socket;
    @Nullable
    private CastMediaServer server;
    /** Identifies the running receiver app as destination for messages. */
    @Nullable
    private String transportId;
    @Nullable
    private String appSessionId;
    /** Identifies our media in the receiver app, or -1 if it was not loaded yet. */
    private int mediaSessionId = -1;
    private int loadRequestId = -1;
    private int lastRequestId = 0;

    CastSession(@NonNull final InetAddress address,
                final int port,
                @NonNull final CastMedia media,
                final long startPositionMs,
                @NonNull final CastMediaServer.Upstream upstream,
                @NonNull final Consumer<CastStatus> listener) {
        this.address = address;
        this.port = port;
        this.media = media;
        this.startPositionMs = media.live ? 0 : startPositionMs;
        this.upstream = upstream;
        this.listener = listener;
        this.status = new CastStatus(CastStatus.State.CONNECTING, this.startPositionMs,
                media.live ? 0 : media.durationMs, 1);
    }

    void start() {
        final Thread thread = new Thread(this::run, "CastSession");
        thread.setDaemon(true);
        thread.start();
    }

    @NonNull
    synchronized CastStatus getStatus() {
        return status;
    }

    void play() {
        sendMediaCommand(new JsonObject(), "PLAY");
    }

    void pause() {
        sendMediaCommand(new JsonObject(), "PAUSE");
    }

    void seekTo(final long positionMs) {
        final CastStatus old;
        synchronized (this) {
            if (mediaSessionId == -1) {
                return; // not loaded yet
            }
            old = status;
        }
        final JsonObject request = new JsonObject();
        request.put("currentTime", positionMs / 1000.0);
        sendMediaCommand(request, "SEEK");
        // Don't wait for the device, so that seeking multiple times in a row adds up
        updateStatus(new CastStatus(old.state, positionMs, old.durationMs, old.volume));
    }

    /**
     * Seeks relative to the current position.
     *
     * @param offsetMs by how much to seek forward, or backward if negative
     */
    void seekBy(final long offsetMs) {
        final CastStatus current = getStatus();
        if (current.durationMs > 0) { // otherwise it's a livestream
            seekTo(Math.max(0, Math.min(current.durationMs, current.getPositionMs() + offsetMs)));
        }
    }

    void setVolume(final double volume) {
        final JsonObject level = new JsonObject();
        level.put("level", Math.max(0, Math.min(1, volume)));
        final JsonObject request = new JsonObject();
        request.put("volume", level);
        sendRequest(PLATFORM, NS_RECEIVER, "SET_VOLUME", request);
    }

    /** Stops the playback on the device and ends the session. */
    @Override
    public void close() {
        synchronized (this) {
            if (status.state.isTerminal()) {
                return;
            }
            if (appSessionId != null) {
                final JsonObject request = new JsonObject();
                request.put("sessionId", appSessionId);
                sendRequest(PLATFORM, NS_RECEIVER, "STOP", request);
            }
        }
        end(CastStatus.State.STOPPED);
    }

    private void run() {
        try {
            final Socket connected = connect();
            synchronized (this) {
                if (status.state.isTerminal()) { // closed in the meantime
                    connected.close();
                    return;
                }
                socket = connected;
                // The address of our side of the connection is by definition in the same network
                // as the device, while there could be other addresses, e.g. of mobile data.
                server = new CastMediaServer(connected.getLocalAddress(), media, upstream);
            }

            sendConnect(PLATFORM);
            sender.scheduleWithFixedDelay(() -> send(PLATFORM, NS_HEARTBEAT, message("PING")),
                    0, HEARTBEAT_INTERVAL_MS, TimeUnit.MILLISECONDS);
            final JsonObject launch = new JsonObject();
            launch.put("appId", APP_ID);
            sendRequest(PLATFORM, NS_RECEIVER, "LAUNCH", launch);

            final DataInputStream in = new DataInputStream(connected.getInputStream());
            while (!getStatus().state.isTerminal()) {
                handle(CastMessage.readFrom(in));
            }
        } catch (final IOException | GeneralSecurityException | RejectedExecutionException e) {
            // does nothing if the connection was closed on purpose
            end(CastStatus.State.CONNECTION_FAILED);
        }
    }

    private Socket connect() throws IOException, GeneralSecurityException {
        final SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[]{new CastTrustManager()}, new SecureRandom());

        final Socket plainSocket = new Socket();
        try {
            plainSocket.connect(new InetSocketAddress(address, port), CONNECT_TIMEOUT_MS);
            plainSocket.setSoTimeout(READ_TIMEOUT_MS);
            final SSLSocket sslSocket = (SSLSocket) context.getSocketFactory()
                    .createSocket(plainSocket, address.getHostAddress(), port, true);
            sslSocket.startHandshake();
            return sslSocket;
        } catch (final IOException e) {
            plainSocket.close();
            throw e;
        }
    }

    private void handle(final CastMessage message) {
        final JsonObject payload;
        try {
            payload = JsonParser.object().from(message.payload);
        } catch (final JsonParserException e) {
            return; // binary or for something that we don't know about
        }

        final String type = payload.getString("type", "");
        switch (message.namespace) {
            case NS_HEARTBEAT:
                if (type.equals("PING")) {
                    send(message.source, NS_HEARTBEAT, message("PONG"));
                }
                break;
            case NS_CONNECTION:
                if (type.equals("CLOSE") && isFromApp(message)) {
                    end(CastStatus.State.STOPPED);
                }
                break;
            case NS_RECEIVER:
                if (type.equals("RECEIVER_STATUS")) {
                    handleReceiverStatus(payload.getObject("status", new JsonObject()));
                } else if (type.equals("LAUNCH_ERROR")) {
                    end(CastStatus.State.PLAYBACK_FAILED);
                }
                break;
            case NS_MEDIA:
                if (isFromApp(message)) {
                    handleMediaMessage(type, payload);
                }
                break;
            default:
                break;
        }
    }

    private synchronized boolean isFromApp(final CastMessage message) {
        return message.source.equals(transportId);
    }

    private void handleReceiverStatus(final JsonObject receiverStatus) {
        final double volume = receiverStatus.getObject("volume", new JsonObject())
                .getDouble("level", -1);
        if (volume >= 0) {
            updateStatus(getStatus().withVolume(volume));
        }

        JsonObject app = null;
        for (final Object item : receiverStatus.getArray("applications", new JsonArray())) {
            if (item instanceof JsonObject
                    && APP_ID.equals(((JsonObject) item).getString("appId"))) {
                app = (JsonObject) item;
            }
        }

        final String newTransportId = app == null ? null : app.getString("transportId");
        synchronized (this) {
            if (transportId == null) {
                if (newTransportId == null) {
                    return; // still launching
                }
                transportId = newTransportId;
                appSessionId = app.getString("sessionId");
            } else if (transportId.equals(newTransportId)) {
                return;
            } else {
                // the app was closed or replaced by another one, there is nothing to be stopped
                appSessionId = null;
                end(CastStatus.State.STOPPED);
                return;
            }
        }
        sendConnect(newTransportId);
        load(newTransportId);
    }

    private void load(final String destination) {
        final JsonObject metadata = new JsonObject();
        metadata.put("metadataType", 0); // generic
        metadata.put("title", media.title);
        metadata.put("subtitle", media.subtitle);
        if (media.thumbnailUrl != null) {
            final JsonObject image = new JsonObject();
            image.put("url", media.thumbnailUrl);
            final JsonArray images = new JsonArray();
            images.add(image);
            metadata.put("images", images);
        }

        final JsonObject mediaInformation = new JsonObject();
        synchronized (this) {
            if (server == null) {
                return; // closed in the meantime
            }
            mediaInformation.put("contentId", server.getMediaUrl());
        }
        mediaInformation.put("contentType", media.contentType);
        mediaInformation.put("streamType", media.live ? "LIVE" : "BUFFERED");
        mediaInformation.put("metadata", metadata);
        if (!media.live && media.durationMs > 0) {
            mediaInformation.put("duration", media.durationMs / 1000.0);
        }

        final JsonObject request = new JsonObject();
        request.put("media", mediaInformation);
        request.put("autoplay", true);
        if (startPositionMs > 0) {
            request.put("currentTime", startPositionMs / 1000.0);
        }
        synchronized (this) {
            loadRequestId = sendRequest(destination, NS_MEDIA, "LOAD", request);
        }
    }

    private void handleMediaMessage(final String type, final JsonObject payload) {
        switch (type) {
            case "MEDIA_STATUS":
                for (final Object item : payload.getArray("status", new JsonArray())) {
                    if (item instanceof JsonObject) {
                        handleMediaStatus((JsonObject) item, payload.getInt("requestId", 0));
                    }
                }
                break;
            case "LOAD_FAILED":
            case "LOAD_CANCELLED":
                end(CastStatus.State.PLAYBACK_FAILED);
                break;
            case "INVALID_REQUEST":
                synchronized (this) {
                    if (payload.getInt("requestId", 0) != loadRequestId) {
                        return; // e.g. seeking is not supported, which is not a problem
                    }
                }
                end(CastStatus.State.PLAYBACK_FAILED);
                break;
            default:
                break;
        }
    }

    private void handleMediaStatus(final JsonObject mediaStatus, final int requestId) {
        final int newMediaSessionId = mediaStatus.getInt("mediaSessionId", -1);
        synchronized (this) {
            if (mediaSessionId == -1) {
                // If the receiver app was already running it might still tell about its old media
                if (requestId != loadRequestId && !isStatusOfOurMedia(mediaStatus)) {
                    return;
                }
                mediaSessionId = newMediaSessionId;
            } else if (mediaSessionId != newMediaSessionId) {
                if (newMediaSessionId > mediaSessionId) {
                    // another sender loaded something else in the same app
                    appSessionId = null; // don't stop it
                    end(CastStatus.State.STOPPED);
                }
                return;
            }
        }

        final CastStatus.State state;
        switch (mediaStatus.getString("playerState", "")) {
            case "PLAYING":
                state = CastStatus.State.PLAYING;
                break;
            case "PAUSED":
                state = CastStatus.State.PAUSED;
                break;
            case "BUFFERING":
            case "LOADING":
                state = CastStatus.State.BUFFERING;
                break;
            case "IDLE":
                handleIdle(mediaStatus.getString("idleReason", ""));
                return;
            default:
                return;
        }

        // the duration is only sent if it changed
        final CastStatus old = getStatus();
        final double duration = media.live ? 0 : mediaStatus
                .getObject("media", new JsonObject()).getDouble("duration", 0);
        updateStatus(new CastStatus(state,
                (long) (mediaStatus.getDouble("currentTime", 0) * 1000),
                duration > 0 ? (long) (duration * 1000) : old.durationMs,
                old.volume));
    }

    private boolean isStatusOfOurMedia(final JsonObject mediaStatus) {
        return server != null && server.getMediaUrl().equals(mediaStatus
                .getObject("media", new JsonObject()).getString("contentId"));
    }

    private void handleIdle(final String reason) {
        switch (reason) {
            case "FINISHED":
                end(CastStatus.State.FINISHED);
                break;
            case "ERROR":
                end(CastStatus.State.PLAYBACK_FAILED);
                break;
            case "CANCELLED":
            case "INTERRUPTED":
                end(CastStatus.State.STOPPED);
                break;
            default:
                break; // the media is still being loaded
        }
    }

    private void updateStatus(final CastStatus newStatus) {
        synchronized (this) {
            if (status.state.isTerminal()) {
                return;
            }
            status = newStatus;
        }
        listener.accept(newStatus);
    }

    /**
     * Ends the session if it did not end yet.
     *
     * @param state the terminal state that describes why the session ended
     */
    private void end(final CastStatus.State state) {
        final Socket oldSocket;
        final CastMediaServer oldServer;
        synchronized (this) {
            if (status.state.isTerminal()) {
                return;
            }
            status = status.withState(state);
            oldSocket = socket;
            oldServer = server;
            socket = null;
            server = null;
        }

        // Close from the sender thread so that messages that are still queued get sent before.
        // The heartbeat is canceled by the shutdown.
        sender.execute(() -> {
            try {
                if (oldServer != null) {
                    oldServer.close();
                }
                if (oldSocket != null) {
                    oldSocket.close();
                }
            } catch (final IOException e) {
                // it's closed one way or the other
            }
        });
        sender.shutdown();
        listener.accept(getStatus());
    }

    private void sendMediaCommand(final JsonObject request, final String type) {
        final String destination;
        synchronized (this) {
            if (transportId == null || mediaSessionId == -1) {
                return;
            }
            destination = transportId;
            request.put("mediaSessionId", mediaSessionId);
        }
        sendRequest(destination, NS_MEDIA, type, request);
    }

    private void sendConnect(final String destination) {
        final JsonObject connect = message("CONNECT");
        connect.put("origin", new JsonObject());
        send(destination, NS_CONNECTION, connect);
    }

    private int sendRequest(final String destination,
                            final String namespace,
                            final String type,
                            final JsonObject request) {
        final int requestId;
        synchronized (this) {
            requestId = ++lastRequestId;
        }
        request.put("type", type);
        request.put("requestId", requestId);
        send(destination, namespace, request);
        return requestId;
    }

    private void send(final String destination, final String namespace, final JsonObject payload) {
        final byte[] frame = new CastMessage(SENDER, destination, namespace,
                JsonWriter.string(payload)).toFrame();
        final Socket currentSocket;
        synchronized (this) {
            currentSocket = socket;
        }
        if (currentSocket == null) {
            return;
        }
        try {
            sender.execute(() -> {
                try {
                    final OutputStream out = currentSocket.getOutputStream();
                    out.write(frame);
                    out.flush();
                } catch (final IOException e) {
                    end(CastStatus.State.CONNECTION_FAILED);
                }
            });
        } catch (final RejectedExecutionException e) {
            // the session ended in the meantime
        }
    }

    private static JsonObject message(final String type) {
        final JsonObject message = new JsonObject();
        message.put("type", type);
        return message;
    }

    /**
     * Cast devices use self-signed certificates which change regularly, so there is nothing they
     * could be checked against. Official senders authenticate devices with a proprietary challenge
     * instead. It is fine to skip this: the only thing the device gets to know is the media to
     * play. This must never be used for anything else than connecting to Cast devices.
     */
    @SuppressLint("CustomX509TrustManager")
    private static final class CastTrustManager implements X509TrustManager {
        @SuppressLint("TrustAllX509TrustManager")
        @Override
        public void checkClientTrusted(final X509Certificate[] chain, final String authType) {
            // see above
        }

        @SuppressLint("TrustAllX509TrustManager")
        @Override
        public void checkServerTrusted(final X509Certificate[] chain, final String authType) {
            // see above
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
