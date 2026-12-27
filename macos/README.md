# 附近恢复抹除（Nearby Erase）· macOS 原生版

这是 [Nearby Erase](../README.md) 的 macOS 移植版：用一台 Mac 当“附近设备”，对停在“附近恢复 / 两台设备靠近”界面的**自有** iPhone / iPad 复现 Nearby Recovery EACS 研究路径——扫描广播、BLE L2CAP 直连、Pair-Setup、读取并校验 BasicConfig，最后在你明确确认后发送**唯一一次** `NeRDCommandEACS`。

> ## ⛔ 不能用来绕过密码锁，也不能用来绕过激活锁
>
> 本工具**不是解锁工具**：它不解屏幕锁、不破解/清除/绕过密码，不绕过 Apple ID 或激活锁，也不会帮你进入“附近恢复”界面。它只适用于**已经进入“附近恢复 / 两台设备靠近”界面、你能看到目标屏幕上六位验证码的自有设备**。抹除完成后，设备仍可能停在“锁定至所有者”，需要原绑定账户/所有者凭证才能激活。不要拿别人的设备试。
>
> **会清空目标设备的全部数据，无法恢复。** 只在你拥有或有权管理的设备上使用。**不保证保留系统版本。** 失败、超时或断线后**不要连续重试**。
>
> **反对滥用：** 本项目不提供、不支持也不背书任何密码锁/激活锁/物主锁绕过、付费解锁或“无信号激活”服务；把本工具与第三方绕过工具串联的教程或收费服务与作者无关，并明确反对。详见 [docs/ANTI-MISUSE.md](../docs/ANTI-MISUSE.md)。

当前版本 `0.1.1-experimental`（与 Android 0.1.1 协议/门禁对齐）；Mock 变体 `0.1.1-experimental-mock`。本目录是独立实现，没有复制上游仓库的代码或二进制；协议细节与 Android 版共用同一套离线测试向量。

## 验证状态（先看这里）

| 事项 | 状态 | 依据 |
| --- | --- | --- |
| 协议层（TLV8 / OPACK / SRP-6a / HKDF-SHA512 / ChaCha20-Poly1305 / 帧层 / BasicConfig 门禁 / NearbySession / AttemptRecord） | **本工程离线：161 / 161 通过**（核心协议 124 项与 Java 版逐项一致 + macOS 专项 37 项；含 RFC 8439 §2.8.2 AEAD 已知答案向量） | `./run-tests.sh` |
| App 状态机（启动、F-1 尝试记录锁定/解锁与写盘失败 fail-closed、F-6 日志快照恢复、清除记录、Mock PSM 隔离） | **本工程离线：正常版 22 / 22、Mock 版 24 / 24 通过**（源码共 25 个断言，按构建变体执行） | `NearbyErase.app/Contents/MacOS/NearbyErase --self-check` |
| F-1 写盘失败 fail-closed | **本工程离线：故障注入通过**（`FailingAttemptStore`：IN_PROGRESS 写盘失败时中止抹除、不发送 EACS；终态/日志写盘失败会告警） | `./run-tests.sh` + `--self-check` |
| 构建与启动 | **已验证**：macOS 27.3 arm64（Apple Silicon）+ Xcode 27.0 构建成功；ad-hoc 签名；应用可启动并创建窗口，首次启动会请求蓝牙权限 | 本机实测 |
| CoreBluetooth 扫描过滤（`0x004C` + `0x0F/0x25`） | **仅离线过滤逻辑测试**；真实广播未验证 | `AdvertisementFilter` 测试 + 代码核对 |
| CoreBluetooth L2CAP CoC（PSM `0x82`）连接与流读写 | **未验证**：本 macOS 客户端没有在真实 iPhone / iPad 上跑过 | 待确认 |
| 真实设备 Pair-Setup / BasicConfig / EACS | **未验证**：本 macOS 客户端没有真机记录；Android 版有 2 例真机成功，但那不是本 macOS 传输层的验证 | 待确认 |
| Mock 双机（Mac 客户端 ↔ Android `mock-target`） | **未验证**：未做真机联调 | 待确认 |
| Intel Mac / 旧 macOS（macOS 13 以下） | **未验证**；当前部署目标 macOS 13.0，Big Sur（11.x）不能直接运行，见下文“Big Sur 说明” | 待确认 |

