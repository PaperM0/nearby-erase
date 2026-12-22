# Nearby Mock Target（无 Apple 设备测试用）

> **仅用于两台安卓本地 mock 测试，不模拟真实 Apple 固件，不会擦除任何设备。**

这是 `nearby-erase-android` 的配套安卓“假目标”App（module `:mock-target`）。它伪装成 Nearby Recovery 目标侧，让**测试版客户端（app 的 `mock` 构建）**在没有 iPhone/iPad 的情况下，用两台安卓手机验证：

- 扫描过滤（Apple 厂商数据 `0x004C` / `0x0F` / `0x25`）
- 动态 PSM 的 BLE L2CAP 连接
- Pair-Setup M1–M4（SRP-3072、固定验证码 `123456`）
- HKDF + ChaCha20-Poly1305 加密会话
- BasicConfig 读取与客户端配置门禁
- EACS 事件与各种状态回报
- 客户端 Start/Stop、重连、权限拒绝等 UI/状态机路径

它不是 Apple 设备模拟器，也不是安全实现：验证码写死、没有限流、没有 Pair-Verify，不碰任何真实擦除逻辑。

---

## 1. 构建与安装

只构建本 module（PowerShell，仓库 `nearby-erase-android` 的上一级目录执行）：

```powershell
$env:JAVA_HOME="$env:USERPROFILE\android-build-env\jdk\jdk17.0.21_0"
$env:ANDROID_HOME="$env:USERPROFILE\android-build-env\sdk"
$env:ANDROID_SDK_ROOT=$env:ANDROID_HOME
& "$env:USERPROFILE\android-build-env\gradle\gradle-8.9\bin\gradle.bat" `
  -p nearby-erase-android :mock-target:assembleDebug
