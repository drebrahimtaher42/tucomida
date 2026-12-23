package food.tucomida.pos;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import android.widget.ArrayAdapter;
import android.widget.Toast;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Native Android BLE GATT bridge exposing window.TucomidaBle for the
 * navigator.bluetooth polyfill injected by TucomidaNative.
 * Enables TuComida Cashier's bt-printer.js (Xprinter 58mm BLE) to work
 * natively inside Android WebView with auto-reconnect and full GATT flow control.
 */
public class TucomidaBlePrinter {

    public static final String NAME = "TucomidaBle";
    private static final int REQ_BLE = 9202;
    private static final long SCAN_DURATION_MS = 8000L;
    private static final String PREFS_NAME = "tc_ble";
    private static final String PREF_LAST_ID = "last_id";
    private static final String PREF_LAST_NAME = "last_name";

    private static final String SVC_PRINTER_1 = "000018f0-0000-1000-8000-00805f9b34fb";
    private static final String SVC_PRINTER_2 = "e7810a71-73ae-499d-8c15-faa9aef0c3f2";

    private final Activity activity;
    private final WebView webView;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final BluetoothAdapter adapter;

    private Runnable pendingAfterPermission;
    private int pendingPermissionRejectCb = -1;

    private boolean scanning = false;
    private ScanCallback scanCallback;
    private Runnable stopScanRunnable;
    private AlertDialog pickerDialog;
    private ArrayAdapter<String> pickerAdapter;
    private final List<DeviceEntry> discoveredList = new ArrayList<>();
    private final Map<String, DeviceEntry> discoveredMap = new LinkedHashMap<>();

    private BluetoothGatt activeGatt;
    private String activeDeviceId;
    private int pendingConnectCb = -1;
    private int pendingWriteCb = -1;
    private boolean connectResultSent = false;
    private boolean servicesDiscoveredStarted = false;
    private Runnable mtuFallbackRunnable;

    private static class DeviceEntry {
        final String id;
        final String name;
        final boolean priority;
        final BluetoothDevice device;

        DeviceEntry(String id, String name, boolean priority, BluetoothDevice device) {
            this.id = id;
            this.name = name;
            this.priority = priority;
            this.device = device;
        }
    }

    public TucomidaBlePrinter(Activity activity, WebView webView) {
        this.activity = activity;
        this.webView = webView;
        BluetoothManager bm = (BluetoothManager) activity.getSystemService(Context.BLUETOOTH_SERVICE);
        this.adapter = (bm != null) ? bm.getAdapter() : BluetoothAdapter.getDefaultAdapter();
    }

    @JavascriptInterface
    public boolean isAvailable() {
        return adapter != null;
    }

    @JavascriptInterface
    public void getDevices(final int cbId) {
        mainHandler.post(() -> {
            JSONArray arr = new JSONArray();
            SharedPreferences prefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            String lastId = prefs.getString(PREF_LAST_ID, null);
            String lastName = prefs.getString(PREF_LAST_NAME, "");
            if (lastId != null && !lastId.isEmpty()) {
                try {
                    JSONObject obj = new JSONObject();
                    obj.put("id", lastId);
                    obj.put("name", lastName != null ? lastName : "");
                    arr.put(obj);
                } catch (JSONException ignored) {}
            }
            resolveJs(cbId, true, arr.toString());
        });
    }

    @JavascriptInterface
    public void requestDevice(final int cbId) {
        mainHandler.post(() -> {
            if (adapter == null) {
                rejectJs(cbId, "البلوتوث غير متاح على هذا الجهاز");
                return;
            }
            withBlePermissions(cbId, () -> {
                if (!isBluetoothEnabled()) {
                    toast(activity.getString(R.string.bt_disabled));
                    rejectJs(cbId, activity.getString(R.string.bt_disabled));
                    return;
                }
                showPickerAndScan(cbId);
            });
        });
    }

