package com.shaforostoff.livequeueplayer;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRouting;
import android.media.AudioTrack;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

final class SilenceStreamer {

    /** Checked by FileBrowserQueueActivity to gate drag-preview. */
    static volatile boolean isActive = false;

    /** Preferred output value in effect when the current instance was started. */
    static volatile int sPreferredOutputAtStart = AudioOutputRouter.OUTPUT_DEFAULT;

    /** Identity of the resolved secondary output when the current instance started (see resolvedSecondaryId). */
    static volatile int sSecondaryIdAtStart = -1;

    /** Application context captured by ensure(), used by the device-topology callback. */
    private static volatile Context sAppContext;

    /** Registered while previews are wanted; fires when outputs are plugged/unplugged. */
    private static AudioDeviceCallback sDeviceCallback;

    static volatile long previewPositionMs;
    static volatile long previewDurationMs;

    static volatile SilenceStreamer current;

    static final int PREVIEW_VOLUME_STEPS = 15;
    /**
     * Preview loudness, applied as this track's own gain: Android has no public per-device volume,
     * and the hardware keys move the main output's.
     */
    private static volatile float sPreviewGain = 1f;

    /**
     * Where routing changes are reported. Not the main thread: the topology callback that restarts
     * the streamer runs there, and this must act before it, whatever the main thread is doing.
     */
    private static Handler sRoutingHandler;

    /**
     * Wake time a paused track may keep the streamer running while no activity is on screen. The
     * activity's onStop() leaves it running whenever a track is loaded, so a paused session left in
     * the background kept an AudioTrack thread writing silence — holding the audio path awake — for
     * as long as the pause lasted. Wake time (postDelayed) is the right clock: the streamer only
     * costs anything while the device is awake.
     */
    private static final long PAUSED_HIDDEN_STOP_MS = 60 * 60 * 1_000L;
    private static final Handler sMainHandler = new Handler(Looper.getMainLooper());
    private static final Runnable sPausedHiddenStop = SilenceStreamer::stopIfStillPausedAndHidden;
    private static boolean sPausedHiddenArmed;
    /** Set when stopped for sitting paused and hidden, so the next play brings the streamer back. */
    private static boolean sStoppedWhilePausedHidden;

    private volatile AudioTrack audioTrack;
    private Thread thread;
    private volatile boolean running;
    private volatile boolean fadingOut;
    private volatile boolean pendingFlush;
    /** False while Android has moved the track off the preview output; it stays muted then. */
    private volatile boolean routedToPreview = true;
    private final AtomicReference<PcmDecoder> previewDecoder = new AtomicReference<>();
    /** Bumped on every start/stop so a slow background decode can detect it was superseded. */
    private final AtomicInteger previewGen = new AtomicInteger();

