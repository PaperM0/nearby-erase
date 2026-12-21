# 附近恢复抹除（Nearby Erase）· Android 实验版

用一台 Android 10+ 手机当“附近设备”，对停在“附近恢复 / 两台设备靠近”界面的**自有** iPhone / iPad 复现 Nearby Recovery EACS 研究路径：扫描广播、BLE L2CAP 直连、Pair-Setup、读取并校验 BasicConfig，最后在你明确确认后发送**唯一一次** `NeRDCommandEACS`。

当前版本 `0.1.0-experimental`，包名 `com.papermo.nearbyerase`。GitHub 仓库：<https://github.com/PaperM0/nearby-erase>；预发布 Release：<https://github.com/PaperM0/nearby-erase/releases/tag/v0.1.0-experimental>。

**欢迎 fork、开 issue、提 PR！** 尤其是真实设备测试报告（脱敏的）、协议证据、安全审查和兼容性反馈；详见 [CONTRIBUTING.md](CONTRIBUTING.md)。本工程自己的代码与文档采用 **MIT License**（见 [LICENSE](LICENSE)）。

> 本文里“上游”指本项目参考的三个公开仓库：`dreampiggy/nearby-recovery-eacs`、`rhcp011235/erase-tool`、`MchinaMd57764/version-safe-erase`；“本工程”指这个 Android 项目。上游实机结果和本工程验证是两回事，下面分开写。

| 速览 | 状态 |
| --- | --- |
| 最低系统 | Android 10（API 29），需要真机 BLE |
| 协议实现 | 独立 Java 实现，不调用 SetupKit、不联网 |
| 本工程真机验证 | **没有**。没有连接过真实 iPhone / iPad，也没有真机扫描、配对或抹除记录 |
| 离线自测 | **87 / 87 通过**（协议向量、模拟对端全流程、错误/无回报/门禁、二次发送拒绝；超时逻辑仅代码核对） |
| 真正发送 EACS | 已按协议实现并离线测试；**没有实机验证**，上游独立 Android 实现也没有公开的实机发送记录 |

## 重要警告

- **会清空目标设备的全部数据，无法恢复。** 只在你拥有或有权管理的设备上使用。
- **只适用于已进入“附近恢复 / 两台设备靠近”界面的设备。** 普通 DFU / 恢复模式（线缆 + 电脑图标）不是这个界面；本工具也不是 Apple 官方恢复工具的替代品。
- **不绕过激活锁。** 抹除后设备仍可能停在“锁定至所有者”界面，需要原绑定账户或所有者凭证才能激活。
- **不保证保留系统版本。** 上游有个别案例保留了原版本，但那是特定设备 + 系统 + 路径的观察结果，不是承诺，更不是本工程能保证的事。
- **本工程没有实机验证。** 上游的 C/macOS 参考路径验证到“配对 + 加密会话 + 读取 BasicConfig”；真正发送 `NeRDCommandEACS` 在独立 Android 实现上仍是未知数。别把“能配对、能读配置”当成“能抹除”。
- **不要连续重试。** 失败、超时或断线后，设备可能已经收到命令，也可能进入冷却。重复尝试只会让情况更糟。
- **不要拿别人的设备试。** 需要目标屏幕上的六位码，但这只能证明你能看到屏幕，不代表你有权处置这台设备。

## 它做什么

- **发现**：扫描 Apple 厂商数据 `0x004C` 下、AD 类型 `0x0F`、action 子类型 `0x25` 的 Nearby Recovery 广播；只显示候选的 BLE 地址和 RSSI。广播只用于发现，不能证明设备归属或唯一身份。
- **连接**：使用 Android API 29+ 的 BLE L2CAP CoC（PSM `0x82`，`BluetoothDevice.createInsecureL2capChannel`）直连目标，在通道上收发原始字节流。**不使用 SetupKit 私有框架**，不走 GATT，不碰 USB。
- **配对**：Pair-Setup M1–M4：SRP-6a（3072-bit 群、`g=5`、SHA-512、username `Pair-Setup`）、目标屏幕上的六位码、临时配对。**没有 pair-verify**；Pair-Setup 完成后直接派生 `main` 加密流密钥，和上游审阅过的流程一致。
- **加密会话**：HKDF-SHA512（空 salt）派生 `ClientEncrypt-main` / `ServerEncrypt-main`；ChaCha20-Poly1305，16 字节 tag、12 字节小端递增 nonce、AAD 为 4 字节帧头。
- **帧与消息**：帧头 1 字节类型 + 3 字节大端长度；用到帧类型 `2`（Pair-Setup 开始）、`3`（Pair-Setup 继续）、`5`（加密 OPACK）、`8`（PS_CONFIG，配对阶段忽略）。OPACK 消息字典键：`1`=类型（1 事件 / 2 请求 / 3 响应）、`2`=body、`3`=id、`4`=xid。
- **配置读取与门禁**：发 `_bsCf` 读取 BasicConfig。只有 `NeRDIntent=NeRDIntentRecoveryMenu`、`NeRDVersionKey=2`、`NeRDSupportsMessaging=true`、`NeRDSupportsOOBMessaging=true`、`NeRDSupportsEACS=false` 全部满足才算通过；`NeRDSupportsErase`、`NeRDEraseEnabled` 等字段只展示，不参与放行（与上游 Mac 审阅条件一致）。
- **一次性抹除**：发送 `osrEventID` + `{NeRDCommand: NeRDCommandEACS}`；等待 `NeRDStateEACSSuccess` / `NeRDStateEACSFailed`，没有兜底命令、不自动重试。
- **两阶段 UI**：先“配对并检查”（只读配置，不会抹除）；通过后“抹除…”才可用。发送前必须勾选确认并输入大写 `ERASE`；发送前会**重新读取并复核 BasicConfig**。
- **安全约束**：每个扫描周期最多进入一次抹除流程；发送后不允许在同一轮重试，必须重新扫描；一旦进入抹除流程（即使最后显示“未发送”），也要重新扫描后才能再次配对。抹除中不能取消，最多等 120 秒；配对总超时 180 秒。若已尝试发送后遇到写失败、断线、超时或未知状态，界面会明确报告“结果未知，不要重试”。
- **内存日志**：运行日志只保存在内存和界面里（最多 350 行），可一键复制；含 BLE 地址，分享前请脱敏。

