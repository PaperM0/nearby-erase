import Foundation
import CoreBluetooth
import NearbyEraseCore

/// One open L2CAP CoC connection to a selected peripheral.
final class L2CAPConnection {
    let peripheral: CBPeripheral
    let channel: CBL2CAPChannel
    let stream: L2CAPStream

    init(peripheral: CBPeripheral, channel: CBL2CAPChannel) {
        self.peripheral = peripheral
        self.channel = channel
        self.stream = L2CAPStream(channel: channel)
    }

    func close() {
        stream.close()
    }
}

struct DiscoveredDevice {
    let key: String
    let address: String
    let rssi: Int
    let peripheral: CBPeripheral
}

/// CoreBluetooth central manager for the macOS client.
///
/// Scans for Apple's 0x004C manufacturer data carrying AD type 0x0F with
/// action/subtype 0x25, connects to the selected peripheral, and opens an LE
/// L2CAP connection-oriented channel on the requested PSM (0x82 in normal
/// builds; editable only in the mock build).
final class BluetoothManager: NSObject {
    enum State: Equatable {
        case unknown
        case poweredOn
        case poweredOff
        case unauthorized
        case unsupported
        case resetting
    }

    var onStateChange: ((State) -> Void)?
    var onDiscover: ((DiscoveredDevice) -> Void)?
    var onScanFailed: ((String) -> Void)?
    var onDisconnected: (() -> Void)?

    private let queue = DispatchQueue(label: "com.papermo.nearbyerase.bluetooth")
    private var central: CBCentralManager!
    private var state: State = .unknown
    private var scanning = false
    private var pendingScan = false
    private var generation = 0
    private var pendingConnect: PendingConnect?
    private var activeConnection: L2CAPConnection?

    private final class PendingConnect {
        let generation: Int
        let peripheral: CBPeripheral
        let psm: UInt16
        let completion: (Result<L2CAPConnection, Error>) -> Void

        init(generation: Int, peripheral: CBPeripheral, psm: UInt16,
             completion: @escaping (Result<L2CAPConnection, Error>) -> Void) {
            self.generation = generation
            self.peripheral = peripheral
            self.psm = psm
            self.completion = completion
        }
    }

    override init() {
        super.init()
        central = CBCentralManager(delegate: self, queue: queue,
                                   options: [CBCentralManagerOptionShowPowerAlertKey: false])
    }

    func startScan() {
        queue.async {
            self.pendingScan = true
            switch self.state {
            case .poweredOn:
                self.beginScan()
            case .unknown:
                break
            default:
                self.pendingScan = false
                self.reportScanFailure(self.state)
            }
        }
    }

    func stopScan() {
        queue.async {
            self.pendingScan = false
            if self.scanning {
                self.central.stopScan()
                self.scanning = false
            }
        }
    }

    func connect(peripheral: CBPeripheral, psm: Int,
                 completion: @escaping (Result<L2CAPConnection, Error>) -> Void) {
        queue.async {
            self.generation += 1
            let generation = self.generation
            if let previous = self.pendingConnect {
                self.pendingConnect = nil
                self.dispatch(previous.completion, .failure(TransportError("已取消")))
                self.central.cancelPeripheralConnection(previous.peripheral)
            }
            if let active = self.activeConnection {
                active.close()
                self.activeConnection = nil
                self.central.cancelPeripheralConnection(active.peripheral)
            }
            guard self.state == .poweredOn else {
                self.dispatch(completion, .failure(TransportError(Self.stateMessage(self.state))))
                return
            }
            self.pendingConnect = PendingConnect(generation: generation, peripheral: peripheral,
                                                 psm: UInt16(truncatingIfNeeded: psm), completion: completion)
            peripheral.delegate = self
            self.central.connect(peripheral, options: nil)
        }
    }

    func cancelPendingConnect() {
        queue.async {
            self.generation += 1
            if let pending = self.pendingConnect {
                self.pendingConnect = nil
                self.central.cancelPeripheralConnection(pending.peripheral)
                self.dispatch(pending.completion, .failure(TransportError("已取消")))
            }
        }
    }

    func closeConnection(_ connection: L2CAPConnection) {
        connection.close()
        queue.async {
            if self.activeConnection === connection {
                self.activeConnection = nil
                self.central.cancelPeripheralConnection(connection.peripheral)
            }
        }
    }

    private func dispatch(_ completion: @escaping (Result<L2CAPConnection, Error>) -> Void,
                          _ result: Result<L2CAPConnection, Error>) {
        DispatchQueue.main.async { completion(result) }
    }

