package com.papermo.nearbyerase.mocktarget;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.Context;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Owns the BLE advertiser and the insecure L2CAP server socket of the mock
 * target. Threads are created here; the network reads never touch the UI
 * thread. All {@link Listener} callbacks may arrive on a background thread, so
 * the activity posts them to the main looper.
 *
 * <p>Lifecycle: {@link #start()} opens a dynamic-PSM L2CAP server, starts an
 * accept thread and starts advertising; {@link #stop()} is idempotent and
 * closes the advertiser, the server socket, every client socket and interrupts
 * the worker threads. A new {@link #start()} creates a fresh generation so a
 * late callback from an old generation cannot affect it.
 */
@SuppressLint("MissingPermission") // The activity checks runtime permissions; SecurityException is caught as well.
public final class MockTargetController {
    /** Apple's Bluetooth SIG company ID, 0x004C on air as 4C 00. */
    private static final int MANUFACTURER_ID = 0x004C;

    /**
     * Exact manufacturer payload expected by the test client's
     * isNearbyRecoveryAdvertisement (type 0x0F, len 3, flags 0x40, action 0x25,
     * extra 0x10). Android prepends the company ID itself.
     */
    private static final byte[] MANUFACTURER_PAYLOAD = {0x0F, 0x03, 0x40, 0x25, 0x10};

    public interface Listener {
        void onLog(String line);

        /** 0 when the server socket is closed. */
        void onPsmChanged(int psm);

        void onRunningChanged(boolean running);

        void onAdvertiseResult(boolean success, int errorCode);

        void onClientCountChanged(int activeClients);

        void onEacsReceived(int totalCount, int sessionCount);
    }

    private final BluetoothAdapter adapter;
    private final Listener listener;
    private final Object lock = new Object();
    private final AtomicInteger totalEacs = new AtomicInteger();
    private volatile ServerInstance current;
    private volatile MockScenarios.Config configScenario = MockScenarios.Config.NORMAL;
    private volatile MockScenarios.EacsAction eacsScenario = MockScenarios.EacsAction.SUCCESS;

    public MockTargetController(Context context, Listener listener) {
        if (context == null || listener == null) throw new IllegalArgumentException("null argument");
        this.listener = listener;
        BluetoothManager manager = (BluetoothManager) context.getApplicationContext()
                .getSystemService(Context.BLUETOOTH_SERVICE);
        this.adapter = manager == null ? null : manager.getAdapter();
    }

    // ---------------------------------------------------------------- scenarios

    public void setConfigScenario(MockScenarios.Config scenario) {
        if (scenario == null) throw new IllegalArgumentException("null scenario");
        configScenario = scenario;
        listener.onLog("配置场景切换为 " + scenario.label + "：" + scenario.description);
    }

    public void setEacsScenario(MockScenarios.EacsAction scenario) {
        if (scenario == null) throw new IllegalArgumentException("null scenario");
        eacsScenario = scenario;
        listener.onLog("EACS 场景切换为 " + scenario.label + "：" + scenario.description);
    }

    public MockScenarios.Config getConfigScenario() {
        return configScenario;
    }

    public MockScenarios.EacsAction getEacsScenario() {
        return eacsScenario;
    }

    public boolean isRunning() {
        return current != null;
    }

    public int getPsm() {
        ServerInstance instance = current;
        return instance == null ? 0 : instance.psm;
    }

    public int getActiveClientCount() {
        ServerInstance instance = current;
        return instance == null ? 0 : instance.clients.size();
    }

    public int getTotalEacs() {
        return totalEacs.get();
    }

    // ---------------------------------------------------------------- lifecycle

    /**
     * Starts the L2CAP server and BLE advertising. Caller must already hold
     * BLUETOOTH_ADVERTISE / BLUETOOTH_CONNECT (or the legacy permissions on
     * Android 10/11); permission failures are caught and logged.
     *
     * @return true when the server and advertising were started.
     */
    public boolean start() {
        synchronized (lock) {
            if (current != null) {
                listener.onLog("服务已在运行；如需重启用 Stop 先停止。");
                return false;
            }
            if (adapter == null) {
                listener.onLog("此设备没有蓝牙适配器，无法运行 mock 目标。");
                return false;
            }
            try {
                if (!adapter.isEnabled()) {
                    listener.onLog("蓝牙未开启，请先在系统设置中打开蓝牙，再点 Start。");
                    return false;
                }
            } catch (SecurityException e) {
                listener.onLog("缺少蓝牙权限，无法读取蓝牙状态：" + safeMessage(e));
                return false;
            }
            BluetoothLeAdvertiser advertiser;
            try {
                advertiser = adapter.getBluetoothLeAdvertiser();
            } catch (SecurityException e) {
                listener.onLog("缺少 BLUETOOTH_ADVERTISE 权限，无法获取 BLE 广播器：" + safeMessage(e));
                return false;
            }
            if (advertiser == null) {
                listener.onLog("此设备不支持 BLE 广播（BluetoothLeAdvertiser 为 null）；请确认蓝牙已开启。");
                return false;
            }

            BluetoothServerSocket serverSocket = null;
            ServerInstance instance;
            try {
                serverSocket = adapter.listenUsingInsecureL2capChannel();
                if (serverSocket == null) {
                    listener.onLog("创建不安全 L2CAP 服务端失败：系统返回 null。");
                    return false;
                }
                int psm = serverSocket.getPsm();
                if (psm <= 0) {
                    closeQuietly(serverSocket);
                    listener.onLog("创建 L2CAP 服务端失败：拿到的动态 PSM 无效（" + psm + "）。");
                    return false;
                }
                AdvertiseCallbackImpl callback = new AdvertiseCallbackImpl();
                instance = new ServerInstance(serverSocket, psm, advertiser, callback);
                callback.instance = instance;
                current = instance;
                totalEacs.set(0);
            } catch (SecurityException e) {
                closeQuietly(serverSocket);
                listener.onLog("缺少蓝牙权限（需要 BLUETOOTH_CONNECT，Android 10/11 需要 BLUETOOTH/BLUETOOTH_ADMIN），"
                        + "无法创建 L2CAP 服务端：" + safeMessage(e));
                return false;
            } catch (IOException e) {
                closeQuietly(serverSocket);
                listener.onLog("创建不安全 L2CAP 服务端失败：" + safeMessage(e));
                return false;
            } catch (RuntimeException e) {
                closeQuietly(serverSocket);
                listener.onLog("创建不安全 L2CAP 服务端异常：" + e);
                return false;
            }

            listener.onLog(String.format(java.util.Locale.US,
                    "不安全 L2CAP 服务端已监听，动态 PSM 0x%04X（%d）。仅用于两台安卓本地 mock 测试。",
                    instance.psm, instance.psm));
            listener.onPsmChanged(instance.psm);
            listener.onRunningChanged(true);
            listener.onClientCountChanged(0);
            listener.onEacsReceived(0, 0);

            Thread accept = new Thread(() -> acceptLoop(instance), "mock-l2cap-accept");
            accept.setDaemon(true);
            instance.threads.add(accept);
            instance.acceptThread = accept;
            accept.start();
            listener.onLog("accept 线程已在独立线程启动，等待客户端连接。");

            boolean advertising = startAdvertising(instance);
            if (!advertising) {
                // startAdvertising() already logged the reason and closed the instance.
                return false;
            }
            return true;
        }
    }

    /** Idempotent; safe to call from the UI thread and from onDestroy(). */
    public void stop() {
        ServerInstance instance;
        synchronized (lock) {
            instance = current;
            if (instance == null) {
                listener.onLog("服务当前未运行，无需停止。");
                return;
            }
            current = null;
            instance.stopped = true;
        }

        try {
            instance.advertiser.stopAdvertising(instance.advertiseCallback);
        } catch (RuntimeException e) {
            listener.onLog("停止 BLE 广播时出错：" + safeMessage(e));
        }
        closeQuietly(instance.serverSocket);

        ArrayList<BluetoothSocket> clients = new ArrayList<>(instance.clients);
        instance.clients.clear();
        for (BluetoothSocket client : clients) closeQuietly(client);

        ArrayList<Thread> threads;
        synchronized (instance.threads) {
            threads = new ArrayList<>(instance.threads);
        }
        for (Thread thread : threads) thread.interrupt();

        listener.onLog("已停止：L2CAP 服务端、BLE 广播、" + clients.size() + " 个客户端连接已关闭，工作线程已请求退出。");
        listener.onPsmChanged(0);
        listener.onClientCountChanged(0);
        listener.onRunningChanged(false);
    }

    private boolean startAdvertising(ServerInstance instance) {
        AdvertiseSettings settings = new AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(true)
                .setTimeout(0)
                .build();
        AdvertiseData data = new AdvertiseData.Builder()
                .addManufacturerData(MANUFACTURER_ID, MANUFACTURER_PAYLOAD.clone())
                .setIncludeDeviceName(false)
                .setIncludeTxPowerLevel(false)
                .build();
        try {
            instance.advertiser.startAdvertising(settings, data, instance.advertiseCallback);
            listener.onLog("正在启动 BLE 广播（connectable=true、低延迟、timeout=0、company ID 0x004C、"
                    + "payload 0f 03 40 25 10）…");
            return true;
        } catch (SecurityException e) {
            listener.onLog("缺少 BLUETOOTH_ADVERTISE 权限，BLE 广播启动失败：" + safeMessage(e));
            stopFromInternalFailure();
            return false;
        } catch (RuntimeException e) {
            listener.onLog("BLE 广播启动异常：" + e);
            stopFromInternalFailure();
            return false;
        }
    }

    private void stopFromInternalFailure() {
        // stop() takes the same lock, so this also works while start() is still
        // inside its synchronized block (reentrant).
        stop();
    }

    // ---------------------------------------------------------------- accept / sessions

    private void acceptLoop(ServerInstance instance) {
        try {
            while (!instance.stopped) {
                BluetoothSocket client;
                try {
                    client = instance.serverSocket.accept();
                } catch (IOException e) {
                    if (!instance.stopped) {
                        listener.onLog("L2CAP accept 失败：" + safeMessage(e));
                    }
                    break;
                }
                if (client == null) continue;
                if (instance.stopped) {
                    closeQuietly(client);
                    break;
                }

                // Snapshot the scenarios per connection; see README ("场景什么时候生效").
                final MockScenarios.Config config = configScenario;
                final MockScenarios.EacsAction eacs = eacsScenario;

                instance.clients.add(client);
                notifyClientCount(instance);
                listener.onLog("客户端已连接：" + remoteAddress(client) + "（活动连接 " + instance.clients.size() + "）。"
                        + "本连接快照：配置场景=" + config.label + "，EACS 场景=" + eacs.label
                        + "；现在切换场景要重新连接才生效。");

                Thread worker = new Thread(() -> handleClient(instance, client, config, eacs),
                        "mock-l2cap-session-" + instance.sessionCounter.incrementAndGet());
                worker.setDaemon(true);
                instance.threads.add(worker);
                worker.start();
            }
        } finally {
            instance.threads.remove(Thread.currentThread());
            listener.onLog(instance.stopped ? "accept 线程已退出。" : "accept 循环已结束。");
        }
    }

    private void handleClient(ServerInstance instance, BluetoothSocket socket,
                              MockScenarios.Config config, MockScenarios.EacsAction eacs) {
        try {
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            MockPeerSession session = new MockPeerSession(in, out, config, eacs,
                    new MockPeerSession.Listener() {
                        @Override
                        public void log(String message) {
                            listener.onLog("[会话] " + message);
                        }

                        @Override
                        public void onEacsReceived(int sessionCount) {
                            int total = totalEacs.incrementAndGet();
                            listener.onEacsReceived(total, sessionCount);
                        }
                    });
            session.run();
        } catch (IOException e) {
            if (!instance.stopped) {
                listener.onLog("会话连接 I/O 异常：" + safeMessage(e));
            }
        } catch (RuntimeException e) {
            listener.onLog("会话异常：" + e);
        } finally {
            instance.clients.remove(socket);
            instance.threads.remove(Thread.currentThread());
            closeQuietly(socket);
            notifyClientCount(instance);
            listener.onLog("客户端连接已关闭（剩余活动连接 " + instance.clients.size() + "）。");
        }
    }

    /** Suppresses late count callbacks from a generation that has already been replaced. */
    private void notifyClientCount(ServerInstance instance) {
        if (current == instance) {
            listener.onClientCountChanged(instance.clients.size());
        }
    }

    // ---------------------------------------------------------------- helpers

    private String remoteAddress(BluetoothSocket socket) {
        try {
            BluetoothDevice device = socket.getRemoteDevice();
            String address = device == null ? null : device.getAddress();
            return address == null ? "未知地址" : address;
        } catch (RuntimeException e) {
            return "未知地址";
        }
    }

    private static String describeAdvertiseError(int errorCode) {
        switch (errorCode) {
            case AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE:
                return "广播数据超过 31 字节";
            case AdvertiseCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS:
                return "系统广播实例已占满";
            case AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED:
                return "广播已启动";
            case AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR:
                return "内部错误";
            case AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED:
                return "设备不支持 BLE 广播";
            default:
                return "未知错误";
        }
    }

    private static String safeMessage(Throwable e) {
        String message = e == null ? null : e.getMessage();
        return message == null || message.isEmpty() ? e.getClass().getSimpleName() : message;
    }

    private static void closeQuietly(BluetoothServerSocket socket) {
        if (socket == null) return;
        try {
            socket.close();
        } catch (IOException | RuntimeException ignored) {
            // Best effort while tearing down.
        }
    }

    private static void closeQuietly(BluetoothSocket socket) {
        if (socket == null) return;
        try {
            socket.close();
        } catch (IOException | RuntimeException ignored) {
            // Best effort while tearing down.
        }
    }

    /** One start() generation. Callbacks from old instances are ignored via identity checks. */
    private final class AdvertiseCallbackImpl extends AdvertiseCallback {
        private ServerInstance instance;

        @Override
        public void onStartSuccess(AdvertiseSettings settingsInEffect) {
            ServerInstance inst = instance;
            synchronized (lock) {
                if (inst == null || current != inst) return;
            }
            listener.onAdvertiseResult(true, 0);
            listener.onLog("BLE 广播启动成功：connectable=true，低延迟，timeout=0，"
                    + "manufacturer 0x004C payload 0f 03 40 25 10。");
        }

        @Override
        public void onStartFailure(int errorCode) {
            ServerInstance inst = instance;
            synchronized (lock) {
                if (inst == null || current != inst) return;
            }
            listener.onAdvertiseResult(false, errorCode);
            listener.onLog("BLE 广播启动失败：" + describeAdvertiseError(errorCode)
                    + "（错误码 " + errorCode + "）。将关闭本次 L2CAP 服务端；可点 Start 重试。");
            stop();
        }
    }

    private static final class ServerInstance {
        final BluetoothServerSocket serverSocket;
        final int psm;
        final BluetoothLeAdvertiser advertiser;
        final AdvertiseCallbackImpl advertiseCallback;
        final Set<BluetoothSocket> clients = ConcurrentHashMap.newKeySet();
        final Set<Thread> threads = ConcurrentHashMap.newKeySet();
        final AtomicInteger sessionCounter = new AtomicInteger();
        volatile boolean stopped;
        volatile Thread acceptThread;

        ServerInstance(BluetoothServerSocket serverSocket, int psm,
                       BluetoothLeAdvertiser advertiser, AdvertiseCallbackImpl advertiseCallback) {
            this.serverSocket = serverSocket;
            this.psm = psm;
            this.advertiser = advertiser;
            this.advertiseCallback = advertiseCallback;
        }
    }
}
