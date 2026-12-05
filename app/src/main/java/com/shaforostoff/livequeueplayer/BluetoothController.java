package com.shaforostoff.livequeueplayer;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

class BluetoothController {

    static final int PERMISSION_REQUEST_CODE = 2003;
    private static final String PREFS_BLUETOOTH = "remote_queue_bluetooth";
    private static final String KEY_TARGET_DEVICE = "target_device";

    interface Callback {
        void onModeSelected();
        void onQueueRequestsReceived(List<BluetoothQueueBridge.TrackRequest> tracks);
        void onMatchResultReceived(String jsonLine);
        void onRemoteQueueMessageReceived(String type, JSONObject obj);
        default void onConnectionStateChanged(boolean connected) {}
    }

    private final Activity activity;
    private final Callback callback;
    private final BluetoothAdapter bluetoothAdapter;
    // Owned by App (application-scoped) so the connection survives activity recreation; this
    // controller is just the per-activity UI/permission facade that attaches to it.
    private final BluetoothQueueBridge bridge;
    private String targetDeviceAddress;
    private boolean serverMode;
    private BroadcastReceiver bondingReceiver;
    private AlertDialog devicePickerDialog;
    private int pendingMode = -1; // -1 = unset, 1 = server, 0 = client
    private List<BluetoothQueueBridge.TrackRequest> pendingRequests;

    BluetoothController(Activity activity, Callback callback) {
        this.activity = activity;
        this.callback = callback;
        this.bridge = ((App) activity.getApplication()).getBluetoothBridge();
        bluetoothAdapter = BluetoothAdapter.getDefaultAdapter();
        targetDeviceAddress = activity.getSharedPreferences(PREFS_BLUETOOTH, Context.MODE_PRIVATE)
                .getString(KEY_TARGET_DEVICE, null);
    }

    boolean isServerMode() {
        return serverMode;
    }

    void startRemoteSetupAsServer() {
        pendingMode = 1;
        startRemoteSetup();
    }

    void startRemoteSetupAsClient() {
        pendingMode = 0;
        startRemoteSetup();
    }

    void startRemoteSetup() {
        // Attach this activity to the shared bridge. On recreation (rotation) the previous
        // activity's listener is replaced here, so the app-scoped bridge never leaks it.
        bridge.setListener(new BluetoothQueueBridge.Listener() {
            @Override
            public void onQueueRequestsReceived(List<BluetoothQueueBridge.TrackRequest> tracks) {
                activity.runOnUiThread(() -> {
                    if (!activity.isDestroyed())
                        callback.onQueueRequestsReceived(tracks);
                });
            }

            @Override
            public void onMatchResultReceived(String jsonLine) {
                activity.runOnUiThread(() -> {
                    if (!activity.isDestroyed())
                        callback.onMatchResultReceived(jsonLine);
                });
            }

            @Override
            public void onRemoteQueueMessageReceived(String type, JSONObject obj) {
                activity.runOnUiThread(() -> {
                    if (!activity.isDestroyed())
                        callback.onRemoteQueueMessageReceived(type, obj);
                });
            }

            @Override
            public void onConnectionStateChanged(boolean connected, String message) {
                activity.runOnUiThread(() -> {
                    if (activity.isDestroyed()) return;
                    Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
                    callback.onConnectionStateChanged(connected);
                    if (connected && pendingRequests != null) {
                        List<BluetoothQueueBridge.TrackRequest> toSend = pendingRequests;
                        pendingRequests = null;
                        if (bridge.sendQueueRequests(toSend)) {
                            //String msg = toSend.size() == 1
                            //        ? "Track request sent"
                            //        : "Sent " + toSend.size() + " track(s)";
                            //Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show();
                        }
                    }
                });
            }
        });
        ensurePermissions();
    }

    void onPermissionGranted() {
        showModeDialog();
    }

    boolean isConnected() {
        return bridge.isConnected();
    }