```

产物（debug 签名，直接 `adb install` 或发到手机安装）：

```text
nearby-erase-android/mock-target/build/outputs/apk/debug/mock-target-debug.apk
```

- `minSdk 29`（Android 10+），`targetSdk 34`，`compileSdk 35`
- 应用名 `Nearby Mock Target`，包名 `com.papermo.nearbyerase.mocktarget`
- 可选静态检查：`gradle -p nearby-erase-android :mock-target:lintDebug`（当前 0 error、4 warning，见 §6）

客户端那边需要 **MOCK 构建**（`:app:assembleMock`）：只有它才有可编辑目标 PSM 的横幅。普通 debug/release 构建固定使用 Apple 的 PSM `0x82`，接不上本 App 的动态 PSM。客户端代码不在本模块职责内，本模块没有改动它。

---

## 2. 两台手机怎么配合

### 2.1 准备

- 两台安卓手机都安装好 App；手机 A 装本 mock target，手机 B 装测试版客户端的 **MOCK 构建**。
- 两台手机都打开蓝牙。手机 B 的扫描权限/定位按客户端自己的提示处理。

### 2.2 目标侧（手机 A，本 App）

1. 点 **Start**。
2. 第一次会请求蓝牙权限：
   - Android 12+：`BLUETOOTH_ADVERTISE`、`BLUETOOTH_CONNECT`（“附近的设备”）
   - Android 10/11：使用 manifest 里的 `BLUETOOTH`、`BLUETOOTH_ADMIN`（安装时授予；缺失时也会请求）
   - 拒绝后不会启动，并在日志区提示去系统设置里重新允许。
3. 启动成功后：
   - 状态显示“运行中，广播成功，等待客户端连接”
   - PSM 同时显示十六进制和十进制，例如 `PSM：0x0081 / 129`
   - 点 **复制 PSM** 会把 `0x0081` 复制到剪贴板（客户端 PSM 输入框同时支持十进制和 `0x` 十六进制）
   - 验证码固定显示为 `123456`
4. 选择 **配置场景**（点按钮循环切换）和 **EACS 场景**（点按钮循环切换）。

### 2.3 客户端侧（手机 B，MOCK 构建）

1. 点客户端顶部的 **MOCK 横幅**，把目标 PSM 改成手机 A 上显示的数值（复制粘贴 `0x0081` 或手输 `129`）。
2. 扫描 → 选择本 mock target（广播里带 Apple 厂商数据，候选会因地址轮换而刷新）→ 开始配对。
3. 客户端提示输入六位码时输入 **`123456`**。
4. 看客户端显示的 BasicConfig 与门禁结果：
   - 配置场景 = `正常`：应通过门禁，显示 `RecoveryMenu`、版本 2、EACS=false 等。
   - 其他三个场景：应被门禁拒绝，**且不会发送 EACS**。
5. 需要测 EACS 时，先确认当前 EACS 场景，再让客户端进入“发送 EACS”的确认流程。
6. 测完点 **Stop**；也可以直接重连，做下一轮。

### 2.4 场景什么时候生效（重要）

**配置场景和 EACS 场景都在“客户端 L2CAP 连接建立时”快照。**

- 想换场景：先让客户端断开（或手机 A 点 Stop），在手机 A 上切换按钮，**再让客户端重新连接/重新配对**才会使用新场景。
- 连接已经建立后再点按钮，只会改下一轮；当前连接仍按连接时的快照走。日志里会明确打印“本连接快照：配置场景=…，EACS 场景=…”。
- 这个行为是为了结果可复现；如果你在测试时发现场景“没生效”，先看是否忘了重新连接。

PSM 每次点 Start 都可能变（系统动态分配）。Stop 后重新 Start，需要把新的 PSM 再填到客户端。

---

## 3. 它具体做了什么

### 3.1 BLE 广播

- `AdvertiseSettings`：`connectable=true`、`ADVERTISE_MODE_LOW_LATENCY`、`ADVERTISE_TX_POWER_HIGH`、`timeout=0`
- `AdvertiseData`：只放厂商数据，`addManufacturerData(0x004C, {0x0F, 0x03, 0x40, 0x25, 0x10})`
  - Android 会在前面自动加 company ID（`4C 00`）
  - 不开 device name / tx power，避免超过 legacy 31 字节上限
  - 客户端从 `getManufacturerSpecificData(0x004C)` 取回后，会解析到 `type=0x0F`、`len=3`、`flags=0x40`、`action=0x25`
- 监听 `onStartSuccess` / `onStartFailure` 并写日志；失败时关闭这次启动的 L2CAP 服务端并提示错误码。
- Start/Stop 可重复；Stop 是幂等的；重复 Start 只提示“已在运行”。

### 3.2 L2CAP 服务端与线程

- 调用 `BluetoothAdapter.listenUsingInsecureL2capChannel()`，`getPsm()` 显示动态 PSM。
- `accept()` 在独立线程循环；每个连接再开一个会话线程（`mock-l2cap-session-N`）运行协议。
- 客户端连接建立时打印对端地址与场景快照。
- 所有帧读取、SRP 计算、AEAD 加解密都在工作线程；UI 回调通过主线程 `Handler` 投递。
- Stop / `onDestroy` 会：
  - 调 `advertiser.stopAdvertising(...)`
  - 关闭 `BluetoothServerSocket`
  - 关闭所有活动客户端 `BluetoothSocket`
  - `interrupt()` accept 线程和会话线程
  - 清空 PSM 显示与活动连接计数
- 旧一轮启动的广播回调/连接结束回调会按实例身份过滤，不会污染新一轮的状态。

### 3.3 Pair-Setup（M1–M4）

实现参考 `tools/ProtocolSelfTest.java` 的 `MockPeer`，使用共享协议类（`Crypto`、`Srp`、`Tlv8`、`Opack`、`FrameCodec`）。

1. **M1**：读帧类型 2，`{"_pd": TLV}`，校验 `state(6)=1`、`method(0)=0`、`tag(0x13)=0x10`。校验失败回配对错误 `TLV {7:1}` 并结束。
2. 回复前先发 **NOOP（type 1）** 和 **PS_CONFIG（type 8，`{"_pt":2}`）**，用来覆盖客户端的跳过逻辑；默认会发。
3. **M2**：帧类型 3，TLV `{6:2, 2:salt(随机 16 字节), 3:B, 27:1}`。
   - 服务端 SRP：`x = H(salt, H("Pair-Setup:" + PIN))`，`k = H(N || pad(g))`，`B = k·g^x + g^b mod N`；`b` 每次连接随机 32 字节。
   - 固定验证码 `123456`。可用错误验证码测失败路径。
4. **M3**：读帧类型 3，取 A 和客户端证明；校验 `clientProof = H(H(N)⊕H(g) || H("Pair-Setup") || salt || A || B || K)`。
   - 失败：发 `TLV {7:2}`（验证码错误）并关闭。
   - 成功：发 **M4** `TLV {6:4, 4:serverProof}`，`serverProof = H(A || clientProof || K)`。
5. 会话密钥（空 salt 的 HKDF-SHA512）：
   - 服务端加密键：`ServerEncrypt-main`
   - 服务端解密键：`ClientEncrypt-main`
   - 与客户端方向相反。
6. 加密循环：只处理帧类型 5（`E_OPACK`）；nonce 为 12 字节全零起、按**小端**递增；AAD 为 4 字节帧头；ChaCha20-Poly1305 解密后是 OPACK 字典。
   - NOOP / PS_CONFIG 帧在加密阶段也会被跳过并记日志。
   - 其他帧类型、其他 id 的消息只记日志、不回应。
   - 解密失败（nonce 不同步/密钥不匹配）会记日志并结束会话，避免继续错位。

### 3.4 BasicConfig 场景

收到加密消息 `type=2, id="_bsCf"` 时，按当前连接快照的配置场景回 `type=3`，`id(4)=请求 xid`，`body(2)` 为：

| 场景 | NeRDIntent | NeRDVersionKey | Messaging | OOB | SupportsEACS | SupportsErase | EraseEnabled | NeRDModel | 客户端预期 |
|---|---|---|---|---|---|---|---|---|---|
| **正常** | `NeRDIntentRecoveryMenu` | 2 | true | true | false | true | false | `MockTarget` | 门禁通过 |
| **版本3** | 同上 | **3** | true | true | false | true | false | `MockTarget` | 门禁拒绝 |
| **EACS=true** | 同上 | 2 | true | true | **true** | true | false | `MockTarget` | 门禁拒绝 |
| **缺OOB** | 同上 | 2 | true | **不返回该键** | false | true | false | `MockTarget` | 门禁拒绝 |

注意：客户端的门禁只看 `NeRDIntent`、`NeRDVersionKey`、`NeRDSupportsMessaging`、`NeRDSupportsOOBMessaging`、`NeRDSupportsEACS`；`NeRDSupportsErase`、`NeRDEraseEnabled`、`NeRDModel` 只展示不参与放行。这与 README/docs 一致。

### 3.5 EACS 场景

收到加密事件 `type=1, id="osrEventID"`、`body={"NeRDCommand":"NeRDCommandEACS"}` 时递增计数（本会话次数 + 本次运行的累计次数，UI 显示）并记日志，然后：

| 场景 | Mock 行为 |
|---|---|
| **Success** | 加密回报事件 `{"NeRDState":"NeRDStateEACSSuccess"}` |
| **Failed** | 加密回报事件 `{"NeRDState":"NeRDStateEACSFailed"}` |
| **Unexpected** | 加密回报事件 `{"NeRDState":"NeRDStateUnexpected"}` |
| **Drop** | 不回报任何状态，**直接关闭连接** |
| **Error** | 加密回报 `type=3, {"_ec":1,"_em":"mock rejected"}` |

成功/失败状态事件形状：`type=1, id="osrEventID", xid=1`，`body={"NeRDState": ...}`。Drop 场景客户端会得到 `UNKNOWN`（命令已尝试）；Error 场景客户端会得到“设备返回错误”的失败结果。

同一会话里如果又收到第二次 EACS，mock 会继续按场景响应并打印警告；真实客户端每次会话只发一次（客户端自己会拒绝重发）。

### 3.6 UI

- 标题“Nearby Mock Target（无 Apple 设备测试用）”
- 免责声明“仅用于两台安卓本地 mock 测试，不模拟真实 Apple 固件，不会擦除任何设备。”
- 状态、PSM（`0x0081 / 129`）+ 复制按钮
- 固定验证码 `123456`
- Start / Stop、配置场景按钮、EACS 场景按钮
- “收到 EACS 次数：累计 N（本会话 M）”
- 日志区（可滚动、可选中、最多保留最近 500 行、可清空）
- 场景快照说明、用法提示

权限被拒绝时不会崩溃，只在日志里说明。`onDestroy` 会停止服务并清理。

---

## 4. 能验证什么

在**两台安卓真机**上（客户端 MOCK 构建 + 本 App）可以验证：

1. BLE 广播过滤：客户端能扫到 `0x004C` / `0x0F` / `0x25` 厂商数据。
2. 动态 PSM：`listenUsingInsecureL2capChannel()` 分配的 PSM 能以十进制/十六进制填入客户端并建立 L2CAP CoC。
3. Pair-Setup 成功路径：M1 校验、M2 参数、输入 `123456`、M4 服务端证明、加密会话建立。
4. Pair-Setup 失败路径：输错验证码时客户端收到 `TLV {7:2}` 并给出用户可读错误；不会进入配置/擦除阶段。
5. 客户端对 NOOP + PS_CONFIG 跳过帧的兼容性。
6. BasicConfig 的四个场景：正常通过；版本 3、EACS=true、缺 OOB 被拒绝；拒绝时不发 EACS。
7. EACS 的五个场景：Success/Failed/Unexpected/Drop/Error 在客户端上的结果分类与提示。
8. 客户端 UI/状态机：Start/Stop、重连、重扫、EACS 计数、日志。
9. 本 App 自身的 Start/Stop 重复、权限拒绝与恢复、断开后的资源释放。

**离线 JVM 回环测试**（不需要手机，验证协议逻辑本身）：

`tools/MockLoopbackTest.java` 把本 App 使用的同一个 `MockPeerSession` 与真实客户端的 `NearbySession` 通过本地 TCP 回环连起来，覆盖：

- 正常配置 + EACS 的 Success / Failed / Unexpected / Drop / Error（含“每次会话恰好一次 EACS”“配对时和发送前各读一次 BasicConfig”）
- 版本 3 / EACS=true / 缺 OOB 被门禁拒绝，`eraseOnce()` 返回 `NOT_SENT`，EACS 次数为 0
- 错误验证码 → 客户端报“验证码不正确”，mock 回 `0x02`，没有配置读取

本次结果：**77 passed, 0 failed**。

编译运行（在 `nearby-erase-android` 目录）：

```powershell
$env:JAVA_HOME="$env:USERPROFILE\android-build-env\jdk\jdk17.0.21_0"
New-Item -ItemType Directory -Force mock-target\build\loopback-classes | Out-Null
& "$env:JAVA_HOME\bin\javac.exe" -encoding UTF-8 -d mock-target\build\loopback-classes `
  (Get-ChildItem app\src\main\java\com\papermo\nearbyerase\protocol\*.java).FullName `
  mock-target\src\main\java\com\papermo\nearbyerase\mocktarget\MockPeerSession.java `
  mock-target\src\main\java\com\papermo\nearbyerase\mocktarget\MockScenarios.java `
  mock-target\tools\MockLoopbackTest.java