    @JavascriptInterface
    @SuppressLint("MissingPermission")
    public void connect(final String deviceId, final int cbId) {
        mainHandler.post(() -> {
            if (adapter == null || deviceId == null || deviceId.trim().isEmpty()) {
                rejectJs(cbId, "معرّف الطابعة غير صالح");
                return;
            }
            withBlePermissions(cbId, () -> {
                if (!isBluetoothEnabled()) {
                    rejectJs(cbId, activity.getString(R.string.bt_disabled));
                    return;
                }
                try {
                    // Fail any previous pending connect
                    if (pendingConnectCb >= 0) {
                        int old = pendingConnectCb;
                        pendingConnectCb = -1;
                        rejectJs(old, "تم استبدال محاولة الاتصال");
                    }
                    closeActiveGattSilent();

                    BluetoothDevice device = null;
                    DeviceEntry known = discoveredMap.get(deviceId);
                    if (known != null) {
                        device = known.device;
                    }
                    if (device == null) {
                        device = adapter.getRemoteDevice(deviceId);
                    }
                    if (device == null) {
                        rejectJs(cbId, "لم يتم العثور على الطابعة");
                        return;
                    }

                    pendingConnectCb = cbId;
                    activeDeviceId = deviceId;
                    connectResultSent = false;
                    servicesDiscoveredStarted = false;

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        activeGatt = device.connectGatt(activity, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
                    } else {
                        activeGatt = device.connectGatt(activity, false, gattCallback);
                    }
                } catch (Exception e) {
                    pendingConnectCb = -1;
                    activeDeviceId = null;
                    rejectJs(cbId, "تعذر الاتصال بالطابعة: " + safeMsg(e));
                }
            });
        });
    }

    @JavascriptInterface
    @SuppressLint("MissingPermission")
    public void disconnect(final String deviceId) {
        mainHandler.post(() -> {
            if (activeGatt != null && (deviceId == null || deviceId.equals(activeDeviceId))) {
                String oldId = activeDeviceId;
                closeActiveGattSilent();
                failPendingCallbacks("تم فصل الطابعة");
                if (oldId != null) {
                    emitDisconnected(oldId);
                }
            }
        });
    }