> 证据口径沿用 [docs/PROTOCOL.md](../docs/PROTOCOL.md)：**本工程离线**只代表代码 + 离线自测，不代表真实蓝牙/设备可用；“能配对/读配置”不等于“能抹除”。

## 与 Android 版的对应关系

| 能力 | Android 版（0.1.1） | macOS 版 |
| --- | --- | --- |
| 语言 / UI | Java + Android View | Swift + SwiftUI（AppKit 窗口/菜单/剪贴板） |
| 广播发现 | `BluetoothLeScanner` 过滤 Apple `0x004C` 下 AD 类型 `0x0F`、action `0x25` | `CBCentralManager` 扫描，`CBAdvertisementDataManufacturerDataKey` 用同一套过滤逻辑（兼容带/不带 `4C 00` 公司 ID） |
| 连接 | `BluetoothDevice.createInsecureL2capChannel(0x82)` | `CBCentralManager.connect` → `CBPeripheral.openL2CAPChannel(0x82)` → `CBL2CAPChannel` 的 `inputStream` / `outputStream` |
| 设备标识 | BLE MAC 地址（会轮换） | CoreBluetooth `peripheral.identifier` UUID（macOS 不向应用暴露 MAC 地址；日志和尝试记录里保存的是 UUID） |
| 权限 | Android 12+ 附近设备；Android 10/11 精确定位 | 仅蓝牙权限（`NSBluetoothAlwaysUsageDescription`，首次启动系统弹窗）；不需要定位 |
| 协议 | TLV8 / OPACK / SRP-6a（3072-bit, g=5, SHA-512）/ HKDF-SHA512 / ChaCha20-Poly1305 / 帧层 / BasicConfig 五字段门禁 / 单次 EACS | 完整移植到 Swift（CryptoKit + 自带的 Montgomery 大数模幂，无第三方依赖、不联网） |
| 两阶段 UI | “配对并检查”只读配置；“抹除…”需勾选 + 输入 `ERASE` | 相同；发送前重新读取并复核 BasicConfig |
| 单次限制 | 每个扫描周期最多一次抹除流程；失败/超时/取消/配置不匹配后必须重新扫描 | 相同（`lastCycleEacsAttempted`、`rescanRequired`、`operationToken`） |
| 超时 / 取消 | 配对总超时 180 秒；抹除最多等 120 秒；抹除中不能取消 | 相同（主线程 watchdog + 关闭 L2CAP 流解除阻塞；取消/超时同时调用 `cancelPendingConnect()` 取消尚未完成的 CoreBluetooth 连接） |
| 跨进程尝试记录（F-1） | SharedPreferences `nearby_erase_attempt_history`；`commit()` 失败时中止抹除（未发送 EACS） | `~/Library/Application Support/NearbyErase/last_attempt`（Mock 版为 `NearbyEraseMock`）；**写盘失败时 fail-closed**：中止抹除、不发送 EACS，提示检查磁盘空间/权限 |
| 日志快照（F-6） | SharedPreferences 最近 120 行 / ≤12000 字符 | `~/Library/Application Support/NearbyErase/last_attempt_log`；重开自动恢复并加分隔行 |
| 抹除中退出 | 返回键被拦截 | `Cmd+Q` / 关闭窗口被拦截并提示等待设备状态 |
| Mock 变体 | `NearbyErase-0.1.1-experimental-mock.apk`（可改 PSM，默认 `0x0081`；禁止 `0x0082`） | `NearbyErase Mock.app`（`-DMOCK_BUILD` 编译，默认 PSM `0x0081`，点顶部 MOCK 横幅修改；**禁止正式 PSM `0x0082`**） |