**它不做什么**：不下载或刷写固件、不发送 `NeRDCommandRecover` 或其它兜底命令、不绕过配对验证、不绕过激活锁、不保证保留系统版本、不自动选择设备、不后台静默运行、不保存验证码、不把日志写到磁盘。

## 当前验证边界

| 事项 | 状态 | 依据 |
| --- | --- | --- |
| `0x004C` + `0x0F/0x25` 广播发现 | 上游 macOS 实机验证过；本工程只做了离线代码核对 | `erase-tool` README / VALIDATION |
| BLE L2CAP CoC（PSM `0x82`）连接 | 上游 macOS 实机验证过；上游自称 Android 参考客户端也读过配置，但源文件注释与 README 矛盾（见下）；**本工程未真机验证** | `erase-tool` README / VALIDATION / Android 源文件注释 |
| Pair-Setup M1–M4、六位码、加密会话 | 上游 macOS 路径在真实 iPhone 上验证过；Android 参考路径的说法有矛盾（见下）；本工程仅模拟对端离线验证 | `erase-tool` README / VALIDATION；`tools/ProtocolSelfTest.java` |
| BasicConfig 读取 | 上游 macOS 路径在真实 iPhone 上验证过；其 Android 客户端是否真机读取过存在说法矛盾（见下）；本工程仅离线验证 | `erase-tool` VALIDATION / Android 源文件注释 |
| 发送 `NeRDCommandEACS` | 上游 macOS 私有 SetupKit 路径有个别成功案例；上游 Android 参考实现**没有**公开实机发送记录；**本工程没有真机验证** | `nearby-recovery-eacs` README / RESEARCH；`erase-tool` README |
| 抹除完成、系统版本保留、激活 | 只有上游个别设备/系统组合的观察，无保证 | `nearby-recovery-eacs` README；`version-safe-erase` README |
| 本工程离线自测 | **87 / 87 通过**（JDK 17） | `tools/ProtocolSelfTest.java` |
| 本工程真机 | **无记录**：没有连接过任何真实 iPhone / iPad | 截至 2026-12-21 |
| 独立静态复核（14:05 快照 + §9 修复后复核 + §9.6 追加复核） | 协议逐项与参考一致；无阻断/高危问题。F-2/F-3/F-4/F-5/F-7/F-9 已修复；F-8 部分修复（4 项）；F-10 部分修复；F-1/F-6 未解决；N-1～N-6 已在 §9 后进一步处理并经 §9.6 追加复核确认；N-4 的 token 校验已在 §9.6 后补上（lead 自检） | [docs/independent-review.md](docs/independent-review.md)（静态审查 + 离线测试，非实机验收） |
| Android 各厂商 BLE / L2CAP CoC / 权限差异 | 未验证 | 仅按 API 29+ 编写并离线测试 |

> 说明：87 项离线断言包含协议向量、模拟对端、配置门禁、错误路径、发送后无回报、二次 `eraseOnce()` 拒绝等；`MainActivity` 里的 180 秒 / 120 秒超时和 watchdog 行为**不在**这 87 项里，只做了代码核对并在 [docs/PROTOCOL.md](docs/PROTOCOL.md) §10.3 列为未覆盖项。

> **关于上游 Android 验证的说法矛盾：** `erase-tool` 的 README 与 VALIDATION 称其 Android 客户端也在真机上独立读取过 BasicConfig；但该仓库 `android/app/src/main/java/com/recoverycli/MainActivity.java` 的文件头注释明确写着 “BLE/L2CAP glue in this file has not been run against real hardware yet”。我们无法判断是注释过期还是 README 写得过头，所以本工程不把“Android 端 L2CAP 直连 + 读配置”当成已独立复核的事实，只当作上游自述。macOS 路径的 L2CAP、Pair-Setup、BasicConfig 实机记录相对明确。这一点直接影响本工程最大的未知：**Android 的 BLE/L2CAP 传输能否在真机上连上目标**。

把上游的成功案例说清楚，免得误会：

- `erase-tool` 的作者称在一台真实 iPhone 上跑通了发现、L2CAP 连接、完整 Pair-Setup、加密会话和 BasicConfig 读取（README 还称 Android 客户端也读到了 BasicConfig，但该仓库 Android 源文件注释又写 BLE/L2CAP glue 未在真机跑过，见上）；作者**故意没有触发**真正的 EACS 抹除。Windows 的 HCI/USB 传输、Intel Mac 执行都未验证，且只测过一台 iPhone。本工程能确认的是：其 C 协议实现、测试和 macOS 传输逻辑是完整且与协议核对一致的；其 Android 传输的实机状态存疑。
- `nearby-recovery-eacs` 走的是 macOS 私有 SetupKit 路径，在一台 iPad mini（A17 Pro，iPadOS 18.6.2）上记录了**一例** EACS：配对、配置校验、单次发送、收到 `NeRDStateEACSSuccess`、重启后擦除，系统仍是 18.6.2 / 22G100，最后停在“iPad Locked to Owner”。这是特定组合的单个案例，未验证 Intel Mac、其它 macOS 或其它设备组合。
- `version-safe-erase` 的 macOS 版复用 `nearby-recovery-eacs` 的二进制；它的 iOS 客户端在应用进程内 `dlopen` SetupKit，README 自述在 iPhone 16 Pro Max / iOS 27.2.1 上完成过一次 EACS。

