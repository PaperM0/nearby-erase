import SwiftUI
import NearbyEraseCore

struct ContentView: View {
    @EnvironmentObject var model: AppModel

    var body: some View {
        ZStack(alignment: .bottom) {
            Theme.bg.ignoresSafeArea()
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    if let previous = model.previousAttempt {
                        AttemptBanner(record: previous, locked: model.attemptBannerLocked) {
                            model.activeSheet = .attempt
                        }
                    }
                    if model.isMockBuild {
                        MockBanner(psm: model.targetPsm) {
                            model.activeSheet = .mockPsm
                        }
                    }
                    HeaderCard()
                    ControlsCard()
                    DeviceListCard()
                    if let config = model.shownConfig {
                        ConfigCard(config: config, reauditPending: model.configReauditPending)
                    }
                    LogCard()
                }
                .padding(18)
            }
            .alert("清除上次抹除尝试记录？", isPresented: $model.showClearAttemptConfirm) {
                Button("清除", role: .destructive) { model.clearAttemptRecord() }
                Button("取消", role: .cancel) {}
            } message: {
                Text("将删除本机保存的上次尝试摘要（时间、地址、结果）和日志快照。设备上的实际状态不会因此改变。")
            }
        }
        .frame(minWidth: 620, minHeight: 780)
        .background(Theme.bg)
        .preferredColorScheme(.dark)
        .sheet(item: $model.activeSheet) { sheet in
            switch sheet {
            case .pin(let prompt):
                PinDialogView(prompt: prompt).environmentObject(model)
            case .eraseConfirm:
                EraseConfirmView().environmentObject(model)
            case .attempt:
                AttemptDialogView().environmentObject(model)
            case .mockPsm:
                MockPsmDialogView().environmentObject(model)
            }
        }
        .alert(item: $model.outcomeDialog) { dialog in
            Alert(title: Text(dialog.title), message: Text(dialog.message),
                  dismissButton: .default(Text("知道了")))
        }
        .overlay(alignment: .bottom) {
            if let toast = model.toastMessage {
                Text(toast)
                    .font(.system(size: 12, weight: .medium))
                    .foregroundStyle(Theme.textMain)
                    .padding(.horizontal, 14)
                    .padding(.vertical, 9)
                    .background(Capsule().fill(Theme.surface))
                    .overlay(Capsule().stroke(Theme.border, lineWidth: 1))
                    .padding(.bottom, 18)
            }
        }
    }
}

struct AttemptBanner: View {
    let record: AttemptRecord
    let locked: Bool
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            HStack(alignment: .top, spacing: 10) {
                Text(locked ? "⚠" : "ℹ")
                    .font(.system(size: 15, weight: .bold))
                    .foregroundStyle(locked ? Theme.amber : Theme.textMuted)
                VStack(alignment: .leading, spacing: 3) {
                    Text((locked ? "上次抹除尝试尚未确认：" : "上次抹除尝试：") + record.summaryLine())
                        .font(.system(size: 12, weight: .semibold))
                        .foregroundStyle(locked ? Theme.amber : Theme.textMuted)
                        .multilineTextAlignment(.leading)
                    Text(locked ? "点此查看并确认设备状态后才能开始新的扫描" : "点此查看详情")
                        .font(.system(size: 11))
                        .foregroundStyle(locked ? Theme.amber.opacity(0.85) : Theme.textFaint)
                }
                Spacer()
            }
            .padding(12)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(RoundedRectangle(cornerRadius: 12).fill(locked ? Theme.amberDark : Theme.card))
            .overlay(RoundedRectangle(cornerRadius: 12).stroke(locked ? Theme.amber.opacity(0.5) : Theme.border, lineWidth: 1))
        }
        .buttonStyle(.plain)
    }
}

struct MockBanner: View {
    let psm: Int
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            HStack {
                Text(String(format: "MOCK 测试版 · 目标 PSM 0x%04X (%d) · 点此修改", psm, psm))
                    .font(.system(size: 12, weight: .semibold))
                    .foregroundStyle(Theme.accent)
                Spacer()
            }
            .padding(12)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(RoundedRectangle(cornerRadius: 12).fill(Theme.accentDark))
            .overlay(RoundedRectangle(cornerRadius: 12).stroke(Theme.accent.opacity(0.5), lineWidth: 1))
        }
        .buttonStyle(.plain)
    }
}

