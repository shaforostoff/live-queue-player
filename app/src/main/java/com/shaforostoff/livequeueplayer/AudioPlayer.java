package com.shaforostoff.livequeueplayer;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * audio playing logic class
 */
class AudioPlayer extends Thread implements MediaPlayer.OnCompletionListener, PlaybackEngine {

  private final Service service;
  private final MediaPlayer mediaPlayer;
  private final AudioManager audioManager;
  private final AudioManager.OnAudioFocusChangeListener legacyFocusChangeListener;
  private final AudioDeviceCallback audioDeviceCallback;
  private AudioFocusRequest audioFocusRequest;
  private volatile boolean released;
  // Main thread only: set once onPrepared() runs; transport commands before that are deferred.
  private boolean prepared;
  private Boolean pendingPlayIntent; // transport command that arrived before prepared
  private int pendingSeekMs = -1;    // seek that arrived before prepared
  private volatile boolean fadeOutInProgress;
  private volatile boolean pausedForFocusLoss;
  private final AtomicInteger fadeToken = new AtomicInteger();
  // Serializes volume writes between the background fade thread and cancelFadeOutAndResume()
  // (main thread). Both do a token-check-then-setVolume; without a common lock a resume's
  // baseGain restore can be overwritten by the fade thread's next near-zero step, leaving
  // playback running but silent. See fadeOutAndStop()/cancelFadeOutAndResume().
  private final Object fadeLock = new Object();
  private final float baseGain;
  private EqController equalizer;
  // Main thread: the output this track plays to, as resolved when routing was last applied.
  private AudioDeviceInfo mainOutput;
  private final Handler mainHandler = new Handler(Looper.getMainLooper());