这些结果和本工程的关系是：**它们证明协议路径在别的实现、别的平台上走过；不能证明本工程的 Android 独立实现能走通 EACS。** 本工程把同样的消息路径用 Android 原生 BLE + Java 加密库重新实现，并做了离线对齐；最后一跳在 Android 独立实现上仍然没有公开的实机结果。

## 独立复核与审查后修复

独立静态复核报告在 [docs/independent-review.md](docs/independent-review.md)（只读静态审查 + 离线测试 + 独立 Python/RFC 8439 交叉验证；**不是实机验收**）。审查快照为 2026-12-21 14:05 左右；reviewer 随后于 14:10–14:12 对 14:07–14:08 的修复做了复核（报告 §9），又在 §9.6 追加复核了 N-1～N-6。

- 协议逐项与上游参考/反编译行为一致；**没有发现阻断项或高危问题**（修复后复核也未发现新的阻断/高危问题）。
- 审查后（14:07–14:08）的代码处理了 F-2/F-3/F-4/F-5/F-7/F-8/F-9/F-10。reviewer 已在 §9 复核通过：**F-2/F-3/F-4/F-5/F-7/F-9 已修复，F-8/F-10 部分修复，F-1/F-6 仍开放**；未发现新的阻断/高危问题。修复后本工程自测仍为 87 / 87 通过，但没有新增真机验证。
- reviewer §9.3 提到的 N-1～N-6 低风险残余，已在 §9 之后进一步处理；reviewer 在 §9.6 追加复核确认 **N-1～N-6 均已修复**；N-4 的 token 校验又在 §9.6 后进一步补上（lead 自检）。

审查后已处理（reviewer 复核确认）：

| 发现 | 审查后改动 | 状态 |
| --- | --- | --- |
| F-2 配对成功与取消/超时竞态 | 成功路径也捕获 `operationCancelled`/`watchdogFired`；`finishPair` 用 `cancelledNow`/`timedOutNow` 判定；增加 `operationToken`，过期回调只关 socket、不持有会话 | 已修复（复核确认） |
| F-3 迟到 `onScanFailed` | 仅当 `scanning && phase == SCANNING` 才处理；`startErase` 增加 `phase == PAIRED` 与配置审计检查；`operationToken` 防过期 `finishPair`/`finishErase` | 已修复（复核确认） |
| F-4 PIN 销毁竞态 | `showPinDialog` 遇 `destroyed` 会 `complete(null)`；`requestPinBlocking` 设置 `activePinPrompt` 后再查一次 `destroyed` | 已修复（复核确认） |
| F-5 配对失败不强制重扫 | 新增 `rescanRequired`：失败/超时/取消/配置不匹配后原候选的 Pair 禁用、`startPairCheck` 拦截；N-3 后进一步收紧为改选另一个候选也不解除，必须重新扫描 | 已修复（复核确认） |
| F-7 旧配置显示 | 新增 `configReauditPending`：抹除开始显示“正在复核配置”；预读失败且未发送时清空旧配置 | 已修复（复核确认） |
| F-8 协议边界差异（部分） | 加密阶段也跳过 `PS_CONFIG(8)`；`NeRDVersionKey` 必须是整数 2；OPACK 重复键保留第一个；SRP salt ≤ 64 字节 | 部分修复（复核确认） |
| F-9 自测编码 | 自测头与命令补 `-encoding UTF-8` / `-Dfile.encoding=UTF-8` | 已修复（复核确认） |
| F-10 内存密钥 | 新增 `NearbySession.wipeSecrets()`，会话关闭/结束后清零密钥与 nonce；Java 字符串（验证码、证明）仍无法可靠清零 | 部分修复（复核确认） |

复核新增的**低风险残余 N-1～N-6**（都不是阻断/高危，正常流程不触发；详见报告 §9.3）已在 §9 之后进一步处理，并经 reviewer §9.6 追加复核确认已修复；N-4 的 token 校验在 §9.6 后补上（lead 自检）：

- **N-1**：`finishErase` 现在接收自己的 session；token 不匹配/销毁时只擦该会话，不再误擦当前 `heldSession`。
- **N-2**：`closeHeldSession` 在 `isBusy()` 时不并发擦键；ERASING/配对中由 `finishErase`/`finishPair` 收尾时擦自己的会话。
- **N-3**：`selectDevice` 不再清除 `rescanRequired`；配对失败/超时/取消/配置不匹配后，**改选另一个候选也不解除，必须重新扫描**。
- **N-4**：看门狗主线程回调先检查 `isBusy()`；§9.6 指出“未校验 token”的理论残留后，现已把整个超时动作放到主线程、由 `armWatchdog` 捕获 token，先比对 `token == operationToken` 且 `isBusy()`，才置 `watchdogFired`/关 socket；`operationToken` 改为 `volatile`（§9.6 后追加，lead 自检）。
- **N-5**：`readEncrypted` 跳过 NOOP/PS_CONFIG 的循环加上 `MAX_FRAMES_PER_STEP`（64 帧）上限。
- **N-6**：`finishErase` 重算 `timedOutNow`，极端时序下的超时文案更准确。

