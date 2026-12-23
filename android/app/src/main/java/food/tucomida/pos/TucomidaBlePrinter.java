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
import android.bluetooth.BluetoothSocket;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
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
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Dual-mode Android Bluetooth Thermal Printer bridge (Classic SPP RFCOMM + BLE GATT)
 * exposing window.TucomidaBle for the navigator.bluetooth polyfill in TucomidaNative.
 *
 * Works with both paired Classic Bluetooth thermal printers (Xprinter / POS-58 / etc.)
 * and BLE GATT printers, even on Android 6-11 tablets where GPS/Location may be off.
 */
public class TucomidaBlePrinter {

    public static final String NAME = "TucomidaBle";
    private static final int REQ_BLE_CONNECT = 9202;
    private static final int REQ_BLE_PICKER = 9203;
    private static final long SCAN_DURATION_MS = 8000L;
    private static final long CONNECT_TIMEOUT_MS = 9000L;
    private static final long WRITE_TIMEOUT_MS = 8000L;

    private static final String PREFS_NAME = "tc_ble";
    private static final String PREF_LAST_ID = "last_id";
    private static final String PREF_LAST_NAME = "last_name";

    private static final UUID SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
    private static final String SVC_PRINTER_1 = "000018f0-0000-1000-8000-00805f9b34fb";
    private static final String SVC_PRINTER_2 = "e7810a71-73ae-499d-8c15-faa9aef0c3f2";
    private static final String VIRTUAL_CHAR_UUID = "00002af1-0000-1000-8000-00805f9b34fb";

    private final Activity activity;
    private final WebView webView;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final BluetoothAdapter adapter;
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();
    private volatile boolean destroyed = false;

    private Runnable pendingAfterPermission;
    private int pendingPermissionRejectCb = -1;
    private int pendingPermissionRequestCode = 0;

    private boolean scanning = false;
    private ScanCallback scanCallback;
    private BroadcastReceiver discoveryReceiver;
    private boolean discoveryRegistered = false;
    private Runnable stopScanRunnable;
    private AlertDialog pickerDialog;
    private ArrayAdapter<String> pickerAdapter;
    private final List<DeviceEntry> discoveredList = new ArrayList<>();
    private final Map<String, DeviceEntry> discoveredMap = new LinkedHashMap<>();

    // Active transport state (either Classic SPP OR BLE GATT)
    private BluetoothGatt activeGatt;
    private BluetoothSocket activeSppSocket;
    private OutputStream activeSppOut;
    private String activeDeviceId;

    private int pendingConnectCb = -1;
    private int pendingWriteCb = -1;
    private boolean connectResultSent = false;
    private boolean servicesDiscoveredStarted = false;
    private boolean allowSppFallbackFromGatt = false;
    private Runnable mtuFallbackRunnable;
    private Runnable connectTimeoutRunnable;
    private Runnable writeTimeoutRunnable;

    private static class DeviceEntry {
        final String id;
        final String name;
        final boolean priority;
        final boolean bonded;
        final boolean bleAdvertised;
        final BluetoothDevice device;

