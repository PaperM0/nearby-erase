# 独立复核：Android 协议实现与安全边界

- 审查日期：2026-12-21
- 审查对象：`nearby-erase-android/`（纯 Java Android 工程）
- 审查范围：`app/src/main/java/com/papermo/nearbyerase/protocol/`、`MainActivity.java`、`AndroidManifest.xml`、`tools/ProtocolSelfTest.java`
- 对照材料（只读）：`ref-erasetool/`（C 参考实现 + 上游 Android + tests）、`ref-out/`（SetupKit 反编译）、`ref-vse/`、`nearby-recovery-eacs/`、`ref-erasetool/README.md` 与 `VALIDATION.md`
- 方式：只读静态审查 + 离线测试 + 独立 Python/RFC 8439 交叉验证
- 约束遵守：未修改 app 代码、README、PROTOCOL.md、MACBOOK-2014.md；未连接真实设备；未执行任何擦除；只写本文件。

> 本报告是**静态复核**，不是实机验收。文中明确区分「代码事实」「参考实现支持」「需实机才能确认」。

---

## 0. 审查快照与并发修改说明

审查期间源码发生过并发修改，本报告以 **2026-12-21 14:05 左右**的源码为准：

| 文件 | 最后修改 | 说明 |
| --- | --- | --- |
| `protocol/*.java` | 13:39–13:40 | 审查期间未再变化；本报告行号按此版本 |
| `MainActivity.java` | 13:58（1294 行） | 相比审查初期新增 `onBackPressed()`、权限防御、PIN 取消置 `operationCancelled` 等 |
| `AndroidManifest.xml` | 13:54 | 新增 `android:configChanges=...`（旋转不再重建 Activity） |
| `tools/ProtocolSelfTest.java` | 14:03（763 行） | 新增“第二次 eraseOnce 被拒绝”等检查；当前为 87 项 |
| `app-debug.apk` | 13:58:54 | 晚于 MainActivity/Manifest 修改；本次未重新构建 APK |
| `docs/PROTOCOL.md`、`docs/MACBOOK-2014.md` | 14:01–14:03 | 由其他协作者写入，不在本审查修改范围 |

审查初期记录到的问题（例如 ERASING 期间 Back/旋转直接销毁 Activity、PIN 对话框取消被报成“配对失败”）已在上述 13:54–13:58 的修改中部分修复；本报告按当前代码重新评估，并保留仍未修复的问题。

> **2026-12-21 14:07–14:08 追加修复后的快照**：lead 按本报告 F-2/F-3/F-4/F-5/F-7/F-8/F-9/F-10 修改了源码。修复后行数：`MainActivity.java` 1363 行、`NearbySession.java` 436 行、`BasicConfig.java` 127 行、`Opack.java` 353 行、`Srp.java` 132 行、`ProtocolSelfTest.java` 763 行。**§0–§8 保留为修复前（14:05 左右）的审查记录，行号对应修复前版本；修复后复核与当前行号以 §9 为准。**

---

## 1. 结论摘要（先看这里）

### 1.1 协议实现

**逐项与参考实现一致，未发现会导致真实设备必然拒绝或会话必然失败的协议差异。**

- M1–M4 TLV 类型/值、帧类型、SRP-3072（含 `seed + 3072` 指数与 `k`/`u`/`x`/`M1`/`M2` 公式）、HKDF info（`ClientEncrypt-main` / `ServerEncrypt-main`）、ChaCha20-Poly1305 的 AAD/小端 nonce、OPACK 标签与 UID 缓存、4 字节帧头、BasicConfig 键 1/2/3/4、EACS 事件与 `NeRDState` 均与参考 C、`ref-out` 反编译行为和上游 Android 实现对应。
- 独立验证：用 Python 按参考公式重算 SRP/HKDF，与我用纯 Python 实现的 RFC 8439 ChaCha20-Poly1305 以及 Java 输出逐字节比对；BasicConfig 请求、EACS 事件、M1 负载与加密帧的线上字节也与按参考 C 编码顺序独立构造的结果完全一致。详见 §6。
- 协议层面只有若干**更严格或更宽松的边界差异**（如加密阶段不跳过 PS_CONFIG、未知 EACS 状态归为 UNKNOWN、帧上限 1 MiB、salt 长度不设上限等），均未发现真实设备流量会触发；详见 F-8。

### 1.2 一次性 EACS 门禁

**结论分两层：**

1. **在单个 App 进程 / 单个 Activity 实例 / 单个已配对会话 / 单个扫描周期内：具备安全的一次性 EACS 门禁。**
   - 真正的发送门禁在 `NearbySession.eraseOnce()` 内部（`NearbySession.java:141-208`），不是仅靠 UI：
     - 发送前**强制重新读取并审计 BasicConfig**（`149-153`）；不匹配直接 `NOT_SENT`，不发送；
     - `eacsAttempted` 在写入前置位（`165`），第二次调用直接返回 `NOT_SENT`（`145-147`）；
     - 发送后只等待设备回报，不重试、不发兜底命令；写失败/断线/超时/未知状态均为 `UNKNOWN` 或 `REPORTED_FAILURE`。
   - UI 侧：勾选确认 + 输入大写 `ERASE`（`MainActivity.java:775-812`）；`startErase()` 再检查 `isBusy()`/会话状态（`819`）；`startErase` 一开始就置 `lastCycleEacsAttempted = true`（`822`），而 `startPairCheck()` 在该标记为真时拒绝再次配对（`601-605`）；`eraseOnce` 在 `startScan()` 重新扫描时才解除标记（`408`）。
   - **未发现“配置不匹配仍发送”的代码路径**；**未发现同一会话或同一扫描周期内重复发送 EACS 的正常路径**。补充离线测试专门验证了“配对时配置通过、发送前重读时配置改变 → 不发送”，以及“同一会话第二次 `eraseOnce` 被拒绝”（§6.2）。

2. **但“一次性”不是跨进程的持久化安全边界。**
   - `lastCycleEacsAttempted`、held session、`shownConfig`、日志全部只存在内存（`MainActivity.java:98, 123-127, 134`）；无 `SharedPreferences` / `onSaveInstanceState` / 文件日志。
   - 旋转和运行中 Back 已处理：Manifest 的 `configChanges`（`AndroidManifest.xml:38`）避免旋转重建；`onBackPressed()` 在 `ERASING` 或 busy 时拦截（`MainActivity.java:171-181`）。
   - **仍未解决**：系统杀进程、强制停止、“不保留活动”、后台低内存回收、或结果出来后退出再重开，会丢失“已尝试”标记、结果与日志。重开后没有任何“上次尝试”提示；若设备尚未重启，用户可重新扫描 → 配对（需屏幕验证码）→ 确认（勾选 + 输入 `ERASE`）→ 再发一次 EACS。这不是自动重复，仍需多步人工操作；但“只发一次”的保证不跨进程成立。详见 F-1。
   - 若对外承诺的是“跨重启也只允许一次”，F-1 应升级为**高**；按“每次扫描周期最多一次”的设计，它是**中**等级的持久化/提示缺口。

### 1.3 运行时主要发现

- **无明显可静态证明的崩溃路径**；未发现空指针、主线程阻塞网络/配对、未捕获的 UI 线程异常。
- 仍有 3 个中等级别状态机问题：
  - **F-2**：`finishPair` 成功路径硬编码 `cancelled=false, timedOut=false`（`MainActivity.java:655`），用户取消/看门狗超时与配对成功竞态时，可能把**已关闭的 socket** 当作 held session 设为 `PAIRED`；界面显示“已配对”，但点抹除会在重读 BasicConfig 时失败，**不会发 EACS**。
  - **F-3**：`onScanFailed` 不检查 `scanning`/`phase`（`321-329`），迟到的扫描失败回调可把正在 CONNECTING/PAIRING/ERASING/PAIRED 的状态覆盖成 IDLE，造成按钮/状态与会话不一致；极端复合竞态下可重叠操作（理论上的重复 EACS 路径，非正常流程）。
  - **F-1** 本身（一次性状态不持久化）。
- 低等级问题：PIN 弹窗在 Activity 销毁竞态下可能不完成 latch（线程泄漏，F-4）；配对失败后不强制重新扫描（F-5）；日志仅内存（F-6）；预读失败时配置区仍显示上次通过（F-7）；协议边界差异（F-8）；测试命令缺少 `-encoding UTF-8`（F-9）；内存敏感数据未清零（F-10）。

### 1.4 设备可用性与证据边界

- **本工程的 Android 传输（BLE 扫描 → L2CAP CoC PSM 0x82 → Java 协议栈）从未在真机验证**；静态审查不能确认它能扫描到、连上、完成配对或收到 EACS 状态。
- **真正发送 EACS 的 raw Android 路径没有任何公开的实机记录**：C 参考实现刻意没有触发 EACS；上游 Android 参考实现没有公开 EACS 发送记录；`nearby-recovery-eacs`/`ref-vse` 的实机成功走的是 macOS 私有 SetupKit 路径（iPad mini A17 Pro / iPadOS 18.6.2，`RESEARCH.md:66-75`）。协议消息相同，但“消息相同”不等于“本工程真机可用”。
- **上游 Android “实机验证”说法与源码注释直接矛盾**（详见 T-1）：`ref-erasetool/README.md:5`、`VALIDATION.md:24` 称 Android 客户端实机读到了 BasicConfig，但 `ref-erasetool/android/.../MainActivity.java:55-59` 明确写 BLE/L2CAP glue 未在真机运行。不能把上游 Android 的传输当作已验证证据。
- **阻断项**：在静态可证范围内**未发现阻断项**；**高**：未发现可稳定复现的确定性高危缺陷（若把跨进程“只发一次”作为硬性安全要求，F-1 升为高）。

---

## 2. 发现（按严重程度）

### 2.1 阻断

**无（仅限静态可审查范围）。**

这不等于“已通过实机验收”。在 T-1～T-9 解决前，不能对外宣称本 App 能完成真实设备的扫描/配对/EACS，也不能把“离线全绿”当作实机可用。

### 2.2 高

**未发现可稳定复现、且能静态证明会导致错误 EACS、配置不匹配发送或崩溃的高危缺陷。**