另外，F-8 的四处修复（跳过 `PS_CONFIG(8)`、整数版本、重复键首值、salt ≤ 64）还没加进 87 项自测，reviewer 用临时探针验证过；后续可补断言。

仍然保留的边界（不是遗漏，是设计/环境限制）：

- **F-1 一次性/结果/日志不跨进程。** `lastCycleEacsAttempted`、已配对会话、配置区、日志都只在内存。旋转与运行中 Back 已处理（Manifest `configChanges`、`onBackPressed` 拦截），但系统杀进程、强制停止、“不保留活动”、后台回收、或结果出来后退出重开都会丢掉它们。重开后 App 不会提示“上次已尝试”；要再发必须重新扫描 → 配对 → 输码 → 勾选并输入 `ERASE`，不是自动重发，但**“只发一次”只在单次运行 + 单扫描周期内成立**。**UNKNOWN/FAILED 后不要靠重开再试；先“复制日志”再离开。**
- **F-6 日志/结果只在内存。** 结果弹窗和日志退出即丢；需要复盘时先“复制日志”（含 BLE 地址，分享前脱敏）。
- **T-1 上游 Android 实机验证说法矛盾未定论。** 见上文和 [docs/PROTOCOL.md](docs/PROTOCOL.md) §3.2；本工程不把它当既定事实。
- 审查与复核都是静态/离线工作，没有真机验收；F-1/F-6 与 T-1 仍未解决。协议层仍保留的边界差异见 [docs/PROTOCOL.md](docs/PROTOCOL.md) §9.2，N-1～N-6 的后续处理见 §9.4，追加复核见 [docs/independent-review.md](docs/independent-review.md) §9.6；N-4 的 token 校验为 §9.6 后追加（lead 自检）。

## 安装

### 要求

- Android 10（API 29）或更高版本的**真机**，支持 BLE；模拟器不行。
- 手机系统需要支持 LE L2CAP CoC（`BluetoothDevice.createInsecureL2capChannel`）。Android 10+ 的 AOSP 有这个 API，但各厂商 BLE 栈是否都正常，本工程没有实机数据。
- Android 12+：授予“附近的设备”（`BLUETOOTH_SCAN` / `BLUETOOTH_CONNECT`）权限。
- Android 10 / 11：授予精确位置权限，并打开系统定位开关（系统要求 BLE 扫描必须开定位）。

### 安装 APK

本次 `v0.1.0-experimental` 已发布到 GitHub Releases：<https://github.com/PaperM0/nearby-erase/releases/tag/v0.1.0-experimental>。Release 资产和项目根目录 `nearby-erase-android/dist/` 下是同一批文件：

| 文件 | 说明 |
| --- | --- |
| `NearbyErase-0.1.0-experimental.apk` | **主交付 APK**：release 变体、R8 压缩；使用本机 debug 证书签名；构建于 2026-12-21 14:17 |
| `NearbyErase-0.1.0-experimental-debug.apk` | debug 变体，便于排查；同样只适合自用；构建于 2026-12-21 14:17 |
| `nearby-erase-android-0.1.0-experimental-src.zip` | 源码归档（不含构建产物与 `dist/`） |
| `SHA256SUMS.txt` | 两个 APK 与源码包的 SHA-256（大小与哈希以 `dist/` 实际文件与本文件为准） |

也可以从源码重新构建（`app/build/outputs/apk/debug/app-debug.apk` / `app/build/outputs/apk/release/app-release.apk`）。项目根目录下：

```powershell
# release 主交付版
adb install -r dist\NearbyErase-0.1.0-experimental.apk
# 或 debug 版
adb install -r dist\NearbyErase-0.1.0-experimental-debug.apk
```

也可以把 APK 拷到手机上，允许“安装未知来源应用”后手动安装。装之前可核对：

```powershell
Get-FileHash dist\NearbyErase-0.1.0-experimental.apk -Algorithm SHA256
Get-Content dist\SHA256SUMS.txt
```

说明：

- 两个 APK 都使用**本机 debug 证书**签名（release 版也复用了 debug 签名），仅供个人 sideload；不要把它们当正式发布包公开分发。要正式分发，请换成你自己的 keystore，并相应修改 `app/build.gradle.kts` 里 release 的签名配置。
- 构建产物在 `app/build/` 下，已被 `.gitignore` 忽略；本次版本已上传到 GitHub Releases 并保留在 `dist/`。源码构建方式见下文“构建”。
- 装之前确认 APK 来源是你自己构建的产物；不要用来路不明的二次打包版本碰自己的设备。
- 当前构建**没有在 Android 真机或模拟器上启动过**：没有连接过真实 iPhone / iPad，也没有做过 UI 真机冒烟测试。离线验证见“当前验证边界”与 `docs/PROTOCOL.md`。

## 使用

### 0. 准备目标

1. 确认目标设备归你所有或你有权管理，并接受**全部数据会被清除、无法恢复**；能备份的先备份，目标接上电源。
2. 让目标进入“附近恢复 / 两台设备靠近”画面。上游资料里出现过的入口，**不是通用按键脚本**，只在特定机型/系统上有记录：
   - 锁屏多次输错密码后出现“抹除 iPhone”入口；先开飞行模式/断网，否则可能走在线抹除，不会打开 BLE 广播。
   - 已经停在普通恢复模式（线缆 + 电脑图标）时，上游案例在 iPad mini（iPadOS 18.6.2）上短按顶部/侧边按钮两次进入“两台设备靠近”动画；`erase-tool` 文档也提到短按侧边键约十次的路径。是否适用于你的机型和系统未知，**以屏幕出现“两台设备靠近”动画为准**。