struct HeaderCard: View {
    @EnvironmentObject var model: AppModel

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(alignment: .center) {
                VStack(alignment: .leading, spacing: 2) {
                    Text("附近恢复抹除")
                        .font(.system(size: 22, weight: .bold))
                        .foregroundStyle(Theme.textMain)
                    Text("Nearby Erase · macOS 原生版 \(model.versionName)")
                        .font(.system(size: 11))
                        .foregroundStyle(Theme.textFaint)
                }
                Spacer()
                Text(model.statusLabel)
                    .font(.system(size: 12, weight: .semibold))
                    .foregroundStyle(model.statusTone.foreground)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 5)
                    .background(Capsule().fill(model.statusTone.background))
            }
            Text(model.targetSummaryText)
                .font(.system(size: 12, design: .monospaced))
                .foregroundStyle(Theme.textMuted)
                .textSelection(.enabled)
            Text(model.userSummary)
                .font(.system(size: 13))
                .foregroundStyle(Theme.textMain)
                .fixedSize(horizontal: false, vertical: true)
        }
        .padding(16)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(RoundedRectangle(cornerRadius: 14).fill(Theme.card))
        .overlay(RoundedRectangle(cornerRadius: 14).stroke(Theme.border, lineWidth: 1))
    }
}

struct ControlsCard: View {
    @EnvironmentObject var model: AppModel

    var body: some View {
        HStack(spacing: 8) {
            ActionButton(title: model.scanButtonTitle, tone: .primary, enabled: !model.isBusy) {
                model.toggleScan()
            }
            ActionButton(title: "配对并检查", tone: .primary, enabled: model.canPair) {
                model.startPairCheck()
            }
            ActionButton(title: "抹除…", tone: .danger, enabled: model.canErase) {
                model.confirmErase()
            }
            ActionButton(title: model.disconnectButtonTitle, tone: .secondary, enabled: model.disconnectButtonEnabled) {
                model.cancelOrDisconnect()
            }
        }
    }
}

struct ActionButton: View {
    let title: String
    let tone: ButtonTone
    let enabled: Bool
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Text(title)
                .font(.system(size: 12.5, weight: .semibold))
                .lineLimit(1)
                .minimumScaleFactor(0.8)
                .frame(maxWidth: .infinity)
                .padding(.vertical, 10)
                .padding(.horizontal, 6)
        }
        .buttonStyle(.plain)
        .foregroundStyle(enabled ? tone.foreground : Theme.textFaint)
        .background(RoundedRectangle(cornerRadius: 10).fill(enabled ? tone.background : Theme.surface))
        .overlay(RoundedRectangle(cornerRadius: 10).stroke(enabled ? tone.border : Theme.border, lineWidth: 1))
        .disabled(!enabled)
        .opacity(enabled ? 1 : 0.65)
    }
}

struct DeviceListCard: View {
    @EnvironmentObject var model: AppModel

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Text("候选设备")
                    .font(.system(size: 13, weight: .semibold))
                    .foregroundStyle(Theme.textMain)
                Spacer()
                Text(model.deviceCountText)
                    .font(.system(size: 11))
                    .foregroundStyle(Theme.textMuted)
            }
            if model.devices.isEmpty {
                Text("尚未发现候选")
                    .font(.system(size: 12))
                    .foregroundStyle(Theme.textFaint)
                    .padding(.vertical, 8)
            } else {
                VStack(spacing: 7) {
                    ForEach(model.devices) { entry in
                        DeviceRow(entry: entry, selected: entry.key == model.selectedKey, disabled: model.isBusy) {
                            model.selectDevice(entry)
                        }
                    }
                }
            }
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(RoundedRectangle(cornerRadius: 14).fill(Theme.card))
        .overlay(RoundedRectangle(cornerRadius: 14).stroke(Theme.border, lineWidth: 1))
    }
}

