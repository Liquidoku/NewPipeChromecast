package org.schabi.newpipe.player.cast;

import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.fragment.app.Fragment;

import org.schabi.newpipe.R;
import org.schabi.newpipe.extractor.stream.StreamInfo;
import org.schabi.newpipe.util.ListHelper;
import org.schabi.newpipe.util.image.ImageStrategy;

/**
 * The entry point for casting from the user interface.
 */
public final class CastDialogs {
    private CastDialogs() { }

    /**
     * Shows the controls if the stream is already being cast. Otherwise the stream is cast to the
     * device that is currently in use, or to a device which gets chosen by the user.
     *
     * @param fragment        the fragment from which the dialogs are shown
     * @param info            the stream to cast
     * @param startPositionMs the position from which to start
     * @param onStart         called when it starts to be cast
     */
    public static void cast(@NonNull final Fragment fragment,
                            @NonNull final StreamInfo info,
                            final long startPositionMs,
                            @NonNull final Runnable onStart) {
        final CastService.Cast current = CastService.getCurrent().getValue();
        if (current != null && current.streamUrl.equals(info.getUrl())) {
            new CastControlDialog().show(fragment.getParentFragmentManager(), null);
            return;
        }

        final CastMedia media = new CastMediaSelector(info,
                ImageStrategy.choosePreferredImage(info.getThumbnails()),
                streams -> ListHelper.getDefaultAudioFormat(fragment.requireContext(), streams))
                .select();
        if (media == null) {
            Toast.makeText(fragment.requireContext(), R.string.cast_not_supported,
                    Toast.LENGTH_LONG).show();
            return;
        }

        if (current != null) {
            start(fragment, current.device, info, media, startPositionMs, onStart);
        } else {
            CastDeviceDialog.newInstance(device -> {
                if (fragment.isAdded()) {
                    start(fragment, device, info, media, startPositionMs, onStart);
                }
            }).show(fragment.getParentFragmentManager(), null);
        }
    }

    private static void start(final Fragment fragment,
                              final CastDiscovery.Device device,
                              final StreamInfo info,
                              final CastMedia media,
                              final long startPositionMs,
                              final Runnable onStart) {
        onStart.run();
        CastService.start(fragment.requireContext(), device, info.getUrl(), media,
                startPositionMs);
        new CastControlDialog().show(fragment.getParentFragmentManager(), null);
    }
}