3. 不要同时启动 iPhone / iPad 自带的恢复向导。如果设备弹出“恢复附近的设备”，取消它；辅助设备只留这一台 Android 手机。
4. 周围最好只留这一台目标设备，避免多个候选同时出现；目标离手机近一点。

### 1. 扫描

1. 打开 App，按提示授予蓝牙（Android 12+ 为“附近的设备”）或定位权限（Android 10/11）。
2. 点“扫描”。App 开始扫描 Apple `0x0F / 0x25` 广播。
3. 目标停在靠近界面时，通常几秒内会出现“Nearby Recovery 候选”。候选只显示 BLE 地址和 RSSI；**广播地址会轮换**，所以选中后尽快进入下一步，不要拖太久，也不要用之前扫描到的旧地址。
4. 多个候选时先隔离目标。候选名称/地址不能证明归属，最终以目标屏幕上的六位码为准。

### 2. 配对并检查

1. 选中候选，点“**配对并检查**”。App 会停止扫描、用同一扫描会话里的 `BluetoothDevice` 建立 L2CAP 通道（PSM `0x82`），然后发 Pair-Setup 的 M1。
2. 目标屏幕此时会显示**六位验证码**。在 App 弹窗里输入这六位数字；验证码只用于本次配对，不保存、不写日志。配对中按返回键会被拦截；要取消请用 PIN 弹窗的“取消”或“取消当前操作”（取消不会发送任何抹除命令）。
3. 配对成功后会读取 BasicConfig 并显示全部字段和校验结果。**这一步只读配置，不会抹除。** 成功后会保持会话，下一步可直接复用，不需要第二次验证码。
4. 如果失败或超时（配对总超时 180 秒），看状态和日志。失败/超时/取消/配置不匹配后，“配对并检查”会被禁用，**必须重新扫描后再试**；改选扫描列表里的另一个候选也不解除（独立复核 F-5 已修复，N-3 后进一步收紧，reviewer §9/§9.6 复核确认）。旧地址可能已轮换；多次输错或失败会触发设备限流，**先冷却，别连续刷**。

### 3. 查看配置

配置校验必须同时满足：

| 字段 | 要求 |
| --- | --- |
| `NeRDIntent` | `NeRDIntentRecoveryMenu` |
| `NeRDVersionKey` | `2` |
| `NeRDSupportsMessaging` | `true` |
| `NeRDSupportsOOBMessaging` | `true` |
| `NeRDSupportsEACS` | `false` |

`NeRDSupportsErase`、`NeRDEraseEnabled` 以及其它设备上报字段会显示出来，但**不参与放行**（和上游 Mac 审阅条件一致）。校验不通过会自动断开，不会发送任何抹除命令。不要试图绕过；先确认目标真的在“附近恢复菜单”里，把显示的字段记下来再排查。

### 4. 确认抹除

1. 只有“会话保持 + 配置校验通过”时，“抹除…”按钮才可点。
2. 点“抹除…”后会弹出确认框：确认设备归属、接受无法保留系统版本、并提示真正发送 EACS 尚未有公开的 Android 实机验证结果。
3. 必须**勾选确认项**，并在输入框里输入大写 `ERASE`，再点“发送抹除命令”。
4. 点下之后，App 会**重新读取并复核 BasicConfig**；只有复核通过，才会发送唯一一次 `NeRDCommandEACS`。发送后只等待设备回报，不重试、不发送兜底命令。
5. 抹除过程中“断开”按钮与返回键都会被拦截，最多等 120 秒；这期间不要重复点击，也不要同时开其它恢复工具。

### 5. 等待结果

| 界面结果 | 含义 | 你该做什么 |
| --- | --- | --- |
| **标记成功**（`NeRDStateEACSSuccess`） | 设备只确认“EACS 标记/触发成功”，不等于擦除已经完成；App 收到状态后会结束会话并关闭连接 | 等待设备重启并完成擦除；**不要重复发送**。最终是否完成、系统版本是否保留，以设备屏幕和重启后的系统为准 |
| **设备报告失败**（`NeRDStateEACSFailed` 或错误响应） | 设备明确拒绝/报告失败；没有发送任何兜底命令 | 停止操作，记录现象，不要连续重试；冷却后重新扫描、重新配对 |
| **结果未知**（写失败 / 断线 / 超时 / 超过等待帧数 / 未预期状态） | 命令可能已经送达，也可能没有；无法确认 | **不要重试**。等待设备反应；**先点“复制日志”再离开**（日志只在内存，退出即丢）；如设备无反应，走官方恢复/售后路径 |
| **未发送**（配置复核失败 / 发送前超时等） | 没有发出抹除命令 | 本轮同样按“已进入抹除流程”处理；**重新扫描**后再试，别原地重试 |

几条铁律：