    void start() {
        if (running) return;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return;

        AudioDeviceInfo secondary = AudioOutputRouter.sResolvedSecondary;
        boolean secondaryIsDefault = AudioOutputRouter.sResolvedSecondaryIsDefault;
        if (secondary == null && !secondaryIsDefault) return;

        int sampleRate = 44100;
        int minBuffer = AudioTrack.getMinBufferSize(sampleRate,
                AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        if (minBuffer <= 0) return;

        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_GAME)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();

        AudioFormat format = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build();

        AudioTrack track;
        try {
            track = new AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(minBuffer * 4)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    // Keep off the music's deep_buffer output: one output feeds one device, and the
                    // last-started client's preferred device wins, so sharing it pulled the music
                    // to the preview earbuds (seen with USB DAC + A2DP on a Motorola edge 60 fusion).
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .build();
        } catch (Exception ignored) {
            return;
        }

        try {
            if (track.getState() != AudioTrack.STATE_INITIALIZED) {
                track.release();
                return;
            }
            if (secondary != null && !track.setPreferredDevice(secondary)) {
                track.release();
                return;
            }
            track.play();
        } catch (Exception ignored) {
            track.release();
            return;
        }

        final AudioTrack trackRef = track;
        // When the preview output goes (earbuds switched off, a cable pulled), Android moves this
        // track to its default output — the room, if the main output is a cable. Mute it the moment
        // it lands anywhere but the preview output; the topology callback then restarts or stops it.
        AudioRouting.OnRoutingChangedListener onRerouted = router -> {
            try {
                AudioDeviceInfo routed = router.getRoutedDevice();
                routedToPreview = onPreviewOutput(routed, secondary, secondaryIsDefault);
                trackRef.setVolume(gain());
                // Landed on the music's device while its own is still there: the hardware can't split.
                Context ctx = sAppContext;
                AudioDeviceInfo music = AudioOutputRouter.sResolvedMain;
                if (!routedToPreview && secondary != null && ctx != null && music != null
                        && AudioOutputRouter.contains(new AudioDeviceInfo[]{routed}, music)
                        && AudioOutputRouter.isConnected(ctx, secondary)) {
                    AudioOutputRouter.warnSingleDevice(ctx, "prelisten moved to type " + routed.getType());
                }
            } catch (Exception ignored) {
            }
        };
        track.addOnRoutingChangedListener(onRerouted, routingHandler());
        audioTrack = track;
        try { track.setVolume(gain()); } catch (Exception ignored) {}
        final int bufSize = minBuffer * 4;
        running = true;
        isActive = true;
        current = this;
        sSecondaryIdAtStart = resolvedSecondaryId();

        thread = new Thread(() -> {
            final byte[] silence = new byte[bufSize];
            final byte[] decBuf = new byte[bufSize];
            final byte[] monoBuf = new byte[bufSize / 2];
            boolean died = false;
            // This thread owns setPlaybackRate: it is the only one that knows when the track's
            // buffer has drained/flushed, and the decoder's rate can still change after start()
            // (HE-AAC with implicit SBR only reports its true rate once decoding begins).
            int appliedRate = sampleRate;
            while (running) {
                if (pendingFlush) {
                    pendingFlush = false;
                    try {
                        trackRef.pause();
                        trackRef.flush();
                        trackRef.play();
                    } catch (Exception e) {
                        // If play() failed after pause()/flush() the track is stuck paused; the next
                        // blocking write() would never return and interrupt() can't unblock it. Treat
                        // the track as dead and tear down instead of wedging the thread forever.
                        died = true;
                        break;
                    }
                }
                PcmDecoder dec = previewDecoder.get();
                int wantRate = dec != null ? dec.sampleRate : sampleRate;
                if (wantRate != appliedRate) {
                    // Assign first either way: a rate the track rejects must not be retried every pass.
                    appliedRate = wantRate;
                    try { trackRef.setPlaybackRate(wantRate); } catch (Exception ignored) {}
                }
                if (dec != null) {
                    int n;
                    if (dec.channelCount == 1) {
                        n = dec.read(monoBuf, 0, monoBuf.length);
                        if (n > 0) n = upmixMonoToStereo(monoBuf, n, decBuf);
                    } else {
                        n = dec.read(decBuf, 0, decBuf.length);
                    }
                    if (n < 0) {
                        if (previewDecoder.compareAndSet(dec, null)) {
                            dec.close(); // natural EOS: we own the cleanup
                            // The preview is over, so drop the flag the explicit stop paths clear:
                            // it is how the browser notices a preview that ended on its own and
                            // stops advertising it (see FileBrowserQueueActivity's 1s sync tick).
                            PreviewManager.isPreviewActive = false;
                        }
                        // Otherwise an external stop got there first and already closed it. Either
                        // way the next pass sees a null decoder and restores the track's own rate.
                    } else if (n > 0) {
                        previewPositionMs = dec.positionUs / 1000;
                        if (trackRef.write(decBuf, 0, n) < 0) { died = true; break; }
                        continue;
                    } else {
                        continue; // codec pipeline momentarily dry; don't inject silence
                    }
                }
                if (trackRef.write(silence, 0, silence.length) < 0) { died = true; break; }
            }
            if (fadingOut) {
                final int chunkSize = bufSize / 8; // ~10ms per write paces the loop naturally
                for (int i = 20; i > 0; i--) {
                    trackRef.setVolume(i / 20f * gain());
                    if (trackRef.write(silence, 0, chunkSize) < 0) break;
                }
            }
            // Clear the shared reference before releasing so a concurrent reader (the decoder-init
            // thread, the UI thread) never touches a released track.
            audioTrack = null;
            trackRef.removeOnRoutingChangedListener(onRerouted);
            try { trackRef.stop(); } catch (IllegalStateException ignored) {}
            trackRef.release();
            if (died) onStreamerDied();
        }, "SilenceStreamer");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * Whether a track routed to {@code routed} plays where previews belong: the pinned preview
     * output, or on Android 13 and older (where Bluetooth can't be pinned) any Bluetooth output.
     * An unknown route counts as fine: muting on it could silence a healthy preview.
     */
    static boolean onPreviewOutput(AudioDeviceInfo routed, AudioDeviceInfo secondary, boolean secondaryIsDefault) {
        if (routed == null) return true;
        if (secondary != null) return AudioOutputRouter.contains(new AudioDeviceInfo[]{routed}, secondary);
        return !secondaryIsDefault || AudioOutputRouter.isBluetooth(routed);
    }

    private float gain() {
        return routedToPreview ? sPreviewGain : 0f;
    }

    /** Step 0..PREVIEW_VOLUME_STEPS over a 40 dB range, 0 being silent; takes effect at once. */
    static void setPreviewVolume(int step) {
        sPreviewGain = step <= 0 ? 0f
                : (float) Math.pow(10.0, -2.0 * (PREVIEW_VOLUME_STEPS - step) / PREVIEW_VOLUME_STEPS);
        SilenceStreamer inst = current;
        AudioTrack track = inst != null ? inst.audioTrack : null;
        if (track != null) {
            try { track.setVolume(inst.gain()); } catch (Exception ignored) {}
        }
    }

    private static synchronized Handler routingHandler() {
        if (sRoutingHandler == null) {
            HandlerThread thread = new HandlerThread("SilenceStreamer-routing");
            thread.start();
            sRoutingHandler = new Handler(thread.getLooper());
        }
        return sRoutingHandler;
    }

    void stop() {
        current = null;
        PreviewManager.isPreviewActive = false;
        doStopPreview();
        fadingOut = false;
        running = false;
        isActive = false;
        unregisterDeviceCallback();
        if (thread != null) { thread.interrupt(); thread = null; }
        // audioTrack released by streaming thread on exit
    }

    /**
     * The streaming thread exited because the AudioTrack write failed — typically the secondary
     * output device vanished (ERROR_DEAD_OBJECT). Reset the lifecycle statics so a later
     * {@link #ensure(Context)} (e.g. from the device-topology callback or the activity's sync tick)
     * can start a fresh streamer instead of finding a stale isActive flag and no-op'ing forever.
     */
    private void onStreamerDied() {
        synchronized (SilenceStreamer.class) {
            if (current != this) return; // already superseded by stop()/release()
            current = null;
            isActive = false;
        }
        running = false;
        fadingOut = false;
        PreviewManager.isPreviewActive = false;
        doStopPreview(); // close any decoder still installed when the track failed
    }

    private void fadeOutAndStop() {
        current = null;
        PreviewManager.isPreviewActive = false;
        doStopPreview();
        isActive = false;
        fadingOut = true;
        running = false;
        unregisterDeviceCallback();
        thread = null; // detach; streaming thread cleans up itself
    }

    /**
     * Start a SilenceStreamer on the secondary output if none is running yet.
     * Resolves device outputs first so sResolvedSecondary is populated.
     * Safe to call when a Service-owned instance is already active — it is a no-op then.
     */
    static void ensure(Context context) {
        sAppContext = context.getApplicationContext();
        sStoppedWhilePausedHidden = false;
        if (isActive) return;
        AudioOutputRouter.resolve(context);
        sPreferredOutputAtStart = AudioOutputRouter.getPreferredOutput(context);
        setPreviewVolume(AudioOutputRouter.getPreviewVolume(context));
        new SilenceStreamer().start();
        // Listen for outputs appearing/disappearing so we can retarget or (re)start — even when
        // start() bailed just now because no secondary output was connected yet.
        registerDeviceCallback();
    }

    static void reinitIfOutputChanged(Context context) {
        if (!isActive) return;
        if (AudioOutputRouter.getPreferredOutput(context) == sPreferredOutputAtStart) return;
        release();
        ensure(context);
    }

    /** Stable identity of the resolved secondary output, or -1 (none) / -2 (default-routed BT). */
    private static int resolvedSecondaryId() {
        AudioDeviceInfo secondary = AudioOutputRouter.sResolvedSecondary;
        if (secondary != null) return secondary.getId();
        return AudioOutputRouter.sResolvedSecondaryIsDefault ? -2 : -1;
    }

    private static void registerDeviceCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return;
        if (sDeviceCallback != null) return;
        Context ctx = sAppContext;
        if (ctx == null) return;
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        sDeviceCallback = new AudioDeviceCallback() {
            @Override public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
                onDeviceTopologyChanged();
            }
            @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
                onDeviceTopologyChanged();
            }
        };
        // null handler -> delivered on the main thread, same as the other callers of ensure/release.
        am.registerAudioDeviceCallback(sDeviceCallback, null);
    }

    private static void unregisterDeviceCallback() {
        Context ctx = sAppContext;
        AudioDeviceCallback cb = sDeviceCallback;
        if (ctx == null || cb == null) return;
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        if (am != null) am.unregisterAudioDeviceCallback(cb);
        sDeviceCallback = null;
    }

    /**
     * An output was plugged or unplugged. Re-resolve routing and, if the secondary output we pinned
     * to has changed identity, restart the streamer on the new one. If the streamer isn't running
     * (never started for lack of a second output, or died when its device vanished), (re)start it.
     * Runs on the main thread.
     */
    private static void onDeviceTopologyChanged() {
        Context ctx = sAppContext;
        if (ctx == null) return;
        AudioOutputRouter.resolve(ctx);
        if (!isActive) {
            ensure(ctx);
            return;
        }
        if (resolvedSecondaryId() != sSecondaryIdAtStart) {
            release();
            ensure(ctx);
        }
    }

    /**
     * Main thread. Called whenever playback state or activity visibility changes: counts down while
     * a track sits paused with no activity on screen, and brings back a streamer that countdown
     * stopped once playback resumes.
     */
    static void onPlaybackOrVisibilityChanged() {
        if (Service.sCurrentUri == null) {
            sStoppedWhilePausedHidden = false; // playback is over; the next track ensure()s anyway
        } else if (Service.sIsPlaying && sStoppedWhilePausedHidden && sAppContext != null) {
            ensure(sAppContext);
        }
        if (!isPausedAndHidden()) {
            sMainHandler.removeCallbacks(sPausedHiddenStop);
            sPausedHiddenArmed = false;
        } else if (!sPausedHiddenArmed) {
            // Not re-armed while already counting, so the hour runs from when the state began.
            sPausedHiddenArmed = true;
            sMainHandler.postDelayed(sPausedHiddenStop, PAUSED_HIDDEN_STOP_MS);
        }
    }

    private static boolean isPausedAndHidden() {
        return !Service.sIsPlaying && Service.sCurrentUri != null
                && !FileBrowserQueueActivity.sActivityStarted;
    }

    private static void stopIfStillPausedAndHidden() {
        sPausedHiddenArmed = false;
        if (!isPausedAndHidden() || current == null) return;
        release();
        sStoppedWhilePausedHidden = true;
    }

    /** Stop the current instance immediately, if any. Counterpart to ensure(). */
    static void release() {
        SilenceStreamer inst = current;
        if (inst != null) inst.stop();
    }

    /** Stop the current instance with a short fade-out, if any. */
    static void fadeOutAndRelease() {
        SilenceStreamer inst = current;
        if (inst != null) inst.fadeOutAndStop();
    }

    static void startPreview(Context context, Uri uri) {
        SilenceStreamer inst = current;
        if (inst != null) inst.doStartPreview(context, uri);
    }

    static void stopPreview() {
        SilenceStreamer inst = current;
        if (inst != null) inst.doStopPreview();
    }

    private void doStartPreview(Context context, Uri uri) {
        final int gen;
        synchronized (this) {
            clearPreviewLocked();
            gen = previewGen.incrementAndGet();
        }
        // Build the decoder off the calling (UI) thread: software ALAC decodes the whole track to
        // PCM up front (see AlacMediaDataSource), which would otherwise freeze the file browser.
        Thread init = new Thread(() -> {
            PcmDecoder decoder;
            try {
                decoder = new PcmDecoder(context, uri);
            } catch (Exception | OutOfMemoryError ignored) {
                // OOM included: AIFF/ALAC sources are decoded into memory up front, and an Error
                // escaping this thread would kill the process, playback and all.
                return;
            }
            synchronized (this) {
                if (gen != previewGen.get()) {
                    decoder.close(); // a newer start/stop superseded us while decoding
                    return;
                }
                // The streaming thread picks up the decoder's sample rate on its next pass.
                previewPositionMs = 0;
                previewDurationMs = decoder.durationUs / 1000;
                previewDecoder.set(decoder);
            }
        }, "PreviewDecoderInit");
        init.setDaemon(true);
        init.start();
    }

    private synchronized void doStopPreview() {
        clearPreviewLocked();
        previewGen.incrementAndGet();
    }

    private void clearPreviewLocked() {
        PcmDecoder old = previewDecoder.getAndSet(null);
        if (old != null) {
            old.close();
            pendingFlush = true; // streaming thread flushes, then restores the track's own rate
        }
        previewPositionMs = 0;
        previewDurationMs = 0;
    }

    private static int upmixMonoToStereo(byte[] mono, int monoBytes, byte[] stereo) {
        int stereoBytes = monoBytes * 2;
        for (int i = 0, j = 0; i < monoBytes; i += 2, j += 4) {
            stereo[j] = mono[i];
            stereo[j + 1] = mono[i + 1];
            stereo[j + 2] = mono[i];
            stereo[j + 3] = mono[i + 1];
        }
        return stereoBytes;
    }
}