## 系统要求与 Big Sur 说明

- **当前构建要求**：macOS 13.0 或更高（`LSMinimumSystemVersion = 13.0`），Apple Silicon 或 Intel 均可构建；本机验证环境为 macOS 27.3 arm64 + Xcode 27.0（Swift 6.4）。
- **Big Sur（macOS 11）不能直接运行当前构建**：
  1. 部署目标是 macOS 13.0，界面使用了 macOS 12/13 才有的 SwiftUI API（`.windowResizability`、`.interactiveDismissDisabled`、`.textSelection`、新式 `.alert(_:isPresented:)`、`@FocusState` 等）；
  2. 本机 Xcode 27 的 macOS SDK 最低部署目标为 macOS 12.0，无法编出 macOS 11 可执行文件。
- **原理上不是“缺 SetupKit”的硬障碍**：本移植版不依赖 Apple 私有 SetupKit，走 CoreBluetooth + L2CAP CoC（`openL2CAPChannel` 自 macOS 10.13 起提供），CryptoKit 自 macOS 10.15 起提供。若要用 Big Sur，需要：用 Xcode 15 或更早（支持 macOS 11 部署目标的 SDK）构建；把部署目标降到 macOS 11；把 macOS 12/13 的 SwiftUI API 替换为 AppKit/旧 API 实现；重新跑离线测试。**即使编出来，Big Sur（尤其 Intel + BCM20702）上的扫描、L2CAP CoC、配对/EACS 都没有实机验证，不保证能连上设备。**
- 关于 2014 款 MacBook Air 的兼容性结论见 [docs/MACBOOK-2014.md](../docs/MACBOOK-2014.md)；其中“Big Sur 跑不了原版 macOS 客户端”指的是依赖私有 SetupKit 的上游客户端，不是本移植版。

## 构建

需要 Xcode（或带可用 `swift package` 的 Command Line Tools）。脚本会自动寻找可用工具链：如果当前 `swift package` 不可用，会依次尝试 `/Applications/Xcode*.app` 和 `/Volumes/*/APPS/Xcode*.app`；也可以手动指定 `DEVELOPER_DIR`。

```bash
cd macos
./build-app.sh
```

产物（ad-hoc 签名，仅本机自用）：

```text
macos/build/NearbyErase.app          # 正式协议，PSM 固定 0x0082
macos/build/NearbyErase Mock.app     # Mock 测试版，默认 PSM 0x0081，可改
```

可选：`CONFIG=debug ./build-app.sh` 构建 debug 版本；`DEVELOPER_DIR="/path/to/Xcode.app/Contents/Developer" ./build-app.sh` 指定 Xcode。

> 说明：本工程没有 Apple 开发者签名证书，使用 ad-hoc 签名（`codesign --sign -`）。每次重新构建后签名会变化，macOS 可能会重新询问蓝牙权限；如果之前拒绝过，请到 **系统设置 → 隐私与安全性 → 蓝牙** 中允许“附近恢复抹除”。不要公开分发 ad-hoc 签名产物。

## 运行与使用

```bash
open "macos/build/NearbyErase.app"
```

首次启动会弹出蓝牙权限请求，请选择“允许”。之后流程与 Android 版一致：

### 0. 准备目标

1. 确认目标设备归你所有或你有权管理，并接受**全部数据会被清除、无法恢复**；能备份的先备份，目标接上电源。
2. 让目标进入“附近恢复 / 两台设备靠近”画面（入口只在特定机型/系统上有记录，以屏幕出现“两台设备靠近”动画为准）。
3. 不要同时启动 iPhone / iPad 自带的恢复向导；辅助设备只留这一台 Mac。
4. 周围最好只留这一台目标设备，目标离 Mac 近一点。

### 1. 扫描