说明：F-1 若按“跨进程/重开也只发一次”的硬性要求衡量，应升级为高；按当前“单扫描周期一次”的设计，列在中等级别。F-2/F-3 是复合竞态，正常情况下不触发，且均不能绕过 `eraseOnce` 的 BasicConfig 重读门禁。

### 2.3 中

#### F-1 一次性状态、结果与日志不跨进程持久化；进程重建/重开后无“上次尝试”提示

- **证据类型**：代码事实 + 参考实现对照 + 需实机确认后果。
- **代码事实**：
  - `lastCycleEacsAttempted` 是普通字段（`MainActivity.java:134`），只在 `startScan()` 复位（`408`），在 `startErase()` 置真（`822`），在 `startPairCheck()` 检查（`601-605`）。没有 `SharedPreferences`、`onSaveInstanceState`、数据库或文件持久化。
  - held socket/session/config（`123-127`）与日志（`98`）均为内存；`onDestroy()`（`184-194`）主动关闭 socket、清空会话；重新创建 Activity 后全部丢失。
  - 旋转已被 `AndroidManifest.xml:38` 的 `configChanges` 覆盖（`orientation|screenSize|screenLayout|smallestScreenSize|keyboardHidden|uiMode`），`onBackPressed()` 在 `ERASING`/busy 时拦截（`MainActivity.java:171-181`）；因此“运行中旋转”和“运行中按 Back”不再直接销毁。
  - 但以下路径仍会销毁/重建：系统杀进程、强制停止、“不保留活动”、后台低内存回收、结果出来后按 Back 退出再重开（此时 `isBusy()` 为假，`onBackPressed` 放行）。
  - 重开后的流程：`startScan()` 会清除旧状态并允许重新配对；`startErase()` 会重新置一次标记；`eraseOnce()` 仍会重读并审计 BasicConfig（`NearbySession.java:149-153`）。也就是说，**第二次 EACS 仍需设备仍可配对、配置仍匹配、用户重新输验证码并确认 `ERASE`**；它不是自动重发，但“只发一次”已被重置。
- **参考实现支持/对比**：
  - 参考 C 与 Windows GUI 的 held session 同样是进程内状态（`ref-erasetool/src/windows_gui.c:281-357`）；`nearby-recovery-eacs/src/nearby_eacs.m:17,63,69` 的 `eacsSent` 也是单次运行内标志。因此“无持久化”并非本实现独有。
  - 但参考 Windows GUI 的“未确认/未知后不要重试”是操作员责任；本 App 若在文档/界面承诺“唯一一次”，就应说明该承诺只在单次运行内成立。
- **需实机确认**：
  - 一次 EACS 尚未处理完时再发一次会发生什么（设备状态机处于 EACS/CleanupAndReboot，可能忽略、拒绝或产生未知行为）；
  - EACSFailed/UNKNOWN 后设备多久仍可被配对、是否保持广播；
  - 设备端是否会对同一会话/重复事件做幂等保护（目前无公开数据）。
- **影响**：在“结果未知”场景下，用户离开再回来可能看不到上次结果；若设备未重启，存在再次发送 EACS 的人工路径。
- **建议**：
  - 在 `SharedPreferences`（或 `onSaveInstanceState` + 本地文件）记录“最近一次 EACS 尝试”：目标地址/时间/结果/是否未知；重开时明确提示并要求用户确认设备状态；
  - 对 `UNKNOWN`/`FAILED` 后的新尝试增加显式冷却/二次确认，或要求先确认“设备未重启/未擦除”；
  - 若要严格做到“跨进程一次”，在用户显式“清除记录”前阻止配对/抹除；
  - 结果结束后不要只靠一次性弹窗，状态栏/摘要应保留“上次结果”。
- **严重度说明**：按“单次扫描周期最多一次”的设计为**中**；若产品承诺跨重启只发一次，则为**高**。

#### F-2 `finishPair` 成功路径忽略取消/超时标志，取消/超时竞态可产生“PAIRED + 已关闭 socket”

- **证据类型**：代码事实（竞态）；参考实现无对应问题；影响可静态推导。
- **代码事实**：
  - 配对成功路径：`pairWorker()` 在 `pairAndReadConfig()` 返回后，无条件 `mainHandler.post(() -> finishPair(..., null, false, false))`（`MainActivity.java:651-655`）。
  - 异常路径才会捕获 `operationCancelled` / `watchdogFired`（`656-661`）。
  - `finishPair()` 的 `if (cancelled || timedOut)`（`675-693`）注释声称“取消/超时优先”，但该分支只对异常路径生效；成功路径永远以 `cancelled=false, timedOut=false` 进入 `result != null` 分支（`695-707`），设置 `heldSocket = socket`、`sessionHeld = true`、`phase = PAIRED`。
  - 竞态触发：用户在配对即将完成时点“取消当前操作”（`cancelOrDisconnect()`，`930-941`：置 `operationCancelled=true` 并 `closeQuietly(operationSocket)`）或看门狗 180 秒超时（`1094-1106`：`watchdogFired=true` 并关闭 `operationSocket`）。若 `pairAndReadConfig()` 已返回成功、但主线程还没执行 `finishPair`，`finishPair` 会把**已被关闭的 socket** 当作 held session。
  - 结果：UI 显示“已配对 / 配置校验通过，会话保持中”，`eraseButton` 可用；但 socket 已死。用户点抹除时，`eraseOnce()` 会在重读 BasicConfig 时抛异常（`attempted=false`），`finishErase` 显示“抹除前检查失败，未发送抹除命令”（`900-915`）——**不会发送 EACS**。
  - 若看门狗主线程 runnable 在 `finishPair` 之后才执行，`operationSocket` 已被置空，`closeQuietly(null)` 不会关闭 held socket；日志会误报“操作等待超时”，但阶段仍是 PAIRED，会话实际可能存活。
- **参考实现支持/对比**：参考 C 的配对是阻塞式单线程流程，取消通过关闭流使读失败；不存在“成功回调与取消标志并发”的 UI 层。上游 Android 的 `runCheck` 在 `finally` 关闭 socket，且 `sessionActive` 标志会阻止并发，但也有“配对成功后 socket 交给 held”的近似竞态（见 `ref-erasetool/android/.../MainActivity.java:397-421`）；本实现多了看门狗与取消按钮，因此更容易触发。
- **需实机确认**：BLE 连接关闭后 `pairAndReadConfig()` 是否还可能在极短时间内返回成功（取决于 Android 栈与设备时序）；静态只能确认“若返回成功，标志会被忽略”。
- **影响**：界面与实际会话不一致；用户以为已取消/超时却显示已配对；点抹除必然失败（安全，但体验/状态错误）。不导致错误 EACS。
- **建议**：在成功路径也传入捕获的 `operationCancelled`/`watchdogFired`；在 `finishPair` 开头检查 `phase` 是否仍为 `CONNECTING`/`PAIRING`，并给每次操作分配递增 token；若 socket 已关闭/标志为真，走取消/超时分支并关闭。
- **严重度**：**中**（窄竞态；不绕过配置门禁）。

#### F-3 `onScanFailed` 无 `scanning`/`phase` 守卫，迟到回调可覆盖正在进行的操作状态

- **证据类型**：代码事实 + 理论复合路径；需实机确认 Android 回调时序。
- **代码事实**：
  - `onScanFailed()`（`MainActivity.java:321-329`）只检查 `destroyed`，随后无条件 `scanning = false` 并 `setState(Phase.IDLE, "扫描失败", ...)`；没有检查当前是否仍在 `SCANNING`，也没有检查 `isBusy()` 或 `sessionHeld`。
  - 对比 `onScanResult()` 的 UI 更新在 `mainHandler.post` 内检查 `destroyed || !scanning`（`343-344`），`onScanFailed` 没有等价守卫。
  - `startPairCheck()` 在开始连接前会 `stopScanInternal()`（`609`）；若此前/同时系统投递了 `onScanFailed`，回调可在 `CONNECTING`/`PAIRING` 期间把 `phase` 改成 `IDLE`：
    - `isBusy()` 变假，`pairButton`/`scanButton` 可能重新可用；
    - 用户可启动第二次配对；第一个 worker 的 `finishPair` 仍会运行并覆盖 `operationSocket`/`heldSession`/`phase`（`665-707`）；
    - 极端复合时序（第二次配对恰好在第一次抹除期间完成、其 `finishPair` 把 `phase` 改回 `PAIRED` 并替换 held session）理论上可让用户再次确认并发送第二次 EACS。该路径需要**晚到的 onScanFailed + 重叠配对 + 用户在极短窗口内的多次操作**，不是正常流程，静态无法证明可达性。
  - 若 `onScanFailed` 在 `PAIRED`/`ERASING` 期间到达，也会把状态改为“扫描失败/IDLE”，造成界面与会话不一致；`eraseButton` 因 `phase != PAIRED` 被禁用，但若确认对话框已打开，`startErase()` 只检查 `isBusy()`/`sessionHeld`/`heldSocket`（`819`），不会检查 `phase == PAIRED`；`eraseOnce` 仍会重读配置，故不会在配置不匹配时发送。
- **参考实现支持/对比**：参考 C/上游 Android 没有 Android `ScanCallback` 状态机，无法直接对照；这是本 App 的运行时编排问题。
- **需实机确认**：Android 各厂商栈在 `stopScan()` 之后是否还会投递 `onScanFailed`，以及投递时序；`onScanFailed` 是否可能在已有结果后因内部错误到达。
- **影响**：界面/会话状态不一致；可造成重叠配对与资源泄漏；理论上存在重复 EACS 的复合路径，但正常流程无此问题。
- **建议**：`onScanFailed` 只在 `scanning && phase == Phase.SCANNING` 时处理；引入 `operationGeneration` token，在 `finishPair`/`finishErase` 校验；`startErase` 增加 `phase == Phase.PAIRED` 检查；在进入 ERASING 后忽略扫描回调。
- **严重度**：**中**（回调竞态；需复合条件）。

### 2.4 低

#### F-4 PIN 弹窗在 Activity 销毁竞态下可能不完成 latch（线程泄漏）