  /**
   * Initiate an audio player, throws exceptions if failed.
   *
   * @param service  the service initialising this.
   * @param location the Uri containing the location of the audio.
   * @throws IllegalArgumentException when the media player need cookies, but we do not supply it.
   * @throws IllegalStateException    when the media player is not in the correct state.
   * @throws SecurityException        when the audio file is protected and cannot be played.
   * @throws IOException              when the audio file cannot be read.
   */
  public AudioPlayer(Service service, Uri location) throws IllegalArgumentException, IllegalStateException, SecurityException, IOException {
    this.service = service;
    this.audioManager = (AudioManager) service.getSystemService(android.content.Context.AUDIO_SERVICE);
    this.legacyFocusChangeListener = this::onMainAudioFocusChange;
    this.audioDeviceCallback = new AudioDeviceCallback() {
      @Override
      public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
        reapplyPreferredOutput();
      }

      @Override
      public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
        if (!released && AudioOutputRouter.contains(removedDevices, mainOutput)) {
          service.onMainOutputLost(AudioPlayer.this);
        }
        reapplyPreferredOutput();
      }
    };
    /* initiate new audio player */
    mediaPlayer = new MediaPlayer();

    // No wake lock of its own: the Service holds one from before this player is built (so across
    // prepare()) for as long as playback is meant to run.

    /* setup player variables */
    if (AiffMediaDataSource.isAiff(location)) {
      mediaPlayer.setDataSource(new AiffMediaDataSource(service, location));
    } else if (AlacMediaDataSource.shouldUseFor(service, location)) {
      // ALAC isn't decoded by MediaPlayer; decode to PCM/WAV in memory and feed that instead.
      mediaPlayer.setDataSource(new AlacMediaDataSource(service, location));
    } else {
      mediaPlayer.setDataSource(service, location);
    }
    AudioOutputRouter.applyPreferredOutput(service, mediaPlayer);
    mainOutput = AudioOutputRouter.sResolvedMain; // the Service resolved routing just before
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      mediaPlayer.addOnRoutingChangedListener(router -> {
        AudioDeviceInfo routed = router.getRoutedDevice();
        AudioDeviceInfo want = mainOutput;
        // Only a collapse while the prelisten runs and the music's device is still there.
        if (released || routed == null || want == null || !SilenceStreamer.isActive) return;
        if (AudioOutputRouter.contains(new AudioDeviceInfo[]{routed}, want)) return;
        if (AudioOutputRouter.isConnected(service, want)) AudioOutputRouter.warnSingleDevice(service, "music moved to type " + routed.getType());
      }, new Handler(Looper.getMainLooper()));
    }
    baseGain = new MetadataExtractor(service.getContentResolver()).readReplayGain(location);

    mediaPlayer.setAudioAttributes(
      new AudioAttributes.Builder()
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .build()
    );

    mediaPlayer.setLooping(false);

    /* setup listeners for further logics */
    mediaPlayer.setOnCompletionListener(this);

    if (audioManager != null) {
      audioManager.registerAudioDeviceCallback(audioDeviceCallback, null);
    }
  }

  @Override
  public void run() {
    /* get ready for playback; prepare() blocks (for ALAC it decodes the whole track) */
    try {
      mediaPlayer.prepare();
    } catch (IOException | RuntimeException e) {
      // Not just the documented IOException/IllegalStateException: prepare() pulls data through our
      // own MediaDataSources, and anything uncaught on this thread kills the process.
      String msg = Exceptions.messageFor(e);
      mainHandler.post(() -> onPrepareFailed(msg));
      return;
    }
    // Everything past prepare() touches Service state, the MediaSession and the notification, all of
    // which the main thread owns, so finish there. Calling into the Service from this thread raced
    // the main thread's own transitions on the playlist fields.
    mainHandler.post(this::onPrepared);
  }

  /** Main thread. A released player is one the Service already replaced or tore down — typically a
   *  skip landed mid-prepare, and release() is what made prepare() fail. Reporting that failure would
   *  retry or skip the track that replaced this one, so a released player stays silent. */
  private void onPrepareFailed(String msg) {
    if (released) return;
    Exceptions.throwError(service, msg);
    service.playOrDestroy();
  }

  /** Main thread; see {@link #onPrepareFailed} for why a released player must not report back. */
  private void onPrepared() {
    if (released) return;
    try {
      mediaPlayer.setVolume(baseGain, baseGain);
      // Attach the equalizer to this session and apply persisted settings. Guarded internally,
      // so an unsupported device just skips EQ rather than failing playback. Skip it entirely when
      // a second output is available: the EQ is a single global effect that can't be confined to
      // the main output, so it must never touch audio while previewing is possible. The condition
      // is snapshotted at track start so it stays fixed for the whole track. On API 28+ use the
      // parametric DynamicsProcessing backend; older devices keep the graphic Equalizer.
      if (!AudioOutputRouter.sAudioPreviewAvailableAtTrackStart) {
        int sessionId = mediaPlayer.getAudioSessionId();
        Context ctx = service.getApplicationContext();
        equalizer = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
            ? new DynamicsEqController(sessionId, ctx)
            : new EqualizerController(sessionId, ctx);
      }
      // prepare() has returned, so the native player is now in a valid state — transport commands
      // may touch it from here on. Anything that arrived earlier was deferred (see setState).
      prepared = true;
      // getDuration() returns -1 for unknown/streamed sources; the service clamps that to 0 (its
      // existing "unknown" value).
      int durationMs;
      try {
        durationMs = mediaPlayer.getDuration();
      } catch (IllegalStateException e) {
        durationMs = 0;
      }
      service.onTrackDurationResolved(this, durationMs);
      // Request audio focus with GAIN priority for main playback
      // This ensures preview (with TRANSIENT_MAY_DUCK) won't interrupt us
      requestAudioFocus();
      if (pendingSeekMs >= 0) mediaPlayer.seekTo(pendingSeekMs);
      // Honor any PLAY/PAUSE that landed during the (long, for ALAC) prepare; default to play.
      Boolean pending = pendingPlayIntent;
      service.setState(pending == null || pending);
    } catch (IllegalStateException e) {
      Exceptions.throwError(service, Exceptions.IllegalState);
      service.playOrDestroy();
    }
  }

  /**
   * check if audio is playing
   */
  public boolean isPlaying() {
    if (released) return false;
    try {
      return mediaPlayer.isPlaying();
    } catch (IllegalStateException e) {
      // MediaPlayer can be in an invalid state (released/errored) during a backgrounded
      // auto-advance transition; treat that as "not playing" rather than crashing the service.
      return false;
    }
  }

  @Override
  public void setState(boolean playing) {
    if (released) return;
    if (!prepared) {
      // prepare() is still running. For ALAC the decode happens *inside* prepare() on this player's
      // background thread, so this window is seconds long; a PLAY/PAUSE forwarded to the native
      // MediaPlayer now hits it mid-prepare ("start called in state 4 / error -38") and poisons the
      // prepare, failing the track. Defer the intent — run() applies the latest one once prepared.
      pendingPlayIntent = playing;
      return;
    }
    try {
      if (playing) {
        if (pausedForFocusLoss) {
          // Re-request focus lost to another app; this call comes from the main thread so the
          // Looper requirement for AudioFocusRequest.Builder is satisfied.
          pausedForFocusLoss = false;
          requestAudioFocus();
        }
        mediaPlayer.start();
      } else {
        pausedForFocusLoss = false; // explicit user pause should not auto-resume on focus gain
        mediaPlayer.pause();
      }
    } catch (IllegalStateException ignored) {
      // A transport command (PLAY/PAUSE) can arrive before prepare() finishes — the window is wide
      // for ALAC, whose decode runs inside prepare() — or after an undecodable file left the player
      // in an error state. run() issues the authoritative start() once prepare() succeeds, so
      // swallowing this premature/invalid call prevents crashing the service.
    }
  }

  public void cancelFadeOutAndResume() {
    if (released) return;

    // Bump the token and restore baseGain under fadeLock so the fade thread — which holds the
    // same lock across its own token-check-then-setVolume — cannot overwrite this restore with a
    // stale mid-fade (near-zero) step value after we return. Without this the track resumes silent.
    synchronized (fadeLock) {
      fadeToken.incrementAndGet();
      fadeOutInProgress = false;
      try {
        mediaPlayer.setVolume(baseGain, baseGain);
        if (!mediaPlayer.isPlaying()) {
          mediaPlayer.start();
        }
      } catch (IllegalStateException ignored) {
      }
    }
  }

  public boolean isFadeOutInProgress() {
    return fadeOutInProgress;
  }

  public void seekTo(int positionMs) {
    if (released) return;
    if (!prepared) {
      // Same window as setState: a seek into a player still in prepare() is rejected. Resuming a
      // parked track seeks right after building its player, so this is not just a corner case.
      pendingSeekMs = positionMs;
      return;
    }
    try { mediaPlayer.seekTo(positionMs); }
    catch (IllegalStateException ignored) {}
  }

  @Override
  public int getCurrentPositionMs() {
    if (released || !prepared) return -1;
    try {
      return mediaPlayer.getCurrentPosition();
    } catch (IllegalStateException e) {
      return -1;
    }
  }

  /** Re-read persisted equalizer settings and push them to the live effect. */
  public void applyEqualizerSettings() {
    if (equalizer != null) equalizer.applySettings(service);
  }

  /**
   * notifies playback completion
   */
  @Override
  public void onCompletion(MediaPlayer mp) {
    service.onMediaPlayerComplete();
  }

  /**
   * Fade out playback over the requested duration, then stop the service.
   */
  @SuppressWarnings("unused")
  public void fadeOutAndStop(long durationMs) {
    if (released) {
      service.onFadeOutComplete();
      return;
    }

    final int token = fadeToken.incrementAndGet();
    fadeOutInProgress = true;
    new Thread(() -> {
      try {
        // isPlaying() rather than mediaPlayer.isPlaying(): the main thread may release the player
        // at any moment, and the raw call then throws on this thread, crashing the process.
        if (released || !isPlaying()) return; // nothing to fade; the finally completes the stop

        final int steps = 40;
        final long stepDelay = Math.max(1L, durationMs / steps);
        for (int i = steps; i >= 0 && !released; i--) {
          // Hold fadeLock across the token check AND the volume write so a concurrent
          // cancelFadeOutAndResume() can't slip its baseGain restore between them and then have
          // this thread stomp it back to a near-silent step value. Whoever takes the lock last
          // wins: if cancel ran, the token no longer matches and we bail without writing; if we
          // ran, cancel's baseGain is applied afterwards and is the final value. Sleep outside
          // the lock so cancel is never blocked for a whole step.
          synchronized (fadeLock) {
            if (token != fadeToken.get()) {
              fadeOutInProgress = false;
              return;
            }
            float t = i / (float) steps;
            float volume = (t == 0f) ? 0f : baseGain * (float) Math.pow(10.0, -40.0 * (1.0 - t) / 20.0);
            try {
              mediaPlayer.setVolume(volume, volume);
            } catch (IllegalStateException ignored) {
              break;
            }
          }
          SystemClock.sleep(stepDelay);
        }

        if (!released) {
          // Same guard as the ramp: a cancel that lands here (fully ramped, about to pause) has
          // already resumed the track, so this thread must not pause it back off.
          synchronized (fadeLock) {
            if (token != fadeToken.get()) {
              fadeOutInProgress = false;
              return;
            }
            try {
              mediaPlayer.pause();
            } catch (IllegalStateException ignored) {
            }
          }
        }
      } finally {
        // Skip onFadeOutComplete if we were released externally (e.g. KILL while fading): the
        // service has already torn down playback and may have started a new track. Calling
        // onFadeOutComplete now would tear down that new track. Likewise skip if a cancel bumped
        // the token — it resumed this player and owns it now. The service callback runs on the
        // main thread, which owns all playback state, and re-checks there: a KILL or cancel can
        // still land between this decision and the posted callback running.
        boolean complete;
        synchronized (fadeLock) {
          complete = token == fadeToken.get() && !released;
          if (complete) fadeOutInProgress = false;
        }
        if (complete) {
          mainHandler.post(() -> {
            if (token == fadeToken.get() && !released) service.onFadeOutComplete();
          });
        }
      }
    }).start();
  }

  /**
   * Release everything this player holds — the native MediaPlayer, the AudioDeviceCallback, the
   * audio focus request and the EQ effect. A player is never reused: a track change builds a new
   * one. Idempotent; an in-flight prepare() or fade notices {@code released} and stays silent.
   */
  @Override
  public void release() {
    if (!released) {
      released = true;
      if (audioManager != null) {
        audioManager.unregisterAudioDeviceCallback(audioDeviceCallback);
      }
      abandonAudioFocus();
      if (equalizer != null) {
        equalizer.release();
        equalizer = null;
      }
      mediaPlayer.release();
    }
  }

  /**
   * Request audio focus for main playback.
   * Uses AUDIOFOCUS_GAIN to ensure preview playback (TRANSIENT_MAY_DUCK)
   * won't interrupt main playback.
   */
  private void requestAudioFocus() {
    if (audioManager == null) return;

    try {
      // API 8+ supports requestAudioFocus with stream type
      if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
        // Legacy API for Android < 8.0
        audioManager.requestAudioFocus(
            legacyFocusChangeListener,
            AudioManager.STREAM_MUSIC,
            AudioManager.AUDIOFOCUS_GAIN
        );
      } else {
        // Modern API for Android 8.0+
        AudioAttributes audioAttributes = new AudioAttributes.Builder()
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .build();

        audioFocusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(audioAttributes)
            .setOnAudioFocusChangeListener(this::onMainAudioFocusChange)
            .build();

        audioManager.requestAudioFocus(audioFocusRequest);
      }
    } catch (Exception ignored) {
      // Audio focus request failed - continue playing anyway
    }
  }

  /**
   * Abandon audio focus when playback ends.
   */
  private void abandonAudioFocus() {
    if (audioManager == null) return;

    try {
      if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
        audioManager.abandonAudioFocus(legacyFocusChangeListener);
      } else if (audioFocusRequest != null) {
        audioManager.abandonAudioFocusRequest(audioFocusRequest);
        audioFocusRequest = null;
      }
    } catch (Exception ignored) {
    }
  }

  private void onMainAudioFocusChange(int focusChange) {
    if (released) return;
    try {
      if (focusChange == AudioManager.AUDIOFOCUS_LOSS
          || focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
        // Drag preview can trigger either LOSS or LOSS_TRANSIENT depending on the OEM.
        // Suppress both while preview is active; the drag is user-driven and brief.
        if (!PreviewManager.isPreviewActive && mediaPlayer.isPlaying()) {
          int pos = mediaPlayer.getCurrentPosition();
          mediaPlayer.pause();
          pausedForFocusLoss = true;
          service.onAudioFocusLoss(pos);
        }
      } else if (focusChange == AudioManager.AUDIOFOCUS_GAIN) {
        if (!fadeOutInProgress && pausedForFocusLoss && !mediaPlayer.isPlaying()) {
          pausedForFocusLoss = false;
          int pos = mediaPlayer.getCurrentPosition();
          mediaPlayer.start();
          service.onAudioFocusResume(pos);
        }
      }
    } catch (IllegalStateException ignored) {
    }
  }

  private void reapplyPreferredOutput() {
    if (released || Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return;
    AudioOutputRouter.resolve(service);
    mainOutput = AudioOutputRouter.sResolvedMain;
    try {
      AudioOutputRouter.applyPreferredOutput(service, mediaPlayer);
    } catch (IllegalStateException ignored) {
    }
  }
}