        DeviceEntry(
            String id,
            String name,
            boolean priority,
            boolean bonded,
            boolean bleAdvertised,
            BluetoothDevice device
        ) {
            this.id = id;
            this.name = name;
            this.priority = priority;
            this.bonded = bonded;
            this.bleAdvertised = bleAdvertised;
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
    @SuppressLint("MissingPermission")
    public void getDevices(final int cbId) {
        mainHandler.post(() -> {
            JSONArray arr = new JSONArray();
            Set<String> seenIds = new LinkedHashSet<>();
            SharedPreferences prefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            String lastId = prefs.getString(PREF_LAST_ID, null);
            String lastName = prefs.getString(PREF_LAST_NAME, "");
            if (lastId != null && !lastId.isEmpty()) {
                seenIds.add(lastId);
                try {
                    JSONObject obj = new JSONObject();
                    obj.put("id", lastId);
                    obj.put("name", lastName != null ? lastName : "");
                    arr.put(obj);
                } catch (JSONException ignored) {}
            }
            if (adapter != null && hasConnectPermission()) {
                try {
                    Set<BluetoothDevice> bonded = adapter.getBondedDevices();
                    if (bonded != null) {
                        for (BluetoothDevice d : bonded) {
                            if (d == null) continue;
                            String addr = d.getAddress();
                            if (addr == null || addr.isEmpty() || seenIds.contains(addr)) continue;
                            String dName = safeDeviceName(d);
                            if (isLikelyPrinter(dName, null)) {
                                seenIds.add(addr);
                                try {
                                    JSONObject obj = new JSONObject();
                                    obj.put("id", addr);
                                    obj.put("name", dName != null ? dName : ("Printer (" + addr + ")"));
                                    arr.put(obj);
                                } catch (JSONException ignored) {}
                            }
                        }
                    }
                } catch (Exception ignored) {}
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
            requestPickerPermissions(cbId, () -> {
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
            withConnectPermission(cbId, () -> {
                if (!isBluetoothEnabled()) {
                    rejectJs(cbId, activity.getString(R.string.bt_disabled));
                    return;
                }
                stopScan();
                try {
                    adapter.cancelDiscovery();
                } catch (Exception ignored) {}

                try {
                    if (pendingConnectCb >= 0) {
                        int old = pendingConnectCb;
                        pendingConnectCb = -1;
                        rejectJs(old, "تم استبدال محاولة الاتصال");
                    }
                    closeActiveConnectionsSilent();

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

                    int devType = BluetoothDevice.DEVICE_TYPE_UNKNOWN;
                    int bondState = BluetoothDevice.BOND_NONE;
                    try {
                        devType = device.getType();
                        bondState = device.getBondState();
                    } catch (Exception ignored) {}

                    boolean preferBleFirst = (devType == BluetoothDevice.DEVICE_TYPE_LE)
                        || (known != null && known.bleAdvertised && !known.bonded && bondState != BluetoothDevice.BOND_BONDED);

                    if (preferBleFirst) {
                        connectGattInternal(device, deviceId, cbId, true);
                    } else {
                        connectSppInternal(device, deviceId, cbId, true);
                    }
                } catch (Exception e) {
                    pendingConnectCb = -1;
                    activeDeviceId = null;
                    rejectJs(cbId, "تعذر الاتصال بالطابعة: " + safeMsg(e));
                }
            });
        });
    }

    @SuppressLint("MissingPermission")
    private void connectSppInternal(
        final BluetoothDevice device,
        final String deviceId,
        final int cbId,
        final boolean allowGattFallback
    ) {
        ioExecutor.execute(() -> {
            if (destroyed || pendingConnectCb != cbId || !deviceId.equals(activeDeviceId)) {
                return;
            }
            BluetoothSocket socket = null;
            Exception lastErr = null;

            try {
                try {
                    adapter.cancelDiscovery();
                } catch (Exception ignored) {}

                try {
                    socket = device.createRfcommSocketToServiceRecord(SPP_UUID);
                    socket.connect();
                } catch (Exception secureErr) {
                    lastErr = secureErr;
                    if (socket != null) {
                        try { socket.close(); } catch (Exception ignored) {}
                        socket = null;
                    }
                    try {
                        socket = device.createInsecureRfcommSocketToServiceRecord(SPP_UUID);
                        socket.connect();
                        lastErr = null;
                    } catch (Exception insecureErr) {
                        lastErr = insecureErr;
                        if (socket != null) {
                            try { socket.close(); } catch (Exception ignored) {}
                            socket = null;
                        }
                    }
                }
            } catch (Exception e) {
                lastErr = e;
                if (socket != null) {
                    try { socket.close(); } catch (Exception ignored) {}
                    socket = null;
                }
            }

            final BluetoothSocket connectedSocket = socket;
            final Exception finalErr = lastErr;
            mainHandler.post(() -> {
                if (destroyed || pendingConnectCb != cbId || !deviceId.equals(activeDeviceId)) {
                    if (connectedSocket != null) {
                        try { connectedSocket.close(); } catch (Exception ignored) {}
                    }
                    return;
                }
                if (connectedSocket != null && connectedSocket.isConnected()) {
                    try {
                        OutputStream out = connectedSocket.getOutputStream();
                        activeSppSocket = connectedSocket;
                        activeSppOut = out;
                        saveLastDevice(deviceId, safeDeviceName(device));

                        JSONArray virtualServices = new JSONArray();
                        JSONObject svc = new JSONObject();
                        svc.put("uuid", SVC_PRINTER_1);
                        JSONArray chars = new JSONArray();
                        JSONObject ch = new JSONObject();
                        ch.put("uuid", VIRTUAL_CHAR_UUID);
                        ch.put("write", true);
                        ch.put("writeWithoutResponse", false);
                        chars.put(ch);
                        svc.put("characteristics", chars);
                        virtualServices.put(svc);

                        if (pendingConnectCb == cbId && !connectResultSent) {
                            connectResultSent = true;
                            pendingConnectCb = -1;
                            resolveJs(cbId, true, virtualServices.toString());
                        }
                        return;
                    } catch (Exception streamErr) {
                        try { connectedSocket.close(); } catch (Exception ignored) {}
                        activeSppSocket = null;
                        activeSppOut = null;
                    }
                }

                if (allowGattFallback) {
                    connectGattInternal(device, deviceId, cbId, false);
                } else {
                    failConnectCallback("تعذر الاتصال بالطابعة — تأكد من تشغيلها والقرب منها"
                        + (finalErr != null ? " (" + safeMsg(finalErr) + ")" : ""));
                }
            });
        });
    }

    @SuppressLint("MissingPermission")
    private void connectGattInternal(
        final BluetoothDevice device,
        final String deviceId,
        final int cbId,
        final boolean allowSppFallback
    ) {
        if (destroyed || pendingConnectCb != cbId || !deviceId.equals(activeDeviceId)) {
            return;
        }
        allowSppFallbackFromGatt = allowSppFallback;
        cancelConnectTimeout();
        connectTimeoutRunnable = () -> {
            if (pendingConnectCb == cbId && !connectResultSent && deviceId.equals(activeDeviceId)) {
                closeActiveGattOnly();
                if (allowSppFallback) {
                    connectSppInternal(device, deviceId, cbId, false);
                } else {
                    failConnectCallback("انتهت مهلة الاتصال بالطابعة — تأكد من تشغيلها");
                }
            }
        };
        mainHandler.postDelayed(connectTimeoutRunnable, CONNECT_TIMEOUT_MS);

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                activeGatt = device.connectGatt(activity, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
            } else {
                activeGatt = device.connectGatt(activity, false, gattCallback);
            }
            if (activeGatt == null) {
                cancelConnectTimeout();
                if (allowSppFallback) {
                    connectSppInternal(device, deviceId, cbId, false);
                } else {
                    failConnectCallback("تعذر فتح اتصال البلوتوث بالطابعة");
                }
            }
        } catch (Exception e) {
            cancelConnectTimeout();
            if (allowSppFallback) {
                connectSppInternal(device, deviceId, cbId, false);
            } else {
                failConnectCallback("تعذر الاتصال بالطابعة: " + safeMsg(e));
            }
        }
    }

    @JavascriptInterface
    @SuppressLint("MissingPermission")
    public void disconnect(final String deviceId) {
        mainHandler.post(() -> {
            if ((activeGatt != null || activeSppSocket != null)
                && (deviceId == null || deviceId.equals(activeDeviceId))) {
                String oldId = activeDeviceId;
                closeActiveConnectionsSilent();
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
            if (activeDeviceId == null || !activeDeviceId.equals(deviceId)) {
                rejectJs(cbId, "الطابعة غير متصلة");
                return;
            }
            final byte[] bytes;
            try {
                bytes = Base64.decode(base64Data == null ? "" : base64Data, Base64.DEFAULT);
            } catch (Exception e) {
                rejectJs(cbId, "بيانات الطباعة غير صالحة");
                return;
            }

            // Classic SPP transport
            final OutputStream sppOut = activeSppOut;
            final BluetoothSocket sppSock = activeSppSocket;
            if (sppOut != null && sppSock != null && sppSock.isConnected()) {
                ioExecutor.execute(() -> {
                    try {
                        sppOut.write(bytes);
                        sppOut.flush();
                        mainHandler.post(() -> {
                            if (!destroyed) {
                                resolveJs(cbId, true, "true");
                            }
                        });
                    } catch (IOException e) {
                        mainHandler.post(() -> {
                            String oldId = activeDeviceId;
                            closeActiveConnectionsSilent();
                            failPendingCallbacks("انقطع الاتصال بالطابعة");
                            rejectJs(cbId, "انقطع الاتصال بالطابعة: " + safeMsg(e));
                            if (oldId != null) {
                                emitDisconnected(oldId);
                            }
                        });
                    }
                });
                return;
            }

            // BLE GATT transport
            if (activeGatt == null) {
                rejectJs(cbId, "الطابعة غير متصلة");
                return;
            }
            if (!hasConnectPermission()) {
                rejectJs(cbId, activity.getString(R.string.bt_permission_denied));
                return;
            }
            try {
                BluetoothGattCharacteristic ch = findCharacteristic(activeGatt, serviceUuid, charUuid);
                if (ch == null) {
                    rejectJs(cbId, "قناة الطباعة غير متاحة");
                    return;
                }
                int writeType = withResponse
                    ? BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    : BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;

                if (pendingWriteCb >= 0) {
                    int old = pendingWriteCb;
                    pendingWriteCb = -1;
                    rejectJs(old, "تم مقاطعة أمر كتابة سابق");
                }
                pendingWriteCb = cbId;
                scheduleWriteTimeout(cbId);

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
                    cancelWriteTimeout();
                    pendingWriteCb = -1;
                    rejectJs(cbId, "فشل إرسال البيانات للطابعة");
                }
            } catch (Exception e) {
                cancelWriteTimeout();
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
                                    handleGattConnectFailure(gatt.getDevice(), "فشل اكتشاف خدمات الطابعة");
                                }
                            }
                        };
                        mainHandler.postDelayed(mtuFallbackRunnable, 1200L);
                    } else {
                        servicesDiscoveredStarted = true;
                        try {
                            gatt.discoverServices();
                        } catch (Exception e) {
                            handleGattConnectFailure(gatt.getDevice(), "فشل اكتشاف خدمات الطابعة");
                        }
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    cancelMtuFallback();
                    cancelConnectTimeout();
                    cancelWriteTimeout();
                    BluetoothDevice dev = gatt.getDevice();
                    try { gatt.close(); } catch (Exception ignored) {}
                    activeGatt = null;

                    if (pendingConnectCb >= 0 && !connectResultSent) {
                        if (allowSppFallbackFromGatt && dev != null && activeDeviceId != null) {
                            int cb = pendingConnectCb;
                            allowSppFallbackFromGatt = false;
                            connectSppInternal(dev, activeDeviceId, cb, false);
                            return;
                        }
                        String disconnectedId = activeDeviceId;
                        activeDeviceId = null;
                        failPendingCallbacks("تم قطع الاتصال بالطابعة");
                        if (disconnectedId != null) {
                            emitDisconnected(disconnectedId);
                        }
                        return;
                    }

                    String disconnectedId = activeDeviceId;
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
                        handleGattConnectFailure(gatt.getDevice(), "فشل اكتشاف خدمات الطابعة");
                    }
                }
            });
        }