    /** The user is back: pick reconnecting up again if it gave up while they were away. */
    void resumeReconnectIfGaveUp() {
        bridge.resumeReconnectIfGaveUp();
    }

    boolean sendRaw(String line) {
        return bridge.sendRaw(line);
    }

    /**
     * Sends the message {@code {"type": type, key1: value1, ...}}. A null value leaves its key out,
     * which is how optional fields are written.
     */
    boolean send(String type, Object... keysAndValues) {
        return bridge.send(type, keysAndValues);
    }

    void setFileSink(BluetoothQueueBridge.FileSink sink) {
        bridge.setFileSink(sink);
    }

    boolean sendQueueRequests(List<BluetoothQueueBridge.TrackRequest> requests) {
        if (!bridge.isConnected()) {
            pendingRequests = requests;
            startRemoteSetup();
            return false;
        }
        boolean sent = bridge.sendQueueRequests(requests);
        if (!sent) {
            Toast.makeText(activity, R.string.bt_not_connected, Toast.LENGTH_SHORT).show();
        }
        return sent;
    }

    boolean sendQueueRequest(String name, String relativePath, String title, String artist, String date) {
        List<BluetoothQueueBridge.TrackRequest> list = new ArrayList<>(1);
        list.add(new BluetoothQueueBridge.TrackRequest(name, relativePath, title, artist, date));
        return sendQueueRequests(list);
    }

    /**
     * Called from the activity's onDestroy. On a configuration change (e.g. rotation) the bridge
     * is left running so the connection survives — we only detach this dying activity as its
     * listener. On a genuine finish, the bridge is fully torn down.
     */
    void onActivityDestroyed(boolean changingConfigurations) {
        dismissDialog();
        unregisterBondingReceiver();
        bridge.setListener(null);
        if (!changingConfigurations) {
            // The file sender/receiver are app-scoped, so a rotation keeps feeding them mid-file.
            // A link still up reports its loss to the sink it fed even after this detaches it.
            bridge.setFileSink(null);
            bridge.shutdown();
        }
    }

    void dismissDialog() {
        if (devicePickerDialog != null && devicePickerDialog.isShowing()) {
            devicePickerDialog.dismiss();
        }
    }