- **一个扫描周期最多一次抹除流程。** 在确认框里点“发送抹除命令”后，不管最后是成功、失败、未知还是未发送，都必须重新扫描才能再配对/再抹除。
- **“只发一次”只在本次运行 + 本次扫描周期内成立（F-1）。** 已尝试标记、结果、日志都只在内存；进程被杀、强停、退出重开后丢失。UNKNOWN/FAILED 后不要靠重开再试；先复制日志。
- **重新扫描会开启新一轮并重置“本轮已尝试”限制；App 不强制冷却。** 成功之后不要立刻重扫重试；失败、未知或超时后先冷却，等目标退出/重新进入靠近界面、手机蓝牙或目标设备重启稳定后，再决定要不要重新开始；不要在几分钟内反复尝试。
- **不要同时启动 iPhone / iPad 自带恢复向导**，也不要在目标上同时开其它恢复工具。
- **不要用“超时”推断“没执行”。** 发出去之后断线或超时，命令可能已经到达设备。
- **不要把“EACSSuccess”当“擦除成功”。** 它只表示标记阶段成功；设备随后会重启并擦除，最终以屏幕和系统版本为准。

## 故障排查

| 现象 | 可能原因 | 处理 |
| --- | --- | --- |
| 一直扫描不到候选 | 目标不在“两台设备靠近”界面；蓝牙未开；没有权限；Android 10/11 没开定位；目标退出了靠近界面 | 确认目标屏幕是“两台设备靠近”动画；打开蓝牙和定位；检查权限后重启 App；Android 12+ 确认“附近的设备”权限 |
| 连接超时 / 刚连就断 | 广播地址已经轮换；目标退出靠近界面；距离太远；厂商 BLE 栈对 LE L2CAP CoC 支持不好 | 重新扫描后立刻选择并配对；贴近目标；关开蓝牙、重启手机和目标再试；换一台 Android 手机对比 |
| 六位码不出现 | 配对还没走到 M2；目标屏幕没有停在当前配对；连接已断；设备处于限流 | 确认连接没有断；重新扫描重来；若刚失败过，先冷却；不要连续输错 |
| 输入六位码后失败 | 码输错；屏幕上的码已过期/刷新；目标退出了配对；设备限流；协议不兼容 | 核对目标屏幕当前数字；等冷却、重新进入靠近界面后重新扫描；记录错误提示和日志 |
| 配置校验未通过 | 目标不是 `NeRDIntentRecoveryMenu`；不是已审阅的版本/配置；进错恢复界面 | 不要绕过。确认目标屏幕是“附近恢复/两台设备靠近”路径；记录显示的字段，重新进入后重试 |
| “抹除…”按钮灰色 | 还没配对成功；会话已断；配置未通过；上一轮已进入过抹除流程 | 回到第 2 步；若上一轮已进入过抹除流程，或刚配对失败/超时/取消/配置不匹配，需重新扫描后再配对 |
| 配对失败后“配对并检查”是灰的 | 审查后修复并经复核确认的 F-5：必须重新扫描；改选扫描列表里的另一个候选也不解除（N-3 后收紧） | 重新扫描；不要复用旧地址 |
| 状态一直“抹除中” | 设备没有回状态；连接还在等；或设备端已进入重启/擦除 | 最多等 120 秒；不要点取消/重发；超时后界面会显示“结果未知，不要重试” |
| 显示“结果未知，不要重试” | 写失败、断线、等待超时、未收到状态或未知状态 | **不要重试**。等待设备反应；**先复制日志**再离开（日志只在内存）；若长时间无反应，走 Apple 官方恢复/售后路径 |
| 扫描失败（带错误码） | 蓝牙/权限/定位状态异常 | 关闭再打开蓝牙；重启手机；确认权限和定位；再扫描 |
| 抹除后停在“锁定至所有者” | 激活锁的正常表现，不是抹除失败 | 用原绑定账户/所有者凭证激活；本工具不处理激活锁 |
| 设备长时间停在进度条或无法启动 | 擦除/重启异常；设备端其它问题 | 记录现象，走 Apple 官方恢复或售后；本工具不提供固件下载、降级或修复 |
| 构建失败 | JDK 不对；SDK 路径不对；缺 platform 35；Gradle 8.9 未就绪 | 用 JDK 17、Android SDK 35、Gradle 8.9；设置 `JAVA_HOME` / `ANDROID_HOME` 后重试，详见“构建” |

## 隐私

- **不保存六位验证码**：只留在内存里用于本次 SRP 计算，不写日志、不写磁盘，也不参与后续连接。
- **不写日志到磁盘**：运行日志只是内存里的列表（最多 350 行）和界面上的文本框，退出 App 就没了；需要复盘时先点“复制日志”（F-6）。
- **不联网**：`AndroidManifest.xml` 没有 `INTERNET` 权限；应用没有分析、统计、广告 SDK，也没有网络调用；`usesCleartextTraffic=false`。
- **不参与系统备份**：`android:allowBackup="false"`。
- **权限最小化**：只申请蓝牙 / 附近设备 /（Android 10/11）精确位置；没有存储、通讯录、相机、网络权限。
- **日志会含 BLE 地址和配置字段**：“复制日志”会把日志放进剪贴板，分享到群里或 issue 前请手动删除 BLE 地址、设备型号、时间等可能指向具体设备的信息。
- 提醒：输入法、系统备份、剪贴板管理器、截图、系统 logcat 属于设备/系统层面，不属于本 App 的控制范围；要分享日志或截图时自己注意脱敏。

## 构建

| 项 | 值 |
| --- | --- |
| 最低系统 | Android 10（`minSdk = 29`） |
| 编译 SDK | `compileSdk = 35` |
| 目标 SDK | `targetSdk = 34` |
| JDK | 17 |
| Gradle | 8.9（wrapper 配置） |
| Android Gradle Plugin（AGP） | 8.7.3 |
| 应用版本 | `0.1.0-experimental`（`versionCode 1`） |