- **证据类型**：代码事实；触发条件已因本次修改收窄。
- **代码事实**：
  - `requestPinBlocking()` 先检查 `destroyed`，创建 `PinPrompt`，设置 `activePinPrompt`，再 `mainHandler.post(() -> showPinDialog(prompt))`，最后在 `prompt.await()` 阻塞（`MainActivity.java:967-975`）。
  - `showPinDialog()` 开头 `if (destroyed || prompt.isDone()) return;`（`978`）——如果 `destroyed` 为真且 `prompt` 尚未完成，它直接返回，**不调用 `prompt.complete(null)`**；`cancelPinPrompt()`（`1053-1066`）只在 `activePinPrompt != null` 时完成 latch。
  - 极窄竞态：worker 通过 `destroyed` 检查后、尚未设置 `activePinPrompt` 时，主线程执行 `onDestroy()` → `cancelPinPrompt()` 看到 `null`；随后 worker 设置 `activePinPrompt` 并 post；`showPinDialog` 看到 `destroyed` 直接返回；worker 永久阻塞在 `prompt.await()`（`1077-1085`），非 daemon 线程泄漏。
  - 当前 `onBackPressed` 在 busy 时拦截（`171-181`）、旋转由 `configChanges` 保留 Activity，因此正常用户操作已不会触发 `onDestroy` 于配对中；但系统回收/“不保留活动”/后台销毁仍可能触发。进程被杀则线程随进程结束，无实际影响。
- **参考实现支持/对比**：上游 Android 的 PIN 对话框在 `lock.wait()` 中等待（`ref-erasetool/android/.../MainActivity.java:495-521`），未处理 Activity 销毁；同样存在类似风险。参考 C 的 prompt 是终端/阻塞式。
- **需实机确认**：在低内存/后台销毁场景下是否真的会观察到线程泄漏；无 UI 崩溃，仅资源泄漏。
- **影响**：Worker 线程与 socket/会话引用泄漏；Activity 已销毁，用户无感；极端情况下影响进程退出。
- **建议**：`showPinDialog` 在 `destroyed` 分支调用 `prompt.complete(null)`；`requestPinBlocking` 在 post 前再次检查 `destroyed`；`onDestroy` 主动中断 worker/取消 latch。
- **严重度**：**低**。

#### F-5 配对失败（错码/配置不匹配/超时）后不强制重新扫描，Pair 按钮仍可用

- **证据类型**：代码事实 + 参考文档对照。
- **代码事实**：
  - 配对失败后 `phase=FAILED`，`sessionHeld=false`，`lastCycleEacsAttempted` 仍为 false；`updateUi()` 只在 `busy`/`sessionHeld`/`lastCycleEacsAttempted`/`DONE`/`UNKNOWN` 时禁用 `pairButton`（`MainActivity.java:1135-1167`，`1146-1147`），因此 `pairButton` 仍可用。
  - `startPairCheck()` 只要求 `selectedDevice != null`（`599-605`），继续使用上次扫描得到的 `BluetoothDevice` 对象；`selectedDevice` 不会在失败后失效。
  - `ref-erasetool/README.md:18` 指出 BLE 地址会在广播突发间轮换，建议在同一个扫描会话内连接；失败后应重新扫描。
- **参考实现支持/对比**：参考 macOS/Windows 客户端在连接失败后通常要求重新扫描；上游 Android 的 `startCheck` 同样允许在失败后再次点击（其 `finally` 释放 socket），但未强制重扫。
- **需实机确认**：地址轮换周期；失败后立即重试是否常失败；设备限流窗口。
- **影响**：用户可能用已轮换的旧地址反复重试，触发设备限流或浪费配对码；不会导致错误 EACS（每次仍走完整门禁）。
- **建议**：配对失败/超时/错码后清空 `selectedDevice` 或禁用 Pair 直到重新扫描；UI 已提示“重新扫描后尽快配对”，但按钮状态未对齐。
- **严重度**：**低**。

#### F-6 日志与结果只在内存，退出/进程死亡即丢失

- **证据类型**：代码事实。
- **代码事实**：
  - `logLines` 为内存 `ArrayList`（`MainActivity.java:98`），最多 350 行（`1203`）；`copyLog()` 仅放入剪贴板（`1212-1227`）；无文件/持久化。
  - 结果通过一次性 `AlertDialog`（`919-926`）与内存状态展示；Activity 重建/进程死亡后丢失。
  - 对 `UNKNOWN` 场景，`finishErase` 建议“记录日志”（`882-884`），但日志不落盘。
- **参考实现支持/对比**：参考 C 的 macOS GUI/CLI 有终端日志；Windows GUI 也是内存日志；不构成本实现独有的协议问题。README 已声明“日志仅内存、含地址需脱敏”，属于有意识取舍。
- **需实机确认**：无（纯运行时行为）。
- **影响**：现场取证/复盘困难；用户可能在看到“结果未知”后未复制日志就离开。
- **建议**：对 EACS 尝试/结果增加可选本地文件日志（明确含地址与隐私提示）；或在结果弹窗中提供“保存/复制日志”入口；`onSaveInstanceState` 至少保留结果摘要（注意不要把验证码写入状态）。
- **严重度**：**低**（与 F-1 相关；不改变 EACS 发送逻辑）。

#### F-7 抹除前重读失败时，配置区可能仍显示“✓ 配置校验通过”

- **证据类型**：代码事实。
- **代码事实**：
  - 配置区由 `shownConfig` 驱动（`MainActivity.java:1177-1194`）；`shownConfig` 只在 `pairAndReadConfig` 的配对配置和每次 `onConfig` 回调时更新（`MainActivity.java:642-649`；`NearbySession.java:286-291`）。
  - `eraseOnce()` 在发送前重读配置；若重读过程因断线/超时**在收到响应前失败**，不会触发 `onConfig`，`shownConfig` 仍是配对时通过的旧配置，`auditBadge` 仍显示“✓ 配置校验通过”；`finishErase` 同时显示“抹除前检查失败，未发送抹除命令”（`900-915`）。
  - 若重读收到**不匹配**配置，会先触发 `onConfig`，配置区会显示未通过；这点正确。
- **参考实现支持/对比**：参考 CLI 在失败时不会把旧 profile 当成本次结果；本实现只是显示层未标记过期。
- **需实机确认**：无。
- **影响**：轻微误导；不会发送 EACS。
- **建议**：`startErase()` 时把配置区标记为“正在复核/已过期”，或 `finishErase` 失败时清除/灰化旧配置。
- **严重度**：**低**。

#### F-8 协议/边界差异（均未发现真实设备流量会触发）

以下为对照参考 C / 上游 Android 发现的宽松或严格差异；**无一项构成静态可证的拒连/拒配路径**：

| # | 差异 | 本实现（代码事实） | 参考 | 评估 |
| --- | --- | --- | --- | --- |
| 1 | 加密阶段对 PS_CONFIG(8) 的处理 | `readEncrypted()` 只跳过 NOOP(1)（`NearbySession.java:338-346`） | `recovery_session_receive()` 跳过 1 和 8（`ref-erasetool/src/session.c:34-38`） | 若设备在配对完成后仍发 8，Android 会报未知帧；参考真机记录未见。待实机。 |
| 2 | 错误帧判定时机 | `hasError()` 在检查 `type`/`xid`/`event` 之前，任何 `_ec`/`_em` 都立即失败（`NearbySession.java:182,278,367-369`） | BasicConfig 只对匹配事务的响应解码；EACS 等待状态事件时错误帧被忽略，最终可能 UNKNOWN（`recovery.c:64-82,123-145`） | 更保守；若出现无关错误帧会提前终止。真实设备正常流程未见。 |
| 3 | 未预期 EACS 状态 | 返回 `UNKNOWN`（`NearbySession.java:203-204`） | 任何非 Success 状态一律 `REPORTED_FAILURE`（`recovery.c:137-139`） | 更保守；不重试。 |
| 4 | 版本字段类型 | `BasicConfig.auditReasons()` 接受任何 `Number` 且 `longValue()==2`（`BasicConfig.java:51-54`） | 参考要求 `OP_INTEGER`（`recovery.c:75-77`） | 浮点 `2.0`/`2.9` 也会通过；真实设备返回整数 2。仅畸形/异常设备相关。 |
| 5 | 重复字符串键 | OPACK 解码用 `LinkedHashMap.put`，后写覆盖先写（`Opack.java:257-279`）；`BasicConfig.stringKeyed` 保留最终值 | `recovery_dictionary_get` 返回第一个匹配键（`opack_decode.c:91-98`） | 仅在设备发送重复键时不同；真实设备不会。 |
| 6 | 空 TLV 7（配对错误） | 只要出现类型 7 即报错（`NearbySession.java:316-317`） | `pairing.c:21-23` 要求 `error_result>=0 && !error.size` 才视为无错误（空 TLV 7 被当作无错） | 仅畸形设备；Android 更严格。 |
| 7 | 帧长度上限 | 1 MiB（`FrameCodec.java:21`） | 256 KiB（`ref-erasetool/src/framing.h:4`） | 更宽松；实际消息 < 1 KiB。 |
| 8 | OPACK 深度/浮点 | 深度 32；支持并缓存 float/double（`Opack.java:24-27,204-215`） | 深度 16；参考 C 不支持 float 标签（`opack_decode.c:23,30-38`）；上游 Java 支持并缓存浮点（`OpackCodec.java:153-154`） | 与上游 Java 一致；比参考 C 宽松。 |
| 9 | SRP salt 长度 | 仅要求非空（`Srp.java:76`） | 要求 ≤ 64（`srp.c:56`） | 更宽松；真实 salt 16 字节。 |
| 10 | nonce 溢出 | 回绕（`Crypto.java:119-126`，自测也验证回绕） | 溢出即失败（`session.c:6-9,29,45`） | 2^96 帧不可达；低。 |
| 11 | 配对错误码映射 | 1–7 映射与上游一致（`NearbySession.java:383-396`） | 上游 `NearbyRecoverySession.java:327-337` | 一致。 |
| 12 | Pairing 响应帧 | Android 只接受 `FRAME_PS_NEXT(3)`（`NearbySession.java:302-325`） | 参考 `pairing.c:9-31` 只解码 type 3；`ref-out/SKConnection.mm:4215-4228` 以 `start?2:3` 发送 M2/M4 | 一致；上游同。 |
| 13 | 加密阶段 no-pair-verify | 配对后直接用 `ClientEncrypt-main`/`ServerEncrypt-main` 打开 main 流（`NearbySession.java:252-259`） | 参考 C/上游一致；`ref-out/SKConnection.mm:3714-3728` 由 `openStreamWithName:@"main"` 直接打开 | 一致，非缺陷。 |
| 14 | 未检查 NeRDSupportsErase / NeRDEraseEnabled | 只展示不入闸（`BasicConfig.java:41-68`） | 参考 gate 同样不检查（`recovery.c:107-110`）；研究实机两者均 false（`RESEARCH.md:69`） | 刻意与参考一致；策略问题见 T-4。 |