1. 点“扫描”。App 开始扫描 Apple `0x0F / 0x25` 广播。
2. 目标停在靠近界面时，通常几秒内会出现“Nearby Recovery 候选”。候选只显示 CoreBluetooth UUID 和 RSSI；**macOS 不暴露 BLE MAC 地址，UUID 也可能随广播轮换/重新出现**，选中后尽快进入下一步，不要用之前扫描到的旧候选。
3. 多个候选时先隔离目标。候选名称/地址不能证明归属，最终以目标屏幕上的六位码为准。

### 2. 配对并检查

1. 选中候选，点“**配对并检查**”。App 会停止扫描、连接该外设并打开 L2CAP CoC（PSM `0x82`），然后发 Pair-Setup 的 M1。
2. 目标屏幕此时会显示**六位验证码**。在弹窗里输入这六位数字；验证码只用于本次配对，不保存、不写日志。
3. 配对成功后会读取 BasicConfig 并显示全部字段和校验结果。**这一步只读配置，不会抹除。** 成功后保持会话，下一步可直接复用，不需要第二次验证码。
4. 失败或超时（配对总超时 180 秒）后，“配对并检查”会被禁用，**必须重新扫描后再试**；改选列表里的另一个候选也不解除。多次输错或失败会触发设备限流，先冷却，别连续刷。

### 3. 查看配置

配置校验必须同时满足：

| 字段 | 要求 |
| --- | --- |
| `NeRDIntent` | `NeRDIntentRecoveryMenu` |
| `NeRDVersionKey` | `2`（必须是整数） |
| `NeRDSupportsMessaging` | `true` |
| `NeRDSupportsOOBMessaging` | `true` |
| `NeRDSupportsEACS` | `false` |

`NeRDSupportsErase`、`NeRDEraseEnabled` 等其它字段只展示，不参与放行。校验不通过会自动断开，不会发送任何抹除命令。

### 4. 确认抹除

1. 只有“会话保持 + 配置校验通过”时，“抹除…”按钮才可点。
2. 点“抹除…”后会弹出确认框：确认设备归属、接受无法保留系统版本、并提示风险。
3. 必须**勾选确认项**，并在输入框里输入大写 `ERASE`，再点“发送抹除命令”。
4. 点下之后，App 会**重新读取并复核 BasicConfig**；只有复核通过，才会发送唯一一次 `NeRDCommandEACS`。发送后只等待设备回报，不重试、不发送兜底命令。
5. 抹除过程中“断开”按钮与 `Cmd+Q` / 关闭窗口都会被拦截，最多等 120 秒；这期间不要重复点击，也不要同时开其它恢复工具。

### 5. 等待结果

| 界面结果 | 含义 | 你该做什么 |
| --- | --- | --- |
| **标记成功**（`NeRDStateEACSSuccess`） | 设备只确认“EACS 标记/触发成功”，不等于擦除已经完成；App 收到状态后会结束会话并关闭连接 | 等待设备重启并完成擦除；**不要重复发送**。最终是否完成、系统版本是否保留，以设备屏幕和重启后的系统为准 |
| **设备报告失败**（`NeRDStateEACSFailed` 或错误响应） | 设备明确拒绝/报告失败；没有发送任何兜底命令 | 停止操作，记录现象，不要连续重试；冷却后重新扫描、重新配对 |
| **结果未知**（写失败 / 断线 / 超时 / 超过等待帧数 / 未预期状态） | 命令可能已经送达，也可能没有；无法确认 | **不要重试**。等待设备反应；先点“复制日志”再离开（最近 120 行日志快照会自动保存并在重开时恢复）；如设备无反应，走官方恢复/售后路径 |
| **未发送**（配置复核失败 / 发送前超时等） | 没有发出抹除命令 | 本轮同样按“已进入抹除流程”处理；**重新扫描**后再试，别原地重试 |

几条铁律（与 Android 版相同）：

