package org.schabi.newpipe.player.cast;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.function.Consumer;

/**
 * Searches for Cast devices in the local network using mDNS. Has to be used on the main thread.
 *
 * <p>
 * Note: apps which target Android 17 have to request a permission to access the local network.
 * </p>
 */
final class CastDiscovery {
    private static final String TAG = CastDiscovery.class.getSimpleName();
    private static final String SERVICE_TYPE = "_googlecast._tcp";
    /** The key of the name that was given to the device by the user. */
    private static final String ATTRIBUTE_NAME = "fn";
    private static final int MAX_RESOLVE_ATTEMPTS = 3;
    private static final int RESOLVE_RETRY_DELAY_MS = 500;

    /** A Cast device that can be connected to. */
    static final class Device {
        /** Identifies the device in the network. */
        @NonNull final String id;
        @NonNull final String name;
        @NonNull final InetAddress address;
        final int port;

        Device(@NonNull final String id,
               @NonNull final String name,
               @NonNull final InetAddress address,
               final int port) {
            this.id = id;
            this.name = name;
            this.address = address;
            this.port = port;
        }
    }

    private final NsdManager nsdManager;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Consumer<Device> onFound;
    private final Consumer<String> onLost;
    private final Runnable onError;

    /** Before Android 14 only a single service can be resolved at the same time. */
    private final Queue<NsdServiceInfo> resolveQueue = new ArrayDeque<>();
    private boolean resolving = false;
    private boolean running = false;

    /**
     * @param context any context
     * @param onFound called on the main thread for every device, possibly multiple times
     * @param onLost  called on the main thread with the ID of a device that disappeared
     * @param onError called on the main thread if searching is not possible
     */
    CastDiscovery(@NonNull final Context context,
                  @NonNull final Consumer<Device> onFound,
                  @NonNull final Consumer<String> onLost,
                  @NonNull final Runnable onError) {
        this.nsdManager = ContextCompat.getSystemService(
                context.getApplicationContext(), NsdManager.class);
        this.onFound = onFound;
        this.onLost = onLost;
        this.onError = onError;
    }

    void start() {
        if (nsdManager == null) {
            onError.run();
            return;
        }
        running = true;
        nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener);
    }

    void stop() {
        if (!running) {
            return;
        }
        running = false;
        resolveQueue.clear();
        handler.removeCallbacksAndMessages(null);
        try {
            nsdManager.stopServiceDiscovery(discoveryListener);
        } catch (final IllegalArgumentException e) {
            Log.w(TAG, "Discovery was not running", e);
        }
    }

    // Runs something on the main thread, but only if stop() was not called by then
    private void post(final Runnable runnable, final long delayMs) {
        handler.postDelayed(() -> {
            if (running) {
                runnable.run();
            }
        }, delayMs);
    }

    private final NsdManager.DiscoveryListener discoveryListener =
            new NsdManager.DiscoveryListener() {
                @Override
                public void onStartDiscoveryFailed(final String serviceType, final int errorCode) {
                    Log.e(TAG, "Could not start discovery: " + errorCode);
                    post(() -> {
                        running = false; // stopping what was not started would throw
                        onError.run();
                    }, 0);
                }

                @Override
                public void onStopDiscoveryFailed(final String serviceType, final int errorCode) {
                    Log.w(TAG, "Could not stop discovery: " + errorCode);
                }

                @Override
                public void onDiscoveryStarted(final String serviceType) {
                    // nothing to do
                }

                @Override
                public void onDiscoveryStopped(final String serviceType) {
                    // nothing to do
                }

                @Override
                public void onServiceFound(final NsdServiceInfo service) {
                    post(() -> {
                        resolveQueue.add(service);
                        resolveNext();
                    }, 0);
                }

                @Override
                public void onServiceLost(final NsdServiceInfo service) {
                    post(() -> onLost.accept(service.getServiceName()), 0);
                }
            };

    private void resolveNext() {
        if (resolving || resolveQueue.isEmpty()) {
            return;
        }
        resolving = true;
        resolve(resolveQueue.remove(), 1);
    }

    @SuppressWarnings("deprecation") // the replacement requires Android 14
    private void resolve(final NsdServiceInfo service, final int attempt) {
        nsdManager.resolveService(service, new NsdManager.ResolveListener() {
            @Override
            public void onResolveFailed(final NsdServiceInfo serviceInfo, final int errorCode) {
                Log.w(TAG, "Could not resolve " + serviceInfo.getServiceName() + ": " + errorCode);
                post(() -> {
                    // fails e.g. if a previous dialog is still resolving
                    if (attempt < MAX_RESOLVE_ATTEMPTS) {
                        resolve(service, attempt + 1);
                    } else {
                        resolving = false;
                        resolveNext();
                    }
                }, RESOLVE_RETRY_DELAY_MS);
            }

            @Override
            public void onServiceResolved(final NsdServiceInfo serviceInfo) {
                post(() -> {
                    resolving = false;
                    if (serviceInfo.getHost() != null) {
                        onFound.accept(new Device(service.getServiceName(),
                                getName(serviceInfo), serviceInfo.getHost(),
                                serviceInfo.getPort()));
                    }
                    resolveNext();
                }, 0);
            }
        });
    }

    private static String getName(final NsdServiceInfo service) {
        final byte[] name = service.getAttributes().get(ATTRIBUTE_NAME);
        return name == null || name.length == 0
                ? service.getServiceName() : new String(name, StandardCharsets.UTF_8);
    }
}