#### F-9 自测头部编译命令缺少 `-encoding UTF-8`（GBK 默认 JDK 17 下编译失败）

- **证据类型**：代码事实（已复现）。
- **现象**：`tools/ProtocolSelfTest.java:36-38` 给出 `javac -d out ...`，未指定源码编码。本机 JDK 17 默认 `file.encoding=GBK`（`user.language=zh`），按头部命令编译会报“编码 GBK 的不可映射字符”，失败；必须加 `-encoding UTF-8`（并用 `-Dfile.encoding=UTF-8` 运行以正确输出中文）。
- **说明**：这是测试/文档可移植性问题，不是 app 缺陷；Gradle 构建有 `gradle.properties:1` 的 `-Dfile.encoding=UTF-8`，APK 已构建。
- **建议**：把自测头部命令改为 `javac -encoding UTF-8 -d out ...`；README/PROTOCOL 同步。
- **严重度**：**低**。

#### F-10 内存中的 PIN / 会话密钥无法可靠清零

- **证据类型**：代码事实 + 参考实现对比。
- **代码事实**：
  - `Srp.ClientKeys.wipe()` 只清零 `sharedSecret`（`Srp.java:61-64`），`NearbySession` 在 HKDF 后调用 `keys.wipe()`（`NearbySession.java:256`）；`clientPublicA`、`clientProof`、`expectedServerProof` 留在对象中。
  - `StreamCipher` 的 `encryptKey`/`decryptKey` 在会话结束后随对象 GC，但无显式清零（`NearbySession.java:92-102`；`finishErase`/`closeHeldSession` 只丢引用）。
  - PIN 是 Java `String`（`NearbySession.java:225-227`；`PinPrompt.value`，`MainActivity.java:1067-1090`），无法覆写；虽然不写日志、不落盘、不保存（`showPinDialog` 提示与代码一致），但会留在堆中直到 GC。
- **参考实现支持/对比**：参考 C 使用 `recovery_zero()` 清零 code/session key（如 `pairing.c:47,56`、`session_keys.c:17`）；Java 无法完全等价。
- **需实机确认**：无（内存取证不在本 App 威胁模型内）。
- **影响**：本地内存转储/调试可获取临时密钥或 PIN；对一次性 EACS 门禁与设备协议无影响。普通 Android 应用威胁模型下可接受，但应明确记录。
- **建议**：会话结束显式 `Arrays.fill` 密钥字节；`Srp` 内部清零临时数组；文档说明 Java 字符串限制；避免在异常/日志中打印。
- **严重度**：**低**。

### 2.5 待实机确认

以下问题**不能靠静态审查或离线测试解决**：

#### T-1 上游 Android “实机验证”说法与源码注释矛盾（证据本身不确定）

- `ref-erasetool/README.md:5`：“All three have been run against a real iPhone and the pairing and status-check parts work end to end.”
- `ref-erasetool/VALIDATION.md:24`：“The same BasicConfig read, independently, from the Android client.”
- 但 `ref-erasetool/android/app/src/main/java/com/recoverycli/MainActivity.java:55-59`：“UNVERIFIED: ... The BLE/L2CAP glue in this file has not been run against real hardware yet.”
- 同一 README 也承认 Windows 未在硬件上验证（`README.md:25-26`），与“all three”矛盾。
- **结论**：不能把“上游 Android 客户端已实机验证”当作既定事实。可以确定的是：上游 macOS 的 L2CAP CoC PSM 0x82 路径有实机验证记录（`macos_transport.m:39-42,51-56`；`VALIDATION.md:19-24`），上游 Android 的协议逻辑与 macOS 一致。**Android 的 BLE/L2CAP 实现（无论上游还是本工程）应统一标为待实机确认。** 建议最终 README/PROTOCOL 把“上游 Android 实机验证”改为“文档声称与源码注释冲突，未定论”。

#### T-2 本工程 Android 传输层（扫描 + L2CAP CoC PSM 0x82 + 流读写）

- 代码事实：`MainActivity.java:332-383` 扫描过滤，`627` `createInsecureL2capChannel(0x82)`，`631` `connect()`，`637-650` 使用 socket 流。
- 参考支持：PSM 0x82 与 macOS `openL2CAPChannel:0x82`、Windows `recovery_l2cap_connect_request(...,0x82,...)`、`ref-out/SKSetupServer.mm:821`（listen PSM 130）一致；macOS 路径已实机验证。
- **待确认**：不同 Android 手机/系统（API 29–36、各 OEM 蓝牙栈）是否支持 L2CAP CoC 连接、MTU/分段（M3 帧约 500 字节、BasicConfig 约 200 字节）、`BluetoothSocket` 流读写与 `close()` 行为、坐标轮换时序、扫描在息屏/后台的稳定性。静态只能证明“调用方式与 macOS 参考一致”。

#### T-3 Android 12+ `neverForLocation` 与广播发现

- 代码事实：`AndroidManifest.xml:4-7` 声明 `BLUETOOTH_SCAN` + `neverForLocation`；`MainActivity.java:365-383` 要求 `0x0F` + 长度 ≥3 + `0x25` + 高标志位时长度 ≥5。
- 参考支持：与 `ref-erasetool/src/advertisement.c:3-29`、`ref-out/SKSetupServer.mm:1040-1055` 的 Apple Nearby Action（setupType 1 → 0x25，flags 0x40/0xC0）一致；AOSP `getManufacturerSpecificData(0x004C)` 会剥掉 2 字节 company ID（本实现同时兼容未剥的情况）。
- 风险分析：Android 官方文档提示 `neverForLocation` 可能过滤部分 BLE 信标；AOSP 已知过滤规则针对 iBeacon（`4C 00 02`）与 Eddystone（`FEAA`）等“位置信标”，而 Apple Nearby Action 是 `4C 00 0F 25`，**按 AOSP 规则不应命中**；但 OEM 实现可能有差异，且 Android 10/11 仍需定位开关。
- **待确认**：Android 12–16 真机能否收到该广播；部分厂商是否仍要求定位权限/开启定位；`neverForLocation` 是否影响该广播。若发现被过滤，需改为声明位置权限（并承担权限/商店政策代价）。

#### T-4 真机协议互操作与 EACS=false 语义

- 事实：参考 C 的配对 + BasicConfig 已在真机验证；参考 C 的 EACS 从未触发（`ref-erasetool/README.md:22-24`；`VALIDATION.md:26-28`）；上游 Android 无公开 EACS 实机记录；`nearby-recovery-eacs` 的实机成功是 macOS 私有 SetupKit 路径（iPad mini A17 Pro / iPadOS 18.6.2，`RESEARCH.md:66-75`）。
- 为什么 `NeRDSupportsEACS=false` 仍发送：参考 C 的审阅 gate（`recovery.c:107-110`）与 `nearby_eacs.m:19-21` 都要求在 `EACS=false` 的 RecoveryMenu profile 下发送；`RESEARCH.md:21-54` 分析 18.6.2 的 `beginTapToSetup` 固件固定写 false，但服务端处理 `NeRDCommandEACS` 时并不以该标志拦截，并记录了一例成功。`NeRDEraseEnabled` 也未被参考 gate 检查，且在实机上为 false。
- **待确认**：
  - 本工程的 raw 配对 + BasicConfig + EACS 在目标 iPhone/iPad 的具体型号/iOS 版本上是否被接受、是否返回 `NeRDStateEACSSuccess`；
  - 是否还需要 `SKSetupClient` 的其他 setup step（`SKSetupClient.mm:205-236`：BasicConfig 之后按 `skipWifi` 决定是否 WiFi step；研究客户端 `skipWifi=YES` 且只跑 BasicConfig 即成功，说明大概率不需要；但本工程未实机验证）；
  - 目标固件若改为 `NeRDSupportsEACS=true`/`version!=2`，本 App 会因审阅 profile 不匹配而拒绝（安全地不发），这是兼容性策略而非协议错误；
  - `NeRDSupportsErase`/`NeRDEraseEnabled` 到底代表什么、是否应与 EACS 一起作为放行条件，静态无法判定；当前与参考一致。

#### T-5 EACS 成功后的真实行为

- `NeRDStateEACSSuccess` 只表示 `Mobile_Obliterate(MarkStart)` 等标记阶段成功（`RESEARCH.md:35-54`）；是否最终完成擦除、是否保留原系统版本、重启后进入激活锁/桌面、不同机型差异，均需实机观察。
- 本 App 在收到 Success 后立即关闭 socket（`MainActivity.java:848-897`）；参考 C 也在收到状态后结束。研究记录显示即使回送消息失败，设备仍会进入 `ProceedToNextUpdateStep`→重启；但“立即关连接”对特定固件是否有影响，需实机确认。
- 一次成功不等于可重复；不同 iOS 版本/机型可能有不同结果。

#### T-6 重复 EACS 的设备端后果

- 若用户在 `UNKNOWN`/`FAILED` 后重试（本 App 在重开后不阻止），或在 EACS 处理中再发一次，设备状态机会如何反应（忽略、失败、重启循环、未定义），没有公开数据。
- 这也是 F-1/F-3 需要谨慎对待的原因：静态只能证明 App 侧正常路径不重发，不能证明“重发无害”。

#### T-7 真实设备扫码/限流/验证码时序

- 6 位码在设备屏幕上的有效窗口、连接失败后的刷新、错误次数限流（`ref-erasetool/README.md:11`、`nearby_eacs.m:160-167` 的 throttle 处理）、180 秒配对超时与 120 秒抹除超时是否合适，均需真机观察。本 App 不自动重试、不自动选择设备，设计方向正确。

#### T-8 固件相关的 OPACK/消息扩展