- **一个扫描周期最多一次抹除流程。** 点下“发送抹除命令”后，不管最后是成功、失败、未知还是未发送，都必须重新扫描才能再配对/再抹除。
- **跨进程保护（F-1）。** 点下“发送抹除命令”时，本次尝试会立即写入 `~/Library/Application Support/NearbyErase/last_attempt`（时间、UUID、阶段、摘要 + 日志快照）。重开 App 后，若上次记录为“进行中 / 设备回报成功 / 设备回报失败 / 结果未知”，顶部警示横幅会**锁定“扫描 / 配对 / 抹除”**；必须点横幅、阅读详情并点“已确认设备状态，解锁”才能开始新扫描。只有“未发送”不锁定。解锁只表示你确认看过设备状态，**不代表可以重试**；UNKNOWN/FAILED 后不要靠解锁反复尝试。非锁定状态下可在横幅弹窗里“清除记录”（同时删除日志快照）。
- **重新扫描会开启新一轮并重置“本轮已尝试”限制；App 不强制冷却。** 成功之后不要立刻重扫重试；失败、未知或超时后先冷却，等目标退出/重新进入靠近界面、Mac 蓝牙或目标设备重启稳定后，再决定要不要重新开始。
- **不要把“EACSSuccess”当“擦除成功”。** 它只表示标记阶段成功；设备随后会重启并擦除，最终以屏幕和系统版本为准。

## Mock 测试（无 Apple 设备）

`NearbyErase Mock.app` 用于连接另一台 Android 手机上的 `mock-target`（见 [mock-target/README.md](../mock-target/README.md)）：

```bash
open "macos/build/NearbyErase Mock.app"
```

1. 在 Android 手机上打开 Mock Target → Start → 记下屏幕上的 PSM（例如 `0x0081 / 129`）→ 选场景（默认“正常：EACS 标记成功”）。场景在客户端连接建立时快照，切换后需断开重连才生效。
2. 在 Mac 上打开 Mock 客户端 → 点顶部 MOCK 横幅填写同一 PSM → 扫描 → 选候选 → 配对并检查 → 验证码输入 `123456`。正常应显示配置通过并保持会话。**Mock 版禁止把 PSM 设为正式 PSM `0x0082`（130）**：输入框会拒绝，`startPairCheck()` / `startErase()` 也有二次拦截，避免误连真实设备并发送 EACS。
3. 点“抹除…”→ 勾选 + 输入 `ERASE` → 发送。依次把手机 A 的场景切到 `Success / Failed / Unexpected / Drop / Error`（需断开重连后生效），观察客户端的结果分类：`标记成功 / 设备报告失败 / 结果未知 / 未发送`。每次“已进入抹除流程”后都要重新扫描；重开客户端会出现上次尝试横幅并锁定扫描（F-1）。
4. 把手机 A 切到“版本 3 / EACS=true / 缺 OOB”配置场景（同样断开重连后生效），客户端门禁应拒绝并断开，不发送 EACS。

限制：Mock 只验证客户端逻辑与 BLE 栈的广播/L2CAP 通路，**不验证**真实 Apple 设备的协议细节、SRP 数值、限流或 EACS 行为。**Mac ↔ Android mock-target 的 BLE 广播/L2CAP 联调尚未做真机验证。**

## 离线测试与自检

```bash
cd macos
./run-tests.sh
```

预期最后一行：`161 passed, 0 failed`（核心协议 124 项与 Java 版 `tools/ProtocolSelfTest.java` 逐项一致，另加 macOS 专项 37 项：广播过滤、PSM 解析与 Mock 0x0082 拒绝、日志缓冲/F-6 快照、尝试记录存储与 0700/0600 权限、FailingAttemptStore 故障注入）。

App 状态机自检（不访问蓝牙硬件）：

```bash
"macos/build/NearbyErase.app/Contents/MacOS/NearbyErase" --self-check
# 预期：app self-check: 22 passed, 0 failed
"macos/build/NearbyErase Mock.app/Contents/MacOS/NearbyErase" --self-check
# 预期：app self-check: 24 passed, 0 failed
```

