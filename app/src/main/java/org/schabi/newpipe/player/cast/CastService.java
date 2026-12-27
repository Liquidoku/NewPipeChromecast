package org.schabi.newpipe.player.cast;

import static androidx.media.app.NotificationCompat.MediaStyle;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.session.MediaController;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.view.Window;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.app.PendingIntentCompat;
import androidx.core.app.ServiceCompat;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.LifecycleOwner;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;
import androidx.lifecycle.Observer;

import org.schabi.newpipe.MainActivity;
import org.schabi.newpipe.R;

/**
 * Keeps the app and the network alive while something is being cast, since the Cast device gets
 * the media from {@link CastMediaServer}.
 */
public final class CastService extends Service {
    /** What is currently being cast. */
    static final class Cast {
        @NonNull final CastDiscovery.Device device;
        /** The URL of the page of the stream. */
        @NonNull final String streamUrl;
        @NonNull final CastMedia media;
        @NonNull final CastSession session;
        @NonNull final CastStatus status;

        private Cast(@NonNull final CastDiscovery.Device device,
                     @NonNull final String streamUrl,
                     @NonNull final CastMedia media,
                     @NonNull final CastSession session) {
            this.device = device;
            this.streamUrl = streamUrl;
            this.media = media;
            this.session = session;
            this.status = session.getStatus();
        }
    }

    /** By how much the buttons for seeking change the position. */
    static final int SEEK_OFFSET_MS = 30_000;

    private static final int NOTIFICATION_ID = 123_791;
    private static final String ACTION_PLAY_PAUSE = "org.schabi.newpipe.player.cast.PLAY_PAUSE";
    private static final String ACTION_REWIND = "org.schabi.newpipe.player.cast.REWIND";
    private static final String ACTION_FORWARD = "org.schabi.newpipe.player.cast.FORWARD";
    private static final String ACTION_STOP = "org.schabi.newpipe.player.cast.STOP";

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    /** The value is {@code null} while nothing is being cast. Only changed on the main thread. */
    private static final MutableLiveData<Cast> CURRENT = new MutableLiveData<>();

    /** Allows to control what is being cast, {@code null} while the service is not running. */
    private static final MutableLiveData<MediaController> CONTROLLER = new MutableLiveData<>();

    private final Observer<Cast> observer = this::onCastChanged;
    private CastMediaSession mediaSession;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    @NonNull
    static LiveData<Cast> getCurrent() {
        return CURRENT;
    }

    /**
     * Makes the volume keys control the Cast device while something is being cast and the window
     * is in the foreground. The system does this on its own, but only while the media is playing.
     *
     * @param owner  the owner of the window
     * @param window the window which receives the volume keys
     */
    public static void setupVolumeKeys(@NonNull final LifecycleOwner owner,
                                       @NonNull final Window window) {
        CONTROLLER.observe(owner, window::setMediaController);
    }

    /**
     * Starts to cast, and stops what is currently being cast. Has to be called on the main thread
     * while the app is in the foreground.
     *
     * @param context         any context
     * @param device          the device to cast to
     * @param streamUrl       the URL of the page of the stream
     * @param media           what to cast
     * @param startPositionMs the position from which to start
     */
    static void start(@NonNull final Context context,
                      @NonNull final CastDiscovery.Device device,
                      @NonNull final String streamUrl,
                      @NonNull final CastMedia media,
                      final long startPositionMs) {
        final Context appContext = context.getApplicationContext();
        final Cast previous = CURRENT.getValue();

        final CastSession[] session = new CastSession[1];
        session[0] = new CastSession(device.address, device.port, media, startPositionMs,
                new StreamUpstream(), status -> MAIN_HANDLER.post(() ->
                        onStatusChanged(appContext, session[0], status)));
        CURRENT.setValue(new Cast(device, streamUrl, media, session[0]));
        if (previous != null) {
            previous.session.close();
        }

        ContextCompat.startForegroundService(appContext,
                new Intent(appContext, CastService.class));
        session[0].start();
    }

    private static void onStatusChanged(final Context appContext,
                                        final CastSession session,
                                        final CastStatus status) {
        final Cast current = CURRENT.getValue();
        if (current == null || current.session != session) {
            return; // replaced in the meantime
        }

        if (status.state == CastStatus.State.CONNECTION_FAILED) {
            Toast.makeText(appContext, appContext.getString(R.string.cast_connection_failed,
                    current.device.name), Toast.LENGTH_LONG).show();
        } else if (status.state == CastStatus.State.PLAYBACK_FAILED) {
            Toast.makeText(appContext, appContext.getString(R.string.cast_playback_failed,
                    current.device.name), Toast.LENGTH_LONG).show();
        }
        CURRENT.setValue(status.state.isTerminal()
                ? null : new Cast(current.device, current.streamUrl, current.media, session));
    }

