package org.schabi.newpipe.player.cast;

import android.app.Dialog;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.ArrayAdapter;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.fragment.app.DialogFragment;

import org.schabi.newpipe.R;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Lets the user choose one of the Cast devices in the local network.
 */
public final class CastDeviceDialog extends DialogFragment {
    private static final int NOTHING_FOUND_DELAY_MS = 8_000;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final List<CastDiscovery.Device> devices = new ArrayList<>();
    private ArrayAdapter<String> adapter;
    private CastDiscovery discovery;
    private boolean nothingFound = false;
    @Nullable
    private Consumer<CastDiscovery.Device> onChosen;

    static CastDeviceDialog newInstance(final Consumer<CastDiscovery.Device> onChosen) {
        final CastDeviceDialog dialog = new CastDeviceDialog();
        dialog.onChosen = onChosen;
        return dialog;
    }

    @NonNull
    @Override
    public Dialog onCreateDialog(@Nullable final Bundle savedInstanceState) {
        adapter = new ArrayAdapter<>(requireContext(), android.R.layout.simple_list_item_1) {
            @Override
            public boolean areAllItemsEnabled() {
                return false;
            }

            @Override
            public boolean isEnabled(final int position) {
                return !devices.isEmpty(); // otherwise there is only the placeholder
            }
        };
        updateList();

        return new AlertDialog.Builder(requireContext())
                .setTitle(R.string.cast_to)
                .setAdapter(adapter, (dialog, which) -> {
                    if (onChosen != null && which < devices.size()) {
                        onChosen.accept(devices.get(which));
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .create();
    }

    @Override
    public void onStart() {
        super.onStart();
        if (onChosen == null) {
            // the activity was recreated, so it's not known anymore what should be cast
            dismiss();
            return;
        }

        discovery = new CastDiscovery(requireContext(), this::onFound, this::onLost,
                this::onNothingFound);
        discovery.start();
        handler.postDelayed(this::onNothingFound, NOTHING_FOUND_DELAY_MS);
    }

    @Override
    public void onStop() {
        super.onStop();
        handler.removeCallbacksAndMessages(null);
        if (discovery != null) {
            discovery.stop();
            discovery = null;
        }
    }

    private void onFound(final CastDiscovery.Device device) {
        devices.removeIf(other -> other.id.equals(device.id));
        devices.add(device);
        devices.sort((a, b) -> a.name.compareToIgnoreCase(b.name));
        updateList();
    }

    private void onLost(final String id) {
        if (devices.removeIf(device -> device.id.equals(id))) {
            updateList();
        }
    }

    private void onNothingFound() {
        nothingFound = true; // the search continues nevertheless
        updateList();
    }

    private void updateList() {
        adapter.clear();
        if (devices.isEmpty()) {
            adapter.add(getString(nothingFound
                    ? R.string.cast_no_devices_found : R.string.cast_searching));
        }
        for (final CastDiscovery.Device device : devices) {
            adapter.add(device.name);
        }
    }
}