覆盖范围：TLV8、OPACK（含 UID 缓存、重复键、边界）、SRP-6a 向量、HKDF-SHA512、ChaCha20-Poly1305（含 RFC 8439 §2.8.2 已知答案向量）、randomBytes 长度、帧层、BasicConfig 五字段门禁、F-8 边界、AttemptRecord 编码/阻断策略/脱敏、9 个会话场景（成功、NOOP/PS_CONFIG 噪声、配置不匹配、错误 PIN、坏服务端证明、EACS 失败、未知状态、无回报、错误响应、配置错误）、广播过滤、PSM 解析与 Mock 0x0082 拒绝、日志缓冲、尝试存储（含 0700/0600 权限与 FailingAttemptStore）；App 自检覆盖启动状态、F-1 锁定/解锁、F-1 写盘失败 fail-closed、终态/日志写盘失败告警、F-6 日志恢复、清除记录、Mock PSM 隔离。

**未覆盖**：CoreBluetooth 真实扫描/连接/L2CAP 流读写、SwiftUI 交互点击、真实设备配对/读配置/EACS、180 秒/120 秒超时与取消的 UI 路径（仅代码核对）、Mock 双机联调。

## 文件结构

```text
macos/
  Package.swift                     SwiftPM 包定义（NearbyEraseCore / NearbyErase / ProtocolSelfTest）
  build-app.sh                      构建并打包 NearbyErase.app 与 NearbyErase Mock.app（ad-hoc 签名）
  run-tests.sh                      构建并运行离线自测
  toolchain.sh                      自动选择可用的 Swift/Xcode 工具链
  Resources/
    Info.plist                      正式版 Info.plist（bundle id com.papermo.nearbyerase.mac）
    Info-mock.plist                 Mock 版 Info.plist（bundle id ...mac.mock）
  Sources/
    NearbyEraseCore/                纯协议与状态（无 UI、无 CoreBluetooth，可离线测试）
      Errors.swift                  ProtocolError / TransportError / CryptoError 等
      Hex.swift
      Tlv8.swift
      Opack.swift                   OPACK 编解码（UID 缓存、重复键首值、深度/节点/长度限制）
      BigUInt.swift                 无符号大整数 + Montgomery 模幂（无第三方依赖）
      Crypto.swift                  SHA-512 / HKDF-SHA512 / ChaCha20-Poly1305 / little-endian nonce
      Srp.swift                     SRP-6a 客户端（3072-bit、g=5、SHA-512、Pair-Setup）
      FrameCodec.swift              1 字节类型 + 3 字节大端长度
      BasicConfig.swift             五字段门禁与全字段展示
      NearbySession.swift           M1–M4、HKDF、加密帧、BasicConfig 复核、单次 EACS 与结果分类
      AttemptRecord.swift           最近一次抹除尝试摘要（编码/解码、阻断策略、脱敏）
      AttemptStore.swift            Application Support 文件存储（未启用 App Sandbox；目录 0700 / 文件 0600）/ 内存与故障注入测试实现
      LogBuffer.swift               内存日志（350 行）与 F-6 快照（120 行 / 12000 字符）
      AdvertisementFilter.swift     Apple 0x004C / 0x0F / 0x25 广播过滤
      PsmParser.swift               Mock PSM 解析（十进制/十六进制，1–65535；parseMock 拒绝 0x0082）
    NearbyErase/                    SwiftUI 应用
      NearbyEraseApp.swift          @main、AppDelegate（激活、抹除中拦截退出）
      AppModel.swift                状态机（扫描/配对/抹除/超时/取消/尝试记录/日志/自检）
      BluetoothManager.swift        CBCentralManager 扫描、连接、openL2CAPChannel、断开、取消 pending connect
      L2CAPStream.swift             CBL2CAPChannel 流的 ByteReader/ByteWriter 轮询实现（NSStream 访问串行在私有队列）
      ContentView.swift             主界面与 PIN / 抹除确认 / 尝试记录 / Mock PSM 弹窗
      Theme.swift                   配色与按钮样式
    ProtocolSelfTest/               离线自测（124 项核心 + 37 项 macOS 专项）
      main.swift
      MockPeer.swift                模拟设备对端（SRP 服务端、BasicConfig、EACS 状态）
      TestSupport.swift             断言、内存管道、记录监听器、会话加密
```

