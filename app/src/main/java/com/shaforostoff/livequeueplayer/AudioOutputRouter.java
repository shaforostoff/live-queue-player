package com.shaforostoff.livequeueplayer;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;
final class AudioOutputRouter {

    static final int OUTPUT_DEFAULT = 0;
    static final int OUTPUT_BLUETOOTH = 1;
    static final int OUTPUT_WIRED = 2;
    static final int OUTPUT_USB = 3;

    private static final String PREFS = "live_queue_player";
    private static final String KEY_OUTPUT = "preferred_output";
    private static final String KEY_FADE_OUT_SECONDS = "fade_out_seconds";
    static final int DEFAULT_FADE_OUT_SECONDS = 5;
    private static final String KEY_PREVIEW_VOLUME = "preview_volume";

    static volatile AudioDeviceInfo sResolvedPrimary;
    static volatile AudioDeviceInfo sResolvedSecondary;
    static volatile boolean sResolvedSecondaryIsDefault;
    /** The output the main player plays to: the chosen one, or Android's default pick; null for the speaker. */
    static volatile AudioDeviceInfo sResolvedMain;

    /**
     * Whether a second output was available when the current track started. The equalizer must stay
     * disengaged whenever audio preview is possible, but re-evaluating that live would attach or
     * detach the EQ mid-track and interrupt playback. So we snapshot the condition once per track
     * (see {@link #snapshotAudioPreviewAvailability}) — exactly like the routing fields above — and
     * let the EQ engagement and its button read this frozen value.
     */
    static volatile boolean sAudioPreviewAvailableAtTrackStart;

    /** Cached KEY_OUTPUT value; the pref is only ever written via setPreferredOutput (same process). */
    private static volatile int sCachedPreferredOutput = Integer.MIN_VALUE;

    private AudioOutputRouter() {
    }

    static int getPreferredOutput(Context context) {
        int cached = sCachedPreferredOutput;
        if (cached != Integer.MIN_VALUE) return cached;
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        int value = prefs.getInt(KEY_OUTPUT, OUTPUT_DEFAULT);
        sCachedPreferredOutput = value;
        return value;
    }

