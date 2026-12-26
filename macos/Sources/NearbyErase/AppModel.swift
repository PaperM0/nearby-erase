import Foundation
import SwiftUI
import AppKit
import CoreBluetooth
import NearbyEraseCore

enum Phase {
    case idle
    case scanning
    case connecting
    case pairing
    case checking
    case paired
    case erasing
    case done
    case failed
    case unknown
}

enum StatusTone {
    case neutral
    case accent
    case green
    case amber
    case red
}

struct DeviceEntry: Identifiable {
    let key: String
    let address: String
    var rssi: Int
    var seenAt: Date
    var peripheral: CBPeripheral
    var id: String { key }
}

struct OutcomeDialog: Identifiable {
    let id = UUID()
    let title: String
    let message: String
}

final class PinPrompt: Identifiable {
    let id = UUID()
    private let semaphore = DispatchSemaphore(value: 0)
    private let lock = NSLock()
    private var result: String?
    private var completed = false

    func complete(_ value: String?) {
        lock.lock()
        if completed {
            lock.unlock()
            return
        }
        completed = true
        result = value
        lock.unlock()
        semaphore.signal()
    }

    func await() -> String? {
        semaphore.wait()
        lock.lock()
        defer { lock.unlock() }
        return result
    }
}

enum ActiveSheet: Identifiable {
    case pin(PinPrompt)
    case eraseConfirm
    case attempt
    case mockPsm

    var id: String {
        switch self {
        case .pin(let prompt): return "pin-\(prompt.id.uuidString)"
        case .eraseConfirm: return "erase-confirm"
        case .attempt: return "attempt"
        case .mockPsm: return "mock-psm"
        }
    }
}

/// Lock-protected cancellation/timeout flags shared between the main thread
/// and the blocking session workers.
final class OperationFlags {
    private let lock = NSLock()
    private var cancelled = false
    private var timedOut = false

    func reset() {
        lock.lock()
        cancelled = false
        timedOut = false
        lock.unlock()
    }

    func cancel() {
        lock.lock()
        cancelled = true
        lock.unlock()
    }

    func timeout() {
        lock.lock()
        timedOut = true
        lock.unlock()
    }

    var isCancelled: Bool {
        lock.lock()
        defer { lock.unlock() }
        return cancelled
    }

    var isTimedOut: Bool {
        lock.lock()
        defer { lock.unlock() }
        return timedOut
    }

    func snapshot() -> (cancelled: Bool, timedOut: Bool) {
        lock.lock()
        defer { lock.unlock() }
        return (cancelled, timedOut)
    }
}

/// macOS counterpart of MainActivity: scan -> select -> pair + check ->
/// confirm (checkbox + ERASE) -> single EACS -> wait for state. The safety
/// state machine (one attempt per scan cycle, rescanRequired, pre-send config
/// re-audit, watchdog, cross-process attempt lock, log snapshot) mirrors the
/// Android client.
final class AppModel: ObservableObject {
    static let mockBuild: Bool = {
        #if MOCK_BUILD
        return true
        #else
        return false
        #endif
    }()

    let isMockBuild = AppModel.mockBuild
    let versionName: String = {
        let base = (Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String) ?? "0.1.1-experimental"
        #if MOCK_BUILD
        return base.hasSuffix("-mock") ? base : base + "-mock"
        #else
        return base
        #endif
    }()

    @Published var phase: Phase = .idle
    @Published var statusLabel = "待机"
    @Published var statusTone: StatusTone = .neutral
    @Published var userSummary = "扫描后选择一个候选设备。配对只读取配置，不会抹除。"
    @Published var devices: [DeviceEntry] = []
    @Published var selectedKey: String?
    @Published var selectedAddress: String?
    @Published var selectedRssi = 0
    @Published var sessionHeld = false
    @Published var heldConfig: NearbySession.ConfigResult?
    @Published var shownConfig: NearbySession.ConfigResult?
    @Published var configReauditPending = false
    @Published var lastCycleEacsAttempted = false
    @Published var rescanRequired = false
    @Published var logLines: [String] = []
    @Published var previousAttempt: AttemptRecord?
    @Published var previousAttemptAcknowledged = true
    @Published var targetPsm: Int = AppModel.mockBuild ? 0x81 : NearbySession.psm
    @Published var activeSheet: ActiveSheet?
    @Published var outcomeDialog: OutcomeDialog?
    @Published var showClearAttemptConfirm = false
    @Published var toastMessage: String?
    @Published var bluetoothState: BluetoothManager.State = .unknown

    lazy var bluetooth = BluetoothManager()
    private let attemptStore: AttemptStoring
    private var scanning = false
    private var deviceMap: [String: DeviceEntry] = [:]
    private var deviceRefreshWorkItem: DispatchWorkItem?
    private var selectedPeripheral: CBPeripheral?
    private var heldConnection: L2CAPConnection?
    private var heldSession: NearbySession?
    private var operationConnection: L2CAPConnection?
    private var operationToken = 0
    private let flags = OperationFlags()
    private var watchdogWorkItem: DispatchWorkItem?
    private var activePinPrompt: PinPrompt?
    private var activeAttempt: AttemptRecord?
    private var logBuffer = LogBuffer()
    private var toastWorkItem: DispatchWorkItem?
    private var lastBluetoothState: BluetoothManager.State = .unknown
    private let logTimeFormatter: DateFormatter = {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.dateFormat = "HH:mm:ss"
        return formatter
    }()