## 故障排查

| 现象 | 可能原因 | 处理 |
| --- | --- | --- |
| 首次启动没有弹蓝牙权限 / 日志提示“蓝牙权限未授予” | 之前拒绝过，或重新构建后 ad-hoc 签名变化导致权限失效 | 打开 **系统设置 → 隐私与安全性 → 蓝牙**，允许“附近恢复抹除”；必要时退出 App 重开 |
| 日志提示“正在等待蓝牙状态” | App 刚启动，CoreBluetooth 状态还没就绪 | 等一两秒再点“扫描” |
| 日志提示“蓝牙未打开” | 系统蓝牙关闭 | 打开系统蓝牙后重试 |
| 一直扫描不到候选 | 目标不在“两台设备靠近”界面；目标退出了靠近界面；距离太远；蓝牙未授权 | 确认目标屏幕是“两台设备靠近”动画；贴近目标；检查蓝牙权限后重启 App |
| 连接超时 / 刚连就断 / 打开 L2CAP 通道失败 | 广播地址/UUID 已轮换；目标退出靠近界面；距离太远；macOS/蓝牙芯片对 LE L2CAP CoC 支持问题 | 重新扫描后立刻选择并配对；贴近目标；关开蓝牙、重启 Mac 和目标再试。**本 macOS 传输层尚未真机验证**，失败时请记录日志（脱敏后反馈） |
| 六位码不出现 | 配对还没走到 M2；目标屏幕没有停在当前配对；连接已断；设备处于限流 | 确认连接没有断；重新扫描重来；若刚失败过，先冷却；不要连续输错 |
| 输入六位码后失败 | 码输错；屏幕上的码已过期/刷新；目标退出了配对；设备限流；协议不兼容 | 核对目标屏幕当前数字；等冷却、重新进入靠近界面后重新扫描；记录错误提示和日志 |
| 配置校验未通过 | 目标不是 `NeRDIntentRecoveryMenu`；不是已审阅的版本/配置；进错恢复界面 | 不要绕过。确认目标屏幕是“附近恢复/两台设备靠近”路径；记录显示的字段，重新进入后重试 |
| “抹除…”按钮灰色 | 还没配对成功；会话已断；配置未通过；上一轮已进入过抹除流程 | 回到第 2 步；若上一轮已进入过抹除流程，或刚配对失败/超时/取消/配置不匹配，需重新扫描后再配对 |
| 配对失败后“配对并检查”是灰的 | F-5/N-3：必须重新扫描；改选另一个候选也不解除 | 重新扫描；不要复用旧候选 |
| 状态一直“抹除中” | 设备没有回状态；连接还在等；或设备端已进入重启/擦除 | 最多等 120 秒；不要点取消/重发；超时后界面会显示“结果未知，不要重试” |
| 显示“结果未知，不要重试” | 写失败、断线、等待超时、未收到状态或未知状态 | **不要重试**。等待设备反应；先复制日志再离开；若长时间无反应，走 Apple 官方恢复/售后路径 |
| 重开 App 后顶部出现“上次抹除尝试尚未确认”横幅，且扫描/配对被拦截 | F-1 跨进程保护：上次尝试（进行中/成功/失败/未知）可能已送达设备 | **先确认设备实际状态**（是否重启、擦除、退出靠近界面或仍停原界面）。确认后点横幅 →“已确认设备状态，解锁”；UNKNOWN/FAILED 时不要借解锁反复重试 |
| 想删除上次抹除记录 / 日志快照 | 记录存在 `~/Library/Application Support/NearbyErase/` | 点顶部“上次抹除尝试”横幅 →（非锁定状态）“清除记录”；或手动删除该目录下的 `last_attempt` 与 `last_attempt_log` |
| 抹除中按 `Cmd+Q` 或关闭窗口被拦截 | 安全设计：抹除中不能安全退出 | 等待设备回报或最多 120 秒超时后再退出 |
| 点“发送抹除命令”后提示“无法写入尝试记录，未发送抹除命令” | F-1 fail-closed：尝试记录写盘失败（磁盘满/权限问题） | 检查磁盘空间与 `~/Library/Application Support/NearbyErase/` 权限后重新扫描再试；此时没有发送任何抹除命令 |
| 连接阶段点“取消当前操作”或 180 秒超时后卡在“连接中” | 已修复：取消/超时会调用 `cancelPendingConnect()` 取消尚未完成的 CoreBluetooth 连接 | 若仍出现，记录日志并重启 App；本 macOS 传输层尚未真机验证 |
| 构建报 `Library not loaded: .../BuildServerProtocol.framework` | Command Line Tools 的 `swift-package` 损坏/不完整 | 使用 `./build-app.sh`（会自动寻找 Xcode），或手动设置 `DEVELOPER_DIR` 指向 Xcode |
| 构建报部署目标/API 不可用 | 系统或 Xcode 版本低于要求 | 当前需要 macOS 13+ 部署目标与支持它的 Xcode；Big Sur 见上文说明 |
| 抹除后停在“锁定至所有者” | 激活锁的正常表现，不是抹除失败 | 用原绑定账户/所有者凭证激活；本工具不处理激活锁 |