- 本实现支持的 OPACK 标签与参考/上游一致（含浮点）；若特定固件在 BasicConfig/状态消息中使用未支持的标签（0x05/0x06/UUID/date 等）、在加密阶段发送 PS_CONFIG(8) 或额外帧，静态无法覆盖（F-8 #1/#8）。
- 真实设备在配对阶段是否发送除 TLV 0/2/3/4/6/7/0x13/27 之外的字段、PS_CONFIG 内容是否影响 PIN 类型，本实现按参考“忽略未知字段”处理；上游真机验证支持这种宽松处理，但未覆盖所有固件。

#### T-9 各 Android 版本/OEM 的权限与生命周期

- Android 10/11：FINE_LOCATION + 定位开关；Android 12+：SCAN/CONNECT + `neverForLocation`；MIUI/ColorOS/HarmonyOS 等对后台扫描、L2CAP、权限弹窗的差异；息屏/后台/低内存时 Activity 被回收（F-1/F-4）。均需真机验证。

---

## 3. 协议逐项核对

> 结论：**全部与参考实现一致**；未发现会导致真实设备必然拒绝或会话失败的协议差异。详细差异见 F-8。

| 项目 | 本实现（代码事实） | 参考依据 | 结论 |
| --- | --- | --- | --- |
| 广播发现 | `MainActivity.java:332-383`：`getManufacturerSpecificData(0x004C)`，`0x0F`/`0x25`，高标志位时 `len>=5`；兼容数据含 company ID | `advertisement.c:3-29`；`ref-out/SKSetupServer.mm:1039-1055`；`README.md:17-19` | 一致；Android 12+ 过滤见 T-3 |
| L2CAP PSM | `NearbySession.java:28`；`MainActivity.java:627` `createInsecureL2capChannel(0x82)` | `macos_transport.m:39-42,51-56`；`windows_channel.c:118`；`SKSetupServer.mm:821`；`SKConnection.mm:4336-4347` | 一致；Android 传输待实机（T-2） |
| 帧头 | 1 字节 type + 24 位大端长度（`FrameCodec.java:42-64`） | `framing.c:5-30`；`SKConnection.mm:1590-1602` | 一致；独立字节验证通过 |
| M1 | TLV `0=0, 6=1, 0x13=0x10`，帧 type 2，`{"_pd": TLV}`（`NearbySession.java:211-216,296-300`） | `pairing.c:39-40`、`framing.c:31-40`；`SKConnection.mm:4215-4228`（`start?2:3`） | 一致；独立字节验证通过 |
| M2 | 期望状态 2、salt(2)、B(3)；跳过 NOOP(1)/PS_CONFIG(8)（`NearbySession.java:218-223,302-325`） | `pairing.c:9-31,42-43`；上游 `NearbyRecoverySession.java:235-255` | 一致 |
| M3 | 状态 3、A(3)、client proof(4)，帧 type 3（`NearbySession.java:237-241`） | `pairing.c:48-50`；上游 `157-161` | 一致 |
| M4 | 状态 4、server proof(4)、长度 64、常量时间比较（`NearbySession.java:243-250`） | `pairing.c:52-53`；`srp.c:119-126`；上游 `163-165` | 一致 |
| SRP-3072 | RFC5054 3072 位 N、g=5；`a = seed32 + 3072`；`k=SHA512(N‖pad384(g))`；`u=SHA512(pad384(A)‖pad384(B))`；`x=SHA512(salt‖SHA512("Pair-Setup:"+code))`；`S=(B-k·g^x)^(a+u·x) mod N`；`K=SHA512(min(S))`；`M1=SHA512((SHA512(N)⊕SHA512(5))‖SHA512("Pair-Setup")‖salt‖A‖B‖K)`；`M2=SHA512(A‖M1‖K)`（`Srp.java:17-115`） | `srp.c:9-126`；`srp_group.h`；上游 `CryptoUtils.java:65-98` | 一致；N 字节完全相同；独立 Python 复算 A/M1/M2/K 命中硬编码向量 |
| HKDF | SHA-512、空 salt=64 零、info 严格 18 字节 `ClientEncrypt-main`/`ServerEncrypt-main`、输出 32 字节（`Crypto.java:52-83`；`NearbySession.java:252-257`） | `session_keys.c:7-12`；`crypto.c:66-92`；`ref-out/CUPairingSession.mm:297-323,389-397`（`ClientEncrypt-%@`/`ServerEncrypt-%@`，name=main） | 一致；独立向量命中 |
| AEAD | IETF ChaCha20-Poly1305；AAD=4 字节帧头；nonce 12 字节全零 + 小端递增；tag 16 字节附在密文后；帧头长度=明文+16（`Crypto.java:89-126`；`NearbySession.java:327-359`） | `aead.c:11-43`；`session.c:19-51`；`ref-out/SKConnection.mm:654-715,1760-1812` | 一致；纯 Python RFC 8439 与 JCE 输出逐字节一致 |
| OPACK | 标签 1/2/4、0x07–0x2F、0x30–0x33、0x35/0x36、0x40–0x64、0x70–0x94、0xA0–0xC4、0xD0–0xEF；UID 缓存：扩展整数、非空字符串、data≥2、浮点，最多 256（`Opack.java`） | `opack.c`；`opack_decode.c:22-82`；上游 `OpackCodec.java:134-239` | 已用标签与缓存顺序一致；边界差异见 F-8 #5/#8 |
| BasicConfig 请求 | `{1:2, 2:{NeRDVersionKey:2, NeRDSupportsMessaging:true, NeRDSupportsOOBMessaging:true}, 3:"_bsCf", 4:xid}`（`NearbySession.java:262-274`） | `recovery.c:16-25`；`ref-out/SKConnection.mm:1899-1907`；`SKStepBasicConfigClient.mm:73` | 一致；独立字节逐字节一致 |
| BasicConfig 响应 | 匹配 `type==3 && id==xid`；`_ec`/`_em` 视为错误；body 字典按字符串键提取；审计 5 字段 | `recovery.c:64-82`；`SKConnection.mm:1674-1722`；`SKStepBasicConfigServer.mm:22-50` | 一致；边界见 F-8 #2/#4/#5 |
| 配置门禁 | `NeRDIntent=NeRDIntentRecoveryMenu`、`NeRDVersionKey=2`、`NeRDSupportsMessaging=true`、`NeRDSupportsOOBMessaging=true`、`NeRDSupportsEACS=false`；`NeRDSupportsErase`/`NeRDEraseEnabled` 只展示（`BasicConfig.java:41-68`） | `recovery.c:74-81,107-110`；上游 `NearbyRecoverySession.java:51-62`；`nearby_eacs.m:19-21`；`RESEARCH.md:69` | 一致；语义见 T-4 |
| EACS 事件 | `{1:1, 2:{NeRDCommand:"NeRDCommandEACS"}, 3:"osrEventID", 4:xid}`（`NearbySession.java:155-162`） | `recovery.c:99-106`；`nearby_eacs.m:22-24,74`；`SKConnection.mm:2361-2391` | 一致；独立字节一致 |
| EACS 等待/结果 | 64 帧上限；`_ec`/`_em`→FAILURE；`type==1`、`event=="osrEventID"`、`NeRDState` 字符串；Success/Failed/其它→UNKNOWN；不重试（`NearbySession.java:174-207`） | `recovery.c:123-145`；`nearby_eacs.m:185-197`；`ref-vse/ios/Sources/SKErase.m:203-219` | 一致；未知状态更保守（F-8 #3） |
| XID | 随机 31 位起点，逐次 +1；EACS xid = 发送前 BasicConfig xid + 1（`NearbySession.java:107,118,361-365,263,155`） | `recovery.c:111-118`（transaction+1）；`windows_cli.c:112-118` | 一致；补充测试实测 |
| 无 Pair-Verify | 配对后直接 HKDF 打开 main 流 | `pairing.c`；`SKConnection.mm:3714-3728`（`openStreamWithName:@"main"`）；`CUPairingSession.mm:297-323` | 一致，非缺陷 |
| 配对错误 | TLV 7 → 1–7 码映射（`NearbySession.java:316-317,383-396`） | 上游 `NearbyRecoverySession.java:327-337`；`pairing.c:21` | 一致 |

---

## 4. MainActivity 运行时路径核对

| 路径 | 代码位置 | 结论/发现 |
| --- | --- | --- |
| 扫描过滤 | `332-383` | 逻辑与参考一致；`getManufacturerSpecificData(0x004C)` 依赖 AOSP 剥 company ID；`neverForLocation` 需真机确认（T-3） |
| L2CAP PSM 0x82 | `28`、`627`、`631` | 与参考/macOS 一致；Android 栈未验证（T-2） |
| 连接/超时 | `75-76`、`617`、`829`、`1094-1106` | 配对 180s、抹除 120s；看门狗置 `watchdogFired` 并关 `operationSocket`；配对取消/超时与成功竞态见 F-2 |
| 取消 | `930-949`、`171-181`、`1027-1032` | 配对中可取消并关 socket；PIN 取消现在会置 `operationCancelled`（已修复旧版“失败”文案）；ERASING 中禁用取消按钮与 Back；PAIRING/CONNECTING 中 Back 被拦截；无 EACS 取消路径 |
| 销毁 | `184-194`、`AndroidManifest.xml:38` | 关闭 socket/prompt/watchdog；旋转不再重建；系统杀进程/“不保留活动”仍丢状态（F-1）；PIN 销毁竞态见 F-4 |
| 会话保持 | `698-706`、`951-963`、`571-595` | 配对通过后保持 socket/session/config；切换目标/重新扫描/断开/抹除后清理；配置只在 `eraseOnce` 重读时使用 |
| 确认 | `741-816` | 需会话通过审计 + 勾选 + 大写 `ERASE`；双击由 `startErase` 的 `isBusy` 与 `eacsAttempted` 拦截；Back 仅关对话框、不发送 |
| 重读 BasicConfig | `NearbySession.java:149-153`；`MainActivity.java:818-830` | 发送前强制新 xid 重读并审计；成功/不匹配/错误/超时均有测试（§6） |
| 配置不匹配 | `NearbySession.java:150-153`；`BasicConfig.java:41-68` | 直接 `NOT_SENT`；测试验证；不会发送 |
| 重复点击/重复调用 | `MainActivity.java:819`、`NearbySession.java:145-147,165`、`MainActivity.java:822,601-605` | 库层 + UI 双层保护；补充测试验证同会话第二次调用被拒；一扫描周期内不能再配对 |
| 取消/超时后不重发 | `NearbySession.java:166-207` | 写失败/断线/超时/未知状态均不重试、不发兜底；`eraseAttempted` 保持真；UI 丢弃会话 |
| 旋转/后台 | `AndroidManifest.xml:38`、`MainActivity.java:171-181,184-194` | 旋转/运行中 Back 已保护；后台进程被杀/重开丢状态与结果（F-1）；无前台服务，后台不保证存活 |
| 界面与会话一致性 | F-2、F-3、F-7 | 取消/超时成功竞态；迟到 `onScanFailed`；预读失败旧配置显示 |
| 崩溃 | 全局静态检查 | 未发现空指针/主线程 I/O/未捕获异常路径；`adapterSafely()`（`259-266`）、`pairWorker` 权限再检查（`626`）增强健壮性；`PinPrompt` 销毁竞态为线程泄漏而非 UI 崩溃 |
| 日志 | `98`、`1196-1227` | PIN 未写入日志/未持久化（代码核对：`log()` 调用点无 PIN、无 `_pd` 原文）；日志含地址并提示脱敏；仅内存（F-6） |
| 验证码 | `967-1051` | 6 位数字过滤/校验；不保存、不写日志、不参与后续连接；Java 字符串无法清零（F-10）；屏幕截图/输入法不在 App 控制内（README 已说明） |

