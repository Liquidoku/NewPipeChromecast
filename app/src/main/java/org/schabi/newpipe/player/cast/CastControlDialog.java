package org.schabi.newpipe.player.cast;

import static org.schabi.newpipe.player.helper.PlayerHelper.getTimeString;

import android.app.Dialog;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.SeekBar;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.fragment.app.DialogFragment;

import org.schabi.newpipe.R;
import org.schabi.newpipe.databinding.DialogCastControlBinding;
import org.schabi.newpipe.util.SimpleOnSeekBarChangeListener;

import java.util.function.Consumer;

/**
 * Controls what is currently being cast. Closing the dialog does not stop it.
 */
public final class CastControlDialog extends DialogFragment {
    private static final int UPDATE_INTERVAL_MS = 500;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private DialogCastControlBinding binding;
    private boolean seeking = false;
    private boolean changingVolume = false;

    @NonNull
    @Override
    public Dialog onCreateDialog(@Nullable final Bundle savedInstanceState) {
        binding = DialogCastControlBinding.inflate(getLayoutInflater());
        binding.castPlayPause.setOnClickListener(v -> withCast(CastService::playPause));
        binding.castRewind.setOnClickListener(v -> withCast(
                cast -> cast.session.seekBy(-CastService.SEEK_OFFSET_MS)));
        binding.castForward.setOnClickListener(v -> withCast(
                cast -> cast.session.seekBy(CastService.SEEK_OFFSET_MS)));
        binding.castPositionSeekBar.setOnSeekBarChangeListener(
                new SimpleOnSeekBarChangeListener() {
                    @Override
                    public void onStartTrackingTouch(@NonNull final SeekBar seekBar) {
                        seeking = true;
                    }

                    @Override
                    public void onProgressChanged(@NonNull final SeekBar seekBar,
                                                  final int progress,
                                                  final boolean fromUser) {
                        binding.castPosition.setText(getTimeString(progress));
                    }

                    @Override
                    public void onStopTrackingTouch(@NonNull final SeekBar seekBar) {
                        seeking = false;
                        withCast(cast -> cast.session.seekTo(seekBar.getProgress()));
                    }
                });
        binding.castVolumeSeekBar.setOnSeekBarChangeListener(
                new SimpleOnSeekBarChangeListener() {
                    @Override
                    public void onStartTrackingTouch(@NonNull final SeekBar seekBar) {
                        changingVolume = true;
                    }

                    @Override
                    public void onStopTrackingTouch(@NonNull final SeekBar seekBar) {
                        changingVolume = false;
                        withCast(cast -> cast.session.setVolume(seekBar.getProgress() / 100.0));
                    }
                });

        final CastService.Cast cast = CastService.getCurrent().getValue();
        final AlertDialog alertDialog = new AlertDialog.Builder(requireContext())
                .setTitle(cast == null ? "" : cast.media.title)
                .setView(binding.getRoot())
                .setPositiveButton(R.string.close, null)
                .setNegativeButton(R.string.stop,
                        (dialog, which) -> withCast(current -> current.session.close()))
                .create();
        // the keys are not passed on to the window of the activity
        CastService.setupVolumeKeys(this, alertDialog.getWindow());
        return alertDialog;
    }

    @Override
    public void onStart() {
        super.onStart();
        CastService.getCurrent().observe(this, this::update);
        handler.post(this::updateRegularly);
    }

    @Override
    public void onStop() {
        super.onStop();
        CastService.getCurrent().removeObservers(this);
        handler.removeCallbacksAndMessages(null);
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        binding = null;
    }

    private void withCast(final Consumer<CastService.Cast> consumer) {
        final CastService.Cast cast = CastService.getCurrent().getValue();
        if (cast != null) {
            consumer.accept(cast);
        }
    }

    private void updateRegularly() {
        withCast(this::updatePosition);
        handler.postDelayed(this::updateRegularly, UPDATE_INTERVAL_MS);
    }

    private void update(@Nullable final CastService.Cast cast) {
        if (cast == null) {
            dismiss(); // nothing is being cast anymore
            return;
        }

        final boolean connecting = cast.status.state == CastStatus.State.CONNECTING;
        final boolean paused = cast.status.state == CastStatus.State.PAUSED;
        binding.castStatus.setText(getString(connecting
                ? R.string.cast_connecting_to : R.string.cast_casting_to, cast.device.name));
        binding.castPlayPause.setEnabled(!connecting);
        binding.castPlayPause.setImageResource(
                paused ? R.drawable.ic_play_arrow : R.drawable.ic_pause);
        binding.castPlayPause.setContentDescription(
                getString(paused ? R.string.play : R.string.pause));
        final int seekVisibility = cast.status.durationMs > 0 ? View.VISIBLE : View.GONE;
        binding.castPositionLayout.setVisibility(seekVisibility);
        binding.castRewind.setVisibility(seekVisibility);
        binding.castForward.setVisibility(seekVisibility);
        binding.castRewind.setEnabled(!connecting);
        binding.castForward.setEnabled(!connecting);
        binding.castPositionSeekBar.setEnabled(!connecting);
        binding.castVolumeSeekBar.setEnabled(!connecting);
        if (!changingVolume) {
            binding.castVolumeSeekBar.setProgress((int) Math.round(cast.status.volume * 100));
        }
        updatePosition(cast);
    }

    private void updatePosition(final CastService.Cast cast) {
        if (seeking || cast.status.durationMs <= 0) {
            return;
        }
        binding.castPositionSeekBar.setMax((int) cast.status.durationMs);
        binding.castPositionSeekBar.setProgress((int) cast.status.getPositionMs());
        binding.castDuration.setText(getTimeString((int) cast.status.durationMs));
    }
}
