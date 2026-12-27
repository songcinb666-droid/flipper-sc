package sc.flipper;

import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;

/**
 * Plays the emulator's TIM16 speaker tones through the phone speaker.
 * Frequencies and duty cycles come from the running firmware, not from a UI beep.
 */
final class Speaker {
    private static final int SAMPLE_RATE = 22050;

    private final Vibrator vibrator;
    private Thread thread;
    private AudioTrack track;
    private volatile boolean running;
    private volatile boolean enabled = true;
    private volatile boolean vibroOn;
    private volatile float hz;
    private volatile float duty;

    Speaker(Vibrator vibrator) {
        this.vibrator = vibrator;
    }

    void setEnabled(boolean enabled) {
        this.enabled = enabled;
        if (!enabled) {
            hz = 0f;
            duty = 0f;
            stopVibro();
        }
    }

    boolean enabled() {
        return enabled;
    }

    synchronized void start() {
        if (running) {
            return;
        }
        int min = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
        int buffer = Math.max(min, SAMPLE_RATE / 10 * 2);
        track = new AudioTrack(
                AudioManager.STREAM_MUSIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                buffer,
                AudioTrack.MODE_STREAM);
        track.play();
        running = true;
        thread = new Thread(this::loop, "flipper-speaker");
        thread.start();
    }

    synchronized void stop() {
        running = false;
        hz = 0f;
        duty = 0f;
        stopVibro();
        if (thread != null) {
            try {
                thread.join(500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            thread = null;
        }
        if (track != null) {
            try {
                track.pause();
                track.flush();
                track.release();
            } catch (Exception ignored) {
            }
            track = null;
        }
    }

    void applySenses(float[] senses) {
        if (senses == null) {
            return;
        }
        for (int i = 0; i + 3 < senses.length; i += 4) {
            int kind = Math.round(senses[i + 1]);
            if (kind == 0) {
                hz = 0f;
                duty = 0f;
            } else if (kind == 1) {
                hz = senses[i + 2];
                duty = senses[i + 3];
            } else if (kind == 2) {
                stopVibro();
            } else if (kind == 3) {
                startVibro();
            }
        }
    }

    private void loop() {
        short[] pcm = new short[512];
        double phase = 0;
        while (running) {
            AudioTrack out = track;
            if (out == null) {
                break;
            }
            float freq = enabled ? hz : 0f;
            float level = enabled ? duty : 0f;
            if (freq < 20f || level <= 0.01f) {
                for (int i = 0; i < pcm.length; i++) {
                    pcm[i] = 0;
                }
                phase = 0;
            } else {
                double step = freq / SAMPLE_RATE;
                double amp = Math.min(0.42, 0.12 + level * 0.55) * 32767.0;
                for (int i = 0; i < pcm.length; i++) {
                    phase += step;
                    if (phase >= 1.0) {
                        phase -= Math.floor(phase);
                    }
                    pcm[i] = (short) (phase < level ? amp : -amp);
                }
            }
            out.write(pcm, 0, pcm.length);
        }
    }

    boolean firmwareVibroActive() {
        return vibroOn;
    }

    private void startVibro() {
        if (!enabled || vibrator == null || !vibrator.hasVibrator()) {
            return;
        }
        vibroOn = true;
        if (Build.VERSION.SDK_INT >= 26) {
            vibrator.vibrate(VibrationEffect.createOneShot(80, VibrationEffect.DEFAULT_AMPLITUDE));
        } else {
            vibrator.vibrate(80);
        }
    }

    private void stopVibro() {
        vibroOn = false;
        if (vibrator != null) {
            vibrator.cancel();
        }
    }
}