---

## 5. 离线测试与独立交叉验证

### 5.1 工程自带自测（当前版本）

环境：`$env:USERPROFILE\android-build-env\jdk\jdk17.0.21_0`（JDK 17.0.21）。

实际执行命令（源码为 UTF-8，且本机默认 GBK，因此 javac 增加 `-encoding UTF-8`；等价于头部注释的命令但补了编码参数）：

```powershell
$jdk = "$env:USERPROFILE\android-build-env\jdk\jdk17.0.21_0"
$out = "$env:TEMP\nearby-review-javac-current"
$files = @(Get-ChildItem 'nearby-erase-android\app\src\main\java\com\papermo\nearbyerase\protocol' -Filter *.java |
    ForEach-Object { $_.FullName }) + (Resolve-Path 'nearby-erase-android\tools\ProtocolSelfTest.java').Path
& "$jdk\bin\javac.exe" -encoding UTF-8 -d $out @files
& "$jdk\bin\java.exe" '-Dfile.encoding=UTF-8' -cp $out ProtocolSelfTest
```

结果：**87 passed, 0 failed**（current 763-line version；退出码 0）。

- 覆盖：TLV8（分片/截断）、OPACK（整数/字符串/data/UID 引用/越界/尾随字节/字典）、SRP 向量、HKDF 向量、AEAD 往返/篡改/AAD、nonce 小端递增与回绕、BasicConfig gate、帧头、配对成功/配置不匹配/错码/server proof 错误/EACS 失败/未知状态/无回报/错误响应/配置错误，以及“第二次 `eraseOnce` 被拒”。
- 说明：自测中的 MockPeer 复用同一套 `Crypto`/`Srp`/`Opack`/`FrameCodec` 实现，因此其编码/加密部分是“同源往返”，不能替代独立对端或真机；SRP/HKDF 硬编码向量与 wire 字节另行独立验证（5.3）。

### 5.2 补充离线测试（临时测试，不在仓库内）

为覆盖自带测试未单独隔离的门禁路径，我在临时目录另写了测试（不修改仓库），结果 **28 passed, 0 failed**：

1. 未配对直接 `eraseOnce()` → `NOT_SENT`，`eacsAttempted=false`；
2. **配对时 BasicConfig 通过，发送前重读时版本变为 3** → `NOT_SENT`，`eacsCount=0`，确实重读（`configCount=2`），`eacsAttempted=false`；
3. 正常路径 → 成功；**EACS xid = 发送前 BasicConfig xid + 1**（实测 1122834328 = 1122834327+1）；同会话第二次 `eraseOnce()` → `NOT_SENT`，线上仍只有 1 个 EACS；
4. 发送前 BasicConfig 返回 `_ec`/`_em` → 抛 `ProtocolException`，`eacsCount=0`，`eacsAttempted=false`；
5. EACS 返回未知状态 → `UNKNOWN`，仅 1 个 EACS；第二次调用 → `NOT_SENT`。

这些测试直接支持 §1.2 的结论：**配置变化会阻止发送；同会话不会重复发送；发送前检查失败不会发 EACS。**

### 5.3 独立交叉验证（不依赖本工程测试对端）

- **SRP-3072**：用 Python 按参考公式独立复算，固定 seed/salt/B/`123456`；`A`、`M1`、`M2`、`K` 与自测硬编码值**全部一致**；`Srp.java` 的 N 字节与 `ref-erasetool/src/srp_group.h` **逐字节相同**。
- **HKDF**：Python RFC 5869 独立计算 `ClientEncrypt-main` 向量，与 Java 输出一致。
- **AEAD**：用纯 Python 实现 RFC 8439 ChaCha20-Poly1305，对 `Crypto.chacha20Poly1305Encrypt` 的密文（含第二帧 nonce 递增）逐字节比对，一致；说明 AAD=帧头、tag 附加、nonce 小端递增与标准 IETF 实现兼容。
- **Wire bytes**：按 `ref-erasetool/src/recovery.c` 的编码顺序，用 Python 独立构造 BasicConfig 请求（xid=100）、EACS 事件（xid=101）、M1 TLV/负载/帧头，以及与 `NearbySession.sendEncrypted` 同构的加密帧（全零 key、nonce=0/1），与 Java 输出**逐字节一致**：
  - `cfg_plain`、`eacs_plain`、M1 payload/header 一致；
  - 加密后的 `cfg_wire` / `eacs_wire` 一致（AAD 中长度含 16 字节 tag）。
- 结论：协议层的编码、密钥派生、AEAD 与帧封装在字节级别与参考模型一致。

### 5.4 测试局限

- 不覆盖 Android BLE/扫描/L2CAP/权限/生命周期；MockPeer 是同一 JVM 内的字节管道。
- 不覆盖 MainActivity 的 UI 状态机（取消/超时竞态、onScanFailed、旋转/进程重建）；这些只能静态分析（F-1～F-5）。
- 不验证真机是否接受消息（T-1～T-8）。
- 自带自测头部 `javac` 命令缺 `-encoding UTF-8`（F-9）；本机按头部命令编译失败，已复现。

---

## 6. 静态审查无法解决的问题（明确清单）

1. Android 真机能否扫描到目标广播（尤其 Android 12+ `neverForLocation`、OEM 差异）。
2. Android 真机能否通过 `createInsecureL2capChannel(0x82)` 连上并稳定收发 >MTU 的帧（M3 ~500 字节）。
3. 本工程 raw 协议栈能否在真实 iPhone/iPad 上完成 M1–M4、读取 BasicConfig（上游 macOS 已证，本工程未证）。
4. 目标固件是否接受本工程发送的 `NeRDCommandEACS`，是否返回 `NeRDStateEACSSuccess`，以及 `EACS=false`/`NeRDEraseEnabled=false` 的真实含义。
5. EACS 成功后设备是否重启并真正擦除、是否保留系统版本、激活锁状态、不同机型/iOS 版本的差异。
6. 在 `UNKNOWN`/`FAILED` 后再次发送 EACS 的设备端后果；以及 `UNKNOWN` 期间断开连接对设备处理的影响。
7. 真实设备的验证码有效期、限流策略、配对失败后地址轮换/可重试窗口。
8. 目标固件是否会发送本实现未支持的 OPACK 标签/额外 TLV/PS_CONFIG(8) 等。
9. Android 各版本/OEM 对权限、后台、进程回收、L2CAP 的实现差异。
10. 上游 Android 参考“实机验证”说法与源码注释的矛盾（T-1）——需要上游作者或原始记录才能澄清，不能靠本仓库静态判断。

---

## 7. 证据索引（关键路径）

**本工程**

- `app/src/main/java/com/papermo/nearbyerase/protocol/NearbySession.java`：PSM `28`；一次门禁与重读 `141-208`（重读 `149-153`、`eacsAttempted` `145-147,165`、写失败 `166-171`、等待循环 `174-207`）；配对 `210-260`；BasicConfig `262-294`；帧读取 `302-325`；加解密 `327-359`。
- `.../protocol/BasicConfig.java`：gate `41-68`；展示 `71-94`；字符串键 `113-122`。
- `.../protocol/Crypto.java`：HKDF `52-83`；AEAD `89-116`；nonce `119-126`。
- `.../protocol/Srp.java`：N/g `17-43`；SRP `67-115`；清零 `61-64`。
- `.../protocol/Opack.java`：限制 `24-27`；解码/缓存 `189-285`；长度/整数 `287-349`。
- `.../protocol/Tlv8.java:21-70`；`FrameCodec.java:14-21,42-64`。
- `MainActivity.java`：超时 `75-76`；`onBackPressed` `171-181`；`onDestroy` `184-194`；`onScanFailed` `321-329`；扫描/过滤 `332-383`；`startScan` `399-440`（重置 `408`）；`selectDevice` `571-595`；`startPairCheck` `599-619`；`pairWorker` `622-663`（成功 post `655`）；`finishPair` `665-737`；`confirmErase` `741-816`；`startErase` `818-831`；`eraseWorker` `833-846`；`finishErase` `848-917`；`cancelOrDisconnect` `930-949`；`closeHeldSession` `951-963`；PIN `967-1087`；看门狗 `1094-1106`；`isBusy` `1116-1119`；`updateUi` `1135-1167`；`renderConfig` `1177-1194`；日志 `1196-1227`。
- `AndroidManifest.xml:4-7`（权限）、`38`（configChanges）。
- `tools/ProtocolSelfTest.java:26-39,58-76,293-334`。

**参考材料**