## 隐私

- **不保存六位验证码**：只留在内存里用于本次 SRP 计算，不写日志、不写磁盘。
- **最近一次抹除尝试摘要与日志快照**：只有在你点下“发送抹除命令”、进入抹除流程之后，才会写入 `~/Library/Application Support/NearbyErase/last_attempt` 与 `last_attempt_log`（Mock 版为 `NearbyEraseMock` 目录）：开始/结束时间、目标 UUID、阶段（进行中/成功/失败/未知/未发送）、一行结果摘要（≤160 字符）、最近最多 120 行运行日志快照（≤12000 字符）。不含验证码、会话密钥、SRP 证明或协议负载。重开 App 会显示横幅并恢复日志；非锁定状态下可在横幅弹窗“清除记录”。
  - **注意**：本 App 未启用 App Sandbox，该目录是普通用户目录下的应用数据目录（不是系统强制隔离的私有容器）；目录权限设为 `0700`、文件权限设为 `0600`，但同一 macOS 用户下的其它进程仍可能读取。**如果 IN_PROGRESS 记录写盘失败，App 会中止抹除流程、不发送 EACS**（fail-closed），并提示检查磁盘空间/权限。
- **普通运行日志只在内存**：最多 350 行，退出 App 就没了；需要复盘时先点“复制日志”。
- **不联网**：没有网络权限、没有分析/统计/广告 SDK，也没有网络调用；协议实现不加载 SetupKit 或任何 Apple 私有框架。
- **日志会含设备 UUID**：分享日志或截图前请手动删除 UUID、设备型号、时间等可能指向具体设备的信息。

## 安全与合规提醒

- 本项目是研究工具，会清空设备数据；仅用于你拥有或有权管理的设备，**不能绕过密码锁或激活锁**，也不保证保留系统版本。使用者自行承担风险与合规责任。
- 不要公开分发 ad-hoc 签名的构建产物作为正式版本；正式分发请使用自己的 Apple 开发者签名与公证流程。
- Apple、iPhone、iPad、macOS、SetupKit 等是 Apple Inc. 的商标或产品名；本工程与 Apple 无关，不是官方工具，也未获 Apple 认可。
- 本目录代码与文档采用 MIT License（见 [LICENSE](../LICENSE)）。

---

最后更新：2026-12-26（macOS 原生版首次适配；离线自测 161/161、App 自检 22/22（Mock 24/24）通过；已修复 F-1 写盘失败 fail-closed、Mock 0x0082 隔离、连接阶段取消/超时、L2CAPStream 跨线程竞态、SecRandomCopyBytes 返回码与存储权限/文案；CoreBluetooth 传输与真实设备路径尚未实机验证）。