    static void setPreferredOutput(Context context, int value) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        var edit = prefs.edit().putInt(KEY_OUTPUT, value);
        edit.apply();
        sCachedPreferredOutput = value;
    }

    static int getFadeOutSeconds(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return prefs.getInt(KEY_FADE_OUT_SECONDS, DEFAULT_FADE_OUT_SECONDS);
    }

    static void setFadeOutSeconds(Context context, int seconds) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
               .edit().putInt(KEY_FADE_OUT_SECONDS, seconds).apply();
    }

    static int getPreviewVolume(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getInt(KEY_PREVIEW_VOLUME, SilenceStreamer.PREVIEW_VOLUME_STEPS);
    }

    static void setPreviewVolume(Context context, int step) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
               .edit().putInt(KEY_PREVIEW_VOLUME, step).apply();
    }

    /** Snapshot getDevices() once and derive both primary and secondary from the same list. */
    static void resolve(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            sResolvedPrimary = null;
            sResolvedSecondary = null;
            sResolvedMain = null;
            return;
        }
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) { sResolvedPrimary = null; sResolvedSecondary = null; sResolvedMain = null; return; }

        AudioDeviceInfo[] outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        int preferred = getPreferredOutput(context);

        AudioDeviceInfo bluetooth = findBluetooth(outputs);
        AudioDeviceInfo wired     = findWired(outputs);
        AudioDeviceInfo usb       = findUsb(outputs);

        // On Android 13 and older, setPreferredDevice to BT is ignored by the OS;
        // default routing already sends audio to BT when connected.
        final boolean defaultIsBluetooth = preferred == OUTPUT_DEFAULT
                && Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                && isBluetoothConnected(am, outputs);

        AudioDeviceInfo primary = null;
        if (preferred == OUTPUT_BLUETOOTH && bluetooth != null) primary = bluetooth;
        else if (preferred == OUTPUT_WIRED && wired != null)   primary = wired;
        else if (preferred == OUTPUT_USB   && usb  != null)    primary = usb;

        AudioDeviceInfo secondary = null;
        if (primary != null) {
            for (AudioDeviceInfo candidate : new AudioDeviceInfo[]{bluetooth, wired, usb}) {
                if (candidate != null && candidate != primary) {
                    secondary = candidate;
                    break;
                }
            }
        } else if (defaultIsBluetooth) {
            for (AudioDeviceInfo candidate : new AudioDeviceInfo[]{wired, usb}) {
                if (candidate != null) {
                    secondary = candidate;
                    break;
                }
            }
        }

        // Android 13 and older: explicit routing to BT device is ignored;
        // fall back to OS default routing, which naturally sends audio to BT when connected.
        boolean secondaryIsDefault = secondary == bluetooth
                && bluetooth != null
                && Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE;
        if (secondaryIsDefault) secondary = null;

        // Nothing pinned: Android's default routing takes Bluetooth first, then a cable.
        AudioDeviceInfo main = primary;
        if (main == null) {
            for (AudioDeviceInfo candidate : new AudioDeviceInfo[]{bluetooth, wired, usb}) {
                if (candidate != null && candidate != secondary) {
                    main = candidate;
                    break;
                }
            }
        }

        sResolvedPrimary            = primary;
        sResolvedSecondary          = secondary;
        sResolvedSecondaryIsDefault = secondaryIsDefault;
        sResolvedMain               = main;
    }

    /** Whether {@code device} is among {@code devices}; AudioManager hands out new objects each time. */
    static boolean contains(AudioDeviceInfo[] devices, AudioDeviceInfo device) {
        if (devices == null || device == null) return false;
        for (AudioDeviceInfo d : devices) {
            if (d.getId() == device.getId() && d.getType() == device.getType()) return true;
        }
        return false;
    }

    static void applyPreferredOutput(Context context, MediaPlayer player) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return;
        AudioDeviceInfo device = sResolvedPrimary;
        // A pinned prelisten track drags unpinned media of the same strategy onto its device
        // (audio policy follows any active explicit route), so pin the music too.
        if (device == null && sResolvedSecondary != null) device = sResolvedMain;
        if (device != null) {
            player.setPreferredDevice(device);
        }
    }

    private static volatile boolean sWarnedSingleDevice;

    /**
     * Phones whose audio hardware plays one device at a time although Android reports each track on
     * its own (MediaTek with Bluetooth offload). Apps can't see that, so it is listed by model.
     */
    private static final String[] SINGLE_DEVICE_MODELS = {"motorola edge 60 fusion", "motorola edge 60 neo"};

    static boolean isKnownSingleDevicePhone() {
        for (String model : SINGLE_DEVICE_MODELS) {
            if (model.equalsIgnoreCase(Build.MODEL)) return true;
        }
        return false;
    }

    /**
     * Android moved the music or the prelisten onto the other's device although each is pinned.
     * Nothing the app can fix, so say so once per process.
     */
    static void warnSingleDevice(Context context, String why) {
        if (sWarnedSingleDevice) return;
        sWarnedSingleDevice = true;
        Log.w("AudioOutputRouter", "music and prelisten share one device: " + why);
        Context app = context.getApplicationContext();
        new Handler(Looper.getMainLooper()).post(() ->
                Toast.makeText(app, R.string.single_device_audio, Toast.LENGTH_LONG).show());
    }

    /** Whether {@code device} is still connected; a route change while it leaves is no collapse. */
    static boolean isConnected(Context context, AudioDeviceInfo device) {
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        return am != null && contains(am.getDevices(AudioManager.GET_DEVICES_OUTPUTS), device);
    }

    /** Freeze {@link #sAudioPreviewAvailableAtTrackStart} for the track about to start. */
    static void snapshotAudioPreviewAvailability(Context context) {
        sAudioPreviewAvailableAtTrackStart = canUseAudioPreview(context);
    }

    static boolean canUseAudioPreview(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false;

        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return false;

        AudioDeviceInfo[] outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        int available = (isBluetoothConnected(am, outputs) ? 1 : 0)
                      + (findWired(outputs) != null        ? 1 : 0)
                      + (findUsb(outputs)   != null        ? 1 : 0);
        return available >= 2;
    }

    @SuppressLint("InlinedApi")
    private static AudioDeviceInfo findBluetooth(AudioDeviceInfo[] outputs) {
        return findFirst(outputs,
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? AudioDeviceInfo.TYPE_BLE_HEADSET : -1,
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? AudioDeviceInfo.TYPE_BLE_SPEAKER : -1
        );
    }

    /**
     * Whether the phone may have a 3.5mm socket. There is no public API for the socket itself;
     * API 34+ exposes the output types the audio policy declares, older versions can't tell.
     */
    static boolean mayHaveWiredSocket(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return true;
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return true;
        if (findWired(am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) != null) return true;
        var types = am.getSupportedDeviceTypes(AudioManager.GET_DEVICES_OUTPUTS);
        return types.contains(AudioDeviceInfo.TYPE_WIRED_HEADSET)
            || types.contains(AudioDeviceInfo.TYPE_WIRED_HEADPHONES)
            || types.contains(AudioDeviceInfo.TYPE_AUX_LINE);
    }

    @SuppressLint("InlinedApi")
    private static AudioDeviceInfo findWired(AudioDeviceInfo[] outputs) {
        return findFirst(outputs,
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_AUX_LINE
        );
    }

    @SuppressLint("InlinedApi")
    private static AudioDeviceInfo findUsb(AudioDeviceInfo[] outputs) {
        return findFirst(outputs,
                AudioDeviceInfo.TYPE_USB_DEVICE,
                AudioDeviceInfo.TYPE_USB_ACCESSORY,
                AudioDeviceInfo.TYPE_USB_HEADSET
        );
    }

    /** Whether a Bluetooth output is connected to prelisten on rather than to carry the music. */
    static boolean isBluetoothPrelisten() {
        AudioDeviceInfo secondary = sResolvedSecondary;
        return sResolvedSecondaryIsDefault || (secondary != null && isBluetooth(secondary));
    }

    static boolean isBluetooth(AudioDeviceInfo device) {
        return findBluetooth(new AudioDeviceInfo[]{device}) != null;
    }

    private static boolean isBluetoothConnected(AudioManager am, AudioDeviceInfo[] outputs) {
        return findBluetooth(outputs) != null;
    }

    private static AudioDeviceInfo findFirst(AudioDeviceInfo[] outputs, int... types) {
        if (outputs == null) return null;
        for (AudioDeviceInfo info : outputs) {
            for (int t : types) {
                if (t == info.getType()) {
                    return info;
                }
            }
        }
        return null;
    }
}