- `ref-erasetool/src/pairing.c:9-61`；`srp.c:9-126`；`session_keys.c:7-12`；`crypto.c:66-92`；`aead.c:11-43`；`session.c:19-51`；`framing.c:5-40`；`framing.h:4`；`recovery.c:16-146`；`advertisement.c:3-49`；`buffer.c:29-63`。
- `ref-erasetool/tests/protocol.c`、`tests/recovery.c`、`tests/recovery_flow.c`。
- `ref-erasetool/src/macos_transport.m:21-56`（扫描→连接→`openL2CAPChannel:0x82`）；`windows_channel.c:118`（0x82）；`macos_gui.m:405`；`windows_gui.c:281-357`。
- `ref-erasetool/android/app/src/main/java/com/recoverycli/protocol/NearbyRecoverySession.java:51-62,135-172,174-226,280-297`；`CryptoUtils.java:65-98`；`OpackCodec.java:134-239`；`SkConnectionFraming.java:15-24`；`MainActivity.java:55-59,397-421`。
- `ref-erasetool/README.md:5,17-25,31`；`VALIDATION.md:17-31`。
- `ref-out/SKConnection.mm:654-715,740-903,1547-1672,1674-1722,1860-1907,2361-2391,3714-3728,4094-4230`；`CUPairingSession.mm:297-323,389-397,677,731-735`；`SKSetupClient.mm:205-282,598-630`；`SKSetupServer.mm:821,1039-1055,1087-1090`；`SKStepBasicConfigClient.mm:73,85-127`；`SKStepBasicConfigServer.mm:22-50,193`。
- `ref-vse/docs/feasibility-notes.md:45-52,66-78`；`ref-vse/ios/Sources/SKErase.m:70-100,142-232`。
- `nearby-recovery-eacs/docs/RESEARCH.md:21-54,66-75`；`src/nearby_eacs.m:17-24,59-75,160-167,185-197`；`src/nearby_basicconfig.m:101-119`。

---

## 8. 审查声明

- 本报告只评估当前工作区源码与参考材料；不构成对任何设备、固件或系统的可用性/安全性保证。
- 未执行真实擦除、未连接设备、未修改 app 代码、README、PROTOCOL.md、MACBOOK-2014.md。
- 审查期间源码有并发修改（见 §0）；若后续代码再变，行号与结论需复核。
- 最终对外文本应如实区分“上游其他平台的实机结果”与“本工程的实机验证状态”；在 T-1～T-9 解决前，不建议使用“已验证可抹除”“安全可用”等表述。

---

## 9. 修复后复核（lead 修复，reviewer 复核）

- 复核时间：2026-12-21 14:10–14:12（UTC+8）
- 复核快照（修复后）：`MainActivity.java` 14:08:21（1363 行）、`NearbySession.java` 14:07:40（436 行）、`BasicConfig.java` / `Opack.java` / `Srp.java` / `ProtocolSelfTest.java` 14:07:45；`Crypto.java`、`FrameCodec.java`、`Tlv8.java` 未变。
- 方式：只读静态复核 + 重跑离线测试 + 小探针验证 F-8 四处修复；未改 app 代码/README/PROTOCOL/MACBOOK。
- 行号说明：§0–§8 的行号对应 14:05 修复前快照；**本节行号全部对应修复后当前源码，引用当前代码以本节为准**。

### 9.1 结论

- **未发现新的阻断/高危问题。**
- **F-2、F-3、F-4、F-5、F-7、F-9：已修复**（各有低等级残余，见下）；**F-8：部分修复**（#1/#4/#5/#9 已修；#2/#3/#6/#7/#8/#10 保留为已知低风险）；**F-10：部分修复**（会话密钥可清零；PIN/字符串仍受 Java 限制）；**F-1、F-6 未在本次修改范围，仍未解决**。
- 关键安全性质没有回退：`eraseOnce()` 仍强制重读 + 审计 BasicConfig 后才发送（`NearbySession.java:165`），发送前 `eacsAttempted` 置位（`181`），UI 仍要求勾选 + 输入 `ERASE`（`MainActivity.java:806-846`），`startErase` 新增 `phase == PAIRED` 与 `heldConfig.audited` 校验（`850-851`）。
- 补充离线测试重新编译链接当前协议类后仍 **28/28 通过**；自带自测 **87/87 通过**。配置变化、重复调用、预读错误、未知状态下的行为未回退。
- 新发现 2 个**低等级**防御性/并发风险（N-1、N-2）和 4 个低残余（N-3～N-6），均非正常流程，详见 §9.3。

### 9.2 逐条复核

#### F-2（取消/超时竞态）——已修复（残余低）

- **当前证据**：
  - `pairWorker` 成功与异常路径都捕获 `cancelled`/`timedOut`：成功路径 `MainActivity.java:676-680`，异常路径 `684-686`，并把 `token` 传入 `finishPair`。
  - `finishPair` 开头 `token != operationToken` 即只关闭旧 socket、擦旧 session 并返回（`692-696`）；`destroyed` 同样处理（`697-701`）。
  - `cancelledNow = cancelled || operationCancelled`、`timedOutNow = timedOut || watchdogFired`（`706-707`），取消/超时分支优先（`709-729`）。
- **复核**：
  - 原先“取消/超时已关 socket、成功回调仍把死 socket 设为 held”的主竞态被关闭；取消后即使 `pairAndReadConfig` 刚好返回成功，也会走取消分支（关闭 socket、`wipeSecrets`、`rescanRequired=true`）。
  - `finishPair` 的 token 不匹配分支只擦**回调自己的** `session`（参数），不会误擦后续会话；语义正确。
- **残余（低，N-4）**：看门狗线程若在 `cancelWatchdog()`（`702`）之后、`timedOutNow` 读取（`707`）之后才置 `watchdogFired` 并排队主线程 runnable，`finishPair` 已按成功建立 held 会话；随后 runnable 仍会打印“操作等待超时”并 `closeQuietly(operationSocket)`（此时 `operationSocket` 已为 `null`，`703`，不会关闭 held socket）。仅日志/提示误导，无状态损坏、无 EACS 风险。

#### F-3（onScanFailed 覆盖进行中状态）——已修复（残余低/潜在）

- **当前证据**：
  - `onScanFailed` 仅在 `scanning && phase == Phase.SCANNING` 时处理（`MainActivity.java:324-335`，守卫 `327-329`）。
  - `operationToken` 字段（`137`）；`startScan`（`410`）、`startPairCheck`（`633`）、`startErase`（`861`）各递增一次；`finishPair`（`692`）与 `finishErase`（`886`）校验。
  - `startErase` 增加 `phase != Phase.PAIRED`、`heldConfig.audited` 检查（`850-851`）。
- **复核**：
  - 迟到的 `onScanFailed` 不再把 CONNECTING/PAIRING/ERASING/PAIRED 覆盖成 IDLE；过期的 `finishPair` 只处理自己的 socket/session；ERASING 期间 `startScan`/`startPairCheck`/`startErase` 均被 `isBusy()`/`phase` 拦住，正常流程无法递增 token。原先“onScanFailed 清 phase → 重叠配对 → 第二次 EACS”的复合路径被切断。
- **残余（低，潜在，N-1）**：`finishErase` 的 token 不匹配分支擦的是 `heldSession`（`888`），而不是该回调所属的会话。当前正常流程**不可达**（ERASING 期间无法启动新操作递增 token；已完成会话会被清空），但若未来出现重叠操作/过期回调，可能清零**当前新会话**的密钥，导致后续预读/EACS 失败（不会发出 EACS）。建议让 `finishErase` 接收自己的 `session`，只擦该对象。

#### F-4（PIN 弹窗销毁竞态）——已修复

- **当前证据**：`requestPinBlocking` 在设置 `activePinPrompt` 后二次检查 `destroyed` 并 `complete(null)`（`MainActivity.java:1019-1032`，`1023-1026`）；`showPinDialog` 在 `destroyed` 时 `prompt.complete(null)`（`1034-1040`）。
- **复核**：原先“`showPinDialog` 看到 `destroyed` 直接 return，latch 永不完成”的窗口已关闭；worker 不会因此永久阻塞。`cancelPinPrompt`（`1116-1128`）逻辑未变，正确。未发现新问题。

#### F-5（失败后未强制重扫）——已修复（残余低）

- **当前证据**：`rescanRequired` 字段（`135`）；`startScan` 清（`416`）；`selectDevice` 选**不同候选**清（`592`）；`startPairCheck` 检查并拒绝（`619-623`）；`finishPair` 在取消/超时（`715`）、配置不匹配（`750`）、配对失败（`762`）置真；配对成功置假（`739`）；`pairButton` 的启用条件含 `!rescanRequired`（`1209-1210`）。
- **复核**：取消/超时/错码/配置不匹配后 Pair 按钮禁用且 `startPairCheck` 拒绝，UI 与逻辑一致；重新扫描后清除。同一候选重复点击不会清除（`582` early return），保持禁用。
- **残余（低，N-3）**：`selectDevice` 对**另一个候选**清 `rescanRequired`；该候选仍是失败前同一次扫描得到的旧对象（`startPairCheck` 已停扫描），地址可能已轮换，因此“必须重新扫描”并非绝对。属于 lead 明确的设计选择；非安全问题（最坏是连接失败/限流）。

#### F-7（预读失败仍显示旧绿配置）——已修复

- **当前证据**：`configReauditPending`（`136`）在 `startErase` 置真（`859`）并立即 `renderConfig()`（`860`）；`renderConfig` 显示琥珀色“正在复核配置”（`1248-1251`）；`onConfig` 清除（`666`）；`finishErase` 清除（`906`）；`result == null && !attempted` 时清 `shownConfig`（`907-909`）。
- **复核**：预读因断线/超时在收到响应前失败时，旧绿色配置被清掉且状态为 FAILED/超时；预读返回不匹配时 `onConfig` 先更新为红色未通过；预读匹配后发送/等状态失败则显示刚读到的匹配配置，语义正确。未发现新问题。

#### F-8（协议边界差异）——部分修复

