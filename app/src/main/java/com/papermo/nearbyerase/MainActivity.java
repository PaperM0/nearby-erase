package com.papermo.nearbyerase;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputFilter;
import android.text.InputType;
import android.text.format.DateFormat;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.papermo.nearbyerase.protocol.BasicConfig;
import com.papermo.nearbyerase.protocol.NearbySession;
import com.papermo.nearbyerase.protocol.ProtocolException;
import com.papermo.nearbyerase.state.AttemptRecord;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Android client for the Nearby Recovery EACS research path.
 *
 * <p>Transport: scan for Apple's 0x0F/0x25 nearby-recovery advertisement, keep
 * the {@link BluetoothDevice} object from that same scan session, open an LE
 * L2CAP connection-oriented channel on PSM 0x82, then run Pair-Setup and the
 * encrypted SetupKit message layer in {@link NearbySession}.
 *
 * <p>The flow is deliberately two-stage: "Pair + check" never erases. Erase
 * requires a held session that passed the BasicConfig gate, plus a type-to-
 * confirm dialog. EACS is sent at most once per scan cycle; after any attempt
 * the user must rescan before pairing again. The attempt summary and the log
 * tail are persisted app-privately (F-1/F-6): after a restart a blocking record
 * (IN_PROGRESS / SUCCESS / FAILURE / UNKNOWN) locks new scans until the person
 * explicitly confirms the device state in the banner dialog.
 */
public final class MainActivity extends Activity {
    private static final int REQUEST_BLE_PERMISSIONS = 1001;
    private static final long PAIR_TIMEOUT_MS = 180_000L;
    private static final long ERASE_TIMEOUT_MS = 120_000L;

    /** App-private attempt history (F-1/F-6): no backup, cleared from the banner dialog. */
    private static final String ATTEMPT_PREFS = "nearby_erase_attempt_history";
    private static final String KEY_ATTEMPT = "last_attempt";
    private static final String KEY_ATTEMPT_LOG = "last_attempt_log";
    private static final int MAX_PERSISTED_LOG_LINES = 120;
    private static final int MAX_PERSISTED_LOG_CHARS = 12_000;

    private static final int COLOR_BG = 0xFF080C11;
    private static final int COLOR_CARD = 0xFF0F1621;
    private static final int COLOR_SURFACE = 0xFF161F2C;
    private static final int COLOR_TEXT_MAIN = 0xFFF3F7FC;
    private static final int COLOR_TEXT_MUTED = 0xFF91A1B4;
    private static final int COLOR_ACCENT = 0xFF38BDF8;
    private static final int COLOR_GREEN = 0xFF22C55E;
    private static final int COLOR_AMBER = 0xFFF59E0B;
    private static final int COLOR_RED = 0xFFEF4444;
    private static final int COLOR_ACCENT_DARK = 0xFF0B2C42;
    private static final int COLOR_AMBER_DARK = 0xFF3B2A09;
    private static final int COLOR_GREEN_DARK = 0xFF123B27;
    private static final int COLOR_RED_DARK = 0xFF3B1518;