    init(attemptStore: AttemptStoring? = nil, enableBluetooth: Bool = true) {
        self.attemptStore = attemptStore ?? FileAttemptStore(directory: FileAttemptStore.defaultDirectory(mock: AppModel.mockBuild))
        if enableBluetooth {
            bluetooth.onStateChange = { [weak self] state in self?.handleBluetoothState(state) }
            bluetooth.onDiscover = { [weak self] device in self?.handleScanResult(device) }
            bluetooth.onScanFailed = { [weak self] reason in self?.handleScanFailed(reason) }
            bluetooth.onDisconnected = { [weak self] in self?.log("BLE 连接已断开。") }
        }
        loadPreviousAttempt()
        log("实验版 \(versionName)：只用于自有设备，请先确认目标与备份。")
        log("协议：BLE L2CAP PSM 0x82 + Pair-Setup（SRP-3072）+ ChaCha20-Poly1305。")
        log("日志会包含设备地址；对外分享前请自行脱敏。")
        if let previous = previousAttempt {
            log("检测到上次抹除尝试记录：\(previous.summaryLine())。")
            if previous.isBlocking && !previousAttemptAcknowledged {
                log("新的扫描已锁定：请先点上方横幅，确认设备状态后再解锁。")
            }
        }
        if isMockBuild {
            log("MOCK 测试版：用于连接另一台安卓上的 Nearby Mock Target；已禁止使用正式 PSM 0x0082，避免误连真实设备。")
        }
    }

    // ------------------------------------------------------------------ bluetooth state

    private func handleBluetoothState(_ state: BluetoothManager.State) {
        bluetoothState = state
        guard state != lastBluetoothState else { return }
        lastBluetoothState = state
        switch state {
        case .poweredOn: log("蓝牙已就绪。")
        case .poweredOff: log("蓝牙未打开，请先打开系统蓝牙。")
        case .unauthorized: log("蓝牙权限未授予，请在系统设置 → 隐私与安全性 → 蓝牙中允许本应用使用蓝牙。")
        case .unsupported: log("此设备没有可用的蓝牙适配器。")
        case .resetting: log("蓝牙正在重置，请稍后重试。")
        case .unknown: break
        }
    }

    private func ensureBluetoothReady() -> Bool {
        switch bluetoothState {
        case .poweredOn:
            return true
        case .unknown:
            log("正在等待蓝牙状态，请稍候再试。")
            return false
        case .poweredOff:
            log("蓝牙未打开，请先打开系统蓝牙。")
            toast("请先打开蓝牙")
            return false
        case .unauthorized:
            log("蓝牙权限未授予，请在系统设置 → 隐私与安全性 → 蓝牙中允许本应用使用蓝牙。")
            toast("需要蓝牙权限才能扫描附近恢复设备")
            return false
        case .unsupported:
            log("此设备没有可用的蓝牙适配器。")
            toast("此设备没有可用的蓝牙")
            return false
        case .resetting:
            log("蓝牙正在重置，请稍后重试。")
            toast("蓝牙正在重置，请稍后重试")
            return false
        }
    }

    // ------------------------------------------------------------------ scan

    func toggleScan() {
        if isBusy { return }
        if phase == .scanning {
            stopScanInternal()
            log("已停止扫描。")
            setState(.idle, "待机", .neutral,
                     selectedPeripheral == nil ? "扫描后选择一个候选设备。配对只读取配置，不会抹除。"
                         : "已选择候选；点击“配对并检查”。配对只读取配置，不会抹除。")
            return
        }
        startScan()
    }

    private func startScan() {
        if isBusy { return }
        if !ensureAttemptGate() { return }
        if !ensureBluetoothReady() { return }
        if sessionHeld { closeHeldSession(clearConfig: true) }
        stopScanInternal()
        operationToken += 1
        selectedKey = nil
        selectedPeripheral = nil
        selectedAddress = nil
        selectedRssi = 0
        lastCycleEacsAttempted = false
        rescanRequired = false
        configReauditPending = false
        shownConfig = nil
        deviceMap.removeAll()
        devices = []
        scanning = true
        bluetooth.startScan()
        log("开始扫描附近恢复广播（Apple 0x0F / 0x25）…")
        setState(.scanning, "扫描中", .accent,
                 "正在扫描附近恢复设备；请让目标停在“靠近”界面，选中候选后尽快配对（广播地址会轮换）。")
    }

    private func stopScanInternal() {
        if !scanning { return }
        scanning = false
        bluetooth.stopScan()
    }