struct DeviceRow: View {
    let entry: DeviceEntry
    let selected: Bool
    let disabled: Bool
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            HStack(spacing: 10) {
                VStack(alignment: .leading, spacing: 3) {
                    Text("Nearby Recovery 候选")
                        .font(.system(size: 13, weight: .medium))
                        .foregroundStyle(Theme.textMain)
                    Text(entry.address)
                        .font(.system(size: 11, design: .monospaced))
                        .foregroundStyle(Theme.textMuted)
                        .lineLimit(1)
                        .truncationMode(.middle)
                    Text("RSSI \(entry.rssi) dBm · 广播地址会轮换")
                        .font(.system(size: 10))
                        .foregroundStyle(Theme.textFaint)
                }
                Spacer()
                Text(selected ? "✓ 已选中" : "选择")
                    .font(.system(size: 11, weight: .semibold))
                    .foregroundStyle(selected ? Theme.accent : Theme.textFaint)
                    .padding(.horizontal, selected ? 9 : 8)
                    .padding(.vertical, 5)
                    .background(Capsule().fill(selected ? Theme.accentDark : Color.clear))
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 10)
            .background(RoundedRectangle(cornerRadius: 10).fill(Theme.surface))
            .overlay(RoundedRectangle(cornerRadius: 10).stroke(selected ? Theme.accent.opacity(0.6) : Theme.border, lineWidth: 1))
        }
        .buttonStyle(.plain)
        .disabled(disabled)
        .opacity(disabled ? 0.65 : 1)
    }
}

struct ConfigCard: View {
    let config: NearbySession.ConfigResult
    let reauditPending: Bool

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Text("BasicConfig")
                    .font(.system(size: 13, weight: .semibold))
                    .foregroundStyle(Theme.textMain)
                Spacer()
                Text(badgeText)
                    .font(.system(size: 11, weight: .semibold))
                    .foregroundStyle(badgeColor)
                    .padding(.horizontal, 10)
                    .padding(.vertical, 4)
                    .background(Capsule().fill(badgeBackground))
            }
            Text(configText)
                .font(.system(size: 11, design: .monospaced))
                .foregroundStyle(Theme.textMuted)
                .textSelection(.enabled)
                .frame(maxWidth: .infinity, alignment: .leading)
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(RoundedRectangle(cornerRadius: 14).fill(Theme.card))
        .overlay(RoundedRectangle(cornerRadius: 14).stroke(Theme.border, lineWidth: 1))
    }

    private var badgeText: String {
        if reauditPending { return "… 正在复核配置" }
        return config.audited ? "✓ 配置校验通过" : "✕ 配置校验未通过"
    }

    private var badgeColor: Color {
        if reauditPending { return Theme.amber }
        return config.audited ? Theme.green : Theme.red
    }

    private var badgeBackground: Color {
        if reauditPending { return Theme.amberDark }
        return config.audited ? Theme.greenDark : Theme.redDark
    }

    private var configText: String {
        var text = BasicConfig.format(config.raw)
        if !config.audited {
            text += "\n\n未通过原因："
            for reason in config.auditReasons { text += "\n• \(reason)" }
        }
        return text
    }
}

struct LogCard: View {
    @EnvironmentObject var model: AppModel

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Text("运行日志")
                    .font(.system(size: 13, weight: .semibold))
                    .foregroundStyle(Theme.textMain)
                Spacer()
                Button("复制日志") { model.copyLog() }
                    .buttonStyle(.plain)
                    .font(.system(size: 11, weight: .semibold))
                    .foregroundStyle(Theme.accent)
                    .padding(.horizontal, 10)
                    .padding(.vertical, 5)
                    .background(Capsule().fill(Theme.accentDark))
            }
            ScrollViewReader { proxy in
                ScrollView {
                    Text(model.logLines.joined(separator: "\n"))
                        .font(.system(size: 10.5, design: .monospaced))
                        .foregroundStyle(Theme.textMuted)
                        .textSelection(.enabled)
                        .frame(maxWidth: .infinity, alignment: .leading)
                    Color.clear.frame(height: 1).id("log-bottom")
                }
                .frame(height: 220)
                .padding(10)
                .background(RoundedRectangle(cornerRadius: 10).fill(Theme.surface))
                .onChange(of: model.logLines.count) { _ in
                    proxy.scrollTo("log-bottom", anchor: .bottom)
                }
            }
        }
        .padding(14)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(RoundedRectangle(cornerRadius: 14).fill(Theme.card))
        .overlay(RoundedRectangle(cornerRadius: 14).stroke(Theme.border, lineWidth: 1))
    }
}