    @JavascriptInterface
    @SuppressLint("MissingPermission")
    public void writeCharacteristic(
        final String deviceId,
        final String serviceUuid,
        final String charUuid,
        final String base64Data,
        final boolean withResponse,
        final int cbId
    ) {
        mainHandler.post(() -> {
            if (activeGatt == null || activeDeviceId == null || !activeDeviceId.equals(deviceId)) {
                rejectJs(cbId, "الطابعة غير متصلة");
                return;
            }
            if (!hasBlePermissions()) {
                rejectJs(cbId, activity.getString(R.string.bt_permission_denied));
                return;
            }
            try {
                BluetoothGattCharacteristic ch = findCharacteristic(activeGatt, serviceUuid, charUuid);
                if (ch == null) {
                    rejectJs(cbId, "قناة الطباعة غير متاحة");
                    return;
                }
                byte[] bytes = Base64.decode(base64Data == null ? "" : base64Data, Base64.DEFAULT);
                int writeType = withResponse
                    ? BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    : BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;

                if (pendingWriteCb >= 0) {
                    int old = pendingWriteCb;
                    pendingWriteCb = -1;
                    rejectJs(old, "تم مقاطعة أمر كتابة سابق");
                }
                pendingWriteCb = cbId;

                boolean started;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    int status = activeGatt.writeCharacteristic(ch, bytes, writeType);
                    started = (status == android.bluetooth.BluetoothStatusCodes.SUCCESS);
                } else {
                    ch.setWriteType(writeType);
                    ch.setValue(bytes);
                    started = activeGatt.writeCharacteristic(ch);
                }
                if (!started) {
                    pendingWriteCb = -1;
                    rejectJs(cbId, "فشل إرسال البيانات للطابعة");
                }
            } catch (Exception e) {
                pendingWriteCb = -1;
                rejectJs(cbId, "فشل إرسال البيانات للطابعة: " + safeMsg(e));
            }
        });
    }

    private BluetoothGattCharacteristic findCharacteristic(BluetoothGatt gatt, String serviceUuid, String charUuid) {
        if (serviceUuid != null && !serviceUuid.isEmpty() && charUuid != null && !charUuid.isEmpty()) {
            try {
                BluetoothGattService svc = gatt.getService(UUID.fromString(serviceUuid));
                if (svc != null) {
                    BluetoothGattCharacteristic ch = svc.getCharacteristic(UUID.fromString(charUuid));
                    if (ch != null) {
                        return ch;
                    }
                }
            } catch (IllegalArgumentException ignored) {}
        }
        if (charUuid != null && !charUuid.isEmpty()) {
            for (BluetoothGattService svc : gatt.getServices()) {
                for (BluetoothGattCharacteristic ch : svc.getCharacteristics()) {
                    if (ch.getUuid().toString().equalsIgnoreCase(charUuid)) {
                        return ch;
                    }
                }
            }
        }
        return null;
    }

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override
        @SuppressLint("MissingPermission")
        public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
            mainHandler.post(() -> {
                if (gatt != activeGatt) {
                    try { gatt.close(); } catch (Exception ignored) {}
                    return;
                }
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    servicesDiscoveredStarted = false;
                    // Request larger MTU for faster receipt streaming; fall back to discoverServices quickly.
                    cancelMtuFallback();
                    boolean mtuRequested = false;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        try {
                            mtuRequested = gatt.requestMtu(247);
                        } catch (Exception ignored) {}
                    }
                    if (mtuRequested) {
                        mtuFallbackRunnable = () -> {
                            if (gatt == activeGatt && !servicesDiscoveredStarted) {
                                servicesDiscoveredStarted = true;
                                try { gatt.discoverServices(); } catch (Exception e) {
                                    failConnectCallback("فشل اكتشاف خدمات الطابعة");
                                }
                            }
                        };
                        mainHandler.postDelayed(mtuFallbackRunnable, 1200L);
                    } else {
                        servicesDiscoveredStarted = true;
                        try {
                            gatt.discoverServices();
                        } catch (Exception e) {
                            failConnectCallback("فشل اكتشاف خدمات الطابعة");
                        }
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    String disconnectedId = activeDeviceId;
                    cancelMtuFallback();
                    try { gatt.close(); } catch (Exception ignored) {}
                    activeGatt = null;
                    activeDeviceId = null;
                    failPendingCallbacks("تم قطع الاتصال بالطابعة");
                    if (disconnectedId != null) {
                        emitDisconnected(disconnectedId);
                    }
                }
            });
        }

        @Override
        @SuppressLint("MissingPermission")
        public void onMtuChanged(BluetoothGatt gatt, int mtu, int status) {
            mainHandler.post(() -> {
                if (gatt != activeGatt) {
                    return;
                }
                cancelMtuFallback();
                if (!servicesDiscoveredStarted) {
                    servicesDiscoveredStarted = true;
                    try {
                        gatt.discoverServices();
                    } catch (Exception e) {
                        failConnectCallback("فشل اكتشاف خدمات الطابعة");
                    }
                }
            });
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            mainHandler.post(() -> {
                if (gatt != activeGatt) {
                    return;
                }
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    failConnectCallback("فشل اكتشاف خدمات الطابعة");
                    return;
                }
                JSONArray servicesJson = new JSONArray();
                try {
                    List<BluetoothGattService> services = gatt.getServices();
                    for (BluetoothGattService svc : services) {
                        JSONObject sObj = new JSONObject();
                        sObj.put("uuid", svc.getUuid().toString().toLowerCase(Locale.US));
                        JSONArray charsJson = new JSONArray();
                        for (BluetoothGattCharacteristic ch : svc.getCharacteristics()) {
                            int props = ch.getProperties();
                            boolean canWrite = (props & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0;
                            boolean canWriteNoResp = (props & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0;
                            JSONObject cObj = new JSONObject();
                            cObj.put("uuid", ch.getUuid().toString().toLowerCase(Locale.US));
                            cObj.put("write", canWrite);
                            cObj.put("writeWithoutResponse", canWriteNoResp);
                            charsJson.put(cObj);
                        }
                        sObj.put("characteristics", charsJson);
                        servicesJson.put(sObj);
                    }
                } catch (JSONException e) {
                    failConnectCallback("خطأ في قراءة خدمات الطابعة");
                    return;
                }
                if (pendingConnectCb >= 0 && !connectResultSent) {
                    connectResultSent = true;
                    int cb = pendingConnectCb;
                    pendingConnectCb = -1;
                    resolveJs(cb, true, servicesJson.toString());
                }
            });
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, int status) {
            mainHandler.post(() -> {
                if (gatt != activeGatt) {
                    return;
                }
                if (pendingWriteCb >= 0) {
                    int cb = pendingWriteCb;
                    pendingWriteCb = -1;
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        resolveJs(cb, true, "true");
                    } else {
                        rejectJs(cb, "فشل كتابة البيانات للطابعة (code " + status + ")");
                    }
                }
            });
        }
    };

    private void cancelMtuFallback() {
        if (mtuFallbackRunnable != null) {
            mainHandler.removeCallbacks(mtuFallbackRunnable);
            mtuFallbackRunnable = null;
        }
    }

    private void failConnectCallback(String msg) {
        if (pendingConnectCb >= 0 && !connectResultSent) {
            connectResultSent = true;
            int cb = pendingConnectCb;
            pendingConnectCb = -1;
            rejectJs(cb, msg);
        }
    }

    private void failPendingCallbacks(String msg) {
        failConnectCallback(msg);
        if (pendingWriteCb >= 0) {
            int cb = pendingWriteCb;
            pendingWriteCb = -1;
            rejectJs(cb, msg);
        }
    }

    @SuppressLint("MissingPermission")
    private void closeActiveGattSilent() {
        cancelMtuFallback();
        if (activeGatt != null) {
            try { activeGatt.disconnect(); } catch (Exception ignored) {}
            try { activeGatt.close(); } catch (Exception ignored) {}
            activeGatt = null;
        }
        activeDeviceId = null;
        connectResultSent = false;
        servicesDiscoveredStarted = false;
    }

    @SuppressLint("MissingPermission")
    private void showPickerAndScan(final int cbId) {
        stopScan();
        dismissPicker();
        discoveredList.clear();
        discoveredMap.clear();

        // Pre-populate bonded devices matching printer heuristics if available
        try {
            if (hasBlePermissions() && adapter.getBondedDevices() != null) {
                for (BluetoothDevice d : adapter.getBondedDevices()) {
                    addDiscoveredDevice(d, null, false);
                }
            }
        } catch (Exception ignored) {}

        final boolean[] settled = new boolean[] { false };
        pickerAdapter = new ArrayAdapter<>(activity, android.R.layout.simple_list_item_1, new ArrayList<>());
        refreshPickerAdapter();

        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.bt_picker_title) + "\n" + activity.getString(R.string.bt_scanning))
            .setAdapter(pickerAdapter, (dialog, which) -> {
                if (which < 0 || which >= discoveredList.size()) {
                    return;
                }
                DeviceEntry chosen = discoveredList.get(which);
                settled[0] = true;
                stopScan();
                saveLastDevice(chosen.id, chosen.name);
                try {
                    JSONObject obj = new JSONObject();
                    obj.put("id", chosen.id);
                    obj.put("name", chosen.name);
                    resolveJs(cbId, true, obj.toString());
                } catch (JSONException e) {
                    rejectJs(cbId, "خطأ في اختيار الطابعة");
                }
            })
            .setNegativeButton(activity.getString(R.string.bt_cancel), (dialog, which) -> {
                if (!settled[0]) {
                    settled[0] = true;
                    stopScan();
                    rejectJs(cbId, "AbortError");
                }
            })
            .setNeutralButton(activity.getString(R.string.bt_rescan), null)
            .setOnCancelListener(dialog -> {
                if (!settled[0]) {
                    settled[0] = true;
                    stopScan();
                    rejectJs(cbId, "AbortError");
                }
            });

        pickerDialog = builder.create();
        pickerDialog.setOnShowListener(d -> {
            if (pickerDialog != null && pickerDialog.getButton(AlertDialog.BUTTON_NEUTRAL) != null) {
                pickerDialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
                    if (!settled[0]) {
                        startBleScan();
                    }
                });
            }
        });
        pickerDialog.show();
        startBleScan();
    }

    @SuppressLint("MissingPermission")
    private void startBleScan() {
        stopScan();
        if (!hasBlePermissions() || !isBluetoothEnabled()) {
            return;
        }
        final BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) {
            updatePickerTitle(activity.getString(R.string.bt_no_devices));
            return;
        }

        scanning = true;
        updatePickerTitle(activity.getString(R.string.bt_picker_title) + "\n" + activity.getString(R.string.bt_scanning));

        scanCallback = new ScanCallback() {
            @Override
            public void onScanResult(int callbackType, ScanResult result) {
                mainHandler.post(() -> {
                    if (result != null && result.getDevice() != null) {
                        addDiscoveredDevice(result.getDevice(), result, true);
                    }
                });
            }

            @Override
            public void onBatchScanResults(List<ScanResult> results) {
                mainHandler.post(() -> {
                    if (results == null) return;
                    for (ScanResult r : results) {
                        if (r != null && r.getDevice() != null) {
                            addDiscoveredDevice(r.getDevice(), r, true);
                        }
                    }
                });
            }

            @Override
            public void onScanFailed(int errorCode) {
                mainHandler.post(() -> {
                    scanning = false;
                    updatePickerTitle(activity.getString(R.string.bt_picker_title));
                });
            }
        };

        try {
            ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build();
            scanner.startScan(null, settings, scanCallback);
        } catch (Exception e) {
            scanning = false;
            updatePickerTitle(activity.getString(R.string.bt_picker_title));
            return;
        }

        stopScanRunnable = () -> {
            stopScan();
            if (discoveredList.isEmpty()) {
                updatePickerTitle(activity.getString(R.string.bt_picker_title) + "\n" + activity.getString(R.string.bt_no_devices));
            } else {
                updatePickerTitle(activity.getString(R.string.bt_picker_title));
            }
        };
        mainHandler.postDelayed(stopScanRunnable, SCAN_DURATION_MS);
    }

    @SuppressLint("MissingPermission")
    private void stopScan() {
        if (stopScanRunnable != null) {
            mainHandler.removeCallbacks(stopScanRunnable);
            stopScanRunnable = null;
        }
        if (scanning && scanCallback != null && adapter != null && hasBlePermissions()) {
            try {
                BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
                if (scanner != null) {
                    scanner.stopScan(scanCallback);
                }
            } catch (Exception ignored) {}
        }
        scanning = false;
        scanCallback = null;
    }

    private void dismissPicker() {
        if (pickerDialog != null) {
            try {
                if (pickerDialog.isShowing()) {
                    pickerDialog.dismiss();
                }
            } catch (Exception ignored) {}
            pickerDialog = null;
        }
    }

    private void updatePickerTitle(String title) {
        if (pickerDialog != null && pickerDialog.isShowing()) {
            pickerDialog.setTitle(title);
        }
    }

    @SuppressLint("MissingPermission")
    private void addDiscoveredDevice(BluetoothDevice device, ScanResult result, boolean refreshUi) {
        String id = device.getAddress();
        if (id == null || id.isEmpty()) {
            return;
        }
        String name = null;
        try {
            name = device.getName();
        } catch (Exception ignored) {}
        if ((name == null || name.trim().isEmpty()) && result != null && result.getScanRecord() != null) {
            name = result.getScanRecord().getDeviceName();
        }
        boolean priority = isLikelyPrinter(name, result);
        if ((name == null || name.trim().isEmpty()) && !priority) {
            return;
        }
        String displayName = (name != null && !name.trim().isEmpty()) ? name.trim() : ("BLE Printer (" + id + ")");

        DeviceEntry existing = discoveredMap.get(id);
        if (existing != null) {
            if (!existing.priority && priority) {
                discoveredMap.put(id, new DeviceEntry(id, displayName, true, device));
            } else {
                return;
            }
        } else {
            discoveredMap.put(id, new DeviceEntry(id, displayName, priority, device));
        }

        discoveredList.clear();
        discoveredList.addAll(discoveredMap.values());
        Collections.sort(discoveredList, (a, b) -> {
            if (a.priority != b.priority) {
                return a.priority ? -1 : 1;
            }
            return a.name.compareToIgnoreCase(b.name);
        });

        if (refreshUi) {
            refreshPickerAdapter();
        }
    }

    private static boolean isLikelyPrinter(String name, ScanResult result) {
        if (result != null && result.getScanRecord() != null && result.getScanRecord().getServiceUuids() != null) {
            for (ParcelUuid pu : result.getScanRecord().getServiceUuids()) {
                String u = pu.getUuid().toString().toLowerCase(Locale.US);
                if (SVC_PRINTER_1.equals(u) || SVC_PRINTER_2.equals(u)) {
                    return true;
                }
            }
        }
        if (name != null) {
            String lower = name.toLowerCase(Locale.US);
            return lower.contains("xprinter")
                || lower.contains("printer")
                || lower.contains("4b-")
                || lower.contains("mtp")
                || lower.contains("rpp")
                || lower.contains("pos");
        }
        return false;
    }

    private void refreshPickerAdapter() {
        if (pickerAdapter == null) {
            return;
        }
        pickerAdapter.clear();
        for (DeviceEntry entry : discoveredList) {
            String label = (entry.priority ? "🖨 " : "• ") + entry.name;
            pickerAdapter.add(label);
        }
        pickerAdapter.notifyDataSetChanged();
    }

    private void saveLastDevice(String id, String name) {
        activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_LAST_ID, id)
            .putString(PREF_LAST_NAME, name != null ? name : "")
            .apply();
    }

    private boolean isBluetoothEnabled() {
        try {
            return adapter != null && adapter.isEnabled();
        } catch (SecurityException e) {
            return false;
        }
    }

    private String[] requiredPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return new String[] {
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            };
        }
        return new String[] { Manifest.permission.ACCESS_FINE_LOCATION };
    }

    private boolean hasBlePermissions() {
        for (String perm : requiredPermissions()) {
            if (ContextCompat.checkSelfPermission(activity, perm) != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
        }
        return true;
    }

    private void withBlePermissions(int rejectCbId, Runnable action) {
        if (hasBlePermissions()) {
            action.run();
            return;
        }
        pendingAfterPermission = action;
        pendingPermissionRejectCb = rejectCbId;
        ActivityCompat.requestPermissions(activity, requiredPermissions(), REQ_BLE);
    }

    /** Returns true when the permission result belonged to this bridge. */
    public boolean onPermissionResult(int requestCode, int[] grantResults) {
        if (requestCode != REQ_BLE) {
            return false;
        }
        Runnable action = pendingAfterPermission;
        int rejectCb = pendingPermissionRejectCb;
        pendingAfterPermission = null;
        pendingPermissionRejectCb = -1;

        boolean allGranted = grantResults != null && grantResults.length > 0;
        if (allGranted) {
            for (int res : grantResults) {
                if (res != PackageManager.PERMISSION_GRANTED) {
                    allGranted = false;
                    break;
                }
            }
        }
        if (allGranted && action != null) {
            action.run();
        } else {
            String msg = activity.getString(R.string.bt_permission_denied);
            toast(msg);
            if (rejectCb >= 0) {
                rejectJs(rejectCb, msg);
            }
        }
        return true;
    }

    public void destroy() {
        mainHandler.removeCallbacksAndMessages(null);
        stopScan();
        dismissPicker();
        closeActiveGattSilent();
        failPendingCallbacks("تم إغلاق التطبيق");
    }

    private void resolveJs(int cbId, boolean ok, String jsonPayload) {
        String js = "window.__tcBleResolve&&window.__tcBleResolve("
            + cbId + "," + (ok ? "true" : "false") + ","
            + (jsonPayload != null ? jsonPayload : "null") + ");";
        webView.post(() -> webView.evaluateJavascript(js, null));
    }

    private void rejectJs(int cbId, String message) {
        String js = "window.__tcBleResolve&&window.__tcBleResolve("
            + cbId + ",false," + JSONObject.quote(message != null ? message : "BLE error") + ");";
        webView.post(() -> webView.evaluateJavascript(js, null));
    }

    private void emitDisconnected(String deviceId) {
        String js = "window.__tcBleDisconnected&&window.__tcBleDisconnected("
            + JSONObject.quote(deviceId) + ");";
        webView.post(() -> webView.evaluateJavascript(js, null));
    }

    private static String safeMsg(Exception e) {
        String m = e != null ? e.getMessage() : null;
        return (m != null && !m.isEmpty()) ? m : "error";
    }

    private void toast(final String message) {
        activity.runOnUiThread(() -> Toast.makeText(activity, message, Toast.LENGTH_LONG).show());
    }
}