        @Override
        @SuppressLint("MissingPermission")
        public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            mainHandler.post(() -> {
                if (gatt != activeGatt) {
                    return;
                }
                cancelConnectTimeout();
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    handleGattConnectFailure(gatt.getDevice(), "فشل اكتشاف خدمات الطابعة");
                    return;
                }
                JSONArray servicesJson = new JSONArray();
                boolean hasAnyWritableChar = false;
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
                            if (canWrite || canWriteNoResp) {
                                hasAnyWritableChar = true;
                            }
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
                    handleGattConnectFailure(gatt.getDevice(), "خطأ في قراءة خدمات الطابعة");
                    return;
                }

                if (!hasAnyWritableChar && allowSppFallbackFromGatt) {
                    handleGattConnectFailure(gatt.getDevice(), "لا توجد قناة كتابة BLE");
                    return;
                }

                if (pendingConnectCb >= 0 && !connectResultSent) {
                    connectResultSent = true;
                    int cb = pendingConnectCb;
                    pendingConnectCb = -1;
                    saveLastDevice(activeDeviceId, safeDeviceName(gatt.getDevice()));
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
                cancelWriteTimeout();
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

    private void handleGattConnectFailure(BluetoothDevice device, String errorMsg) {
        cancelConnectTimeout();
        cancelMtuFallback();
        if (pendingConnectCb >= 0 && !connectResultSent) {
            if (allowSppFallbackFromGatt && device != null && activeDeviceId != null) {
                int cb = pendingConnectCb;
                allowSppFallbackFromGatt = false;
                closeActiveGattOnly();
                connectSppInternal(device, activeDeviceId, cb, false);
                return;
            }
            closeActiveGattOnly();
            activeDeviceId = null;
            failConnectCallback(errorMsg);
        }
    }

    private void scheduleWriteTimeout(final int cbId) {
        cancelWriteTimeout();
        writeTimeoutRunnable = () -> {
            if (pendingWriteCb == cbId) {
                pendingWriteCb = -1;
                rejectJs(cbId, "انتهت مهلة إرسال البيانات للطابعة");
            }
        };
        mainHandler.postDelayed(writeTimeoutRunnable, WRITE_TIMEOUT_MS);
    }

    private void cancelWriteTimeout() {
        if (writeTimeoutRunnable != null) {
            mainHandler.removeCallbacks(writeTimeoutRunnable);
            writeTimeoutRunnable = null;
        }
    }

    private void cancelConnectTimeout() {
        if (connectTimeoutRunnable != null) {
            mainHandler.removeCallbacks(connectTimeoutRunnable);
            connectTimeoutRunnable = null;
        }
    }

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
        cancelWriteTimeout();
        if (pendingWriteCb >= 0) {
            int cb = pendingWriteCb;
            pendingWriteCb = -1;
            rejectJs(cb, msg);
        }
    }