struct PinDialogView: View {
    @EnvironmentObject var model: AppModel
    let prompt: PinPrompt
    @State private var code = ""
    @State private var error: String?
    @FocusState private var focused: Bool

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text("输入六位验证码")
                .font(.system(size: 17, weight: .bold))
                .foregroundStyle(Theme.textMain)
            Text("请输入目标设备屏幕上显示的六位验证码。\n验证码只用于本次配对，不会保存或写入日志。")
                .font(.system(size: 12))
                .foregroundStyle(Theme.textMuted)
                .fixedSize(horizontal: false, vertical: true)
            TextField("6 位数字", text: $code)
                .textFieldStyle(.plain)
                .font(.system(size: 24, weight: .semibold, design: .monospaced))
                .multilineTextAlignment(.center)
                .foregroundStyle(Theme.textMain)
                .padding(10)
                .background(RoundedRectangle(cornerRadius: 8).fill(Theme.surface))
                .overlay(RoundedRectangle(cornerRadius: 8).stroke(Theme.border, lineWidth: 1))
                .focused($focused)
                .onAppear { focused = true }
                .onChange(of: code) { newValue in
                    let filtered = String(newValue.filter { $0.isNumber }.prefix(6))
                    if filtered != newValue { code = filtered }
                }
                .onSubmit { submit() }
            if let error {
                Text(error).font(.system(size: 11)).foregroundStyle(Theme.red)
            }
            HStack {
                Spacer()
                Button("取消") { model.cancelPinDialog() }
                    .keyboardShortcut(.cancelAction)
                Button("提交") { submit() }
                    .keyboardShortcut(.defaultAction)
            }
        }
        .padding(22)
        .frame(width: 380)
        .background(Theme.card)
        .interactiveDismissDisabled(true)
    }

    private func submit() {
        if code.range(of: "^[0-9]{6}$", options: .regularExpression) == nil {
            error = "需要 6 位数字"
            return
        }
        model.submitPin(code)
    }
}

struct EraseConfirmView: View {
    @EnvironmentObject var model: AppModel
    @State private var acknowledge = false
    @State private var input = ""
    @State private var error: String?

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("确认抹除这台设备？")
                .font(.system(size: 17, weight: .bold))
                .foregroundStyle(Theme.textMain)
            Text("此操作会清空目标设备的全部数据，且无法恢复。\n\n请确认：\n• 设备归你所有，或你有权管理它；\n• 你接受设备可能无法保留当前系统版本；\n• 不能用于绕过密码锁或激活锁；不支持、不参与任何收费解锁或物主锁绕过服务；\n• 本 macOS 客户端尚未实机验证，真正发送抹除命令没有公开的 macOS 独立实现实机成功记录。")
                .font(.system(size: 12.5))
                .foregroundStyle(Theme.warningText)
                .fixedSize(horizontal: false, vertical: true)
            Text("目标候选：\(model.selectedAddress ?? "(未知地址)")")
                .font(.system(size: 12, design: .monospaced))
                .foregroundStyle(Theme.textMain)
                .textSelection(.enabled)
            Text("配置校验：通过（RecoveryMenu / v2 / Messaging / OOB / EACS=false）")
                .font(.system(size: 11))
                .foregroundStyle(Theme.green)
            Toggle(isOn: $acknowledge) {
                Text("我确认设备归我所有或我有权管理，且已知数据会被清除、无法恢复")
                    .font(.system(size: 12))
                    .foregroundStyle(Theme.textMain)
            }
            .toggleStyle(.checkbox)
            TextField("输入 ERASE 以确认", text: $input)
                .textFieldStyle(.plain)
                .font(.system(size: 15, weight: .semibold, design: .monospaced))
                .foregroundStyle(Theme.textMain)
                .padding(10)
                .background(RoundedRectangle(cornerRadius: 8).fill(Theme.surface))
                .overlay(RoundedRectangle(cornerRadius: 8).stroke(Theme.border, lineWidth: 1))
            if let error {
                Text(error).font(.system(size: 11)).foregroundStyle(Theme.red)
            }
            HStack {
                Spacer()
                Button("取消") { model.activeSheet = nil }
                    .keyboardShortcut(.cancelAction)
                Button("发送抹除命令") { send() }
                    .keyboardShortcut(.defaultAction)
                    .tint(Theme.red)
            }
        }
        .padding(22)
        .frame(width: 480)
        .background(Theme.card)
        .interactiveDismissDisabled(true)
    }

    private func send() {
        if !acknowledge {
            error = "请先勾选确认项"
            return
        }
        if input.trimmingCharacters(in: .whitespacesAndNewlines) != "ERASE" {
            error = "请输入大写 ERASE"
            return
        }
        model.activeSheet = nil
        model.startErase()
    }
}