    static void playPause(@NonNull final Cast cast) {
        if (cast.status.state == CastStatus.State.PAUSED) {
            cast.session.play();
        } else {
            cast.session.pause();
        }
    }

    @Override
    @SuppressWarnings("deprecation") // there is no real replacement for the Wi-Fi lock mode
    @SuppressLint("WakelockTimeout") // held exactly as long as the foreground service runs
    public void onCreate() {
        super.onCreate();
        wakeLock = ContextCompat.getSystemService(this, PowerManager.class)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NewPipe:cast");
        wakeLock.acquire();
        wifiLock = ((WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE))
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "NewPipe:cast");
        wifiLock.acquire();
        mediaSession = new CastMediaSession(this);
        CONTROLLER.setValue(mediaSession.getController());
    }

    @Override
    public int onStartCommand(@Nullable final Intent intent, final int flags, final int startId) {
        final Cast cast = CURRENT.getValue();
        // This has to be called in any case after the service was started
        ServiceCompat.startForeground(this, NOTIFICATION_ID, createNotification(cast),
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                        ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK : 0);
        // Not in onCreate(), since the service must not be stopped before startForeground().
        // Does nothing if already observing, otherwise the observer is called immediately.
        CURRENT.observeForever(observer);
        if (cast == null) {
            return START_NOT_STICKY; // ended before the service started, observer stopped it
        }

        final String action = intent == null ? null : intent.getAction();
        if (ACTION_PLAY_PAUSE.equals(action)) {
            playPause(cast);
        } else if (ACTION_REWIND.equals(action)) {
            cast.session.seekBy(-SEEK_OFFSET_MS);
        } else if (ACTION_FORWARD.equals(action)) {
            cast.session.seekBy(SEEK_OFFSET_MS);
        } else if (ACTION_STOP.equals(action)) {
            cast.session.close();
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        CURRENT.removeObserver(observer);
        CONTROLLER.setValue(null);
        mediaSession.release();
        wifiLock.release();
        wakeLock.release();
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(final Intent intent) {
        return null;
    }

    private void onCastChanged(@Nullable final Cast cast) {
        if (cast == null) {
            stop();
        } else {
            mediaSession.update(cast);
            notify(cast);
        }
    }

    private void stop() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @SuppressLint("MissingPermission") // the notification is just not shown without permission
    private void notify(final Cast cast) {
        NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, createNotification(cast));
    }

    private Notification createNotification(@Nullable final Cast cast) {
        final NotificationCompat.Builder builder = new NotificationCompat.Builder(this,
                getString(R.string.notification_channel_id))
                .setSmallIcon(R.drawable.ic_cast)
                .setOngoing(true)
                .setSilent(true)
                .setShowWhen(false)
                .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setContentIntent(PendingIntentCompat.getActivity(this, NOTIFICATION_ID,
                        new Intent(this, MainActivity.class)
                                .setAction(Intent.ACTION_MAIN)
                                .addCategory(Intent.CATEGORY_LAUNCHER),
                        PendingIntent.FLAG_UPDATE_CURRENT, false));
        if (cast != null) {
            final boolean paused = cast.status.state == CastStatus.State.PAUSED;
            final boolean seekable = cast.status.durationMs > 0;
            builder.setContentTitle(cast.media.title)
                    .setContentText(getString(R.string.cast_casting_to, cast.device.name));
            if (seekable) {
                builder.addAction(R.drawable.ic_fast_rewind, getString(R.string.cast_rewind),
                        createActionIntent(ACTION_REWIND));
            }
            builder.addAction(paused ? R.drawable.ic_play_arrow : R.drawable.ic_pause,
                    getString(paused ? R.string.play : R.string.pause),
                    createActionIntent(ACTION_PLAY_PAUSE));
            if (seekable) {
                builder.addAction(R.drawable.ic_fast_forward, getString(R.string.cast_forward),
                        createActionIntent(ACTION_FORWARD));
            }
            builder.addAction(R.drawable.ic_close, getString(R.string.stop),
                    createActionIntent(ACTION_STOP));
            // other notifications can only have three actions
            final MediaStyle style = new MediaStyle();
            if (seekable) {
                style.setShowActionsInCompactView(0, 1, 2);
            } else {
                style.setShowActionsInCompactView(0, 1);
            }
            builder.setStyle(style);
        }
        return builder.build();
    }

    private PendingIntent createActionIntent(final String action) {
        return PendingIntentCompat.getService(this, NOTIFICATION_ID,
                new Intent(this, CastService.class).setAction(action),
                PendingIntent.FLAG_UPDATE_CURRENT, false);
    }
}