通用构建（需要 JDK 17、Android SDK Platform 35 和 build-tools 35.0.0，并让 Gradle 找到 SDK）：

```powershell
cd nearby-erase-android
.\gradlew.bat :app:assembleDebug
```

SDK 可以用 `ANDROID_HOME` / `ANDROID_SDK_ROOT` 环境变量指定，或者在项目根目录放一个被 `.gitignore` 忽略的 `local.properties`（`sdk.dir=...`）。使用 wrapper 首次构建通常需要联网下载 Gradle 和依赖。

本机可复用环境在 `%USERPROFILE%\android-build-env`，里面已有 JDK 17、Android SDK 和 Gradle 8.9。PowerShell 示例：

```powershell
$env:JAVA_HOME      = "$env:USERPROFILE\android-build-env\jdk\jdk17.0.21_0"
$env:ANDROID_HOME   = "$env:USERPROFILE\android-build-env\sdk"
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
$env:Path           = "$env:JAVA_HOME\bin;$env:ANDROID_HOME\platform-tools;$env:Path"

cd nearby-erase-android
.\gradlew.bat :app:assembleDebug
```

如果不想让 wrapper 联网下载 Gradle 发行包（或要离线构建），可以直接用本机自带的 Gradle 8.9（同样要先设置上面的 `JAVA_HOME` 和 `ANDROID_HOME`）：

```powershell
& "$env:USERPROFILE\android-build-env\gradle\gradle-8.9\bin\gradle.bat" :app:assembleDebug
```

构建产物：

```text
app/build/outputs/apk/debug/app-debug.apk
app/build/outputs/apk/release/app-release.apk
```

签名说明：

- 默认产出的是 debug 签名 APK，只能个人 sideload。
- `app/build.gradle.kts` 里 release 构建目前也复用了 debug 签名；正式分发前请换自己的 keystore，并修改 release 的 `signingConfig`。
- 本次 `v0.1.0-experimental` 已发布到 GitHub Releases（附 APK 与源码包）；`dist/` 里是同一批本地构建、用 debug 证书签名的交付包（见“安装”），不是正式商店发布包；不要公开分发这些 debug 签名产物。
- APK 构建于 2026-12-21 14:17（含 §9.6 后追加的 N-4 token 校验）；release APK 84,970 字节，debug APK 172,582 字节；源码包大小以 `dist/` 实际文件为准。如果你要验证“审查后修复”的代码，请以 `dist/SHA256SUMS.txt` 和实际构建时间为准，或直接按本仓库源码重新构建。

离线协议自测（不需要蓝牙或设备）：

```powershell
$jdk = "$env:USERPROFILE\android-build-env\jdk\jdk17.0.21_0"
New-Item -ItemType Directory -Force out | Out-Null
& "$jdk\bin\javac.exe" -encoding UTF-8 -d out `
  (Get-ChildItem app\src\main\java\com\papermo\nearbyerase\protocol\*.java).FullName `
  tools\ProtocolSelfTest.java
& "$jdk\bin\java.exe" '-Dfile.encoding=UTF-8' -cp out ProtocolSelfTest
```

预期最后一行是 `87 passed, 0 failed`。测试覆盖与证据分级见 [docs/PROTOCOL.md](docs/PROTOCOL.md)。

## 协议与实现

```
app/src/main/java/com/papermo/nearbyerase/
  MainActivity.java            扫描、候选、L2CAP 连接、两阶段 UI、确认弹窗、超时、日志
  protocol/
    NearbySession.java         M1–M4、HKDF、加密帧、BasicConfig 复核、单次 EACS 与结果分类
    Srp.java                   SRP-6a 客户端（3072-bit、g=5、SHA-512）
    Crypto.java                SHA-512 / HKDF-SHA512 / ChaCha20-Poly1305 / little-endian nonce
    FrameCodec.java            1 字节类型 + 3 字节大端长度
    Opack.java                 OPACK 编解码与边界限制
    Tlv8.java                  TLV8 分片与严格解析
    BasicConfig.java           五字段门禁与全字段展示
    Hex.java / ProtocolException.java
tools/ProtocolSelfTest.java    离线测试 + 模拟设备对端
docs/PROTOCOL.md               协议细节、证据分级、离线测试覆盖、待实机确认清单
docs/MACBOOK-2014.md           2014 MacBook Air 的兼容性结论
docs/independent-review.md     独立静态复核（14:05 快照 + 修复后复核）与 F-1～F-10、N-1～N-6、T-1～T-9
dist/                          交付 APK、源码包与 SHA256SUMS（debug 证书签名）
CONTRIBUTING.md                参与贡献 / Fork & PR 指南
LICENSE                        MIT License（本工程代码与文档）
```

- 协议实现全部是 Java：加密用 Android 自带的 JCA（SHA-512、HmacSHA512、ChaCha20-Poly1305），没有 native 库，不加载 SetupKit 或任何 Apple 私有框架。
- 协议细节来自公开资料、上游公开实现与 SetupKit 反编译片段的交叉核对；哪些是实机验证过的、哪些只是离线验证、哪些还未知，[docs/PROTOCOL.md](docs/PROTOCOL.md) 里逐项标了。
- 独立静态复核与审查后修复状态见上文“独立复核与审查后修复”以及 [docs/independent-review.md](docs/independent-review.md)；复核不是实机验收。
- 本工程与上游是独立实现关系：没有复制上游源代码或二进制；协议理解参考了它们的公开文档、实现和反编译观察。
- 如果你只关心“2014 MacBook Air 能不能当主机”，直接看 [docs/MACBOOK-2014.md](docs/MACBOOK-2014.md)：结论是**手机做客户端时不需要 Mac**；Big Sur 原生缺少 SetupKit，原版 macOS 客户端跑不起来；OCLP 路线是折腾选项，不保证。