struct AttemptDialogView: View {
    @EnvironmentObject var model: AppModel

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("上次抹除尝试记录")
                .font(.system(size: 17, weight: .bold))
                .foregroundStyle(Theme.textMain)
            if let record = model.previousAttempt {
                let locked = record.isBlocking && !model.previousAttemptAcknowledged
                Text(record.guidance())
                    .font(.system(size: 12.5))
                    .foregroundStyle(Theme.warningText)
                    .fixedSize(horizontal: false, vertical: true)
                VStack(alignment: .leading, spacing: 4) {
                    Text("时间：\(AttemptRecord.formatTime(record.startedAt, timeZone: .current))"
                         + (record.finishedAt > 0 ? "（结束 \(AttemptRecord.formatTime(record.finishedAt, timeZone: .current))）" : ""))
                    Text("目标：\(record.address)")
                    Text("阶段：\(record.phaseLabel())")
                    if !record.detail.isEmpty { Text("详情：\(record.detail)") }
                }
                .font(.system(size: 12, design: .monospaced))
                .foregroundStyle(Theme.textMuted)
                .textSelection(.enabled)
                Text("该记录只保存在本机用户目录的 NearbyErase 数据目录中（未启用 App Sandbox），不含验证码或密钥。")
                    .font(.system(size: 11))
                    .foregroundStyle(Theme.textFaint)
                HStack {
                    if !locked {
                        Button("清除记录") { model.requestClearAttemptRecord() }
                    }
                    Spacer()
                    if locked {
                        Button("暂不解锁") { model.activeSheet = nil }
                        Button("已确认设备状态，解锁") { model.acknowledgePreviousAttempt() }
                            .keyboardShortcut(.defaultAction)
                    } else {
                        Button("关闭") { model.activeSheet = nil }
                        Button("知道了") { model.activeSheet = nil }
                            .keyboardShortcut(.defaultAction)
                    }
                }
            } else {
                Text("没有记录").font(.system(size: 12)).foregroundStyle(Theme.textMuted)
                HStack {
                    Spacer()
                    Button("关闭") { model.activeSheet = nil }
                }
            }
        }
        .padding(22)
        .frame(width: 480)
        .background(Theme.card)
        .interactiveDismissDisabled(true)
    }
}

struct MockPsmDialogView: View {
    @EnvironmentObject var model: AppModel
    @State private var input = ""
    @State private var error: String?

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("Mock 测试：目标 PSM")
                .font(.system(size: 17, weight: .bold))
                .foregroundStyle(Theme.textMain)
            Text("填另一台安卓上 Nearby Mock Target 显示的动态 PSM。\n支持十进制（如 129）或十六进制（如 0x0081）。\n正式版/调试版固定使用 Apple 的 0x0082；Mock 版禁止使用 0x0082，避免误连真实设备。")
                .font(.system(size: 12))
                .foregroundStyle(Theme.textMuted)
                .fixedSize(horizontal: false, vertical: true)
            TextField("PSM", text: $input)
                .textFieldStyle(.plain)
                .font(.system(size: 18, weight: .semibold, design: .monospaced))
                .foregroundStyle(Theme.textMain)
                .padding(10)
                .background(RoundedRectangle(cornerRadius: 8).fill(Theme.surface))
                .overlay(RoundedRectangle(cornerRadius: 8).stroke(Theme.border, lineWidth: 1))
            if let error {
                Text(error).font(.system(size: 11)).foregroundStyle(Theme.red)
            }
            HStack {
                Spacer()
                Button("取消") { model.activeSheet = nil }
                Button("确定") {
                    if PsmParser.parse(input) == NearbySession.psm {
                        error = "Mock 版不能使用正式 PSM 0x0082（避免误连真实设备）"
                    } else if !model.setMockPsm(input) {
                        error = "输入 1–65535 的十进制，或 0x 开头的十六进制"
                    }
                }
                .keyboardShortcut(.defaultAction)
            }
        }
        .padding(22)
        .frame(width: 420)
        .background(Theme.card)
        .onAppear { input = String(model.targetPsm) }
        .interactiveDismissDisabled(true)
    }
}