& "$env:JAVA_HOME\bin\java.exe" "-Dfile.encoding=UTF-8" -cp mock-target\build\loopback-classes MockLoopbackTest
```

这个回环测试**不经过 Android 蓝牙栈**，所以不能替代真机上的广播/L2CAP 验证。

---

## 5. 不能验证什么

- **不模拟真实 Apple 固件**：广播只是照客户端过滤规则拼出的厂商数据；不支持 Apple 设备的其它广播内容、GATT、配对绑定、Pair-Verify、真实 SRP 限流、真实 BasicConfig 字段全集/版本差异。
- **不验证与真实 iPhone/iPad 的兼容性**：真实设备不会使用这里写死的验证码、动态 PSM 或这些状态回报；不能拿它证明本 App 能配对/擦除 Apple 设备。
- **不验证真实 EACS 擦除**：`NeRDStateEACSSuccess` 只是 mock 字符串；不会重启、不会擦除、不会保留或更新系统版本。
- **不验证 Android 厂商/系统差异带来的 BLE/L2CAP 问题**：本 App 与客户端都只调用公开 API；某台机器能否广播、能否建立 insecure L2CAP CoC、动态 PSM 范围、多连接行为、前后台限制，只能靠真机验证。
- **不验证真实设备的错误码语义、状态时序、重试/冷却限制**：这里的 EACS 错误固定为 `{_ec:1,_em:"mock rejected"}`；配对错误只用 `0x01`/`0x02`。
- **不验证真实设备的身份/归属**：固定验证码 + 已知 PSM 不构成安全身份；任何装了客户端的人都能连。
- **离线回环测试不验证** 权限、广播、L2CAP、线程与 UI 的实际交互；它只验证协议字节流和客户端状态分类。
- **没有真机验收**：本次交付只做了构建 + lint + JVM 回环测试，**没有在两台安卓手机上实际跑过扫描/L2CAP/配对/EACS**。实机结论需要测试同学补上。

---

## 6. 构建与静态检查结果（本次）

- `:mock-target:assembleDebug` → **BUILD SUCCESSFUL**
- `:mock-target:lintDebug` → **BUILD SUCCESSFUL**，`0 errors, 4 warnings`
  - manifest 原有：`allowBackup` 建议加 `dataExtractionRules`、缺少 `android:icon`（各 1 条）
  - Start/Stop 横排按钮触发 `ButtonStyle` 建议（2 条，不影响构建和运行）
- APK：`mock-target/build/outputs/apk/debug/mock-target-debug.apk`，155,656 字节（约 152 KiB）

---

## 7. 已知风险与限制

1. **仅限本地研究/测试**：不要把本 App 当作 Apple 设备或安全工具。固定验证码 `123456` 是公开的；广播和 PSM 也容易识别；在公共场合运行会让附近的人可以尝试连接。
2. **固定验证码、无限次尝试**：没有 Apple 侧的限流/冷却，不能用来测“多次输错后锁定”类逻辑。
3. **场景快照**：只在 L2CAP 连接建立时读取当前配置/EACS 场景。连接中修改按钮不生效；必须重连。
4. **PSM 不稳定**：每次 Start 重新分配；Stop/Start 后要重新填客户端。客户端可能保留旧 PSM，导致连接失败或等到旧 PSM 超时。
5. **Android 10/11 兼容性**：权限模型与 12+ 不同；部分 OEM 的 L2CAP server/动态 PSM 可能有 bug。如果客户端连不上，先确认两台手机蓝牙已开、PSM 刚复制且一致、客户端是 MOCK 构建，再看 logcat（tag/类名可搜索 `MockTarget`）。
6. **同一轮启动里允许重连**：会话线程各自独立；蓝牙物理连接通常只允许一个 LE 连接，但旧连接关闭与新连接之间可能有短暂竞争。必要时 Stop/Start 清场。
7. **Stop 不阻塞等待线程 join**：它关闭 socket 并 interrupt 线程，线程以 daemon 方式退出；Stop 之后日志区可能还会出现一两行旧连接的收尾日志（“客户端连接已关闭”等），属于正常收尾。
8. **后台限制**：没有前台服务；App 被系统杀死/手机休眠可能让广播和 socket 停止。测试时让目标机保持 App 在前台。
9. **BasicConfig 请求体不校验**：mock 只按 `_bsCf` 响应当前场景，不检查客户端请求体字段（和 `tools/ProtocolSelfTest.java` 的 `MockPeer` 不同，那里会断言请求体）。要断言请求字段，请用离线自测；mock 目标侧重端到端响应。
10. **EACS 重复事件**：mock 不强制“每会话只能一次”，只计数和警告；客户端自身会拒绝重发。
11. **没有后台数据持久化**：没有设置保存；场景、日志、EACS 计数在进程/重新 Start 后重置（累计 EACS 每次 Start 归零）。
12. **协议源码共享**：本模块通过 `build.gradle.kts` 的 `sourceSets` 直接编译 `app/.../protocol/`，没有也**不应**改动协议类；协议行为以客户端和我们共用的实现为准。

---

## 8. 代码结构

| 文件 | 作用 |
|---|---|
| `src/main/java/com/papermo/nearbyerase/mocktarget/MockTargetActivity.java` | 中文 UI、权限请求/拒绝处理、按钮与日志、生命周期清理 |
| `src/main/java/com/papermo/nearbyerase/mocktarget/MockTargetController.java` | BLE 广播、动态 PSM 的 L2CAP 服务端、accept/会话线程、启停与场景切换、回调 |
| `src/main/java/com/papermo/nearbyerase/mocktarget/MockPeerSession.java` | Apple 侧协议：SRP 服务端、M2/M4、HKDF、AEAD 循环、BasicConfig、EACS |
| `src/main/java/com/papermo/nearbyerase/mocktarget/MockScenarios.java` | 配置场景与 EACS 场景枚举（含 UI 标签与说明） |
| `src/main/res/layout/activity_mock_target.xml` | 纯 XML 布局（标题、状态、PSM、按钮、日志） |
| `src/main/res/values/strings.xml`、`colors.xml` | 中文文案与少量颜色 |
| `tools/MockLoopbackTest.java` | 离线 JVM 回环测试（协议层，不经过 Android 蓝牙） |
| `build.gradle.kts` | module 配置；共享 `app` 的协议源码目录；显式 UTF-8 编译 |

本模块只改了 `mock-target/**`；`app/`、根 `settings.gradle.kts`、根 README、`docs/` 与协议类均未修改。