    private static func stateMessage(_ state: State) -> String {
        switch state {
        case .poweredOff: return "蓝牙未打开，请先打开系统蓝牙。"
        case .unauthorized: return "蓝牙权限未授予，请在系统设置 → 隐私与安全性 → 蓝牙中允许本应用使用蓝牙。"
        case .unsupported: return "此设备没有可用的蓝牙适配器。"
        case .resetting: return "蓝牙正在重置，请稍后重试。"
        default: return "蓝牙当前不可用。"
        }
    }

    private func reportScanFailure(_ state: State) {
        let message = Self.stateMessage(state)
        DispatchQueue.main.async { self.onScanFailed?(message) }
    }

    private func beginScan() {
        guard state == .poweredOn else { return }
        if scanning { central.stopScan() }
        scanning = true
        central.scanForPeripherals(withServices: nil,
                                   options: [CBCentralManagerScanOptionAllowDuplicatesKey: true])
    }

    private func failPending(_ message: String) {
        guard let pending = pendingConnect else { return }
        pendingConnect = nil
        dispatch(pending.completion, .failure(TransportError(message)))
    }

    private func mapState(_ value: CBManagerState) -> State {
        switch value {
        case .poweredOn: return .poweredOn
        case .poweredOff: return .poweredOff
        case .unauthorized: return .unauthorized
        case .unsupported: return .unsupported
        case .resetting: return .resetting
        default: return .unknown
        }
    }
}

extension BluetoothManager: CBCentralManagerDelegate {
    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        let mapped = mapState(central.state)
        state = mapped
        DispatchQueue.main.async { self.onStateChange?(mapped) }
        if mapped == .poweredOn {
            if pendingScan { beginScan() }
        } else if mapped != .unknown {
            if pendingScan {
                pendingScan = false
                reportScanFailure(mapped)
            }
            if pendingConnect != nil {
                failPending(Self.stateMessage(mapped))
            }
        }
    }

    func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral,
                        advertisementData: [String: Any], rssi RSSI: NSNumber) {
        guard scanning else { return }
        let manufacturer = advertisementData[CBAdvertisementDataManufacturerDataKey] as? Data
        guard AdvertisementFilter.isNearbyRecoveryAdvertisement(manufacturer) else { return }
        let identifier = peripheral.identifier.uuidString
        let device = DiscoveredDevice(key: identifier, address: identifier,
                                      rssi: RSSI.intValue, peripheral: peripheral)
        DispatchQueue.main.async { self.onDiscover?(device) }
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        guard let pending = pendingConnect, pending.generation == generation,
              pending.peripheral.identifier == peripheral.identifier else {
            central.cancelPeripheralConnection(peripheral)
            return
        }
        peripheral.delegate = self
        peripheral.openL2CAPChannel(CBL2CAPPSM(pending.psm))
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        guard let pending = pendingConnect, pending.peripheral.identifier == peripheral.identifier else { return }
        pendingConnect = nil
        let message = error?.localizedDescription ?? "未知错误"
        dispatch(pending.completion, .failure(TransportError("连接失败：\(message)")))
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        if let pending = pendingConnect, pending.peripheral.identifier == peripheral.identifier {
            pendingConnect = nil
            let message = error?.localizedDescription ?? "连接已断开"
            dispatch(pending.completion, .failure(TransportError("连接已断开：\(message)")))
        }
        if let active = activeConnection, active.peripheral.identifier == peripheral.identifier {
            active.close()
            activeConnection = nil
            DispatchQueue.main.async { self.onDisconnected?() }
        }
    }
}

extension BluetoothManager: CBPeripheralDelegate {
    func peripheral(_ peripheral: CBPeripheral, didOpen channel: CBL2CAPChannel?, error: Error?) {
        guard let pending = pendingConnect, pending.generation == generation,
              pending.peripheral.identifier == peripheral.identifier else {
            if let channel {
                channel.inputStream.close()
                channel.outputStream.close()
            }
            return
        }
        pendingConnect = nil
        if let error {
            dispatch(pending.completion, .failure(TransportError("打开 L2CAP 通道失败：\(error.localizedDescription)")))
            central.cancelPeripheralConnection(peripheral)
            return
        }
        guard let channel else {
            dispatch(pending.completion, .failure(TransportError("打开 L2CAP 通道失败：未返回通道")))
            central.cancelPeripheralConnection(peripheral)
            return
        }
        let connection = L2CAPConnection(peripheral: peripheral, channel: channel)
        activeConnection = connection
        dispatch(pending.completion, .success(connection))
    }
}