## 参与贡献 / Fork & PR

**欢迎 fork、开 issue、提 PR。** 这个项目还是实验原型，最需要的不是“更多功能”，而是把证据补扎实：

- **真机测试报告（最需要）**：Android 机型/系统、目标 iPhone/iPad 与系统版本、能否扫描、L2CAP 是否连上、配对/读配置是否成功。**只做“配对并检查”的只读报告也很有价值**，不要为了测试去按抹除。连不上也欢迎报失败现象。
- **协议证据**：真实设备抓包、不同系统版本的 BasicConfig 字段、错误码、`NeRDState` 形状、`NeRDSupportsEACS=false` / `NeRDEraseEnabled=false` 的实际语义。
- **安全/状态机审查**：并发、超时、取消、进程重建、重复发送路径；任何能绕过配置门禁或手动确认的问题。
- **兼容性、UI、文档、离线测试**：OEM BLE/L2CAP 差异、iOS 版本差异、让风险说明更准确。

提 PR 前请先看 [CONTRIBUTING.md](CONTRIBUTING.md)。几个硬要求：

1. 先开 issue 简述问题与证据；协议/安全改动先讨论再写。
2. **不要削弱安全设计**：发送前重读并审计 BasicConfig、勾选 + 输入 `ERASE`、每轮扫描最多一次 EACS、不自动重试、不自动选目标、不发兜底命令、不绕过配对/激活锁——这些默认不改。
3. 协议/门禁改动请补离线测试并贴结果；当前基线 `87 passed, 0 failed`。
4. **隐私红线**：不要提交真实 BLE 地址/UUID、六位码、UDID/ECID/序列号、Apple ID/邮箱、未脱敏日志/截图、Apple 固件或私有框架二进制。
5. 证据等级沿用 [docs/PROTOCOL.md](docs/PROTOCOL.md)：公开/反编译、上游实机、本工程离线、本工程真机、待确认。**“能配对/读配置”不等于“能抹除”**，没真机验证就直说。
6. 提交 PR 即表示同意你的贡献按 MIT License 发布；不要提交来源/许可不明的代码。

> 只想先看看、不写代码也完全欢迎：一个有脱敏日志的真机报告（哪怕只是“扫描不到”或“L2CAP 连不上”）就是最有用的 contribution。

## 致谢与许可

### 致谢

- [dreampiggy/nearby-recovery-eacs](https://github.com/dreampiggy/nearby-recovery-eacs)：最早公开的 Nearby Recovery EACS 研究、macOS 私有 SetupKit 客户端和 EACS 状态机分析，以及一例保留版本的实机记录。
- [rhcp011235/erase-tool](https://github.com/rhcp011235/erase-tool)：从零重写的 C 协议实现与 Android 参考客户端，以及 macOS/C 路径的实机验证记录（发现、L2CAP、Pair-Setup、加密会话、BasicConfig）；其 Android 传输的实机说法存在矛盾，见上文。
- [MchinaMd57764/version-safe-erase](https://github.com/MchinaMd57764/version-safe-erase)：跨平台可行性笔记、iOS/macOS 客户端实践与风险说明。
- 独立复核：[docs/independent-review.md](docs/independent-review.md)（对本工程协议实现、安全门禁与运行时边界的只读静态复核与离线验证）。

### 独立实现声明

本工程是独立实现，**没有包含或复制**上述仓库的源代码或二进制文件。协议细节来自公开文档、公开实现和反编译观察；具体实现、边界处理和安全策略以本仓库代码和离线测试为准。上游的实机结果属于上游，不属于本工程。

### 许可

- **本工程自己的源代码、文档、离线测试与构建脚本以 MIT License 发布**，见 [LICENSE](LICENSE)。欢迎 fork、修改、提 PR；提交 PR 即表示你同意你的贡献按 MIT 许可发布。
- 上游参考仓库的许可状态各自独立：截至本文写作时，`dreampiggy/nearby-recovery-eacs` 与 `rhcp011235/erase-tool` 仓库中未见 LICENSE 文件，`MchinaMd57764/version-safe-erase` 带有 GPL-3.0 LICENSE。这些状态可能变化，引用/再使用上游内容前请以各仓库当时的状态为准，必要时联系作者确认。
- 本仓库不包含上述上游仓库的源代码或二进制文件；本工程的 MIT 许可不改变、也不覆盖上游的代码/文档/二进制。
- **安全与合规提醒**：本项目是研究工具，会清空设备数据；仅用于你拥有或有权管理的设备，不绕过激活锁，也不保证保留系统版本。使用者自行承担风险与合规责任。
- 不要公开分发使用 debug 签名的构建产物作为正式版本；正式分发请换自己的 keystore 并按自己的发布流程签名。
- Apple、iPhone、iPad、macOS、SetupKit 等是 Apple Inc. 的商标或产品名；本工程与 Apple 无关，不是官方工具，也未获 Apple 认可。

---

最后更新：2026-12-21（含审查后修复与复核说明；公开仓库，MIT 许可，欢迎 fork / 提 PR）。版本与上游状态可能变化；涉及设备操作前请以你眼前的屏幕和最新文档为准。