| # | 项 | 状态 | 修复后证据 / 说明 |
| --- | --- | --- | --- |
| 1 | 加密阶段跳过 PS_CONFIG(8) | **已修复** | `readEncrypted()` 现跳过 `FRAME_NOOP || FRAME_PS_CONFIG`（`NearbySession.java:354-360`），与参考 `recovery_session_receive` 一致 |
| 2 | 错误帧判定早于 type/xid/event | 仍保留（低，保守） | `NearbySession.java:198,294,384-386`；更严格，正常设备流程未见 |
| 3 | 未预期 EACS 状态 → UNKNOWN | 仍保留（低，保守） | `NearbySession.java:219-220`；不重试，可接受 |
| 4 | 版本接受非整数 Number | **已修复** | `BasicConfig.java:51-58` 仅接受 `Long`/`Integer` 且值 2；探针：Long 2 / Integer 2 通过，Double 2.0 / Float 2.0 / String 拒绝 |
| 5 | 重复字符串键后值覆盖 | **已修复** | `Opack.java:264-277` 用 `putIfAbsent`，首值优先；探针 `{"a":0,"a":1}` → `a=0`、size=1，与参考 `recovery_dictionary_get` 首匹配一致（极端边界：首值为 `null` 时 `putIfAbsent` 仍会写入后值；仅畸形设备，不影响非 null 的必填审计字段） |
| 6 | 空 TLV 7 视为错误 | 仍保留（低，仅畸形设备） | `NearbySession.java:332-333` |
| 7 | 帧上限 1 MiB vs 参考 256 KiB | 仍保留（低，宽松） | `FrameCodec.java:21` 未改；实际消息 < 1 KiB |
| 8 | OPACK 深度 32、接受/缓存浮点 | 仍保留（低，宽松；与上游 Java 一致） | `Opack.java:24-27,204-215` 未改；上游 `OpackCodec.java:153-154` 同样接受浮点 |
| 9 | SRP salt >64 未拒绝 | **已修复** | `Srp.java:77` 拒绝 >64；探针：16/64 接受、65 拒绝 |
| 10 | nonce 溢出回绕 vs 参考失败 | 仍保留（低；2^96 不可达） | `Crypto.java` 未改；自测仍验证回绕 |
| 11-14 | 错误码映射、PS_NEXT、无 Pair-Verify、NeRDEraseEnabled 不入闸 | 不变，均一致/有意 | 见 §3 |

- **新增小点（低，N-5）**：`readEncrypted()` 对 NOOP/PS_CONFIG 的跳过是单次调用内的无上限循环（`NearbySession.java:354-360`）；参考 `recovery_session_receive` 32 次后失败。App 有 120/180 秒看门狗兜底，仅异常设备/DoS 相关。
- **测试覆盖**：工程自测仍为 87 项，未为 F-8 的 #1/#4/#5/#9 新增断言；本次用临时 `FixProbe` 验证（结果见 §9.4）。建议把四处修复补进自测。

#### F-9（自测编译命令缺编码）——已修复

- **当前证据**：`tools/ProtocolSelfTest.java:36-38` 已改为 `javac -encoding UTF-8 ...` 与 `java -Dfile.encoding=UTF-8 ...`。
- **复核**：本机默认 GBK 的 JDK 17 按新头部命令编译/运行成功；87/87。无残余。

#### F-10（内存敏感数据清零）——部分修复

- **当前证据**：`NearbySession.wipeSecrets()`（`NearbySession.java:135-143`）清零 `encryptKey`/`decryptKey`/`txNonce`/`rxNonce`；调用点：`finishPair`（`MainActivity.java:694,699,712,747,759`）、`finishErase`（`888,893,904`）、`closeHeldSession`（`1009`，`onDestroy` 经 `194` 调用）；javadoc `130-134` 说明 Java 字符串/证明无法可靠擦除。
- **复核**：正常结束、失败、取消、配置不匹配、断开、销毁时都会清零派生会话密钥；`Srp.ClientKeys.wipe()` 仍只清 `sharedSecret`（`Srp.java:62-64`），A/proof/expected proof 与 PIN 仍是 Java 对象/字符串，受语言限制。`wipeSecrets` 后对象未清 `paired`/`cipher` 引用，但正常流程已丢弃会话；即使误用，后续 `eraseOnce` 也会在预读 BasicConfig 时因密钥为零而失败，不会发送 EACS。
- **新增并发注意（低，N-2）**：`onDestroy`（`MainActivity.java:186-197`）先 `closeQuietly(operationSocket)` 再 `closeHeldSession(false)` → `wipeSecrets`；若 ERASING 中 Activity 被系统销毁，erase worker 可能仍在加/解密，主线程同时清零密钥。socket 已先关闭；即使加密读到部分清零密钥，结果也是失败/写入失败，不会形成有效 EACS；仍建议由 worker/finish 负责擦除，或避免在 worker 未结束时清零。

#### F-1 / F-6（本次未修改，仍开放）

- **F-1（中；若跨进程只发一次则高）仍开放**：`lastCycleEacsAttempted`（`134`）、`rescanRequired`（`135`）、`operationToken`（`137`）、held session、`shownConfig` 与日志（`98`）仍全部只在内存；无 `SharedPreferences`/`onSaveInstanceState`/文件日志。旋转（`AndroidManifest.xml:38`）与运行中 Back（`MainActivity.java:173-184`）保护仍在，但进程被杀/强停/“不保留活动”/结果后退出重进仍会丢失一次性标记与结果；重开后无“上次尝试”提示，人工重扫-重配-验证码-确认 `ERASE` 仍可再发 EACS（`eraseOnce` 仍会重新审计配置）。§1.2 结论不变。
- **F-6（低）仍开放**：日志仍仅内存（`MainActivity.java:98,1265-1295`），最多 350 行，仅可复制到剪贴板；退出/进程死亡丢失。

### 9.3 新引入/残余风险清单

均非阻断/高危：

- **N-1（低，潜在）** `finishErase` token 不匹配分支误擦当前 `heldSession`：`MainActivity.java:886-890`。正常流程不可达（ERASING 期间无法启动新操作）；若未来允许重叠操作，会清零新会话密钥（后续预读失败，不会发 EACS）。建议传入回调自己的 session。
- **N-2（低，理论并发）** `onDestroy` 与 erase worker 并发擦键：`187-197` + `1000-1015`。socket 先关闭；不会形成有效 EACS；建议 worker/finish 侧擦除或同步。
- **N-3（低）** `selectDevice` 对不同旧候选清 `rescanRequired`（`592`）：地址可能已轮换，非安全问题。
- **N-4（低）** `finishPair` 成功后迟到看门狗日志（`1157-1169` + `702-743`）：只误报“超时”，`operationSocket` 已 null，不会关 held socket。
- **N-5（低）** `readEncrypted` 跳过循环无单次上限（`354-360`）；看门狗兜底。
- **N-6（低，文案）** `finishErase` 未用当前 `watchdogFired` 重算 `timedOut`（`869-881`、`927`、`956-959`）；极端时序下超时可能被描述为“检查失败”，不影响是否发送/结果类别（仍由 `result` 决定）。

### 9.4 回归验证

- **自带自测（当前 763 行）**：按新头部命令（`-encoding UTF-8`、`-Dfile.encoding=UTF-8`）编译运行，**87 passed, 0 failed**。未新增 F-8 四处修复的断言。
- **补充门禁测试（临时，不提交；重新链接当前 protocol 类）**：**28 passed, 0 failed**；覆盖未配对、配对通过后预读变更、重复 `eraseOnce`、EACS xid 关系、预读错误、未知状态。
- **F-8 探针（临时）**：`dup_a=0 size=1`；`gate(Long 2)=true`、`gate(Integer 2)=true`、`gate(Double 2.0)=false`、`gate(Float 2.0)=false`、`gate(String 2)=false`；`salt16/64=accepted`、`salt65=rejected`。
- 本次未重新构建 APK（lead 称构建通过）；真机项 T-1～T-9 全部不变，仍待实机。

### 9.5 最终判断（修复后）

- 一次性 EACS 门禁：**单进程/单会话/单扫描周期内成立且比修复前更稳**；配置不匹配、预读失败、重复调用、取消、超时路径均有代码与离线测试支撑。跨进程不持久化（F-1）仍在。
- **未发现新的阻断/高危问题**。建议收尾：补 F-8 修复断言、处理 N-1/N-2 的防御语义；真机 L2CAP、raw EACS、`EACS=false` 语义仍是最大未知，不能以离线全绿替代实机验证。

### 9.6 追加复核（N-1..N-6）

- 快照：`MainActivity.java` 14:13:55（1372 行）、`NearbySession.java` 14:13:59（441 行）；`ProtocolSelfTest.java` 未变。只读复核，未改其他文件。重跑：自测 **87/87**、补充门禁 **28/28**。
- **N-1 已修复**：`finishErase` 现接收自己的 `session`（`MainActivity.java:884-885`），token 不匹配/销毁分支只擦该 session（`886-895`）；正常收尾擦 `finishedSession`（`901-906`）并在不同时补擦 `session`（`907`），不再碰当前 `heldSession`。
- **N-2 已修复**：`closeHeldSession` 仅在 `!isBusy()` 时擦键（`1012-1014`）；`onDestroy` 的 ERASING 路径由 worker 的 `finishErase`（含 destroyed 分支 `892-895`）擦自己的 session；已无主线程并发清零 in-flight 密钥的路径。残余极低：若 worker 永不返回（socket 已关，理论不应发生），密钥需等进程结束。
- **N-3 已修复**：`selectDevice` 不再清 `rescanRequired`（`590-592`）；现仅 `startScan`（`416`）、配对成功（`739`）清除（`startErase` 的 `855` 仅在已 PAIRED 后可达，实际冗余）。选不同旧候选不再绕过重扫。
- **N-4 已修复（残留低）**：看门狗 main runnable 先判 `!isBusy()`（`1171`），操作已完成不再误报超时/误关 socket。残留（低，理论）：runnable 只判 `isBusy()`，未校验是否同一 `operationToken`；若旧定时器线程极端延迟到新操作 busy 期间才执行，仍可能误关新 `operationSocket`/置位 `watchdogFired`。建议 `armWatchdog` 捕获 token，runnable 校验 `token == operationToken`。
- **N-5 已修复**：`readEncrypted` 跳过 NOOP/PS_CONFIG 的循环上限为 `MAX_FRAMES_PER_STEP`（`NearbySession.java:359-365`），全为空帧时抛 `ProtocolException`；不再单次无限循环。
- **N-6 已修复**：`finishErase` 在 `900` 重算 `timedOutNow = timedOut || watchdogFired`，并用于 UNKNOWN/NOT_SENT/异常文案（`930`、`940`、`959`）。
- **结论**：N-1..N-6 均已修复，N-4 剩一个低等级理论残留（建议 token 校验）；未发现新阻断/高危，未发现其他新问题。F-1/F-6 仍未解决（不在本次范围），T-1～T-9 仍待实机。