    @SuppressLint("MissingPermission")
    private void closeActiveGattOnly() {
        cancelMtuFallback();
        cancelConnectTimeout();
        if (activeGatt != null) {
            try { activeGatt.disconnect(); } catch (Exception ignored) {}
            try { activeGatt.close(); } catch (Exception ignored) {}
            activeGatt = null;
        }
    }

    private void closeActiveSppOnly() {
        if (activeSppOut != null) {
            try { activeSppOut.close(); } catch (Exception ignored) {}
            activeSppOut = null;
        }
        if (activeSppSocket != null) {
            try { activeSppSocket.close(); } catch (Exception ignored) {}
            activeSppSocket = null;
        }
    }

    private void closeActiveConnectionsSilent() {
        cancelWriteTimeout();
        closeActiveGattOnly();
        closeActiveSppOnly();
        activeDeviceId = null;
        connectResultSent = false;
        servicesDiscoveredStarted = false;
        allowSppFallbackFromGatt = false;
    }

    @SuppressLint("MissingPermission")
    private void showPickerAndScan(final int cbId) {
        stopScan();
        dismissPicker();
        discoveredList.clear();
        discoveredMap.clear();

        // Always load paired/bonded Bluetooth devices first so Classic/paired printers show immediately.
        try {
            if (hasConnectPermission() && adapter.getBondedDevices() != null) {
                for (BluetoothDevice d : adapter.getBondedDevices()) {
                    addDiscoveredDevice(d, null, true, false, false);
                }
            }
        } catch (Exception ignored) {}

        final boolean canScan = hasScanPermissions();
        final boolean[] settled = new boolean[] { false };
        pickerAdapter = new ArrayAdapter<>(activity, android.R.layout.simple_list_item_1, new ArrayList<>());
        refreshPickerAdapter();

        String initialTitle = activity.getString(R.string.bt_picker_title)
            + (canScan ? ("\n" + activity.getString(R.string.bt_scanning)) : "");

        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
            .setTitle(initialTitle)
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
                        startDualScan();
                    }
                });
            }
        });
        pickerDialog.show();
        if (canScan) {
            startDualScan();
        } else if (discoveredList.isEmpty()) {
            updatePickerTitle(activity.getString(R.string.bt_picker_title) + "\n" + activity.getString(R.string.bt_no_devices));
        }
    }

    @SuppressLint("MissingPermission")
    private void startDualScan() {
        stopScan();
        if (!isBluetoothEnabled()) {
            return;
        }
        if (!hasScanPermissions()) {
            if (discoveredList.isEmpty()) {
                updatePickerTitle(activity.getString(R.string.bt_picker_title) + "\n" + activity.getString(R.string.bt_no_devices));
            } else {
                updatePickerTitle(activity.getString(R.string.bt_picker_title));
            }
            return;
        }

        scanning = true;
        updatePickerTitle(activity.getString(R.string.bt_picker_title) + "\n" + activity.getString(R.string.bt_scanning));

        // 1) Classic Bluetooth discovery (finds non-BLE thermal printers too)
        try {
            discoveryReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (BluetoothDevice.ACTION_FOUND.equals(intent.getAction())) {
                        BluetoothDevice dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                        if (dev != null) {
                            mainHandler.post(() -> addDiscoveredDevice(dev, null, false, false, true));
                        }
                    }
                }
            };
            activity.registerReceiver(discoveryReceiver, new IntentFilter(BluetoothDevice.ACTION_FOUND));
            discoveryRegistered = true;
            adapter.startDiscovery();
        } catch (Exception ignored) {}

        // 2) BLE GATT scan
        final BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
        if (scanner != null) {
            scanCallback = new ScanCallback() {
                @Override
                public void onScanResult(int callbackType, ScanResult result) {
                    mainHandler.post(() -> {
                        if (result != null && result.getDevice() != null) {
                            addDiscoveredDevice(result.getDevice(), result, false, true, true);
                        }
                    });
                }

                @Override
                public void onBatchScanResults(List<ScanResult> results) {
                    mainHandler.post(() -> {
                        if (results == null) return;
                        for (ScanResult r : results) {
                            if (r != null && r.getDevice() != null) {
                                addDiscoveredDevice(r.getDevice(), r, false, true, true);
                            }
                        }
                    });
                }

                @Override
                public void onScanFailed(int errorCode) {
                    // Classic discovery may still find devices; let timer finalize title.
                }
            };

            try {
                ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build();
                scanner.startScan(null, settings, scanCallback);
            } catch (Exception ignored) {
                scanCallback = null;
            }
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
        if (scanCallback != null && adapter != null && hasScanPermissions()) {
            try {
                BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
                if (scanner != null) {
                    scanner.stopScan(scanCallback);
                }
            } catch (Exception ignored) {}
        }
        scanCallback = null;

        if (adapter != null && hasScanPermissions()) {
            try {
                if (adapter.isDiscovering()) {
                    adapter.cancelDiscovery();
                }
            } catch (Exception ignored) {}
        }
        if (discoveryRegistered && discoveryReceiver != null) {
            try {
                activity.unregisterReceiver(discoveryReceiver);
            } catch (Exception ignored) {}
        }
        discoveryRegistered = false;
        discoveryReceiver = null;
        scanning = false;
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
    private void addDiscoveredDevice(
        BluetoothDevice device,
        ScanResult result,
        boolean bonded,
        boolean bleAdvertised,
        boolean refreshUi
    ) {
        String id = device.getAddress();
        if (id == null || id.isEmpty()) {
            return;
        }
        String name = safeDeviceName(device);
        if ((name == null || name.isEmpty()) && result != null && result.getScanRecord() != null) {
            name = result.getScanRecord().getDeviceName();
        }
        boolean priority = isLikelyPrinter(name, result);
        if ((name == null || name.trim().isEmpty()) && !priority && !bonded) {
            return;
        }
        String displayName = (name != null && !name.trim().isEmpty()) ? name.trim() : ("Printer (" + id + ")");

        DeviceEntry existing = discoveredMap.get(id);
        if (existing != null) {
            boolean mergedPriority = existing.priority || priority;
            boolean mergedBonded = existing.bonded || bonded;
            boolean mergedBle = existing.bleAdvertised || bleAdvertised;
            String mergedName = (!existing.name.startsWith("Printer (") || displayName.startsWith("Printer ("))
                ? existing.name : displayName;
            if (mergedPriority == existing.priority
                && mergedBonded == existing.bonded
                && mergedBle == existing.bleAdvertised
                && mergedName.equals(existing.name)) {
                return;
            }
            discoveredMap.put(id, new DeviceEntry(id, mergedName, mergedPriority, mergedBonded, mergedBle, device));
        } else {
            discoveredMap.put(id, new DeviceEntry(id, displayName, priority, bonded, bleAdvertised, device));
        }

        discoveredList.clear();
        discoveredList.addAll(discoveredMap.values());
        Collections.sort(discoveredList, (a, b) -> {
            if (a.priority != b.priority) {
                return a.priority ? -1 : 1;
            }
            if (a.bonded != b.bonded) {
                return a.bonded ? -1 : 1;
            }
            return a.name.compareToIgnoreCase(b.name);
        });

        if (refreshUi) {
            refreshPickerAdapter();
        }
    }

    @SuppressLint("MissingPermission")
    private static String safeDeviceName(BluetoothDevice device) {
        if (device == null) return "";
        try {
            String n = device.getName();
            return n != null ? n.trim() : "";
        } catch (Exception e) {
            return "";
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
                || lower.contains("xp-")
                || lower.contains("mtp")
                || lower.contains("mpt")
                || lower.contains("rpp")
                || lower.contains("pos")
                || lower.contains("thermal")
                || lower.contains("innerprinter")
                || lower.contains("bt-")
                || lower.contains("zjiang")
                || lower.contains("gprinter")
                || lower.contains("hprt")
                || lower.contains("sunmi");
        }
        return false;
    }

    private void refreshPickerAdapter() {
        if (pickerAdapter == null) {
            return;
        }
        pickerAdapter.clear();
        for (DeviceEntry entry : discoveredList) {
            String prefix = entry.priority ? "🖨 " : "• ";
            String suffix = entry.bonded ? " (مقترنة)" : "";
            pickerAdapter.add(prefix + entry.name + suffix);
        }
        pickerAdapter.notifyDataSetChanged();
    }

    private void saveLastDevice(String id, String name) {
        if (id == null || id.isEmpty()) return;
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

    private boolean hasConnectPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return ContextCompat.checkSelfPermission(activity, Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED;
        }
        return true; // BLUETOOTH is an install-time normal permission on API < 31
    }

    private boolean hasScanPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return ContextCompat.checkSelfPermission(activity, Manifest.permission.BLUETOOTH_SCAN)
                == PackageManager.PERMISSION_GRANTED
                && ContextCompat.checkSelfPermission(activity, Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED;
        }
        return ContextCompat.checkSelfPermission(activity, Manifest.permission.ACCESS_FINE_LOCATION)
            == PackageManager.PERMISSION_GRANTED;
    }

    private void withConnectPermission(int rejectCbId, Runnable action) {
        if (hasConnectPermission()) {
            action.run();
            return;
        }
        pendingAfterPermission = action;
        pendingPermissionRejectCb = rejectCbId;
        pendingPermissionRequestCode = REQ_BLE_CONNECT;
        ActivityCompat.requestPermissions(
            activity,
            new String[] { Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN },
            REQ_BLE_CONNECT
        );
    }

    private void requestPickerPermissions(int rejectCbId, Runnable action) {
        if (hasScanPermissions()) {
            action.run();
            return;
        }
        pendingAfterPermission = action;
        pendingPermissionRejectCb = rejectCbId;
        pendingPermissionRequestCode = REQ_BLE_PICKER;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ActivityCompat.requestPermissions(
                activity,
                new String[] { Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT },
                REQ_BLE_PICKER
            );
        } else {
            ActivityCompat.requestPermissions(
                activity,
                new String[] { Manifest.permission.ACCESS_FINE_LOCATION },
                REQ_BLE_PICKER
            );
        }
    }

    /** Returns true when the permission result belonged to this bridge. */
    public boolean onPermissionResult(int requestCode, int[] grantResults) {
        if (requestCode != REQ_BLE_CONNECT && requestCode != REQ_BLE_PICKER) {
            return false;
        }
        Runnable action = pendingAfterPermission;
        int rejectCb = pendingPermissionRejectCb;
        pendingAfterPermission = null;
        pendingPermissionRejectCb = -1;
        pendingPermissionRequestCode = 0;

        if (requestCode == REQ_BLE_PICKER && Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            // On Android 6-11, even if Location is denied, paired Classic Bluetooth printers still work!
            if (action != null) {
                action.run();
            }
            return true;
        }

        boolean connectOk = hasConnectPermission();
        if (connectOk && action != null) {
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
        destroyed = true;
        mainHandler.removeCallbacksAndMessages(null);
        stopScan();
        dismissPicker();
        closeActiveConnectionsSilent();
        failPendingCallbacks("تم إغلاق التطبيق");
        ioExecutor.shutdownNow();
    }

    private void resolveJs(int cbId, boolean ok, String jsonPayload) {
        if (destroyed) return;
        String js = "window.__tcBleResolve&&window.__tcBleResolve("
            + cbId + "," + (ok ? "true" : "false") + ","
            + (jsonPayload != null ? jsonPayload : "null") + ");";
        webView.post(() -> webView.evaluateJavascript(js, null));
    }

    private void rejectJs(int cbId, String message) {
        if (destroyed) return;
        String js = "window.__tcBleResolve&&window.__tcBleResolve("
            + cbId + ",false," + JSONObject.quote(message != null ? message : "BLE error") + ");";
        webView.post(() -> webView.evaluateJavascript(js, null));
    }

    private void emitDisconnected(String deviceId) {
        if (destroyed) return;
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