    private enum Phase {
        IDLE, SCANNING, CONNECTING, PAIRING, CHECKING, PAIRED, ERASING, DONE, FAILED, UNKNOWN
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Object logLock = new Object();
    private final List<String> logLines = new ArrayList<>();
    private final LinkedHashMap<String, DeviceEntry> devices = new LinkedHashMap<>();
    private final ScheduledExecutorService watchdogExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "nearby-watchdog");
        thread.setDaemon(true);
        return thread;
    });

    private BluetoothAdapter bluetoothAdapter;
    private BluetoothLeScanner bleScanner;
    private boolean scanning;
    private boolean destroyed;
    private boolean deviceRefreshPending;

    private Phase phase = Phase.IDLE;
    private String statusLabel = "待机";
    private int statusBackground = COLOR_SURFACE;
    private int statusForeground = COLOR_TEXT_MUTED;
    private String userSummary = "扫描后选择一个候选设备。配对只读取配置，不会抹除。";

    private String selectedKey;
    private BluetoothDevice selectedDevice;
    private String selectedAddress;
    private int selectedRssi;

    private boolean sessionHeld;
    private BluetoothSocket heldSocket;
    private NearbySession heldSession;
    private NearbySession.ConfigResult heldConfig;
    private NearbySession.ConfigResult shownConfig;

    private volatile BluetoothSocket operationSocket;
    private volatile boolean operationCancelled;
    private volatile boolean watchdogFired;
    private volatile PinPrompt activePinPrompt;
    private ScheduledFuture<?> watchdogFuture;
    private boolean lastCycleEacsAttempted;
    private boolean rescanRequired;
    private boolean configReauditPending;
    private volatile int operationToken;
    /** Production/debug always use 0x82; only the mock build can change this. */
    private volatile int targetPsm = BuildConfig.MOCK_BUILD ? 0x81 : NearbySession.PSM;
    private TextView mockBanner;

    /** Last attempt loaded from the previous process; blocks new scans until acknowledged. */
    private AttemptRecord previousAttempt;
    private boolean previousAttemptAcknowledged = true;
    /** Attempt started in this process (null before the first erase confirmation). */
    private AttemptRecord activeAttempt;
    private SharedPreferences attemptPrefs;
    private TextView attemptBanner;

    private TextView statusBadge;
    private TextView targetSummary;
    private TextView sessionSummary;
    private TextView scanButton;
    private TextView pairButton;
    private TextView eraseButton;
    private TextView disconnectButton;
    private TextView deviceCount;
    private TextView emptyDevices;
    private LinearLayout deviceList;
    private LinearLayout configBox;
    private TextView auditBadge;
    private TextView configText;
    private TextView logView;
    private ScrollView logScroll;

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Window window = getWindow();
        window.setStatusBarColor(COLOR_BG);
        window.setNavigationBarColor(COLOR_BG);
        setContentView(R.layout.activity_main);
        bindViews();
        bluetoothAdapter = adapterSafely();
        requestBlePermissionsIfNeeded();
        attemptPrefs = getSharedPreferences(ATTEMPT_PREFS, Context.MODE_PRIVATE);
        loadPreviousAttempt();
        updateUi();
        log("实验版 " + BuildConfig.VERSION_NAME + "：只用于自有设备，请先确认目标与备份。");
        log("协议：BLE L2CAP PSM 0x82 + Pair-Setup（SRP-3072）+ ChaCha20-Poly1305。");
        log("日志会包含设备地址；对外分享前请自行脱敏。");
        if (previousAttempt != null) {
            log("检测到上次抹除尝试记录：" + previousAttempt.summaryLine(TimeZone.getDefault()) + "。");
            if (previousAttempt.isBlocking() && !previousAttemptAcknowledged) {
                log("新的扫描已锁定：请先点上方横幅，确认设备状态后再解锁。");
            }
        }
        updateAttemptBanner();
        if (BuildConfig.MOCK_BUILD) {
            mockBanner.setVisibility(View.VISIBLE);
            updateMockBanner();
            mockBanner.setOnClickListener(v -> showMockPsmDialog());
            log("MOCK 测试版：用于连接另一台安卓上的 Nearby Mock Target；已禁止使用正式 PSM 0x0082，避免误连真实设备。");
        }
    }

    @Override
    public void onBackPressed() {
        if (phase == Phase.ERASING) {
            toast("抹除中，请等待设备状态；不能安全地直接退出");
            return;
        }
        if (isBusy()) {
            toast("操作进行中，请先点“取消当前操作”");
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        stopScanInternal();
        cancelPinPrompt();
        cancelWatchdog();
        closeQuietly(operationSocket);
        operationSocket = null;
        closeHeldSession(false);
        watchdogExecutor.shutdownNow();
        super.onDestroy();
    }

    private void bindViews() {
        statusBadge = findViewById(R.id.statusBadge);
        targetSummary = findViewById(R.id.targetSummary);
        sessionSummary = findViewById(R.id.sessionSummary);
        scanButton = findViewById(R.id.scanButton);
        pairButton = findViewById(R.id.pairButton);
        eraseButton = findViewById(R.id.eraseButton);
        disconnectButton = findViewById(R.id.disconnectButton);
        deviceCount = findViewById(R.id.deviceCount);
        emptyDevices = findViewById(R.id.emptyDevices);
        deviceList = findViewById(R.id.deviceList);
        configBox = findViewById(R.id.configBox);
        auditBadge = findViewById(R.id.auditBadge);
        configText = findViewById(R.id.configText);
        logView = findViewById(R.id.logView);
        logScroll = findViewById(R.id.logScroll);
        mockBanner = findViewById(R.id.mockBanner);
        attemptBanner = findViewById(R.id.attemptBanner);

        scanButton.setOnClickListener(v -> toggleScan());
        pairButton.setOnClickListener(v -> startPairCheck());
        eraseButton.setOnClickListener(v -> confirmErase());
        disconnectButton.setOnClickListener(v -> cancelOrDisconnect());
        findViewById(R.id.copyLogButton).setOnClickListener(v -> copyLog());
        findViewById(R.id.thanksButton).setOnClickListener(v -> showAcknowledgementsDialog());
        if (attemptBanner != null) attemptBanner.setOnClickListener(v -> showAttemptDialog());
    }

    // ------------------------------------------------------------------ permissions / bluetooth

    private boolean hasBlePermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
                    && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
        }
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestBlePermissionsIfNeeded() {
        if (hasBlePermissions()) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            requestPermissions(new String[]{
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT
            }, REQUEST_BLE_PERMISSIONS);
        } else {
            requestPermissions(new String[]{
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
            }, REQUEST_BLE_PERMISSIONS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_BLE_PERMISSIONS) return;
        if (hasBlePermissions()) {
            log("蓝牙权限已授予。");
            bluetoothAdapter = adapterSafely();
        } else {
            log("未授予蓝牙权限，无法扫描或连接。");
            toast("需要蓝牙权限才能扫描附近恢复设备");
        }
        updateUi();
    }

    private BluetoothAdapter adapterSafely() {
        try {
            BluetoothManager manager = (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
            return manager == null ? null : manager.getAdapter();
        } catch (SecurityException e) {
            return null;
        }
    }

    private boolean ensureBluetoothReady() {
        if (!hasBlePermissions()) {
            log("缺少蓝牙权限，请先授权。");
            requestBlePermissionsIfNeeded();
            return false;
        }
        BluetoothAdapter adapter = adapterSafely();
        if (adapter == null) {
            log("此设备没有可用的蓝牙适配器。");
            toast("此设备没有可用的蓝牙");
            return false;
        }
        bluetoothAdapter = adapter;
        boolean enabled;
        try {
            enabled = adapter.isEnabled();
        } catch (SecurityException e) {
            log("没有读取蓝牙状态的权限。");
            requestBlePermissionsIfNeeded();
            return false;
        }
        if (!enabled) {
            log("蓝牙未打开，请先打开系统蓝牙。");
            toast("请先打开蓝牙");
            return false;
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.R) {
            LocationManager locationManager = (LocationManager) getSystemService(LOCATION_SERVICE);
            boolean locationEnabled = locationManager != null && locationManager.isLocationEnabled();
            if (!locationEnabled) {
                log("Android 10/11 扫描 BLE 需要系统定位开关；请打开定位后重试。");
                toast("请先打开系统定位（Android 10/11 扫描 BLE 需要）");
                return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------ scan

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            handleScanResult(result);
        }

        @Override
        public void onBatchScanResults(List<ScanResult> results) {
            if (results == null) return;
            for (ScanResult result : results) handleScanResult(result);
        }

        @Override
        public void onScanFailed(int errorCode) {
            mainHandler.post(() -> {
                if (destroyed) return;
                // A late callback from a stopScan() must not clobber an active
                // connection/pairing/erase state.
                if (!scanning || phase != Phase.SCANNING) return;
                scanning = false;
                log("扫描失败（错误码 " + errorCode + "）。可关闭再打开蓝牙后重试。");
                setState(Phase.IDLE, "扫描失败", COLOR_AMBER_DARK, COLOR_AMBER,
                        "扫描失败。请检查蓝牙权限/系统定位后重试。");
            });
        }
    };

    private void handleScanResult(ScanResult result) {
        if (result == null || destroyed) return;
        ScanRecord record = result.getScanRecord();
        if (record == null) return;
        byte[] manufacturer = record.getManufacturerSpecificData(0x004C);
        if (!isNearbyRecoveryAdvertisement(manufacturer)) return;
        BluetoothDevice device = result.getDevice();
        if (device == null) return;
        final String address = safeAddress(device);
        final String key = deviceKey(device);
        final int rssi = result.getRssi();
        mainHandler.post(() -> {
            if (destroyed || !scanning) return;
            DeviceEntry entry = devices.get(key);
            boolean isNew = entry == null;
            if (isNew) {
                entry = new DeviceEntry(key, device, address, rssi);
                devices.put(key, entry);
                log("发现候选：" + address + "（RSSI " + rssi + " dBm）");
            } else {
                entry.device = device;
                entry.rssi = rssi;
                entry.seenAt = System.currentTimeMillis();
            }
            scheduleDeviceRefresh();
        });
    }

    /**
     * Android's getManufacturerSpecificData(0x004C) returns the payload after
     * the two-byte company ID. Some stacks include the ID; accept both.
     * Mirrors the macOS probe's 0x0F / 0x25 check and its high-flag length rule.
     */
    static boolean isNearbyRecoveryAdvertisement(byte[] data) {
        if (data == null || data.length < 2) return false;
        int offset = 0;
        if (data.length >= 4 && (data[0] & 0xFF) == 0x4C && (data[1] & 0xFF) == 0x00) offset = 2;
        while (offset + 1 < data.length) {
            int type = data[offset++] & 0xFF;
            if (type == 0) break;
            if (offset >= data.length) return false;
            int length = data[offset++] & 0xFF;
            if (length > data.length - offset) return false;
            if (type == 0x0F && length >= 3 && (data[offset + 1] & 0xFF) == 0x25) {
                int flags = data[offset] & 0xFF;
                if ((flags & 0x80) != 0 && length < 5) return false;
                return true;
            }
            offset += length;
        }
        return false;
    }

    private void toggleScan() {
        if (isBusy()) return;
        if (scanning) {
            stopScanInternal();
            log("已停止扫描。");
            setState(Phase.IDLE, "待机", COLOR_SURFACE, COLOR_TEXT_MUTED,
                    selectedDevice == null ? "扫描后选择一个候选设备。配对只读取配置，不会抹除。"
                            : "已选择候选；点击“配对并检查”。配对只读取配置，不会抹除。");
            return;
        }
        startScan();
    }

    @SuppressLint("MissingPermission") // ensureBluetoothReady() checks BLUETOOTH_SCAN/CONNECT (or FINE on <=30)
    private void startScan() {
        if (isBusy()) return;
        if (!ensureAttemptGate()) return;
        if (!ensureBluetoothReady()) return;
        if (sessionHeld) closeHeldSession(true);
        stopScanInternal();
        operationToken++;
        selectedKey = null;
        selectedDevice = null;
        selectedAddress = null;
        selectedRssi = 0;
        lastCycleEacsAttempted = false;
        rescanRequired = false;
        configReauditPending = false;
        shownConfig = null;
        renderConfig();
        devices.clear();
        if (deviceCount != null) deviceCount.setText("尚未发现候选");
        rebuildDeviceList();
        bleScanner = bluetoothAdapter.getBluetoothLeScanner();
        if (bleScanner == null) {
            log("BLE 扫描器不可用；请确认蓝牙已打开。");
            setState(Phase.IDLE, "待机", COLOR_SURFACE, COLOR_TEXT_MUTED, "BLE 扫描器不可用，请重新打开蓝牙后重试。");
            return;
        }
        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setReportDelay(0)
                .build();
        try {
            scanning = true;
            bleScanner.startScan(null, settings, scanCallback);
            log("开始扫描附近恢复广播（Apple 0x0F / 0x25）…");
            setState(Phase.SCANNING, "扫描中", COLOR_ACCENT_DARK, COLOR_ACCENT,
                    "正在扫描附近恢复设备；请让目标停在“靠近”界面，选中候选后尽快配对（广播地址会轮换）。");
        } catch (SecurityException e) {
            scanning = false;
            log("缺少蓝牙扫描权限。");
            requestBlePermissionsIfNeeded();
            setState(Phase.IDLE, "待机", COLOR_SURFACE, COLOR_TEXT_MUTED, "缺少蓝牙扫描权限。");
        } catch (RuntimeException e) {
            scanning = false;
            log("无法开始扫描：" + safeMessage(e));
            setState(Phase.IDLE, "扫描失败", COLOR_AMBER_DARK, COLOR_AMBER, "无法开始扫描，请确认蓝牙已打开后重试。");
        }
        updateUi();
    }

    @SuppressLint("MissingPermission") // permission is checked before scanning; stopScan is guarded and caught
    private void stopScanInternal() {
        if (!scanning) return;
        if (!hasBlePermissions()) {
            scanning = false;
            return;
        }
        BluetoothLeScanner scanner = bleScanner;
        scanning = false;
        if (scanner != null) {
            try {
                scanner.stopScan(scanCallback);
            } catch (RuntimeException ignored) {
            }
        }
    }

    private void scheduleDeviceRefresh() {
        if (deviceRefreshPending || destroyed) return;
        deviceRefreshPending = true;
        mainHandler.postDelayed(() -> {
            deviceRefreshPending = false;
            if (destroyed) return;
            rebuildDeviceList();
            updateUi();
        }, 180L);
    }

    private String safeAddress(BluetoothDevice device) {
        try {
            String address = device.getAddress();
            return address == null ? "(地址不可读)" : address;
        } catch (SecurityException e) {
            return "(地址不可读)";
        }
    }

    private String deviceKey(BluetoothDevice device) {
        try {
            String address = device.getAddress();
            if (address != null) return address;
        } catch (SecurityException ignored) {
        }
        return "dev-" + System.identityHashCode(device);
    }

    // ------------------------------------------------------------------ device list

    private void rebuildDeviceList() {
        if (deviceList == null) return;
        deviceList.removeAllViews();
        ArrayList<DeviceEntry> entries = new ArrayList<>(devices.values());
        entries.sort((a, b) -> Long.compare(b.seenAt, a.seenAt));
        boolean empty = entries.isEmpty();
        emptyDevices.setVisibility(empty ? View.VISIBLE : View.GONE);
        deviceList.setVisibility(empty ? View.GONE : View.VISIBLE);
        deviceCount.setText(empty ? "尚未发现候选"
                : "发现 " + entries.size() + " 个候选 · 选中后尽快点“配对并检查”");
        for (DeviceEntry entry : entries) {
            deviceList.addView(buildDeviceRow(entry));
        }
    }

    private View buildDeviceRow(DeviceEntry entry) {
        boolean selected = entry.key.equals(selectedKey);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackgroundResource(R.drawable.bg_device_item);
        int padH = dp(12);
        int padV = dp(11);
        row.setPadding(padH, padV, padH, padV);
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowParams.bottomMargin = dp(7);
        row.setLayoutParams(rowParams);
        row.setClickable(true);
        row.setFocusable(true);
        row.setSelected(selected);
        row.setEnabled(!isBusy());
        row.setAlpha(isBusy() ? 0.65f : 1f);
        row.setOnClickListener(v -> {
            if (!isBusy()) selectDevice(entry);
        });

        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        left.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView title = new TextView(this);
        title.setText("Nearby Recovery 候选");
        title.setTextColor(COLOR_TEXT_MAIN);
        title.setTextSize(13f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        left.addView(title);

        TextView address = new TextView(this);
        address.setText(entry.address);
        address.setTextColor(COLOR_TEXT_MUTED);
        address.setTypeface(Typeface.MONOSPACE);
        address.setTextSize(11f);
        address.setPadding(0, dp(2), 0, 0);
        left.addView(address);

        TextView meta = new TextView(this);
        meta.setText("RSSI " + entry.rssi + " dBm · 广播地址会轮换");
        meta.setTextColor(0xFF6E7F93);
        meta.setTextSize(10f);
        meta.setPadding(0, dp(2), 0, 0);
        left.addView(meta);
        row.addView(left);

        TextView action = new TextView(this);
        action.setText(selected ? "✓ 已选中" : "选择");
        action.setTextSize(11f);
        action.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        if (selected) {
            action.setTextColor(COLOR_ACCENT);
            action.setBackground(pill(COLOR_ACCENT_DARK));
            action.setPadding(dp(9), dp(5), dp(9), dp(5));
        } else {
            action.setTextColor(0xFF6E7F93);
            action.setPadding(dp(8), dp(5), dp(8), dp(5));
        }
        row.addView(action);
        return row;
    }

    private void selectDevice(DeviceEntry entry) {
        if (isBusy()) return;
        if (entry.key.equals(selectedKey)) return; // tapping the held target again keeps the session

        // A different target invalidates any held pairing and its config.
        if (sessionHeld) closeHeldSession(true);
        selectedKey = entry.key;
        selectedDevice = entry.device;
        selectedAddress = entry.address;
        selectedRssi = entry.rssi;
        // Keep rescanRequired set: even a different candidate came from the
        // same pre-failure scan and its address may already have rotated.
        // Only a fresh scan (or a completed pairing) clears it.
        configReauditPending = false;
        shownConfig = null;
        renderConfig();
        rebuildDeviceList();
        if (phase == Phase.SCANNING || scanning) {
            setState(Phase.SCANNING, "扫描中", COLOR_ACCENT_DARK, COLOR_ACCENT,
                    "已选择候选，继续扫描中；请尽快点“配对并检查”（广播地址会轮换）。");
        } else if (lastCycleEacsAttempted) {
            // After an EACS attempt the user must rescan before another pairing.
            updateUi();
        } else {
            setState(Phase.IDLE, "待机", COLOR_SURFACE, COLOR_TEXT_MUTED,
                    "已选择候选；点击“配对并检查”。配对只读取配置，不会抹除。");
        }
        updateUi();
    }

    // ------------------------------------------------------------------ pair / check

    private void startPairCheck() {
        if (isBusy() || sessionHeld || selectedDevice == null) return;
        if (!ensureAttemptGate()) return;
        if (lastCycleEacsAttempted) {
            toast("上一轮已尝试发送过抹除命令；请重新扫描后再配对");
            log("上一轮已尝试过 EACS；为避免重复操作，必须先重新扫描。");
            return;
        }
        if (rescanRequired) {
            toast("请重新扫描后再配对（广播地址会轮换）");
            log("配对失败后需要重新扫描，避免使用已轮换的旧地址。");
            return;
        }
        if (BuildConfig.MOCK_BUILD && targetPsm == NearbySession.PSM) {
            toast("Mock 版禁止使用正式 PSM 0x0082");
            log("MOCK：目标 PSM 为正式 PSM 0x0082，已拒绝连接。");
            return;
        }
        if (!ensureBluetoothReady()) return;
        final BluetoothDevice device = selectedDevice;
        final String address = selectedAddress;
        final int psm = targetPsm;
        stopScanInternal();
        closeHeldSession(true);
        operationCancelled = false;
        watchdogFired = false;
        heldConfig = null;
        configReauditPending = false;
        final int token = ++operationToken;
        setState(Phase.CONNECTING, "连接中", COLOR_AMBER_DARK, COLOR_AMBER,
                "正在连接 " + address + String.format(Locale.US, "（BLE L2CAP PSM 0x%04X）…", psm));
        log(String.format(Locale.US, "连接指定候选 %s；PSM 0x%04X（%d）；不使用自动选择。", address, psm, psm));
        armWatchdog(PAIR_TIMEOUT_MS, 180);
        new Thread(() -> pairWorker(device, token, psm), "nearby-pair").start();
    }

    @SuppressLint("MissingPermission") // ensureBluetoothReady() before start; SecurityException handled below
    private void pairWorker(BluetoothDevice device, int token, int psm) {
        BluetoothSocket socket = null;
        NearbySession session = null;
        try {
            if (!hasBlePermissions()) throw new IOException("缺少蓝牙权限");
            socket = device.createInsecureL2capChannel(psm);
            operationSocket = socket;
            if (operationCancelled || watchdogFired) throw new IOException("已取消");
            log("正在打开 L2CAP 通道…");
            socket.connect();
            if (operationCancelled || watchdogFired) throw new IOException("已取消");
            setState(Phase.PAIRING, "配对中", COLOR_ACCENT_DARK, COLOR_ACCENT,
                    "已连接。请输入目标设备屏幕上显示的六位验证码；配对只读取配置，不会抹除。");
            log("L2CAP 已连接，开始 Pair-Setup。");

            session = new NearbySession(socket.getInputStream(), socket.getOutputStream(), new NearbySession.Listener() {
                @Override public void log(String message) { MainActivity.this.log(message); }

                @Override public String requestPin() { return requestPinBlocking(); }

                @Override public void onConfig(NearbySession.ConfigResult result) {
                    mainHandler.post(() -> {
                        if (destroyed) return;
                        shownConfig = result;
                        configReauditPending = false;
                        renderConfig();
                        updateUi();
                    });
                }
            });
            NearbySession.ConfigResult result = session.pairAndReadConfig();
            final NearbySession.ConfigResult finalResult = result;
            final BluetoothSocket finalSocket = socket;
            final NearbySession finalSession = session;
            // Capture the flags at completion time: a cancel/timeout may have
            // closed the socket just before the result was posted.
            final boolean cancelled = operationCancelled;
            final boolean timedOut = watchdogFired;
            mainHandler.post(() -> finishPair(finalSocket, finalSession, finalResult, null, cancelled, timedOut, token));
        } catch (Exception e) {
            final BluetoothSocket failedSocket = socket;
            final NearbySession failedSession = session;
            final boolean cancelled = operationCancelled;
            final boolean timedOut = watchdogFired;
            mainHandler.post(() -> finishPair(failedSocket, failedSession, null, e, cancelled, timedOut, token));
        }
    }

    private void finishPair(BluetoothSocket socket, NearbySession session, NearbySession.ConfigResult result,
                            Exception error, boolean cancelled, boolean timedOut, int token) {
        if (token != operationToken) {
            closeQuietly(socket);
            if (session != null) session.wipeSecrets();
            return;
        }
        if (destroyed) {
            closeQuietly(socket);
            if (session != null) session.wipeSecrets();
            return;
        }
        cancelWatchdog();
        operationSocket = null;
        cancelPinPrompt();

        boolean cancelledNow = cancelled || operationCancelled;
        boolean timedOutNow = timedOut || watchdogFired;

        if (cancelledNow || timedOutNow) {
            // Cancellation/timeout wins even if the pairing result raced in just after the flag.
            closeQuietly(socket);
            if (session != null) session.wipeSecrets();
            heldConfig = null;
            sessionHeld = false;
            rescanRequired = true;
            shownConfig = result == null ? shownConfig : result;
            renderConfig();
            if (cancelledNow) {
                log("已取消配对。");
                setState(Phase.IDLE, "已取消", COLOR_SURFACE, COLOR_TEXT_MUTED,
                        "已取消配对；没有发送任何抹除命令。请重新扫描后再试。");
            } else {
                log("配对超时（180 秒），已断开。");
                setState(Phase.FAILED, "配对超时", COLOR_AMBER_DARK, COLOR_AMBER,
                        "配对超时，已断开。请确认目标仍在“靠近”界面，重新扫描后马上再试。");
            }
            updateUi();
            return;
        }

        if (result != null) {
            shownConfig = result;
            renderConfig();
            if (result.audited) {
                heldSocket = socket;
                heldSession = session;
                heldConfig = result;
                sessionHeld = true;
                rescanRequired = false;
                setState(Phase.PAIRED, "已配对", COLOR_GREEN_DARK, COLOR_GREEN,
                        "配置校验通过，会话保持中。下一步可抹除；不需要第二次验证码。");
                log("配对完成，会话保持中。");
                updateUi();
                return;
            }
            closeQuietly(socket);
            if (session != null) session.wipeSecrets();
            heldConfig = null;
            sessionHeld = false;
            rescanRequired = true;
            log("配置与已审阅条件不一致，已断开，未发送任何抹除命令。");
            setState(Phase.FAILED, "配置不匹配", COLOR_RED_DARK, COLOR_RED,
                    "设备配置与已审阅条件不一致，未发送抹除命令。请重新扫描并确认设备处于附近恢复菜单且系统版本在已验证范围内。");
            updateUi();
            return;
        }

        closeQuietly(socket);
        if (session != null) session.wipeSecrets();
        heldConfig = null;
        sessionHeld = false;
        rescanRequired = true;
        String message = describeFailure(error);
        log("配对失败：" + message);
        setState(Phase.FAILED, "配对失败", COLOR_RED_DARK, COLOR_RED,
                message + "\n请重新扫描后尽快配对（广播地址会轮换）；不要连续重试。");
        updateUi();
    }

    // ------------------------------------------------------------------ erase

    private void confirmErase() {
        if (isBusy() || !sessionHeld || heldSession == null || heldConfig == null || !heldConfig.audited) return;
        if (!ensureAttemptGate()) return;
        final String target = selectedAddress == null ? "(未知地址)" : selectedAddress;

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(8), dp(22), dp(4));

        TextView warning = new TextView(this);
        warning.setText("此操作会清空目标设备的全部数据，且无法恢复。\n\n"
                + "请确认：\n"
                + "• 设备归你所有，或你有权管理它；\n"
                + "• 你接受设备可能无法保留当前系统版本；\n"
                + "• 不能用于绕过密码锁或激活锁；不支持、不参与任何收费解锁或物主锁绕过服务；\n"
                + "• 实机已有 2 例成功（0.1.0 / 0.1.1）；其它设备/系统组合仍不保证。");
        warning.setTextColor(0xFFF2D39A);
        warning.setTextSize(12.5f);
        warning.setLineSpacing(dp(3), 1f);
        box.addView(warning);

        TextView targetView = new TextView(this);
        targetView.setText("目标候选：" + target);
        targetView.setTextColor(COLOR_TEXT_MAIN);
        targetView.setTextSize(13f);
        targetView.setTypeface(Typeface.MONOSPACE);
        targetView.setPadding(0, dp(12), 0, 0);
        box.addView(targetView);

        TextView configView = new TextView(this);
        configView.setText("配置校验：通过（RecoveryMenu / v2 / Messaging / OOB / EACS=false）");
        configView.setTextColor(COLOR_GREEN);
        configView.setTextSize(11f);
        configView.setPadding(0, dp(4), 0, dp(10));
        box.addView(configView);

        final CheckBox acknowledge = new CheckBox(this);
        acknowledge.setText("我确认设备归我所有或我有权管理，且已知数据会被清除、无法恢复");
        acknowledge.setTextColor(COLOR_TEXT_MAIN);
        acknowledge.setTextSize(12f);
        acknowledge.setPadding(0, dp(4), 0, dp(8));
        box.addView(acknowledge);

        final EditText confirmInput = new EditText(this);
        confirmInput.setHint("输入 ERASE 以确认");
        confirmInput.setHintTextColor(0xFF6E7F93);
        confirmInput.setTextColor(COLOR_TEXT_MAIN);
        confirmInput.setTextSize(15f);
        confirmInput.setSingleLine(true);
        confirmInput.setBackgroundResource(R.drawable.bg_edit);
        confirmInput.setPadding(dp(12), dp(12), dp(12), dp(12));
        confirmInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        box.addView(confirmInput);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("确认抹除这台设备？")
                .setView(box)
                .setPositiveButton("发送抹除命令", null)
                .setNegativeButton("取消", null)
                .create();
        dialog.setCanceledOnTouchOutside(false);
        dialog.setOnShowListener(d -> {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setTextColor(COLOR_RED);
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v -> {
                if (!acknowledge.isChecked()) {
                    toast("请先勾选确认项");
                    return;
                }
                if (!"ERASE".equals(confirmInput.getText().toString().trim())) {
                    confirmInput.setError("请输入大写 ERASE");
                    return;
                }
                dialog.dismiss();
                startErase();
            });
        });
        dialog.show();
    }

    private void startErase() {
        if (isBusy() || phase != Phase.PAIRED || !sessionHeld || heldSession == null || heldSocket == null
                || heldConfig == null || !heldConfig.audited) return;
        if (BuildConfig.MOCK_BUILD && targetPsm == NearbySession.PSM) {
            toast("Mock 版禁止使用正式 PSM 0x0082");
            log("MOCK：目标 PSM 为正式 PSM 0x0082，已拒绝发送抹除命令。");
            return;
        }
        final NearbySession session = heldSession;
        final BluetoothSocket socket = heldSocket;
        lastCycleEacsAttempted = true;
        rescanRequired = true;
        operationCancelled = false;
        watchdogFired = false;
        operationSocket = socket;
        configReauditPending = true;
        renderConfig();
        final int token = ++operationToken;
        // F-1: persist BEFORE the worker can write anything, so a kill or crash
        // at any later point leaves an IN_PROGRESS record that locks new scans
        // on the next launch until the person confirms the device state.
        // Fail closed: if the record cannot be written, abort without sending EACS.
        if (!recordAttemptStart(selectedAddress == null ? AttemptRecord.UNKNOWN_ADDRESS : selectedAddress)) {
            log("无法写入尝试记录，已中止抹除流程（未发送抹除命令）。请检查存储空间/权限后重新扫描再试。");
            closeHeldSession(true);
            setState(Phase.FAILED, "未发送", COLOR_RED_DARK, COLOR_RED,
                    "无法写入尝试记录，未发送抹除命令。请检查存储空间/权限后重新扫描后再试。");
            updateUi();
            return;
        }
        rescanRequired = false;
        setState(Phase.ERASING, "抹除中", COLOR_RED_DARK, COLOR_RED,
                "正在复核配置；通过后才发送唯一一次 EACS 命令，请等待设备回报。");
        log("用户已确认。重读配置后将发送唯一一次 EACS 命令。");
        persistAttemptLog();
        armWatchdog(ERASE_TIMEOUT_MS, 120);
        new Thread(() -> eraseWorker(session, socket, token), "nearby-erase").start();
    }

    private void eraseWorker(NearbySession session, BluetoothSocket socket, int token) {
        NearbySession.EraseResult result = null;
        Exception error = null;
        try {
            result = session.eraseOnce();
        } catch (Exception e) {
            error = e;
        }
        final NearbySession.EraseResult finalResult = result;
        final Exception finalError = error;
        final boolean attempted = session.isEacsAttempted();
        final boolean timedOut = watchdogFired;
        mainHandler.post(() -> finishErase(socket, session, finalResult, finalError, attempted, timedOut, token));
    }

    private void finishErase(BluetoothSocket socket, NearbySession session, NearbySession.EraseResult result,
                             Exception error, boolean attempted, boolean timedOut, int token) {
        if (token != operationToken) {
            closeQuietly(socket);
            // Wipe the session this callback owns, never a newer held session.
            if (session != null) session.wipeSecrets();
            return;
        }
        if (destroyed) {
            closeQuietly(socket);
            if (session != null) session.wipeSecrets();
            return;
        }
        cancelWatchdog();
        operationSocket = null;
        closeQuietly(socket);
        boolean timedOutNow = timedOut || watchdogFired;
        NearbySession finishedSession = heldSession;
        heldSocket = null;
        heldSession = null;
        heldConfig = null;
        sessionHeld = false;
        if (finishedSession != null) finishedSession.wipeSecrets();
        if (session != null && session != finishedSession) session.wipeSecrets();
        cancelPinPrompt();
        configReauditPending = false;
        // If the pre-send re-read failed before any config arrived, the old
        // green config would be misleading: clear it.
        if (result == null && !attempted) shownConfig = null;
        renderConfig();

        if (result != null) {
            switch (result.outcome) {
                case REPORTED_SUCCESS:
                    log("设备回报：EACS 标记成功。");
                    setState(Phase.DONE, "标记成功", COLOR_GREEN_DARK, COLOR_GREEN,
                            "设备报告 EACS 标记成功；等待设备重启并完成擦除。不要重复尝试，最终以设备屏幕与系统版本为准。");
                    recordAttemptFinished(AttemptRecord.PHASE_SUCCESS, "设备回报 NeRDStateEACSSuccess（EACS 标记成功）");
                    showOutcomeDialog("抹除标记成功", "设备已回报 EACS 标记成功。\n\n接下来设备会自行擦除并重启，请勿重复发送。最终是否完成、系统版本是否保留，以设备重启后的实际状态为准。");
                    break;
                case REPORTED_FAILURE:
                    log("设备报告 EACS 失败：" + result.message);
                    setState(Phase.FAILED, "设备报告失败", COLOR_RED_DARK, COLOR_RED,
                            "设备报告 EACS 失败，未发送兜底命令。请停止并记录现象；不要连续重试。");
                    recordAttemptFinished(AttemptRecord.PHASE_FAILURE, result.message);
                    showOutcomeDialog("抹除未完成", "设备报告 EACS 失败。\n\n未发送任何兜底命令。请停止操作并记录设备现象；不要连续重试。如需再次尝试，请重新扫描并重新配对。");
                    break;
                case UNKNOWN:
                    String unknownMessage = timedOutNow
                            ? "等待设备状态超时（120 秒）；命令可能已经送达设备，结果未知。请勿重试。"
                            : result.message;
                    log("抹除结果未知：" + unknownMessage);
                    setState(Phase.UNKNOWN, "结果未知", COLOR_AMBER_DARK, COLOR_AMBER,
                            "命令可能已送达设备，但未收到明确状态。请等待设备反应，切勿重试；必要时断开并记录日志。");
                    recordAttemptFinished(AttemptRecord.PHASE_UNKNOWN, unknownMessage);
                    showOutcomeDialog("结果未知，不要重试", unknownMessage + "\n\n请等待设备反应。不要重复发送；如需再次尝试，请重新扫描并重新配对。");
                    break;
                case NOT_SENT:
                default:
                    String notSent = timedOutNow
                            ? "等待超时，未发送抹除命令。请重新扫描后再试。"
                            : result.message;
                    log("未发送抹除命令：" + notSent);
                    setState(Phase.FAILED, "未发送", COLOR_AMBER_DARK, COLOR_AMBER,
                            notSent + " 没有发送任何抹除命令。");
                    recordAttemptFinished(AttemptRecord.PHASE_NOT_SENT, notSent);
                    break;
            }
            persistAttemptLog();
            updateUi();
            return;
        }

        String message = describeFailure(error);
        if (attempted) {
            log("抹除命令可能已发送，但流程中断：" + message);
            setState(Phase.UNKNOWN, "结果未知", COLOR_AMBER_DARK, COLOR_AMBER,
                    "命令可能已送达设备，但连接中断；请等待设备反应，切勿重试。");
            recordAttemptFinished(AttemptRecord.PHASE_UNKNOWN, "命令发送后流程中断：" + message);
            showOutcomeDialog("结果未知，不要重试", "抹除流程在命令发送后中断：" + message
                    + "\n\n命令可能已经送达设备。请等待设备反应，不要重复发送。");
        } else if (timedOutNow) {
            log("抹除前检查超时，未发送抹除命令。");
            setState(Phase.FAILED, "超时", COLOR_AMBER_DARK, COLOR_AMBER,
                    "等待超时，未发送抹除命令。请重新扫描后再试。");
            recordAttemptFinished(AttemptRecord.PHASE_NOT_SENT, "抹除前检查超时，未发送抹除命令");
        } else {
            log("抹除前检查失败，未发送抹除命令：" + message);
            setState(Phase.FAILED, "未发送", COLOR_RED_DARK, COLOR_RED,
                    "抹除前检查失败，未发送抹除命令：" + message);
            recordAttemptFinished(AttemptRecord.PHASE_NOT_SENT, "抹除前检查失败，未发送：" + message);
        }
        persistAttemptLog();
        updateUi();
    }

    private void showOutcomeDialog(String title, String message) {
        if (destroyed || isFinishing()) return;
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton("知道了", null)
                .show();
    }

    // ------------------------------------------------------------------ attempt history (F-1 / F-6)

    /**
     * Loads the last persisted attempt and its log snapshot from a previous
     * process. A blocking record (IN_PROGRESS / SUCCESS / FAILURE / UNKNOWN)
     * locks new scans until the person explicitly confirms the device state.
     */
    private void loadPreviousAttempt() {
        if (attemptPrefs == null) return;
        previousAttempt = AttemptRecord.decode(attemptPrefs.getString(KEY_ATTEMPT, null));
        previousAttemptAcknowledged = previousAttempt == null || !previousAttempt.isBlocking();
        String savedLog = attemptPrefs.getString(KEY_ATTEMPT_LOG, null);
        if (previousAttempt != null && savedLog != null && !savedLog.isEmpty()) {
            String[] lines = savedLog.split("\n");
            ArrayList<String> restored = new ArrayList<>();
            for (String line : lines) {
                if (line != null && !line.isEmpty()) restored.add(line);
            }
            synchronized (logLock) {
                logLines.clear();
                if (!restored.isEmpty()) {
                    logLines.add("—— 上次会话保存的抹除流程日志（" + restored.size() + " 行）——");
                    logLines.addAll(restored);
                }
                while (logLines.size() > 350) logLines.remove(0);
            }
        }
    }

    private boolean ensureAttemptGate() {
        if (previousAttempt != null && previousAttempt.isBlocking() && !previousAttemptAcknowledged) {
            toast("上次抹除尝试尚未确认，请先确认设备状态");
            log("操作被拦截：上次抹除尝试（" + previousAttempt.phaseLabel() + "）尚未确认。");
            showAttemptDialog();
            return false;
        }
        return true;
    }

    private boolean recordAttemptStart(String address) {
        AttemptRecord record = AttemptRecord.start(address, System.currentTimeMillis());
        if (attemptPrefs == null) return false;
        if (!attemptPrefs.edit().putString(KEY_ATTEMPT, record.encode()).commit()) return false;
        activeAttempt = record;
        // The live attempt replaces the startup banner; prefs now describe this attempt.
        previousAttempt = null;
        previousAttemptAcknowledged = true;
        attemptPrefs.edit().remove(KEY_ATTEMPT_LOG).apply();
        updateAttemptBanner();
        return true;
    }

    private void recordAttemptFinished(String phase, String detail) {
        if (activeAttempt == null) return;
        activeAttempt = activeAttempt.finish(phase, detail, System.currentTimeMillis());
        if (attemptPrefs != null) {
            if (!attemptPrefs.edit().putString(KEY_ATTEMPT, activeAttempt.encode()).commit()) {
                log("警告：无法更新尝试记录（存储空间/权限问题）；磁盘上仍保留“进行中”记录，下次启动会继续锁定扫描。");
            }
        }
        updateAttemptBanner();
    }

    /** Saves the tail of the run log for the current erase attempt only (max 120 lines). */
    private void persistAttemptLog() {
        if (attemptPrefs == null) return;
        String snapshot;
        synchronized (logLock) {
            int from = Math.max(0, logLines.size() - MAX_PERSISTED_LOG_LINES);
            snapshot = String.join("\n", logLines.subList(from, logLines.size()));
        }
        if (snapshot.length() > MAX_PERSISTED_LOG_CHARS) {
            snapshot = snapshot.substring(snapshot.length() - MAX_PERSISTED_LOG_CHARS);
        }
        attemptPrefs.edit().putString(KEY_ATTEMPT_LOG, snapshot).apply();
    }

    private void updateAttemptBanner() {
        if (attemptBanner == null) return;
        AttemptRecord record = previousAttempt;
        if (record == null) {
            attemptBanner.setVisibility(View.GONE);
            return;
        }
        boolean locked = record.isBlocking() && !previousAttemptAcknowledged;
        String text = (locked ? "⚠ 上次抹除尝试尚未确认：" : "上次抹除尝试：")
                + record.summaryLine(TimeZone.getDefault())
                + (locked ? "\n点此查看并确认设备状态后才能开始新的扫描" : "\n点此查看详情");
        attemptBanner.setText(text);
        attemptBanner.setTextColor(locked ? COLOR_AMBER : COLOR_TEXT_MUTED);
        attemptBanner.setBackgroundResource(locked ? R.drawable.bg_warning : R.drawable.bg_card);
        attemptBanner.setVisibility(View.VISIBLE);
    }

    private void showAttemptDialog() {
        AttemptRecord record = previousAttempt;
        if (record == null || destroyed || isFinishing()) return;
        final boolean locked = record.isBlocking() && !previousAttemptAcknowledged;
        StringBuilder message = new StringBuilder();
        message.append(record.guidance()).append("\n\n");
        message.append("时间：").append(AttemptRecord.formatTime(record.startedAt, TimeZone.getDefault()));
        if (record.finishedAt > 0) {
            message.append("（结束 ").append(AttemptRecord.formatTime(record.finishedAt, TimeZone.getDefault())).append("）");
        }
        message.append("\n目标：").append(record.address);
        message.append("\n阶段：").append(record.phaseLabel());
        if (!record.detail.isEmpty()) message.append("\n详情：").append(record.detail);
        message.append("\n\n该记录只保存在本机应用私有存储中，不含验证码或密钥。");

        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle("上次抹除尝试记录")
                .setMessage(message.toString())
                .setPositiveButton(locked ? "已确认设备状态，解锁" : "知道了", null)
                .setNegativeButton(locked ? "暂不解锁" : "关闭", null);
        if (!locked) builder.setNeutralButton("清除记录", (d, w) -> confirmClearAttemptRecord());
        AlertDialog dialog = builder.create();
        dialog.setOnShowListener(d -> dialog.getButton(DialogInterface.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    if (locked) {
                        previousAttemptAcknowledged = true;
                        updateAttemptBanner();
                        log("用户已确认上次抹除尝试的设备状态；新的扫描/配对已解锁（记录仍保留）。");
                        toast("已解锁；请先确认设备状态再决定是否继续");
                    }
                    dialog.dismiss();
                }));
        dialog.show();
    }

    private void confirmClearAttemptRecord() {
        if (destroyed || isFinishing()) return;
        new AlertDialog.Builder(this)
                .setTitle("清除上次抹除尝试记录？")
                .setMessage("将删除本机保存的上次尝试摘要（时间、地址、结果）和日志快照。设备上的实际状态不会因此改变。")
                .setPositiveButton("清除", (d, w) -> {
                    previousAttempt = null;
                    previousAttemptAcknowledged = true;
                    activeAttempt = null;
                    if (attemptPrefs != null) {
                        attemptPrefs.edit().remove(KEY_ATTEMPT).remove(KEY_ATTEMPT_LOG).apply();
                    }
                    updateAttemptBanner();
                    log("已清除上次抹除尝试记录与日志快照。");
                    toast("已清除本机记录");
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ------------------------------------------------------------------ mock build only

    private void updateMockBanner() {
        if (mockBanner == null) return;
        mockBanner.setText(String.format(Locale.US,
                "MOCK 测试版 · 目标 PSM 0x%04X (%d) · 点此修改", targetPsm, targetPsm));
    }

    private void showMockPsmDialog() {
        if (isBusy()) {
            toast("操作进行中，不能修改 PSM");
            return;
        }
        if (sessionHeld) {
            toast("请先断开当前配对再修改 PSM");
            return;
        }
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(8), dp(22), dp(4));

        TextView hint = new TextView(this);
        hint.setText("填另一台安卓上 Nearby Mock Target 显示的动态 PSM。\n支持十进制（如 129）或十六进制（如 0x0081）。\n正式版/调试版固定使用 Apple 的 0x0082；Mock 版禁止使用 0x0082，避免误连真实设备。");
        hint.setTextColor(COLOR_TEXT_MUTED);
        hint.setTextSize(12f);
        hint.setLineSpacing(dp(2), 1f);
        box.addView(hint);

        final EditText input = new EditText(this);
        input.setText(String.valueOf(targetPsm));
        input.setTextColor(COLOR_TEXT_MAIN);
        input.setTextSize(18f);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setBackgroundResource(R.drawable.bg_edit);
        input.setPadding(dp(12), dp(12), dp(12), dp(12));
        LinearLayout.LayoutParams inputParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        inputParams.topMargin = dp(10);
        box.addView(input, inputParams);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Mock 测试：目标 PSM")
                .setView(box)
                .setPositiveButton("确定", null)
                .setNegativeButton("取消", null)
                .create();
        dialog.setOnShowListener(d -> dialog.getButton(DialogInterface.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    int parsed = parsePsm(input.getText().toString());
                    if (parsed <= 0) {
                        input.setError("输入 1–65535 的十进制，或 0x 开头的十六进制");
                        return;
                    }
                    if (parsed == NearbySession.PSM) {
                        input.setError("Mock 版不能使用正式 PSM 0x0082（避免误连真实设备）");
                        return;
                    }
                    targetPsm = parsed;
                    updateMockBanner();
                    dialog.dismiss();
                    log(String.format(Locale.US, "MOCK：目标 PSM 设为 0x%04X（%d）。", parsed, parsed));
                }));
        dialog.show();
    }

    private static int parsePsm(String raw) {
        if (raw == null) return -1;
        String text = raw.trim();
        if (text.isEmpty()) return -1;
        try {
            int value;
            if (text.startsWith("0x") || text.startsWith("0X")) {
                value = Integer.parseInt(text.substring(2), 16);
            } else {
                value = Integer.parseInt(text, 10);
            }
            return value >= 1 && value <= 65535 ? value : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    // ------------------------------------------------------------------ cancel / disconnect

    private void cancelOrDisconnect() {
        if (phase == Phase.ERASING) {
            toast("抹除中不能安全取消，请等待最多 120 秒");
            return;
        }
        if (isBusy()) {
            operationCancelled = true;
            cancelPinPrompt();
            closeQuietly(operationSocket);
            log("正在取消当前操作…");
            return;
        }
        if (sessionHeld) {
            closeHeldSession(true);
            setState(Phase.IDLE, "待机", COLOR_SURFACE, COLOR_TEXT_MUTED,
                    "已断开当前配对；没有发送任何抹除命令。");
            log("已断开当前配对。");
            updateUi();
        }
    }

    private void closeHeldSession(boolean clearConfig) {
        BluetoothSocket socket = heldSocket;
        NearbySession session = heldSession;
        heldSocket = null;
        heldSession = null;
        heldConfig = null;
        sessionHeld = false;
        if (socket != null && socket == operationSocket) operationSocket = null;
        closeQuietly(socket);
        // While an erase worker is still running it owns the session; wiping
        // its keys under a concurrent decrypt would be a use-after-wipe race.
        if (session != null && !isBusy()) session.wipeSecrets();
        configReauditPending = false;
        if (clearConfig) {
            shownConfig = null;
            renderConfig();
        }
    }

    // ------------------------------------------------------------------ PIN prompt

    private String requestPinBlocking() {
        if (destroyed) return null;
        PinPrompt prompt = new PinPrompt();
        activePinPrompt = prompt;
        if (destroyed) {
            activePinPrompt = null;
            prompt.complete(null);
            return null;
        }
        mainHandler.post(() -> showPinDialog(prompt));
        String value = prompt.await();
        if (activePinPrompt == prompt) activePinPrompt = null;
        return value;
    }

    private void showPinDialog(PinPrompt prompt) {
        if (destroyed) {
            // The Activity can be destroyed between requestPinBlocking() and
            // this main-thread runnable; release the worker instead of leaking it.
            prompt.complete(null);
            return;
        }
        if (prompt.isDone()) return;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(24), dp(6), dp(24), dp(4));

        TextView hint = new TextView(this);
        hint.setText("请输入目标设备屏幕上显示的六位验证码。\n验证码只用于本次配对，不会保存或写入日志。");
        hint.setTextColor(COLOR_TEXT_MUTED);
        hint.setTextSize(12f);
        hint.setLineSpacing(dp(2), 1f);
        box.addView(hint);

        final EditText input = new EditText(this);
        input.setHint("6 位数字");
        input.setHintTextColor(0xFF6E7F93);
        input.setTextColor(COLOR_TEXT_MAIN);
        input.setTextSize(24f);
        input.setGravity(Gravity.CENTER);
        input.setLetterSpacing(0.25f);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(6)});
        input.setImeOptions(EditorInfo.IME_ACTION_DONE);
        input.setBackgroundResource(R.drawable.bg_edit);
        input.setPadding(dp(12), dp(12), dp(12), dp(12));
        LinearLayout.LayoutParams inputParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        inputParams.topMargin = dp(10);
        box.addView(input, inputParams);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("输入六位验证码")
                .setView(box)
                .setPositiveButton("提交", null)
                .setNegativeButton("取消", null)
                .create();
        dialog.setCancelable(false);
        dialog.setCanceledOnTouchOutside(false);
        dialog.setOnShowListener(d -> {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v -> {
                String code = input.getText().toString().trim();
                if (!code.matches("[0-9]{6}")) {
                    input.setError("需要 6 位数字");
                    return;
                }
                dialog.dismiss();
                if (activePinPrompt == prompt) activePinPrompt = null;
                prompt.complete(code);
            });
            dialog.getButton(DialogInterface.BUTTON_NEGATIVE).setOnClickListener(v -> {
                operationCancelled = true;
                dialog.dismiss();
                if (activePinPrompt == prompt) activePinPrompt = null;
                prompt.complete(null);
            });
            input.setOnEditorActionListener((v, actionId, event) -> {
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
                    return true;
                }
                return false;
            });
            input.requestFocus();
        });
        prompt.dialog = dialog;
        dialog.show();
        Window dialogWindow = dialog.getWindow();
        if (dialogWindow != null) {
            dialogWindow.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        }
        if (prompt.isDone() && dialog.isShowing()) {
            dialog.dismiss();
        }
    }

    private void cancelPinPrompt() {
        PinPrompt prompt = activePinPrompt;
        if (prompt == null) return;
        activePinPrompt = null;
        prompt.complete(null);
        AlertDialog dialog = prompt.dialog;
        if (dialog != null) {
            try {
                if (dialog.isShowing()) dialog.dismiss();
            } catch (RuntimeException ignored) {
            }
        }
    }

    private static final class PinPrompt {
        private final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        private volatile String value;
        private volatile AlertDialog dialog;

        void complete(String value) {
            this.value = value;
            latch.countDown();
        }

        String await() {
            try {
                latch.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
            return value;
        }

        boolean isDone() {
            return latch.getCount() == 0;
        }
    }

    // ------------------------------------------------------------------ watchdog

    private void armWatchdog(long timeoutMs, int seconds) {
        cancelWatchdog();
        final int token = operationToken;
        // Do the whole timeout action on the main thread after checking the
        // token: an old timer that fires late must not touch a new operation,
        // and watchdogFired must only be set while this exact operation is live.
        watchdogFuture = watchdogExecutor.schedule(() -> mainHandler.post(() -> {
            if (destroyed || token != operationToken || !isBusy()) return;
            watchdogFired = true;
            log("操作等待超时（" + seconds + " 秒），正在断开连接…");
            cancelPinPrompt();
            closeQuietly(operationSocket);
            updateUi();
        }), timeoutMs, TimeUnit.MILLISECONDS);
    }

    private void cancelWatchdog() {
        ScheduledFuture<?> future = watchdogFuture;
        watchdogFuture = null;
        if (future != null) future.cancel(false);
    }

    // ------------------------------------------------------------------ UI helpers

    private boolean isBusy() {
        return phase == Phase.CONNECTING || phase == Phase.PAIRING || phase == Phase.CHECKING
                || phase == Phase.ERASING;
    }

    private void setState(Phase newPhase, String label, int background, int foreground, String summary) {
        Runnable apply = () -> {
            if (destroyed) return;
            phase = newPhase;
            statusLabel = label;
            statusBackground = background;
            statusForeground = foreground;
            userSummary = summary;
            updateUi();
        };
        if (Looper.myLooper() == Looper.getMainLooper()) apply.run();
        else mainHandler.post(apply);
    }

    private void updateUi() {
        if (destroyed || statusBadge == null) return;
        statusBadge.setText(statusLabel);
        statusBadge.setBackground(pill(statusBackground));
        statusBadge.setTextColor(statusForeground);
        targetSummary.setText(targetSummaryText());
        sessionSummary.setText(userSummary);

        boolean busy = isBusy();
        scanButton.setText(phase == Phase.SCANNING ? "停止扫描" : "扫描");
        scanButton.setEnabled(!busy);
        pairButton.setEnabled(!busy && !sessionHeld && selectedDevice != null && !lastCycleEacsAttempted
                && !rescanRequired && phase != Phase.DONE && phase != Phase.UNKNOWN);
        eraseButton.setEnabled(!busy && sessionHeld && phase == Phase.PAIRED
                && heldConfig != null && heldConfig.audited);
        if (phase == Phase.ERASING) {
            disconnectButton.setText("抹除中，请等待…");
            disconnectButton.setEnabled(false);
        } else if (busy) {
            disconnectButton.setText("取消当前操作");
            disconnectButton.setEnabled(true);
        } else {
            disconnectButton.setText("断开当前配对");
            disconnectButton.setEnabled(sessionHeld);
        }
        if (deviceList != null) {
            for (int i = 0; i < deviceList.getChildCount(); i++) {
                View child = deviceList.getChildAt(i);
                child.setEnabled(!busy);
                child.setAlpha(busy ? 0.65f : 1f);
            }
        }
    }

    private String targetSummaryText() {
        if (selectedDevice == null || selectedAddress == null) return "未选择目标设备";
        String summary = "目标候选：" + selectedAddress;
        if (selectedRssi != 0) summary += " · " + selectedRssi + " dBm";
        if (sessionHeld) summary += " · 已配对";
        return summary;
    }

    private void renderConfig() {
        if (configBox == null) return;
        if (shownConfig == null) {
            configBox.setVisibility(View.GONE);
            return;
        }
        configBox.setVisibility(View.VISIBLE);
        boolean audited = shownConfig.audited;
        if (configReauditPending) {
            auditBadge.setText("… 正在复核配置");
            auditBadge.setBackground(pill(COLOR_AMBER_DARK));
            auditBadge.setTextColor(COLOR_AMBER);
        } else {
            auditBadge.setText(audited ? "✓ 配置校验通过" : "✕ 配置校验未通过");
            auditBadge.setBackground(pill(audited ? COLOR_GREEN_DARK : COLOR_RED_DARK));
            auditBadge.setTextColor(audited ? COLOR_GREEN : COLOR_RED);
        }
        StringBuilder text = new StringBuilder(BasicConfig.format(shownConfig.raw));
        if (!audited) {
            text.append("\n\n未通过原因：");
            for (String reason : shownConfig.auditReasons) text.append("\n• ").append(reason);
        }
        configText.setText(text.toString());
    }

    private void log(String message) {
        if (message == null) return;
        Runnable append = () -> {
            if (destroyed || logView == null) return;
            String line = DateFormat.format("HH:mm:ss", System.currentTimeMillis()) + "  " + message;
            synchronized (logLock) {
                logLines.add(line);
                while (logLines.size() > 350) logLines.remove(0);
                logView.setText(String.join("\n", logLines));
            }
            logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
        };
        if (Looper.myLooper() == Looper.getMainLooper()) append.run();
        else mainHandler.post(append);
    }

    private void showAcknowledgementsDialog() {
        String message = "感谢为本项目提供测试设备的各路同行！！！\n\n"
                + "实机验证：\n"
                + "• Android 15 · Redmi Note 12 Turbo（23049RAD8C，OS 3.0.5.0VMRCNXM）→ iPhone 16 Pro（iOS 27.3）\n"
                + "• Android 12 · Sharp AQUOS sense4 lite（SH-RM15）→ iPhone 15 Pro（iOS 26.0.1）\n\n"
                + "上游研究：\n"
                + "• dreampiggy/nearby-recovery-eacs\n"
                + "• rhcp011235/erase-tool\n"
                + "• MchinaMd57764/version-safe-erase\n\n"
                + "也感谢独立静态复核、macOS 原生版贡献者与 PR #1、所有 fork、issue、PR 和脱敏测试报告。\n\n"
                + "本项目只适用于已进入“附近恢复 / 两台设备靠近”界面的自有设备；不能用于绕过密码锁或激活锁，也不是解锁或收费解锁工具。";
        TextView body = new TextView(this);
        body.setText(message);
        body.setTextColor(COLOR_TEXT_MAIN);
        body.setTextSize(12.5f);
        body.setLineSpacing(dp(3), 1f);
        body.setPadding(dp(22), dp(8), dp(22), dp(4));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(body);
        new AlertDialog.Builder(this)
                .setTitle("致谢 · Thanks")
                .setView(scroll)
                .setPositiveButton("关闭", null)
                .show();
    }

    private void copyLog() {
        String text;
        synchronized (logLock) {
            text = String.join("\n", logLines);
        }
        if (text.isEmpty()) {
            toast("还没有日志");
            return;
        }
        ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText("Nearby Erase log", text));
            toast("日志已复制；含设备地址，分享前请脱敏");
        }
    }

    private void toast(String message) {
        if (destroyed) return;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post(() -> {
                if (!destroyed) Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
            });
        } else {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
        }
    }

    private GradientDrawable pill(int color) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.RECTANGLE);
        drawable.setCornerRadius(dp(999));
        drawable.setColor(color);
        return drawable;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void closeQuietly(BluetoothSocket socket) {
        if (socket == null) return;
        try {
            socket.close();
        } catch (IOException | RuntimeException ignored) {
        }
    }

    private static String describeFailure(Throwable error) {
        if (error == null) return "未知错误";
        String message = safeMessage(error);
        if (error instanceof ProtocolException) return message;
        if (error instanceof GeneralSecurityException) return "加密或会话初始化失败：" + message;
        if (error instanceof IOException) return "连接或传输失败：" + message;
        return "操作失败：" + message;
    }

    private static String safeMessage(Throwable error) {
        if (error == null) return "未知错误";
        String message = error.getMessage();
        return message == null || message.isEmpty() ? error.getClass().getSimpleName() : message;
    }

    private static final class DeviceEntry {
        final String key;
        BluetoothDevice device;
        final String address;
        long seenAt;
        int rssi;

        DeviceEntry(String key, BluetoothDevice device, String address, int rssi) {
            this.key = key;
            this.device = device;
            this.address = address;
            this.rssi = rssi;
            this.seenAt = System.currentTimeMillis();
        }
    }
}