    private void ensurePermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ArrayList<String> missing = new ArrayList<>();
            if (!granted(Manifest.permission.BLUETOOTH_CONNECT)) missing.add(Manifest.permission.BLUETOOTH_CONNECT);
            // Server mode makes the phone discoverable when no phone is paired. Same "Nearby devices"
            // group as CONNECT, so this adds no second prompt.
            if (pendingMode == 1 && !granted(Manifest.permission.BLUETOOTH_ADVERTISE)) {
                missing.add(Manifest.permission.BLUETOOTH_ADVERTISE);
            }
            if (!missing.isEmpty()) {
                activity.requestPermissions(missing.toArray(new String[0]), PERMISSION_REQUEST_CODE);
                return;
            }
        }
        showModeDialog();
    }

    private boolean granted(String permission) {
        return activity.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private void showModeDialog() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                && activity.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) {
            ensurePermissions();
            return;
        }
        if (bluetoothAdapter == null) {
            Toast.makeText(activity, R.string.bt_not_available, Toast.LENGTH_LONG).show();
            return;
        }
        if (!bluetoothAdapter.isEnabled()) {
            activity.startActivity(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE));
            return;
        }
        // The launcher always picks the mode up front (server=1 / client=0), so apply it directly;
        // there is no longer an interactive mode dialog.
        if (pendingMode == 1) {
            applyServerMode();
        } else if (pendingMode == 0) {
            applyClientMode();
        }
    }

    private void applyServerMode() {
        serverMode = true;
        // If the shared bridge is already listening (e.g. re-attaching after rotation), leave it —
        // restarting would drop a connected client. Only stand the server up on first setup.
        if (!bridge.isServerRunning()) {
            bridge.disconnect();
            bridge.startServer(bluetoothAdapter);
            // Inside the guard so a rotation doesn't reopen Settings.
            if (!hasPairedPhone()) {
                Toast.makeText(activity, R.string.bt_pair_controller_phone, Toast.LENGTH_LONG).show();
                makeDiscoverable();
            }
        }
        callback.onModeSelected();
    }

    private void applyClientMode() {
        serverMode = false;
        // Likewise, skip the device picker / reconnect when the shared bridge is already connected
        // or reconnecting — the surviving connection just needs the new activity to re-sync (handled
        // via onModeSelected below).
        if (!bridge.isClientActive()) {
            bridge.stopServer();
            pickServerDevice();
        }
        callback.onModeSelected();
    }

    private void pickServerDevice() {
        if (bluetoothAdapter == null) return;

        Set<BluetoothDevice> bondedDevices = bluetoothAdapter.getBondedDevices();
        ArrayList<BluetoothDevice> devices = new ArrayList<>();
        if (bondedDevices != null) {
            for (BluetoothDevice device : bondedDevices) {
                if (couldBeServer(device)) devices.add(device);
            }
        }
        if (devices.isEmpty()) {
            Toast.makeText(activity, R.string.bt_no_paired_devices, Toast.LENGTH_LONG).show();
        }

        ArrayList<String> items = new ArrayList<>();
        int selectedIndex = -1;

        java.util.HashMap<String, Integer> nameCount = new java.util.HashMap<>();
        for (BluetoothDevice device : devices) {
            String name = device.getName() != null ? device.getName() : activity.getString(R.string.unknown_device);
            nameCount.put(name, nameCount.getOrDefault(name, 0) + 1);
        }

        for (int i = 0; i < devices.size(); i++) {
            BluetoothDevice device = devices.get(i);
            String name = device.getName() != null ? device.getName() : activity.getString(R.string.unknown_device);
            boolean duplicate = nameCount.getOrDefault(name, 0) > 1;
            items.add(duplicate ? name + "\n" + device.getAddress() : name);
            if (device.getAddress() != null && device.getAddress().equals(targetDeviceAddress)) {
                selectedIndex = i;
            }
        }

        android.widget.ArrayAdapter<String> adapter = new android.widget.ArrayAdapter<>(
                activity, android.R.layout.simple_list_item_1, items);
        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                .setTitle(R.string.bt_select_server_device)
                .setAdapter(adapter, (dialog, which) -> connectToServer(devices.get(which)))
                .setNegativeButton(android.R.string.cancel, (dialog, which) -> unregisterBondingReceiver());

        if (selectedIndex >= 0) {
            int remembered = selectedIndex;
            builder.setNeutralButton(R.string.bt_connect_remembered,
                    (dialog, which) -> connectToServer(devices.get(remembered)));
        }

        devicePickerDialog = builder.create();
        android.widget.ListView list = devicePickerDialog.getListView();
        android.widget.TextView pairNew = (android.widget.TextView) activity.getLayoutInflater()
                .inflate(android.R.layout.simple_list_item_1, list, false);
        pairNew.setText(R.string.bt_pair_new_device);
        list.addFooterView(pairNew, null, true);
        // replaces the dialog's own listener: the footer must keep the picker open, so a device
        // paired in Settings shows up here via the bonding receiver when the user comes back
        AlertDialog pickerDialog = devicePickerDialog;
        list.setOnItemClickListener((parent, view, position, id) -> {
            if (position < devices.size()) {
                pickerDialog.dismiss();
                connectToServer(devices.get(position));
            } else {
                openPairingSettings();
            }
        });
        devicePickerDialog.show();
        registerBondingReceiver(devices, items, adapter);
    }

    private boolean hasPairedPhone() {
        Set<BluetoothDevice> bonded = bluetoothAdapter.getBondedDevices();
        if (bonded != null) {
            for (BluetoothDevice device : bonded) {
                if (couldBeServer(device)) return true;
            }
        }
        return false;
    }

    /** The server is another phone (or tablet) running this app; earbuds, speakers, watches and cars never are. */
    private boolean couldBeServer(BluetoothDevice device) {
        if (device.getAddress() != null && device.getAddress().equals(targetDeviceAddress)) return true;
        android.bluetooth.BluetoothClass btClass = device.getBluetoothClass();
        if (btClass == null) return true;
        int major = btClass.getMajorDeviceClass();
        return major == android.bluetooth.BluetoothClass.Device.Major.PHONE
                || major == android.bluetooth.BluetoothClass.Device.Major.COMPUTER // tablets report this
                || major == android.bluetooth.BluetoothClass.Device.Major.UNCATEGORIZED;
    }

    /** Lets the controller phone find this one; plain Bluetooth settings leave it hidden. */
    private void makeDiscoverable() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !granted(Manifest.permission.BLUETOOTH_ADVERTISE)) {
            openPairingSettings();
            return;
        }
        try {
            activity.startActivity(new Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE));
        } catch (android.content.ActivityNotFoundException | SecurityException e) {
            openPairingSettings();
        }
    }

    private void openPairingSettings() {
        // the "Pair new device" screen is not a public action, and AOSP guards it with BLUETOOTH_SCAN,
        // which this app doesn't hold; plain Bluetooth settings is the fallback for both
        try {
            activity.startActivity(new Intent("android.settings.BLUETOOTH_PAIRING_SETTINGS"));
        } catch (android.content.ActivityNotFoundException | SecurityException e) {
            activity.startActivity(new Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS));
        }
    }

    private void connectToServer(BluetoothDevice device) {
        if (device == null) return;
        targetDeviceAddress = device.getAddress();
        activity.getSharedPreferences(PREFS_BLUETOOTH, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_TARGET_DEVICE, targetDeviceAddress)
                .apply();
        bridge.connect(device);
    }

    private void registerBondingReceiver(ArrayList<BluetoothDevice> devices,
                                         ArrayList<String> items,
                                         android.widget.ArrayAdapter<String> adapter) {
        unregisterBondingReceiver();
        bondingReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (!BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(intent.getAction())) return;
                BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                int bondState = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE);
                String deviceName = device != null && device.getName() != null ? device.getName() : activity.getString(R.string.unknown_device);
                if (device != null && bondState == BluetoothDevice.BOND_BONDED && couldBeServer(device)) {
                    boolean exists = false;
                    for (BluetoothDevice d : devices) {
                        if (d.getAddress().equals(device.getAddress())) { exists = true; break; }
                    }
                    if (!exists) {
                        boolean nameCollision = false;
                        for (BluetoothDevice d : devices) {
                            if (deviceName.equals(d.getName() != null ? d.getName() : activity.getString(R.string.unknown_device))) {
                                nameCollision = true;
                                break;
                            }
                        }
                        devices.add(device);
                        items.add(nameCollision ? deviceName + "\n" + device.getAddress() : deviceName);
                        adapter.notifyDataSetChanged();
                        Toast.makeText(activity, activity.getString(R.string.bt_device_paired, deviceName), Toast.LENGTH_SHORT).show();
                    }
                } else if (device != null && bondState == BluetoothDevice.BOND_NONE) {
                    for (int i = 0; i < devices.size(); i++) {
                        if (devices.get(i).getAddress().equals(device.getAddress())) {
                            devices.remove(i);
                            items.remove(i);
                            adapter.notifyDataSetChanged();
                            Toast.makeText(activity, activity.getString(R.string.bt_device_unpaired, deviceName), Toast.LENGTH_SHORT).show();
                            break;
                        }
                    }
                }
            }
        };
        IntentFilter filter = new IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            activity.registerReceiver(bondingReceiver, filter, Context.RECEIVER_EXPORTED);
        } else {
            activity.registerReceiver(bondingReceiver, filter);
        }
    }

    private void unregisterBondingReceiver() {
        if (bondingReceiver != null) {
            try {
                activity.unregisterReceiver(bondingReceiver);
            } catch (IllegalArgumentException ignored) {
            }
            bondingReceiver = null;
        }
    }
}
