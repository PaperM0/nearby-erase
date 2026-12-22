package com.papermo.nearbyerase.mocktarget;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.ScrollView;
import android.widget.TextView;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Locale;

/**
 * Chinese-only UI for the local mock target. It shows the dynamic PSM, the
 * fixed pairing code, scenario switches and a log, and forwards start/stop to
 * {@link MockTargetController}. All Bluetooth and socket work happens off the
 * main thread; controller callbacks are posted back to the main looper.
 */
public final class MockTargetActivity extends Activity implements MockTargetController.Listener {
    private static final int REQUEST_BLUETOOTH_PERMISSIONS = 1001;
    private static final int MAX_LOG_LINES = 500;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ArrayDeque<String> logLines = new ArrayDeque<>();
    private final DateTimeFormatter timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US);

    private TextView statusText;
    private TextView psmText;
    private TextView eacsCountText;
    private TextView logText;
    private Button startButton;
    private Button stopButton;
    private Button copyPsmButton;
    private Button clearLogButton;
    private Button configScenarioButton;
    private Button eacsScenarioButton;
    private ScrollView logScroll;

    private MockTargetController controller;

    private volatile boolean destroyed;
    private boolean pendingStart;
    private boolean running;
    private boolean advertiseOk;
    private boolean lastAdvertiseFailed;
    private int lastAdvertiseError;
    private int psm;
    private int activeClients;
    private int totalEacs;
    private int sessionEacs;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_mock_target);

        statusText = findViewById(R.id.statusText);
        psmText = findViewById(R.id.psmText);
        eacsCountText = findViewById(R.id.eacsCountText);
        logText = findViewById(R.id.logText);
        logScroll = findViewById(R.id.logScroll);
        startButton = findViewById(R.id.startButton);
        stopButton = findViewById(R.id.stopButton);
        copyPsmButton = findViewById(R.id.copyPsmButton);
        clearLogButton = findViewById(R.id.clearLogButton);
        configScenarioButton = findViewById(R.id.configScenarioButton);
        eacsScenarioButton = findViewById(R.id.eacsScenarioButton);

        controller = new MockTargetController(this, this);

        startButton.setOnClickListener(v -> onStartClicked());
        stopButton.setOnClickListener(v -> onStopClicked());
        copyPsmButton.setOnClickListener(v -> copyPsm());
        clearLogButton.setOnClickListener(v -> clearLog());
        configScenarioButton.setOnClickListener(v -> {
            controller.setConfigScenario(controller.getConfigScenario().next());
            updateScenarioButtons();
        });
        eacsScenarioButton.setOnClickListener(v -> {
            controller.setEacsScenario(controller.getEacsScenario().next());
            updateScenarioButtons();
        });

        updatePsmText();
        updateScenarioButtons();
        updateEacsCount();
        updateStatus();
        appendLog("就绪。点 Start 创建动态 PSM 的 L2CAP 服务端并开始 BLE 广播。");
        appendLog("这是本地 mock 目标：不模拟真实 Apple 固件，不会擦除任何设备。");
    }

    // ---------------------------------------------------------------- buttons

    private void onStartClicked() {
        if (destroyed) return;
        if (controller.isRunning()) {
            appendLog("服务已在运行；如需重启用 Stop 先停止。");
            return;
        }
        ArrayList<String> missing = missingBluetoothPermissions();
        if (!missing.isEmpty()) {
            pendingStart = true;
            appendLog("需要蓝牙权限才能广播并监听 L2CAP：" + String.join(", ", missing));
            requestPermissions(missing.toArray(new String[0]), REQUEST_BLUETOOTH_PERMISSIONS);
            return;
        }
        pendingStart = false;
        lastAdvertiseFailed = false;
        advertiseOk = false;
        appendLog("请求启动：创建动态 PSM 的 L2CAP 服务端并启动 BLE 广播…");
        controller.start();
        updateStatus();
    }

    private void onStopClicked() {
        pendingStart = false;
        controller.stop();
        updateStatus();
    }

    private void copyPsm() {
        if (psm <= 0) {
            appendLog("PSM 尚未分配，先点 Start。");
            return;
        }
        String hex = String.format(Locale.US, "0x%04X", psm);
        ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard == null) {
            appendLog("系统剪贴板不可用；请手动记下 PSM " + hex + " / " + psm + "。");
            return;
        }
        clipboard.setPrimaryClip(ClipData.newPlainText("Nearby Mock Target PSM", hex));
        appendLog("已复制 PSM " + hex + "（客户端 PSM 输入框也接受十进制 " + psm + "）。");
    }

    private void clearLog() {
        logLines.clear();
        logText.setText("");
        appendLog("日志已清空。");
    }

    // ---------------------------------------------------------------- permissions

    private ArrayList<String> missingBluetoothPermissions() {
        ArrayList<String> missing = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            addIfMissing(missing, Manifest.permission.BLUETOOTH_ADVERTISE);
            addIfMissing(missing, Manifest.permission.BLUETOOTH_CONNECT);
        } else {
            // Android 10/11: manifest permissions are install-time (normal) permissions.
            addIfMissing(missing, Manifest.permission.BLUETOOTH);
            addIfMissing(missing, Manifest.permission.BLUETOOTH_ADMIN);
        }
        return missing;
    }

    private void addIfMissing(ArrayList<String> out, String permission) {
        if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            out.add(permission);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_BLUETOOTH_PERMISSIONS) return;
        if (missingBluetoothPermissions().isEmpty()) {
            appendLog("蓝牙权限已授予。");
            if (pendingStart) {
                pendingStart = false;
                onStartClicked();
            }
        } else {
            pendingStart = false;
            appendLog("蓝牙权限被拒绝，无法启动 BLE 广播 / L2CAP 服务端。请到 系统设置 → 应用 → "
                    + "Nearby Mock Target → 权限 中允许“附近的设备”（Android 12+；Android 10/11 为蓝牙权限）后重试。");
        }
    }

    // ---------------------------------------------------------------- controller callbacks

    @Override
    public void onLog(String line) {
        runOnUi(() -> appendLog(line));
    }

    @Override
    public void onPsmChanged(int newPsm) {
        runOnUi(() -> {
            psm = newPsm;
            updatePsmText();
        });
    }

    @Override
    public void onRunningChanged(boolean nowRunning) {
        runOnUi(() -> {
            running = nowRunning;
            if (!nowRunning) {
                advertiseOk = false;
                activeClients = 0;
            }
            updateStatus();
        });
    }

    @Override
    public void onAdvertiseResult(boolean success, int errorCode) {
        runOnUi(() -> {
            advertiseOk = success;
            lastAdvertiseFailed = !success;
            lastAdvertiseError = errorCode;
            updateStatus();
        });
    }

    @Override
    public void onClientCountChanged(int count) {
        runOnUi(() -> {
            // A new connection starts a new session count for the UI; the
            // cumulative count is reset by the controller on Start.
            if (count > activeClients) {
                sessionEacs = 0;
            }
            activeClients = count;
            updateStatus();
            updateEacsCount();
        });
    }

    @Override
    public void onEacsReceived(int totalCount, int sessionCount) {
        runOnUi(() -> {
            totalEacs = totalCount;
            sessionEacs = sessionCount;
            updateEacsCount();
        });
    }

    private void runOnUi(Runnable action) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (!destroyed) action.run();
        } else {
            mainHandler.post(() -> {
                if (!destroyed) action.run();
            });
        }
    }

    // ---------------------------------------------------------------- view updates

    private void updateStatus() {
        if (!running) {
            if (lastAdvertiseFailed) {
                statusText.setText("状态：已停止（BLE 广播启动失败，错误码 " + lastAdvertiseError + "）");
            } else {
                statusText.setText(R.string.mock_status_idle);
            }
            return;
        }
        if (!advertiseOk) {
            statusText.setText("状态：运行中，正在启动 BLE 广播…");
        } else if (activeClients <= 0) {
            statusText.setText("状态：运行中，广播成功，等待客户端连接");
        } else {
            statusText.setText("状态：运行中，已连接 " + activeClients + " 个客户端");
        }
    }

    private void updatePsmText() {
        if (psm > 0) {
            psmText.setText(String.format(Locale.US, "PSM：0x%04X / %d", psm, psm));
        } else {
            psmText.setText(R.string.mock_psm_placeholder);
        }
    }

    private void updateScenarioButtons() {
        configScenarioButton.setText("配置场景：" + controller.getConfigScenario().label + "（点击切换）");
        eacsScenarioButton.setText("EACS 场景：" + controller.getEacsScenario().label + "（点击切换）");
    }

    private void updateEacsCount() {
        eacsCountText.setText("收到 EACS 次数：累计 " + totalEacs + "（本会话 " + sessionEacs + "）");
    }

    private void appendLog(String message) {
        if (message == null) return;
        logLines.addLast(LocalTime.now().format(timeFormat) + "  " + message);
        while (logLines.size() > MAX_LOG_LINES) {
            logLines.removeFirst();
        }
        StringBuilder out = new StringBuilder();
        for (String line : logLines) {
            if (out.length() > 0) out.append('\n');
            out.append(line);
        }
        logText.setText(out.toString());
        logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
    }

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onDestroy() {
        destroyed = true;
        pendingStart = false;
        if (controller != null) {
            controller.stop();
        }
        mainHandler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