    private func handleScanResult(_ device: DiscoveredDevice) {
        guard scanning else { return }
        let now = Date()
        if deviceMap[device.key] == nil {
            deviceMap[device.key] = DeviceEntry(key: device.key, address: device.address,
                                                rssi: device.rssi, seenAt: now, peripheral: device.peripheral)
            log("发现候选：\(device.address)（RSSI \(device.rssi) dBm）")
        } else {
            deviceMap[device.key]?.rssi = device.rssi
            deviceMap[device.key]?.seenAt = now
            deviceMap[device.key]?.peripheral = device.peripheral
        }
        scheduleDeviceRefresh()
    }

    private func scheduleDeviceRefresh() {
        if deviceRefreshWorkItem != nil { return }
        let item = DispatchWorkItem { [weak self] in
            guard let self else { return }
            self.deviceRefreshWorkItem = nil
            self.devices = self.deviceMap.values.sorted { $0.seenAt > $1.seenAt }
        }
        deviceRefreshWorkItem = item
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.18, execute: item)
    }

    private func handleScanFailed(_ reason: String) {
        guard scanning, phase == .scanning else { return }
        scanning = false
        log("扫描失败：\(reason)")
        setState(.idle, "扫描失败", .amber, "扫描失败。\(reason)")
    }

    func selectDevice(_ entry: DeviceEntry) {
        if isBusy { return }
        if entry.key == selectedKey { return }
        if sessionHeld { closeHeldSession(clearConfig: true) }
        selectedKey = entry.key
        selectedPeripheral = entry.peripheral
        selectedAddress = entry.address
        selectedRssi = entry.rssi
        configReauditPending = false
        shownConfig = nil
        if phase == .scanning || scanning {
            setState(.scanning, "扫描中", .accent,
                     "已选择候选，继续扫描中；请尽快点“配对并检查”（广播地址会轮换）。")
        } else if lastCycleEacsAttempted {
            // After an EACS attempt the user must rescan before another pairing.
        } else {
            setState(.idle, "待机", .neutral,
                     "已选择候选；点击“配对并检查”。配对只读取配置，不会抹除。")
        }
    }

    // ------------------------------------------------------------------ pair / check

    func startPairCheck() {
        if isBusy || sessionHeld || selectedPeripheral == nil { return }
        if !ensureAttemptGate() { return }
        if lastCycleEacsAttempted {
            toast("上一轮已尝试发送过抹除命令；请重新扫描后再配对")
            log("上一轮已尝试过 EACS；为避免重复操作，必须先重新扫描。")
            return
        }
        if rescanRequired {
            toast("请重新扫描后再配对（广播地址会轮换）")
            log("配对失败后需要重新扫描，避免使用已轮换的旧地址。")
            return
        }
        if isMockBuild && targetPsm == NearbySession.psm {
            toast("Mock 版禁止使用正式 PSM 0x0082")
            log("MOCK：目标 PSM 为正式 PSM 0x0082，已拒绝连接。")
            return
        }
        if !ensureBluetoothReady() { return }
        guard let peripheral = selectedPeripheral else { return }
        let address = selectedAddress ?? "(未知地址)"
        let psm = targetPsm
        stopScanInternal()
        closeHeldSession(clearConfig: true)
        flags.reset()
        heldConfig = nil
        configReauditPending = false
        operationToken += 1
        let token = operationToken
        setState(.connecting, "连接中", .amber,
                 "正在连接 \(address)（BLE L2CAP PSM 0x\(String(format: "%04X", psm))）…")
        log("连接指定候选 \(address)；PSM 0x\(String(format: "%04X", psm))（\(psm)）；不使用自动选择。")
        log("正在连接并打开 L2CAP 通道…")
        armWatchdog(timeoutMs: 180_000, seconds: 180)
        bluetooth.connect(peripheral: peripheral, psm: psm) { [weak self] result in
            self?.handleConnectResult(result, token: token)
        }
    }

    private func handleConnectResult(_ result: Result<L2CAPConnection, Error>, token: Int) {
        guard token == operationToken else {
            if case .success(let connection) = result {
                connection.close()
                bluetooth.closeConnection(connection)
            }
            return
        }
        switch result {
        case .failure(let error):
            let snap = flags.snapshot()
            finishPair(connection: nil, session: nil, result: nil, error: error,
                       cancelled: snap.cancelled, timedOut: snap.timedOut, token: token)
        case .success(let connection):
            operationConnection = connection
            let snap = flags.snapshot()
            if snap.cancelled || snap.timedOut {
                finishPair(connection: connection, session: nil, result: nil, error: TransportError("已取消"),
                           cancelled: snap.cancelled, timedOut: snap.timedOut, token: token)
                return
            }
            log("L2CAP 已连接，开始 Pair-Setup。")
            setState(.pairing, "配对中", .accent,
                     "已连接。请输入目标设备屏幕上显示的六位验证码；配对只读取配置，不会抹除。")
            let listener = SessionListenerProxy(model: self)
            let session = NearbySession(reader: connection.stream, writer: connection.stream, listener: listener)
            DispatchQueue.global(qos: .userInitiated).async { [weak self] in
                guard let self else { return }
                do {
                    let config = try session.pairAndReadConfig()
                    let snap = self.flags.snapshot()
                    DispatchQueue.main.async {
                        self.finishPair(connection: connection, session: session, result: config, error: nil,
                                        cancelled: snap.cancelled, timedOut: snap.timedOut, token: token)
                    }
                } catch {
                    let snap = self.flags.snapshot()
                    DispatchQueue.main.async {
                        self.finishPair(connection: connection, session: session, result: nil, error: error,
                                        cancelled: snap.cancelled, timedOut: snap.timedOut, token: token)
                    }
                }
            }
        }
    }

    private func finishPair(connection: L2CAPConnection?, session: NearbySession?,
                            result: NearbySession.ConfigResult?, error: Error?,
                            cancelled: Bool, timedOut: Bool, token: Int) {
        if token != operationToken {
            if let connection {
                connection.close()
                bluetooth.closeConnection(connection)
            }
            session?.wipeSecrets()
            return
        }
        cancelWatchdog()
        operationConnection = nil
        cancelPinPrompt()
        let snap = flags.snapshot()
        let cancelledNow = cancelled || snap.cancelled
        let timedOutNow = timedOut || snap.timedOut

        if cancelledNow || timedOutNow {
            if let connection {
                connection.close()
                bluetooth.closeConnection(connection)
            }
            session?.wipeSecrets()
            heldConfig = nil
            sessionHeld = false
            rescanRequired = true
            if let result { shownConfig = result }
            if cancelledNow {
                log("已取消配对。")
                setState(.idle, "已取消", .neutral, "已取消配对；没有发送任何抹除命令。请重新扫描后再试。")
            } else {
                log("配对超时（180 秒），已断开。")
                setState(.failed, "配对超时", .amber, "配对超时，已断开。请确认目标仍在“靠近”界面，重新扫描后马上再试。")
            }
            return
        }

        if let result {
            shownConfig = result
            if result.audited {
                heldConnection = connection
                heldSession = session
                heldConfig = result
                sessionHeld = true
                rescanRequired = false
                setState(.paired, "已配对", .green, "配置校验通过，会话保持中。下一步可抹除；不需要第二次验证码。")
                log("配对完成，会话保持中。")
                return
            }
            if let connection {
                connection.close()
                bluetooth.closeConnection(connection)
            }
            session?.wipeSecrets()
            heldConfig = nil
            sessionHeld = false
            rescanRequired = true
            log("配置与已审阅条件不一致，已断开，未发送任何抹除命令。")
            setState(.failed, "配置不匹配", .red,
                     "设备配置与已审阅条件不一致，未发送抹除命令。请重新扫描并确认设备处于附近恢复菜单且系统版本在已验证范围内。")
            return
        }

        if let connection {
            connection.close()
            bluetooth.closeConnection(connection)
        }
        session?.wipeSecrets()
        heldConfig = nil
        sessionHeld = false
        rescanRequired = true
        let message = describeFailure(error)
        log("配对失败：\(message)")
        setState(.failed, "配对失败", .red,
                 message + "\n请重新扫描后尽快配对（广播地址会轮换）；不要连续重试。")
    }

    // ------------------------------------------------------------------ erase

    func confirmErase() {
        if isBusy || !sessionHeld || heldSession == nil || heldConfig == nil || heldConfig?.audited != true { return }
        if !ensureAttemptGate() { return }
        activeSheet = .eraseConfirm
    }

    func startErase() {
        if isBusy || phase != .paired || !sessionHeld { return }
        if isMockBuild && targetPsm == NearbySession.psm {
            toast("Mock 版禁止使用正式 PSM 0x0082")
            log("MOCK：目标 PSM 为正式 PSM 0x0082，已拒绝发送抹除命令。")
            return
        }
        guard let session = heldSession, let connection = heldConnection,
              let config = heldConfig, config.audited else { return }
        lastCycleEacsAttempted = true
        rescanRequired = true
        flags.reset()
        operationConnection = connection
        configReauditPending = true
        operationToken += 1
        let token = operationToken
        // F-1 fail-closed: persist IN_PROGRESS before any erase work. If the
        // record cannot be written, abort without sending EACS.
        guard recordAttemptStart(address: selectedAddress ?? AttemptRecord.unknownAddress) else {
            log("无法写入尝试记录，已中止抹除流程（未发送抹除命令）。请检查磁盘空间/权限后重新扫描再试。")
            closeHeldSession(clearConfig: true)
            setState(.failed, "未发送", .red, "无法写入尝试记录，未发送抹除命令。请检查磁盘空间/权限后重新扫描后再试。")
            return
        }
        rescanRequired = false
        setState(.erasing, "抹除中", .red, "正在复核配置；通过后才发送唯一一次 EACS 命令，请等待设备回报。")
        log("用户已确认。重读配置后将发送唯一一次 EACS 命令。")
        persistAttemptLog()
        armWatchdog(timeoutMs: 120_000, seconds: 120)
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            guard let self else { return }
            var result: NearbySession.EraseResult?
            var error: Error?
            do {
                result = try session.eraseOnce()
            } catch let thrown {
                error = thrown
            }
            let attempted = session.isEacsAttempted
            let snap = self.flags.snapshot()
            DispatchQueue.main.async {
                self.finishErase(connection: connection, session: session, result: result, error: error,
                                 attempted: attempted, timedOut: snap.timedOut, token: token)
            }
        }
    }

    private func finishErase(connection: L2CAPConnection, session: NearbySession,
                             result: NearbySession.EraseResult?, error: Error?,
                             attempted: Bool, timedOut: Bool, token: Int) {
        if token != operationToken {
            connection.close()
            bluetooth.closeConnection(connection)
            session.wipeSecrets()
            return
        }
        cancelWatchdog()
        operationConnection = nil
        connection.close()
        bluetooth.closeConnection(connection)
        let snap = flags.snapshot()
        let timedOutNow = timedOut || snap.timedOut
        let finishedSession = heldSession
        heldConnection = nil
        heldSession = nil
        heldConfig = nil
        sessionHeld = false
        finishedSession?.wipeSecrets()
        if session !== finishedSession { session.wipeSecrets() }
        cancelPinPrompt()
        configReauditPending = false
        if result == nil && !attempted { shownConfig = nil }

        if let result {
            switch result.outcome {
            case .reportedSuccess:
                log("设备回报：EACS 标记成功。")
                setState(.done, "标记成功", .green,
                         "设备报告 EACS 标记成功；等待设备重启并完成擦除。不要重复尝试，最终以设备屏幕与系统版本为准。")
                recordAttemptFinished(AttemptRecord.phaseSuccess, "设备回报 NeRDStateEACSSuccess（EACS 标记成功）")
                showOutcomeDialog("抹除标记成功",
                                  "设备已回报 EACS 标记成功。\n\n接下来设备会自行擦除并重启，请勿重复发送。最终是否完成、系统版本是否保留，以设备重启后的实际状态为准。")
            case .reportedFailure:
                log("设备报告 EACS 失败：\(result.message)")
                setState(.failed, "设备报告失败", .red,
                         "设备报告 EACS 失败，未发送兜底命令。请停止并记录现象；不要连续重试。")
                recordAttemptFinished(AttemptRecord.phaseFailure, result.message)
                showOutcomeDialog("抹除未完成",
                                  "设备报告 EACS 失败。\n\n未发送任何兜底命令。请停止操作并记录设备现象；不要连续重试。如需再次尝试，请重新扫描并重新配对。")
            case .unknown:
                let unknownMessage = timedOutNow
                    ? "等待设备状态超时（120 秒）；命令可能已经送达设备，结果未知。请勿重试。"
                    : result.message
                log("抹除结果未知：\(unknownMessage)")
                setState(.unknown, "结果未知", .amber,
                         "命令可能已送达设备，但未收到明确状态。请等待设备反应，切勿重试；必要时断开并记录日志。")
                recordAttemptFinished(AttemptRecord.phaseUnknown, unknownMessage)
                showOutcomeDialog("结果未知，不要重试",
                                  unknownMessage + "\n\n请等待设备反应。不要重复发送；如需再次尝试，请重新扫描并重新配对。")
            case .notSent:
                let notSent = timedOutNow
                    ? "等待超时，未发送抹除命令。请重新扫描后再试。"
                    : result.message
                log("未发送抹除命令：\(notSent)")
                setState(.failed, "未发送", .amber, notSent + " 没有发送任何抹除命令。")
                recordAttemptFinished(AttemptRecord.phaseNotSent, notSent)
            }
            persistAttemptLog()
            return
        }

        let message = describeFailure(error)
        if attempted {
            log("抹除命令可能已发送，但流程中断：\(message)")
            setState(.unknown, "结果未知", .amber,
                     "命令可能已送达设备，但连接中断；请等待设备反应，切勿重试。")
            recordAttemptFinished(AttemptRecord.phaseUnknown, "命令发送后流程中断：\(message)")
            showOutcomeDialog("结果未知，不要重试",
                              "抹除流程在命令发送后中断：\(message)\n\n命令可能已经送达设备。请等待设备反应，不要重复发送。")
        } else if timedOutNow {
            log("抹除前检查超时，未发送抹除命令。")
            setState(.failed, "超时", .amber, "等待超时，未发送抹除命令。请重新扫描后再试。")
            recordAttemptFinished(AttemptRecord.phaseNotSent, "抹除前检查超时，未发送抹除命令")
        } else {
            log("抹除前检查失败，未发送抹除命令：\(message)")
            setState(.failed, "未发送", .red, "抹除前检查失败，未发送抹除命令：\(message)")
            recordAttemptFinished(AttemptRecord.phaseNotSent, "抹除前检查失败，未发送：\(message)")
        }
        persistAttemptLog()
    }

    private func showOutcomeDialog(_ title: String, _ message: String) {
        outcomeDialog = OutcomeDialog(title: title, message: message)
    }

    // ------------------------------------------------------------------ attempt history (F-1 / F-6)

    private func loadPreviousAttempt() {
        previousAttempt = attemptStore.loadAttempt()
        previousAttemptAcknowledged = previousAttempt == nil || previousAttempt?.isBlocking == false
        if previousAttempt != nil, let savedLog = attemptStore.loadLog(), !savedLog.isEmpty {
            logBuffer.restoreSnapshot(savedLog)
            logLines = logBuffer.lines
        }
    }

    private func ensureAttemptGate() -> Bool {
        if let previous = previousAttempt, previous.isBlocking, !previousAttemptAcknowledged {
            toast("上次抹除尝试尚未确认，请先确认设备状态")
            log("操作被拦截：上次抹除尝试（\(previous.phaseLabel())）尚未确认。")
            activeSheet = .attempt
            return false
        }
        return true
    }

    /// Persists the IN_PROGRESS record before any erase work. Returns false if
    /// the record could not be written; callers must abort without sending.
    @discardableResult
    func recordAttemptStart(address: String) -> Bool {
        let record = AttemptRecord.start(address: address, now: nowMillis())
        guard attemptStore.saveAttempt(record) else { return false }
        activeAttempt = record
        previousAttempt = nil
        previousAttemptAcknowledged = true
        attemptStore.clearLog()
        return true
    }

    private func recordAttemptFinished(_ phase: String, _ detail: String) {
        guard let active = activeAttempt else { return }
        guard let finished = try? active.finish(phase: phase, detail: detail, now: nowMillis()) else { return }
        activeAttempt = finished
        if !attemptStore.saveAttempt(finished) {
            log("警告：无法更新尝试记录（磁盘或权限问题）；磁盘上仍保留“进行中”记录，下次启动会继续锁定扫描。")
        }
    }

    private func persistAttemptLog() {
        if !attemptStore.saveLog(logBuffer.snapshot()) {
            log("警告：无法保存日志快照（磁盘或权限问题）。")
        }
    }

    private func nowMillis() -> Int64 {
        Int64(Date().timeIntervalSince1970 * 1000)
    }

    func acknowledgePreviousAttempt() {
        previousAttemptAcknowledged = true
        activeSheet = nil
        log("用户已确认上次抹除尝试的设备状态；新的扫描/配对已解锁（记录仍保留）。")
        toast("已解锁；请先确认设备状态再决定是否继续")
    }

    func requestClearAttemptRecord() {
        activeSheet = nil
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.35) { [weak self] in
            self?.showClearAttemptConfirm = true
        }
    }

    func clearAttemptRecord() {
        previousAttempt = nil
        previousAttemptAcknowledged = true
        activeAttempt = nil
        attemptStore.clear()
        log("已清除上次抹除尝试记录与日志快照。")
        toast("已清除本机记录")
    }

    // ------------------------------------------------------------------ mock build only

    func setMockPsm(_ raw: String) -> Bool {
        guard isMockBuild else { return false }
        guard let parsed = PsmParser.parseMock(raw) else {
            if PsmParser.parse(raw) == NearbySession.psm {
                log("MOCK：拒绝把目标 PSM 设为正式 PSM 0x0082（避免误连真实设备）。")
            }
            return false
        }
        targetPsm = parsed
        activeSheet = nil
        log(String(format: "MOCK：目标 PSM 设为 0x%04X（%d）。", parsed, parsed))
        return true
    }

    // ------------------------------------------------------------------ cancel / disconnect

    func cancelOrDisconnect() {
        if phase == .erasing {
            toast("抹除中不能安全取消，请等待最多 120 秒")
            return
        }
        if isBusy {
            flags.cancel()
            cancelPinPrompt()
            bluetooth.cancelPendingConnect()
            if let connection = operationConnection {
                connection.close()
                bluetooth.closeConnection(connection)
            }
            log("正在取消当前操作…")
            return
        }
        if sessionHeld {
            closeHeldSession(clearConfig: true)
            setState(.idle, "待机", .neutral, "已断开当前配对；没有发送任何抹除命令。")
            log("已断开当前配对。")
        }
    }

    private func closeHeldSession(clearConfig: Bool) {
        let connection = heldConnection
        let session = heldSession
        heldConnection = nil
        heldSession = nil
        heldConfig = nil
        sessionHeld = false
        if let connection {
            if connection === operationConnection { operationConnection = nil }
            connection.close()
            bluetooth.closeConnection(connection)
        }
        if let session, !isBusy { session.wipeSecrets() }
        configReauditPending = false
        if clearConfig { shownConfig = nil }
    }

    // ------------------------------------------------------------------ PIN prompt

    func requestPinBlocking() -> String? {
        let prompt = PinPrompt()
        DispatchQueue.main.async { [weak self] in
            guard let self else {
                prompt.complete(nil)
                return
            }
            let snap = self.flags.snapshot()
            if snap.cancelled || snap.timedOut || !self.isBusy {
                prompt.complete(nil)
                return
            }
            self.activePinPrompt = prompt
            self.activeSheet = .pin(prompt)
        }
        let value = prompt.await()
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            if self.activePinPrompt === prompt {
                self.activePinPrompt = nil
                if case .pin = self.activeSheet { self.activeSheet = nil }
            }
        }
        return value
    }

    func submitPin(_ code: String) {
        guard let prompt = activePinPrompt else {
            if case .pin = activeSheet { activeSheet = nil }
            return
        }
        activePinPrompt = nil
        activeSheet = nil
        prompt.complete(code)
    }

    func cancelPinDialog() {
        flags.cancel()
        cancelPinPrompt()
    }

    private func cancelPinPrompt() {
        guard let prompt = activePinPrompt else {
            if case .pin = activeSheet { activeSheet = nil }
            return
        }
        activePinPrompt = nil
        if case .pin = activeSheet { activeSheet = nil }
        prompt.complete(nil)
    }

    // ------------------------------------------------------------------ watchdog

    private func armWatchdog(timeoutMs: Int, seconds: Int) {
        cancelWatchdog()
        let token = operationToken
        let item = DispatchWorkItem { [weak self] in
            guard let self, token == self.operationToken, self.isBusy else { return }
            self.flags.timeout()
            self.log("操作等待超时（\(seconds) 秒），正在断开连接…")
            self.cancelPinPrompt()
            self.bluetooth.cancelPendingConnect()
            if let connection = self.operationConnection {
                connection.close()
                self.bluetooth.closeConnection(connection)
            }
        }
        watchdogWorkItem = item
        DispatchQueue.main.asyncAfter(deadline: .now() + .milliseconds(timeoutMs), execute: item)
    }

    private func cancelWatchdog() {
        watchdogWorkItem?.cancel()
        watchdogWorkItem = nil
    }

    // ------------------------------------------------------------------ UI helpers

    var isBusy: Bool {
        phase == .connecting || phase == .pairing || phase == .checking || phase == .erasing
    }

    var canPair: Bool {
        !isBusy && !sessionHeld && selectedPeripheral != nil && !lastCycleEacsAttempted
            && !rescanRequired && phase != .done && phase != .unknown
    }

    var canErase: Bool {
        !isBusy && sessionHeld && phase == .paired && heldConfig?.audited == true
    }

    var scanButtonTitle: String {
        phase == .scanning ? "停止扫描" : "扫描"
    }

    var disconnectButtonTitle: String {
        if phase == .erasing { return "抹除中，请等待…" }
        if isBusy { return "取消当前操作" }
        return "断开当前配对"
    }

    var disconnectButtonEnabled: Bool {
        if phase == .erasing { return false }
        if isBusy { return true }
        return sessionHeld
    }

    var targetSummaryText: String {
        guard selectedPeripheral != nil, let address = selectedAddress else { return "未选择目标设备" }
        var summary = "目标候选：\(address)"
        if selectedRssi != 0 { summary += " · \(selectedRssi) dBm" }
        if sessionHeld { summary += " · 已配对" }
        return summary
    }

    var deviceCountText: String {
        devices.isEmpty ? "尚未发现候选" : "发现 \(devices.count) 个候选 · 选中后尽快点“配对并检查”"
    }

    var attemptBannerLocked: Bool {
        guard let previous = previousAttempt else { return false }
        return previous.isBlocking && !previousAttemptAcknowledged
    }

    private func setState(_ newPhase: Phase, _ label: String, _ tone: StatusTone, _ summary: String) {
        if !Thread.isMainThread {
            DispatchQueue.main.async { [weak self] in
                self?.setState(newPhase, label, tone, summary)
            }
            return
        }
        phase = newPhase
        statusLabel = label
        statusTone = tone
        userSummary = summary
    }

    func log(_ message: String) {
        if !Thread.isMainThread {
            DispatchQueue.main.async { [weak self] in self?.log(message) }
            return
        }
        let line = "\(logTimeFormatter.string(from: Date()))  \(message)"
        logBuffer.append(line)
        logLines = logBuffer.lines
    }

    func copyLog() {
        let text = logBuffer.text
        if text.isEmpty {
            toast("还没有日志")
            return
        }
        let pasteboard = NSPasteboard.general
        pasteboard.clearContents()
        pasteboard.setString(text, forType: .string)
        toast("日志已复制；含设备地址，分享前请脱敏")
    }

    func toast(_ message: String) {
        if !Thread.isMainThread {
            DispatchQueue.main.async { [weak self] in self?.toast(message) }
            return
        }
        toastMessage = message
        toastWorkItem?.cancel()
        let item = DispatchWorkItem { [weak self] in self?.toastMessage = nil }
        toastWorkItem = item
        DispatchQueue.main.asyncAfter(deadline: .now() + 2.4, execute: item)
    }

    private func describeFailure(_ error: Error?) -> String {
        guard let error else { return "未知错误" }
        let message = errorMessage(error)
        if error is ProtocolError { return message }
        if error is CryptoError { return "加密或会话初始化失败：\(message)" }
        if error is TransportError { return "连接或传输失败：\(message)" }
        return "操作失败：\(message)"
    }

    /// Headless check of the app-level state machine (no Bluetooth hardware).
    /// Run with: NearbyErase.app/Contents/MacOS/NearbyErase --self-check
    static func runSelfCheck() -> Int32 {
        var passed = 0
        var failed = 0
        func check(_ condition: Bool, _ what: String) {
            if condition {
                passed += 1
                print("  ok   \(what)")
            } else {
                failed += 1
                print("  FAIL \(what)")
            }
        }

        print("App state machine self-check")
        let store = MemoryAttemptStore()
        let model = AppModel(attemptStore: store, enableBluetooth: false)
        check(model.phase == .idle, "fresh model starts idle")
        check(model.previousAttempt == nil && model.previousAttemptAcknowledged, "fresh model has no previous attempt")
        check(model.logLines.count >= 3, "startup log lines present")
        check(!model.canPair && !model.canErase, "pair/erase disabled before selection")
        check(model.targetPsm == (AppModel.mockBuild ? 0x81 : 0x82), "target PSM default matches build variant")

        let lockStore = MemoryAttemptStore()
        let started = AttemptRecord.start(address: "UUID-LOCK", now: 1_797_000_000_000)
        lockStore.saveAttempt(started)
        lockStore.saveLog("saved line 1\nsaved line 2")
        let locked = AppModel(attemptStore: lockStore, enableBluetooth: false)
        check(locked.previousAttempt == started, "blocking attempt record loads on launch")
        check(locked.attemptBannerLocked, "blocking record locks the banner")
        check(locked.logLines.contains { $0.contains("上次会话保存的抹除流程日志（2 行）") }, "log snapshot restored with separator")
        locked.toggleScan()
        check(locked.phase == .idle, "scan is blocked while attempt is unacknowledged")
        check(locked.activeSheet?.id == "attempt", "blocked scan opens attempt dialog")
        locked.acknowledgePreviousAttempt()
        check(!locked.attemptBannerLocked && locked.activeSheet == nil, "acknowledging unlocks the banner")
        locked.toggleScan()
        check(locked.phase == .idle && locked.logLines.contains { $0.contains("正在等待蓝牙状态") }, "scan after unlock reaches bluetooth check")

        let notSentStore = MemoryAttemptStore()
        let notSent = try! started.finish(phase: AttemptRecord.phaseNotSent, detail: "配置复核失败", now: 1_797_000_001_000)
        notSentStore.saveAttempt(notSent)
        let unlocked = AppModel(attemptStore: notSentStore, enableBluetooth: false)
        check(unlocked.previousAttempt == notSent && !unlocked.attemptBannerLocked, "NOT_SENT record does not lock")
        unlocked.clearAttemptRecord()
        check(unlocked.previousAttempt == nil && notSentStore.loadAttempt() == nil, "clearAttemptRecord removes stored record")

        // F-1 fail-closed: a failed IN_PROGRESS write must abort before EACS.
        let failingStore = FailingAttemptStore()
        let failingModel = AppModel(attemptStore: failingStore, enableBluetooth: false)
        check(!failingModel.recordAttemptStart(address: "UUID-FAIL"), "recordAttemptStart fails closed when persistence fails")
        check(failingModel.activeAttempt == nil && failingModel.previousAttempt == nil, "failed persistence leaves no active attempt")
        let okStore = MemoryAttemptStore()
        let okModel = AppModel(attemptStore: okStore, enableBluetooth: false)
        check(okModel.recordAttemptStart(address: "UUID-OK"), "recordAttemptStart succeeds when persistence works")
        check(okModel.activeAttempt?.phase == AttemptRecord.phaseInProgress
                && okStore.loadAttempt()?.phase == AttemptRecord.phaseInProgress,
              "successful persistence writes IN_PROGRESS before erase")

        let flakyStore = FailingAttemptStore(failAttemptSaves: false, failLogSaves: false)
        let flakyModel = AppModel(attemptStore: flakyStore, enableBluetooth: false)
        check(flakyModel.recordAttemptStart(address: "UUID-FLAKY"), "flaky store starts with working saves")
        flakyStore.failAttemptSaves = true
        flakyStore.failLogSaves = true
        flakyModel.recordAttemptFinished(AttemptRecord.phaseUnknown, "断线")
        check(flakyModel.logLines.contains { $0.contains("无法更新尝试记录") }, "failed terminal save logs a warning")
        flakyModel.persistAttemptLog()
        check(flakyModel.logLines.contains { $0.contains("无法保存日志快照") }, "failed log snapshot logs a warning")

        if AppModel.mockBuild {
            check(unlocked.setMockPsm("0x0081") && unlocked.targetPsm == 0x81, "mock build accepts editable PSM")
            check(!unlocked.setMockPsm("0") && unlocked.targetPsm == 0x81, "mock build rejects invalid PSM")
            check(!unlocked.setMockPsm("0x0082") && unlocked.targetPsm == 0x81, "mock build rejects production PSM 0x82")
        } else {
            check(!unlocked.setMockPsm("129") && unlocked.targetPsm == 0x82, "normal build keeps PSM fixed at 0x82")
        }

        print("app self-check: \(passed) passed, \(failed) failed")
        return failed == 0 ? 0 : 1
    }
}

final class SessionListenerProxy: NearbySession.Listener {
    private weak var model: AppModel?

    init(model: AppModel) {
        self.model = model
    }

    func log(_ message: String) {
        DispatchQueue.main.async { [weak self] in self?.model?.log(message) }
    }

    func requestPin() -> String? {
        model?.requestPinBlocking()
    }

    func onConfig(_ result: NearbySession.ConfigResult) {
        DispatchQueue.main.async { [weak self] in
            guard let self, let model = self.model else { return }
            model.shownConfig = result
            model.configReauditPending = false
        }
    }
}
