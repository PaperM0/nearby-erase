# 协议说明与证据边界

本文说明 `nearby-erase-android` 实现的 Nearby Recovery / EACS 协议链路，并逐项区分：

- 哪些内容来自公开实现、公开文档或 SetupKit 反编译观察；
- 哪些被上游在真实设备上验证过；
- 哪些只由本工程离线测试覆盖；
- 哪些未知、需要真机或抓包确认。

**本工程真机状态（2026-12-26 更新）：`0.1.0-experimental` 与 `0.1.1-experimental` 各 1 例完整成功。** 2026-12-23：0.1.0，Android 15 · Redmi Note 12 Turbo（23049RAD8C，OS 3.0.5.0VMRCNXM） → **iPhone 16 Pro / iOS 27.3**；2026-12-26：0.1.1，**Android 12 · Sharp AQUOS sense4 lite（SH-RM15）→ iPhone 15 Pro / iOS 26.0.1**。两例均完成 扫描 → L2CAP → Pair-Setup → BasicConfig → EACS，收到 `NeRDStateEACSSuccess`，用户确认擦除完成且系统版本保留。详见 [REAL-DEVICE-TEST-2026-12-23.md](REAL-DEVICE-TEST-2026-12-23.md) 与 [REAL-DEVICE-TEST-2026-12-26.md](REAL-DEVICE-TEST-2026-12-26.md)。**⛔ 两例都只适用于已进入“附近恢复”界面的自有设备，不能用来绕过密码锁或激活锁；抹除后仍需原账户凭证激活。** 其它组合仍不保证；0.1.1 的 F-1 跨进程异常路径尚未单独真机走查。本文写于 2026-12-21，文中其它“本工程未真机验证/没有真机记录”的表述均指当时快照，不代表 2026-12-23/26 之后仍为空；以 README“当前验证边界”和本段为准。下文的“已验证”如果没写“本工程”，都指上游或离线测试。**0.1.1-experimental 的变更见 §14。**

## 1. 证据标签与来源

| 标签 | 含义 |
| --- | --- |
| **【公开/反编译】** | 来自上游公开源码、公开文档、公开研究，或 SetupKit 反编译片段的交叉核对；不依赖本工程实机 |
| **【上游实机】** | 上游公开记录在真实设备上观察/验证过；会注明是哪条路径、什么设备粒度 |
| **【本工程离线】** | 本工程代码 + `tools/ProtocolSelfTest.java` 的离线测试；不涉及真实蓝牙或设备 |
| **【本工程真机】** | 本工程在真实设备上验证过——**目前没有任何一项** |
| **【待确认】** | 需要真机、抓包或更多固件/系统版本才能确定 |

主要来源：

- `ref-erasetool`（[rhcp011235/erase-tool](https://github.com/rhcp011235/erase-tool)）：从零实现的 C 协议核心、Android 参考客户端，以及 README / VALIDATION 中的实机记录（macOS/C 路径；Android 说法见 §3.2）。
- `nearby-recovery-eacs`（[dreampiggy/nearby-recovery-eacs](https://github.com/dreampiggy/nearby-recovery-eacs)）：macOS 私有 SetupKit 客户端、EACS 状态机与固件静态分析，以及一例实机记录。
- `ref-vse`（[MchinaMd57764/version-safe-erase](https://github.com/MchinaMd57764/version-safe-erase)）：跨平台可行性笔记、iOS/macOS 客户端与风险说明（GPL-3.0）。
- `ref-out`：SetupKit 反编译片段，主要是 `SKConnection.mm`、`SKStepBasicConfigClient/Server`、`SKEventBasicConfigUpdated` 等；用于交叉核对帧、TLV、OPACK、Pair-Setup 与 BasicConfig 的结构。
- 本工程：`app/src/main/java/com/papermo/nearbyerase/protocol/*.java`、`MainActivity.java`、`tools/ProtocolSelfTest.java`。
- 独立复核：[docs/independent-review.md](independent-review.md)（2026-12-21 14:05 快照的只读静态复核 + 离线测试 + 独立 Python/RFC 8439 交叉验证；§9 为 14:10–14:12 修复后复核，§9.6 为 N-1～N-6 追加复核；N-4 的 token 校验在 §9.6 后补上；**不是实机验收**）。

文中不包含真实设备的 BLE 地址、UUID、序列号、配对码或账号信息；上游设备只按公开文档里的型号/系统版本粒度引用。

> **证据口径提醒：** 本文的【上游实机】默认指 `erase-tool` 的 C/macOS 参考实现或 `nearby-recovery-eacs` 的 macOS SetupKit 路径。凡涉及“Android 参考客户端”的实机说法，都受 §3.2 所述矛盾（T-1）影响：`erase-tool` 的 README/VALIDATION 称 Android 客户端读取过 BasicConfig，但其 Android 源文件注释明确写 BLE/L2CAP glue 未在真机跑过。本文把这条路径记为“上游自述、待确认”，不当作确定事实；相对可确认的上游实机路径是 macOS 的 CoreBluetooth/L2CAP 传输。

## 2. 一页总览

```text
目标停在“附近恢复 / 两台设备靠近”界面
        │  BLE 广播：Apple 厂商数据 0x004C，AD type 0x0F，action 0x25
        ▼
Android 手机扫描、选候选（同一扫描会话内保留 BluetoothDevice）
        │  BLE L2CAP CoC，PSM 0x82（createInsecureL2capChannel，API 29+）
        ▼
原始字节流上的 SetupKit 帧（1 字节类型 + 3 字节大端长度）
        │
        ├─ 帧 2 / 帧 3：Pair-Setup M1 → M2 → M3 → M4（TLV8 放在 OPACK `_pd` 里）
        │      SRP-6a（3072-bit、g=5、SHA-512、username "Pair-Setup"、六位码）
        │
        ├─ HKDF-SHA512（空 salt）：
        │      ClientEncrypt-main / ServerEncrypt-main（各 32 字节）
        │
        ├─ 帧 5：ChaCha20-Poly1305 加密的 OPACK 消息
        │      读取 BasicConfig（`_bsCf`），五项门禁校验
        │
        ├─ 用户确认（勾选 + 输入 ERASE）
        │      重新读取并复核 BasicConfig
        │
        └─ 帧 5：事件 `osrEventID` + `{NeRDCommand: NeRDCommandEACS}`
               等待 `NeRDStateEACSSuccess` / `NeRDStateEACSFailed`
```

**本工程没有使用 SetupKit，也没有实现 PairVerify。** Pair-Setup 完成后直接从临时配对的共享密钥派生 `main` 流密钥；这对应上游审阅过的流程（见 §5.5）。

## 3. 发现与连接

### 3.1 广播过滤

- 目标在“附近恢复 / 两台设备靠近”界面时广播 Apple 厂商数据：company ID `0x004C`，AD type `0x0F`，action/subtype `0x25`。【公开/反编译】【上游实机：`erase-tool` 的 macOS 扫描；其 Android 客户端是否真机跑过见 §3.2 的争议说明】
- 本工程从 `ScanRecord.getManufacturerSpecificData(0x004C)` 取数据；Android 各栈对“是否已去掉 2 字节 company ID”不一致，所以实现同时接受带/不带 `4C 00` 的形态。
- 解析时按 AD 结构遍历 `type, length, value`：`type == 0x0F`、`length >= 3`、`value[1] == 0x25` 才视为候选；若 flags 最高位 `0x80` 置位但 `length < 5`，拒绝。该规则沿用上游 probe 的过滤思路。
- 广播只用于发现候选，**不能证明设备归属或唯一身份**；候选列表不显示型号、名称或可验证身份，最终以目标屏幕上的六位码为准。
- 广播地址会轮换；上游实机经验是必须在**同一个扫描会话**里拿到 `BluetoothDevice` 并尽快连接，之前扫描到的地址可能已经失效。【上游实机：`erase-tool` README/VALIDATION】
- 本工程在 `MainActivity` 中保存扫描回调里的 `BluetoothDevice` 对象与地址，选中后停止扫描并直接用该对象发起 L2CAP 连接。配对失败/超时/取消/配置不匹配后会置 `rescanRequired`：原候选的“配对并检查”禁用、`startPairCheck()` 拦截；**改选扫描列表里的另一个候选也不解除，必须重新扫描**（N-3 后进一步收紧；reviewer §9 已复核确认 F-5 修复）。【本工程离线：代码核对；**待确认**：Android 真机上的地址轮换节奏和厂商差异】

### 3.2 BLE L2CAP CoC

- 连接使用 `BluetoothDevice.createInsecureL2capChannel(0x82)`，PSM `0x82`；API 29（Android 10）起提供。随后 `connect()`，把 `getInputStream()` / `getOutputStream()` 当成连续字节流使用。【公开/反编译：`erase-tool` 的 macOS C 传输与 Android 参考源码】【上游实机：`erase-tool` 的 macOS 传输】
- 不使用 GATT 服务/特征、不进行 SMP 绑定、不调用 SetupKit 或任何 Apple 私有框架；安全性由应用层的 Pair-Setup（SRP + 六位码）和 ChaCha20-Poly1305 会话提供。
- 上游 Android 参考客户端也使用同一个 PSM 和 `createInsecureL2capChannel`。其 README/VALIDATION 称 Android 客户端在真实 iPhone 上读到了 BasicConfig，但该仓库 `android/.../MainActivity.java` 的文件头注释又写 “BLE/L2CAP glue in this file has not been run against real hardware yet”。**这两种说法相互矛盾**；在无法联系作者确认的情况下，本文不把“Android L2CAP 直连已实机验证”当成确定事实，只记为上游自述。【上游自述 / 待确认；独立复核 T-1，见 [independent-review.md](independent-review.md)】
- **待确认（本工程最大的传输风险）**：不同 Android 厂商/机型对 LE L2CAP CoC 的支持、credits/MTU、分包、连接稳定性；本工程没有 Android 真机数据。若直连在真机上失败，首先应区分是地址轮换、权限/定位、厂商 L2CAP 栈，还是协议问题。

## 4. 帧层

### 4.1 帧头

每个帧是：

```text
+--------+--------+--------+--------+-------------------+
| type   | len[23:16] | len[15:8] | len[7:0] | body ... |
+--------+--------+--------+--------+-------------------+
   1 字节      3 字节大端无符号长度              len 字节
```

- 帧头固定 4 字节：1 字节类型 + 3 字节大端 body 长度；body 长度为 `0..0xFFFFFF`。【公开/反编译：上游 C `framing.c`、反编译 `SKConnection`】
- 加密帧（类型 5）的 body 长度 = 明文长度 + 16 字节 AEAD tag；帧头本身作为 AAD 参与认证（见 §6.2）。
- 长度检查：本工程单帧 body 上限 `1 MiB`（`FrameCodec.MAX_BODY_LENGTH = 1 << 20`），超过即拒绝；上游 C 参考的上限是 `256 KiB`。两者都低于协议的 24-bit 理论上限。

### 4.2 帧类型

| 类型 | 名称 | 用途 | 本工程处理 |
| --- | --- | --- | --- |
| `1` | NOOP | 空操作/保活 | 配对和加密读帧时跳过 |
| `2` | PS_START | Pair-Setup M1 | 客户端发送 |
| `3` | PS_NEXT | Pair-Setup M2/M3/M4（及错误） | 双向使用 |
| `4` | U_OPACK | 未加密 OPACK（本流程不使用） | 不发送；收到则报意外帧 |
| `5` | E_OPACK | 加密的 OPACK | 会话阶段发送/接收 |
| `6` | PV_START | PairVerify（本流程不使用） | 不发送；收到则报意外帧 |
| `7` | PV_NEXT | PairVerify（本流程不使用） | 不发送；收到则报意外帧 |
| `8` | PS_CONFIG | Pair-Setup 配置帧 | 配对读帧时跳过；加密阶段也跳过（最多 64 次，见 §9 修复记录） |

【公开/反编译：上游 C / Android 参考的帧常量，及反编译 `SKConnection` 的帧分发】【上游实机：类型 2/3/5 的流程在真实 iPhone 上跑通（含 BasicConfig）】【本工程离线：模拟对端覆盖 2/3/5、跳过 1/8、错误类型】【待确认：真实设备在加密阶段是否会发 8 或 1】

配对阶段的帧内容是未加密的 OPACK 字典，键 `_pd` 对应一段 TLV8 字节；加密阶段帧 5 的内容是 ChaCha20-Poly1305 密文（明文为 OPACK 字典）。

## 5. Pair-Setup M1–M4

### 5.1 TLV8

- 编码：`type(1 字节) || length(1 字节) || value`；单条 value 超过 255 字节时，按 255 字节切成多个同 type 的连续块；解析器把相邻同 type 块合并。【公开/反编译：上游 C、Android 参考、SetupKit 的配对 TLV 处理】
- 本工程解析是严格的：截断、长度越界、尾部残缺都报错，不做部分成功；配对数据最大 1 MiB。
- 本流程用到的 TLV type：

| type | 含义 |
| --- | --- |
| `0` | method |
| `2` | salt |
| `3` | public key（A 或 B） |
| `4` | proof（客户端证明 / 服务端证明） |
| `6` | state（步骤号） |
| `7` | error code |
| `0x13` | pairing flags |

【公开/反编译：上游 C `pairing.c`、Android 参考、反编译 SetupKit/CUPairing 交互】

### 5.2 消息流

Pair-Setup 的每条消息都是未加密的 SetupKit 帧，body 为 OPACK 字典 `{"_pd": <TLV8 bytes>}`。

| 消息 | 帧类型 | 方向 | 关键 TLV | 本工程的检查/行为 |
| --- | --- | --- | --- | --- |
| M1 | 2 `PS_START` | 客户端 → 设备 | `0=0`（method）、`6=1`（state）、`0x13=0x10`（flags） | 发送后等 M2 |
| M2 | 3 `PS_NEXT` | 设备 → 客户端 | `6=2`、`2=salt`、`3=B`；可带额外 TLV（测试模拟对端带 `27=1`） | 跳过帧 1/8；要求 state=2、salt 非空、B 非空；忽略额外 TLV；检查 Opack 顶层 `_ec`/`_em` 与 TLV 7 |
| M3 | 3 `PS_NEXT` | 客户端 → 设备 | `6=3`、`3=A`、`4=ClientProof`（64 字节） | 计算 SRP 后发送 |
| M4 | 3 `PS_NEXT` | 设备 → 客户端 | `6=4`、`4=ServerProof`（64 字节） | 要求 state=4、proof 长度 64；常量时间比较；失败即报“验证码不正确或设备拒绝” |
| 错误 | 3 `PS_NEXT` | 设备 → 客户端 | TLV `7=error code`（也可在 OPACK 顶层带 `_ec`/`_em`） | 见 §5.4 |

要点：

- M1 的 method `0`、state `1`、flags `0x10` 在 M1 发送时就已经确定；目标屏幕上的六位码通常在收到 M1/M2 握手后才出现。【公开/反编译】【上游实机】
- 六位码只通过界面输入，不保存、不写日志；码格式要求 `[0-9]{6}`。【本工程离线：代码核对】
- Pair-Setup 是**临时配对**：不建立持久配对，每次连接都要重新跑 SRP 和验证码；成功后会话保持，抹除复用同一会话，不需要第二次验证码。上游 macOS 客户端同样关闭持久/条件持久/反向配对，只保留一次 BasicConfig 步骤。【公开/反编译：`nearby_eacs.m` 配置】【上游实机：`erase-tool` 与 `nearby-recovery-eacs`】【本工程离线】
- M2/M4 的 `state` 必须分别为 2 和 4；帧类型必须是 3；否则报错。配对阶段遇到除 1/8 之外的其它帧类型也报错。

### 5.3 SRP-6a 细节

参数与算法：

- 群：RFC 5054 的 3072-bit 群（384 字节素数 `N`）；生成元 `g = 5`；哈希 `H = SHA-512`；用户名 `I = "Pair-Setup"`；密码 `P` 为目标屏幕上的六位数字（ASCII）。【公开/反编译：上游 C `srp.c`、Android 参考 `CryptoUtils.java`、反编译 CUPairing】【上游实机：完整 M1–M4 在真实 iPhone 上完成】
- 客户端私钥：`a = uint256_be(32 个随机字节) + 3072`（即把 32 个随机字节按无符号大端整数解释，再加 `0xC00`）；`A = g^a mod N`。【公开/反编译：上游 C `srp.c` 注释与实现】
- 计算：

```text
k = int(H(N || PAD(g)))
u = int(H(PAD(A) || PAD(B)))
x = int(H(salt || H("Pair-Setup:" || P)))
S = (B - k * g^x mod N)^(a + u*x) mod N
K = H(S_min)                                      # 64 字节共享密钥
ClientProof = H(H(N) XOR H(g) || H("Pair-Setup") || salt || A_min || B || K)
ServerProof = H(A_min || ClientProof || K)
```

其中 `PAD(X)` 表示左侧补零到 384 字节的大端无符号整数；`_min` 表示最短无符号大端表示；`B` 为 M2 中收到的原始字节。`k`、`u`、`x` 都按无符号整数解释哈希结果。

- 客户端发送 `A`（TLV 3）和 `ClientProof`（TLV 4，64 字节）；验证设备返回的 `ServerProof`（TLV 4，64 字节）。比较使用 `MessageDigest.isEqual` 做常量时间比较；不匹配就按“验证码错误或设备拒绝”处理，不继续派生密钥。【本工程离线：代码核对与测试向量】
- `B` 必须满足 `0 < B < N` 且不超过 384 字节；`salt` 非空且不超过 64 字节（审查后修复，与上游 C 一致）；客户端不发送 `A=0` 或退化共享密钥（实现中有检查）。
- 共享密钥 `K` 在派生会话密钥后会被清零；SRP 计算使用 `BigInteger`，私钥随机字节来自 `SecureRandom`。
- 测试向量：`tools/ProtocolSelfTest.java` 使用固定的 32 字节种子、16 字节 salt 和 384 字节 `B`，断言 `A`、`ClientProof`、`ServerProof`、`K` 与独立 Python 计算的结果一致（见测试中的十六进制向量）。本次本地运行确认全部通过；没有重跑 Python 脚本。【本工程离线】
- **待确认**：真实设备可能要求额外的 TLV/字段、不同的 `B` 长度或提示 flags；上游 C 与本工程都只取必需字段并忽略额外 TLV。M2 中的限流/提示信息（反编译 `SKConnection` 中有 `throttleSeconds`、prompt flags 机制）本工程没有解析。【公开/反编译】【待确认】

### 5.4 错误码与限流

- 设备在 Pair-Setup 阶段返回 TLV type 7（error code）时，本工程按下列表转成中文提示；码义沿用上游 Android 参考实现的映射。【公开/反编译：`erase-tool` Android 参考 `pairSetupErrorName`】【待确认：不同固件/错误场景是否一致】

| code | 本工程提示（简化） |
| --- | --- |
| `1` | 未知配对错误 |
| `2` | 验证码不正确 |
| `3` | 尝试次数过多，设备要求稍后再试 |
| `4` | 设备已达到最大配对数量 |
| `5` | 验证码尝试次数已达上限 |
| `6` | 设备当前不可配对 |
| `7` | 设备繁忙，请稍后再试 |

- 上游文档明确：失败次数多了设备会限流，屏幕可能暂时不再显示验证码，需要冷却或重新进入恢复环境；`SKConnection` 反编译中也有认证限流定时器/`throttleSeconds` 参数。**本工程的对策只是本地策略**：审查后修复的 F-5 让失败后必须重新扫描（改选另一个候选也不解除，N-3 后收紧；reviewer §9 复核确认），并提醒冷却；不实现设备端的限流状态机。【公开/反编译】【公开/研究：`version-safe-erase` README 提到限流】【待确认：具体阈值与所有错误码】
- 配对总超时 180 秒（含连接、M1–M4、BasicConfig 读取），超时由 `MainActivity` 的 watchdog 断开 socket 并提示；协议类本身不带超时。这个 180 秒是**本工程本地策略**，不是协议常量。【本工程离线：代码核对】

### 5.5 Pair-Setup 之后没有 pair-verify

- 上游审阅过的流程：`nearby_eacs.m` 使用 `SKSetupClient`（`setupType=1`、`passwordType=2`、`skipWifi=YES`、关闭持久/条件持久/反向配对），`clientConfig` 只声明 `NeRDVersionKey=2`、Messaging/OOB 为 true；没有单独运行 PairVerify。
- 反编译 `SKConnection.mm` 里同时存在 PairSetup 和 PairVerify 两套方法；审阅流程中的 `_clientPairSetupCompleted:` 路径直接 `openStreamWithName:@"main"` 打开基于 Pair-Setup 会话的 `main` 流。PairVerify 方法在其它配置/流程中如何使用，不是本工程验证过的内容。
- 上游 C 与 Android 参考客户端同样从 Pair-Setup 的共享密钥直接 HKDF 出 `ClientEncrypt-main` / `ServerEncrypt-main`，没有 PairVerify 帧。
- 本工程沿用该路径：M4 验证通过后派生密钥、建立加密流，不发送帧 6/7。【公开/反编译】【上游实机（C/macOS 参考）：Pair-Setup → 加密会话 → BasicConfig 已在真实 iPhone 上跑通】【本工程离线】【待确认：其它 iOS/iPadOS 版本或设备组合是否要求 PairVerify；若要求，本工程会在 M4 后/加密阶段因意外帧或解密失败而停止，不会发送 EACS】

## 6. 会话密钥与加密帧

### 6.1 HKDF-SHA512

- 算法：RFC 5869 HKDF，使用 SHA-512；IKM = SRP 共享密钥 `K`（64 字节）；salt 为空（实现按 64 个零字节处理）；info 为 ASCII 字符串，**不带结尾 NUL**；输出各 32 字节。【公开/反编译：上游 C `session_keys.c`、Android 参考 `CryptoUtils`、反编译 CUPairing 的 `deriveKeyWithSaltPtr:...info...`】【上游实机：加密会话已跑通】
- 两个方向：

```text
ClientEncrypt-main  ->  客户端发送加密密钥（设备用于解密）
ServerEncrypt-main  ->  客户端接收解密密钥（设备用于加密）
```

- 本工程用 JCA `HmacSHA512` 实现 RFC 5869；固定向量（IKM 为 0,3,6,... 的 64 字节、info 为 `ClientEncrypt-main`）在测试里与独立 Python 计算交叉核对，结果一致。【本工程离线】

### 6.2 ChaCha20-Poly1305 与帧加密

- AEAD：ChaCha20-Poly1305（RFC 8439）；密钥 32 字节；每个方向各自维护 12 字节 nonce，初始全零，每发送/成功接收一帧后按**小端 96-bit 计数器**加一；tag 16 字节，附在密文末尾。【公开/反编译：上游 C `aead.c`/`session.c`、Android 参考 `SkConnectionFraming`、反编译 SKConnection 的 `encryptData:aadData:` / `decryptData:aadData:`】【上游实机：加密会话已跑通】
- 加密帧：类型 `5`（E_OPACK）；body 长度 = 明文长度 + 16；**AAD = 完整的 4 字节帧头**（类型 `05` + 3 字节大端长度，长度包含 tag）。接收端用收到的帧头作为 AAD 解密；AAD 被改、密文被改或 nonce 不匹配都会认证失败。【公开/反编译】【本工程离线：测试覆盖 tag 长度、往返、篡改拒绝、错误 AAD 拒绝】
- 发送顺序：先写 4 字节帧头，再写密文 + tag，flush；成功写出后才递增发送 nonce。接收顺序：读帧头与 body，用当前接收 nonce 解密，成功后才递增接收 nonce。写入失败可能发生在设备已收到部分或全部命令之后，因此本工程把“写失败”归为结果未知（见 §8.4）。【公开/反编译：上游 C `session.c` 注释“Any write failure may occur after the peer received some or all of the command”】【本工程离线】
- nonce 回绕：上游 C 在 96-bit 递增溢出时失败；本工程 `incrementNonce` 按 96-bit 回绕（测试验证了回绕结果）。实际会话远达不到回绕；这是实现细节差异，不影响正常路径。【公开/反编译】【本工程离线】

### 6.3 OPACK

- SetupKit 帧里的对象编码是 **OPACK**，不是 plist，也不是 `NSKeyedArchiver`。【公开/反编译：上游 C `opack*.c`、Android 参考 `OpackCodec`、反编译 SKConnection/SKSetupBase】
- 本工程支持的值模型：`null`、`Boolean`、整数（编解码为 `Long`）、`String`（UTF-8）、`byte[]`、`List`、`Map`（保持插入顺序）。【本工程离线】
- 常用标签（节选）：`0x01` true、`0x02` false、`0x04` null、`0x07..0x2F` 内联整数（-1..39）、`0x30..0x33` 1/2/4/8 字节小端有符号整数、`0x35`/`0x36` float/double、`0x40..0x64` 字符串（含内联长度与 1/2/4/8 字节长度）、`0x70..0x94` data、`0xA0..0xC4` UID 引用、`0xD0..0xDF` 数组、`0xE0..0xEF` 字典、`0x03` 长容器结束标记。【公开/反编译】
- 解码器保留了上游参考的对象缓存规则：扩展整数、非空字符串、≥2 字节的 data、float/double 可被后续 UID 引用（最多 256 个）；容器不进入缓存。遇到不存在的引用、尾部多余字节、截断、非法标签、嵌套过深都报错。【公开/反编译：上游 C `opack_decode.c`、Android 参考】【本工程离线：UID 引用、越界引用、尾随字节测试】
- 本工程的防御性限制：解码输入最大 8 MiB、嵌套深度 32、节点数 65536；编码器不支持 float/double（本流程用不到）。这些是本工程自己的限制，不是协议要求。【本工程离线】

### 6.4 消息字典与错误字段

加密帧的明文是一个 OPACK 字典，键的语义：

| 键 | 含义 |
| --- | --- |
| `1` | 消息类型：`1`=事件（event），`2`=请求（request），`3`=响应（response） |
| `2` | body（具体内容，字典） |
| `3` | id（字符串）：请求/事件标识，如 `_bsCf`、`osrEventID` |
| `4` | xid（整数）：事务 ID，用于匹配请求与响应 |

【公开/反编译：上游 C `recovery.c`、Android 参考 `NearbyRecoverySession.java`、反编译 `SKSetupBase` / `SKConnection`】【上游实机：BasicConfig 请求/响应、EACS 事件在真实设备上成功收发】【本工程离线：模拟对端校验键 1/2/3/4】

错误字段：OPACK 字典顶层的 `_ec`（错误码）与 `_em`（错误信息）。本工程只判断是否存在这两个键；`_ec` 的具体数值含义未映射，只在提示里显示。配对阶段的错误还可能是 TLV type 7（见 §5.4）。【公开/反编译：上游 C/Android 参考与反编译】【待确认：错误码语义】

xid 规则：

- 客户端为每个请求分配一个递增的 xid；本工程从一个随机种子开始，`nextTransactionId()` 每次加一并跳过 0（上限 `Integer.MAX_VALUE`，避免符号位）。【本工程离线】
- BasicConfig 请求用 xid `X`；响应必须 `type == 3` 且键 `4 == X`，才会被接受；其它响应帧会被跳过，直到匹配或读帧次数耗尽（64 帧）。响应里的键 `3` 本工程不检查（测试模拟对端也不带键 `3`）。【公开/反编译：上游 C `recovery_basicconfig_decode` 只校验 type 与 transaction】【本工程离线】
- EACS 事件用下一个 xid 发送；等待状态事件时**不校验键 4**，只要求 `type == 1`、键 `3 == "osrEventID"`、body 是字典且 `NeRDState` 是字符串；上游 C 的 `recovery_erase` 同样只看这些字段。【公开/反编译】【待确认：真实设备是否在状态事件中回显 xid 或需要匹配；目前只是不校验】

## 7. BasicConfig 与门禁

### 7.1 读取

请求（加密帧 5 内，OPACK）：

```text
{
  1: 2,                                  # request
  2: {
       "NeRDVersionKey": 2,
       "NeRDSupportsMessaging": true,
       "NeRDSupportsOOBMessaging": true
     },
  3: "_bsCf",
  4: <xid>
}
```

响应（期望）：

```text
{
  1: 3,                                  # response
  2: { ...设备上报的配置字典... },
  4: <收到请求的 xid>
}
```

【公开/反编译：上游 C `recovery_basicconfig_encode`、Android 参考、`nearby_eacs.m` 的 `clientConfig`】【上游实机：真实 iPhone 返回稳定、可重复的 BasicConfig；`erase-tool` 的 macOS 路径读取过，其 Android 客户端是否真机读取过存在 §3.2 所述矛盾】【本工程离线】

### 7.2 门禁（本工程与上游 Mac 审阅条件一致）

| 字段 | 必须为 | 不满足时 |
| --- | --- | --- |
| `NeRDIntent` | 字符串 `"NeRDIntentRecoveryMenu"` | 校验失败 |
| `NeRDVersionKey` | 数值 `2` | 校验失败 |
| `NeRDSupportsMessaging` | 布尔 `true` | 校验失败 |
| `NeRDSupportsOOBMessaging` | 布尔 `true` | 校验失败 |
| `NeRDSupportsEACS` | 布尔 `false` | 校验失败 |

- 只有五项全过，`ConfigResult.audited` 才为 true；否则 `auditReasons` 列出每一项不匹配，UI 显示原因并断开，不发送任何命令。【本工程离线：门禁测试 + 模拟对端】
- `NeRDSupportsErase`、`NeRDEraseEnabled` 以及任何其它设备上报字段都会**显示**在配置区，但**不参与放行**。上游审阅客户端同样不检查这两个字段；`erase-tool` 在其测试 iPhone 上把 `NeRDSupportsEACS` 和 `NeRDEraseEnabled` 观察为 false，并明确说工具链里没人检查 `NeRDEraseEnabled`，也不清楚它到底控制什么。`NeRDSupportsErase` 同样不在审阅门禁里。本工程不猜测、不利用它们放行。【公开/反编译：`nearby_eacs.m` 的 `reviewedConfig()` 只检查五项；`erase-tool` README 对字段的说明】【上游实机：`erase-tool` 观察到的 `NeRDSupportsEACS=false`、`NeRDEraseEnabled=false`】
- 门禁对类型严格：`NeRDVersionKey` 必须是数值（`Number` 且 long 值 2），布尔字段必须是 `Boolean.TRUE`/`Boolean.FALSE`，字符串字段必须是字符串；缺失/类型不对都算失败。【本工程离线】
- 本工程的 `BasicConfig.format()` 会按优先顺序显示已知字段，再按名称排序显示其余字符串键字段；不丢弃未知字段（延续上游 C 的 `dump_dictionary` 思路）。【本工程离线】

### 7.3 抹除前重读

- 配对成功后，`MainActivity` 只有在 `heldConfig.audited == true` 时才保持会话并启用“抹除…”。【本工程离线】
- 用户确认抹除后，`NearbySession.eraseOnce()` 会**再次发送 `_bsCf` 并重新执行同样的五项门禁**；复核不通过时返回 `NOT_SENT`，不会发送 EACS。离线测试断言成功路径上 BasicConfig 被读了两次、EACS 只发一次。【本工程离线】
- 读配置失败/超时/错误响应发生在发送之前时，不会进入 EACS 写入；由 `MainActivity` 按“未发送”或超时处理（见 §8.4）。【本工程离线】

## 8. EACS 与状态

### 8.1 发送

在配置复核通过后，发送一条加密事件：

```text
{
  1: 1,                                  # event
  2: { "NeRDCommand": "NeRDCommandEACS" },
  3: "osrEventID",
  4: <xid>
}
```

【公开/反编译：上游 C `recovery_eacs_encode`、Android 参考、`nearby_eacs.m` 的 `allowedMessage()`】【上游实机：`nearby-recovery-eacs` 的 macOS SetupKit 路径发出一例并收到成功状态；`erase-tool` 的独立实现未触发】【本工程离线】

本工程只发送这一种业务命令。没有 `NeRDCommandRecover`、`NeRDCommandReboot`、`NeRDOOBCommandSelectSU` 等兜底或后续命令，也不下载/刷写固件。【公开/反编译：上游客户端的命令白名单与限制】【本工程离线】

### 8.2 等待状态

发送后最多读取 64 帧（`MAX_FRAMES_PER_STEP`），处理规则：

- 收到顶层 `_ec`/`_em` 错误 → 判定为**设备报告失败**（`REPORTED_FAILURE`）。
- 类型不是事件（`1`）的帧 → 跳过。
- 事件 id 不是 `osrEventID` 或 body 不是字典 → 跳过。
- body 里 `NeRDState` 不是字符串 → 跳过。
- `NeRDState == "NeRDStateEACSSuccess"` → `REPORTED_SUCCESS`，记录该状态，提示“标记成功，等待重启并完成擦除；最终以设备屏幕与系统版本为准”。【公开/反编译】【上游实机：一例收到该状态后设备重启擦除】
- `NeRDState == "NeRDStateEACSFailed"` → `REPORTED_FAILURE`，提示未发送兜底命令、停止并记录现象。【公开/反编译】
- 其它字符串状态 → `UNKNOWN`（未预期状态，结果未知，不要重试）。【本工程离线】
- 读帧时 IOException / EOF / 解密失败 / 协议错误 → `UNKNOWN`；64 帧内未收到状态 → `UNKNOWN`。【本工程离线】

**注意：`NeRDStateEACSSuccess` 只表示“EACS 标记阶段成功”，不等于擦除已经完成。** 上游研究认为设备随后会重启并执行 `Mobile_Obliterate`；最终是否完成、是否保留版本、是否可激活，以设备重启后的实际状态为准。【公开/研究】【上游实机：单例观察】

### 8.3 设备侧 EACS 语义（上游研究，不是本工程验证）

上游对特定固件（18.6.2 的 `nerd` / `mobile_obliterator`）的静态分析，加上一例 macOS 私有 SetupKit 实机记录，给出的状态机大致是：

```text
NeRDCommandEACS
  → setupCompletedDoEACS
  → TriggerEACS
  → ActionDoEACS
  → Mobile_Obliterate(MarkStart)
  → 成功：清除 boot-command，回报 NeRDStateEACSSuccess
  → CleanupAndReboot
  → 原系统重启后执行擦除
```

- 上游研究认为：手动菜单配置里的 `NeRDSupportsEACS=false` 是写死的宣告值，命令处理没有按该字段拦截 EACS；公共 26.1 反编译也看到同样的写法。【公开/研究：`nearby-recovery-eacs` RESEARCH.md；特定固件静态分析 + 公开反编译】
- 这套行为只在被分析的固件/版本和少量实机组合上被研究过；**不能推断所有 iOS/iPadOS 版本、所有机型都一致**。本工程把它当作待验证假设：门禁按上游审阅条件要求 `NeRDSupportsEACS=false`，但仍允许发送 EACS（否则研究路径没有意义）。【待确认】
- 上游同时指出：配对和恢复服务可能有自己的日志/清理副作用；客户端只限制“自己发出的命令”，不能保证设备端绝对零副作用。【公开/研究】
- 擦除后可能显示“锁定至所有者”（Locked to Owner），需要原绑定账户/所有者凭证激活；本路径**不绕过激活锁**，也不处理激活后的设置流程。【公开/研究：Apple Activation Lock；`nearby-recovery-eacs` 实机观察】
- 保留系统版本：上游只有个别成功案例（`nearby-recovery-eacs` 的 iPad mini A17 Pro / iPadOS 18.6.2；`version-safe-erase` 自述的 iPhone 16 Pro Max / iOS 27.2.1）。这不是通用保证；EACS 路径不包含固件下载，但也不等于任何设备都能保留版本。【公开/上游自述】【待确认】

### 8.4 结果分类与安全状态机

`NearbySession.eraseOnce()` 返回 `EraseOutcome`，`MainActivity` 再叠加 watchdog/连接状态，最终呈现给用户：

| 情况 | 协议层结果 | 界面/处理 |
| --- | --- | --- |
| 未配对、加密流未建立、或本次会话已发过 EACS | `NOT_SENT` | 不发送、不重试 |
| 发送前重新读取的 BasicConfig 未通过门禁 | `NOT_SENT` | 不发送；提示配置不一致；要求重新扫描 |
| 发送前读配置失败/超时/断线 | 抛异常，`eacsAttempted` 为 false | 归为“未发送/超时”；本轮仍须重新扫描 |
| 写入 EACS 时抛 IOException/加密异常/运行时异常 | `UNKNOWN` | **“结果未知，不要重试”**（写入可能已部分或全部到达设备） |
| 等待状态时断线、EOF、解密失败、协议错误 | `UNKNOWN` | 同上 |
| 等待状态时收到错误响应，或 `NeRDStateEACSFailed` | `REPORTED_FAILURE` | “设备报告失败”，不发送兜底命令；停止并记录 |
| 收到 `NeRDStateEACSSuccess` | `REPORTED_SUCCESS` | “标记成功”，等待设备重启擦除；**不要重复发送** |
| 收到其它 `NeRDState` 字符串 | `UNKNOWN` | “结果未知，不要重试” |
| 64 帧内没有匹配的状态事件 | `UNKNOWN` | “结果未知，不要重试” |
| 抹除阶段 120 秒 watchdog 触发且已尝试发送 | `UNKNOWN`（或异常后按 attempted 判定） | “结果未知，不要重试” |

【本工程离线：模拟对端覆盖成功、失败、未知状态、无回报、错误响应、配置不匹配、读配置错误；超时/watchdog 由代码核对，未在真机/真实 socket 上测过】

应用层还有几条独立于协议的保护（`MainActivity`，按审查后修复的代码）：

- **两阶段门禁**：`pairAndReadConfig()` 只读取并校验配置；只有 `sessionHeld == true && phase == PAIRED && heldConfig.audited` 时“抹除…”才可用；`confirmErase()` 和 `startErase()` 再次检查，`startErase()` 现在还检查 `phase == PAIRED` 与配置审计。配对不通过不会保持会话，也不会启用抹除。【本工程离线：代码核对；F-3 审查后修复，reviewer §9 复核确认】
- **每轮扫描最多一次抹除流程（正常流程；单进程）**：`startErase()` 一进入就把 `lastCycleEacsAttempted = true`；只有 `startScan()` 会清零。`startPairCheck()` 在 `lastCycleEacsAttempted` 为真时拒绝配对；抹除流程结束后关闭整个会话。因此，即使最终显示“未发送”，也必须重新扫描后才能再次配对/抹除。这比“实际写入后才算一次”更保守。重新扫描会清空候选并开启新一轮；**App 没有强制冷却计时**，失败/未知后的等待完全依赖操作者。【本工程离线；F-1 的跨进程边界见 §9.3】
- **不原地重试**：`NearbySession` 在写入前就设置 `eacsAttempted = true`；`eraseOnce()` 再次调用会返回 `NOT_SENT`（“本次会话已发送过抹除命令”）；`MainActivity` 也不会再次调用。没有自动重试、没有兜底命令。【本工程离线：测试断言 `peer.eacsCount == 1`，并覆盖第二次 `eraseOnce()` 被拒】
- **发送前确认**：必须勾选“设备归我所有/我有权管理且数据会被清除”的确认框，并输入大写 `ERASE`；否则不进入 `startErase()`。【本工程离线：代码核对】
- **抹除中不可取消**：`phase == ERASING` 时断开按钮禁用，`cancelOrDisconnect()` 与 `onBackPressed()` 都会拦截；watchdog 到 120 秒会关闭 socket 并让流程按结果未知/未发送收尾。【本工程离线：代码核对】
- **配对失败/取消/超时后重新扫描（F-5 审查后修复）**：`rescanRequired` 置真后，原候选的 Pair 按钮禁用、`startPairCheck()` 拦截；**改选扫描列表里的另一个候选也不解除**（N-3 后收紧），只有重新扫描会清除；`lastCycleEacsAttempted` 仍优先于它。【本工程离线：代码核对；reviewer §9 复核确认，N-3 为 §9 后追加】
- **过期回调作废（F-2/F-3 审查后修复）**：`operationToken` 递增；`finishPair`/`finishErase` 在 token 不匹配时只关 socket、清密钥；`finishPair` 同时用捕获的与当前的取消/超时标志判定，成功路径不再硬编码 `false`；`onScanFailed` 只在 `scanning && phase == SCANNING` 时处理。【本工程离线：代码核对；reviewer §9 复核确认】
- **§9 之后追加处理的 N-1～N-6**：`finishErase` 接收自己的 session，过期/销毁时只擦该会话，不再误擦当前 `heldSession`（N-1）；`closeHeldSession` 在 `isBusy()` 时不并发擦键，由 worker/finish 收尾时擦自己的会话（N-2）；`selectDevice` 不再清除 `rescanRequired`（N-3）；看门狗主线程回调先检查 `isBusy()`（N-4）；`readEncrypted` 跳过 NOOP/PS_CONFIG 最多 `MAX_FRAMES_PER_STEP`（64）次（N-5）；`finishErase` 重算 `timedOutNow`（N-6）。reviewer §9.6 追加复核确认 N-1～N-6 已修复；N-4 的 token 校验又在 §9.6 后补上：`armWatchdog` 捕获 token，整个超时动作在主线程先比对 `token == operationToken` 且 `isBusy()`，再置 `watchdogFired`/关 socket；`operationToken` 改为 `volatile`（§9.6 后追加，lead 自检）。【本工程离线：代码核对；详见 §9.4】
- **换目标会作废会话**：选择不同候选会关闭已保持的配对；同目标再次点击则保留会话。【本工程离线：代码核对】

**保留的边界（F-1/F-6，未改）**：

- **F-1**：`lastCycleEacsAttempted`、held session、`shownConfig`、日志都只在内存。旋转由 `configChanges` 保持、运行中 Back 在 busy/ERASING 时拦截，但系统杀进程、强制停止、“不保留活动”、后台回收、结果出来后退出重开都会丢失这些状态。重开后 App 不提示“上次已尝试”；要再发必须重新走完整流程（重新扫描 → 配对 → 输码 → 勾选 + 输入 `ERASE`），不是自动重发，但“只发一次”只在单次运行 + 单扫描周期内成立。**UNKNOWN/FAILED 后不要靠重开再试；先复制日志。**
- **F-6**：结果弹窗与日志仅内存；需要复盘时先“复制日志”（含 BLE 地址，分享前脱敏）。

### 8.5 超时与重试策略

| 项 | 值 | 性质 |
| --- | --- | --- |
| 配对（含连接、M1–M4、BasicConfig 读取）总超时 | 180 秒 | 本工程本地策略 |
| 抹除（复核配置 + 发送 + 等待状态）总超时 | 120 秒 | 本工程本地策略 |
| 单步最大读帧数 | 64 帧 | 本工程实现限制（上游 C 在配对/会话/恢复处也使用有限的 32/64 次循环） |
| 失败后的重试 | 不自动重试；重新扫描后由用户手动发起 | 本工程安全策略 + 上游“不要重试”建议 |

超时不是协议常量；上游 `nearby_eacs` 的总超时是 120 秒，本工程配对阶段用 180 秒。超时/断线发生时，如果 EACS 已经进入写入尝试，就按结果未知处理，不能推断“没执行”。【本工程离线 + 代码核对；**待确认**：真实设备的重启/擦除耗时与合适的超时值】

## 9. 审查后修复、§9/§9.6 复核、仍保留的差异与运行时边界

> 审查快照为 2026-12-21 14:05 左右的代码；F-2/F-3/F-4/F-5/F-7/F-8/F-9/F-10 的修复在 14:07–14:08 落地。reviewer 已在 §9（14:10–14:12）复核通过：**F-2/F-3/F-4/F-5/F-7/F-9 已修复；F-8/F-10 部分修复；F-1/F-6 仍开放；无新的阻断/高危问题**。此后 N-1～N-6 又在 §9 之后做了进一步处理，reviewer 在 §9.6 追加复核确认 **N-1～N-6 已修复**；N-4 的 token 校验又在 §9.6 后进一步补上（§9.6 后追加，lead 自检；见 §9.4 与 [independent-review.md](independent-review.md) §9.6）。修复后本工程自测仍为 87 / 87 通过（JDK 17），但没有真机验证。

### 9.1 审查后已修复（reviewer §9 复核确认）

| 发现 | 修复内容 | 状态 |
| --- | --- | --- |
| F-2 配对成功与取消/超时竞态 | 成功路径也捕获 `operationCancelled`/`watchdogFired`；`finishPair` 用 `cancelledNow`/`timedOutNow` 判定；`operationToken` 使过期回调只关 socket、不持有会话；取消/超时也置 `rescanRequired` | 已修复（§9 确认） |
| F-3 迟到 `onScanFailed` / 状态机 | `onScanFailed` 仅在 `scanning && phase == SCANNING` 时处理；`startErase()` 要求 `phase == PAIRED` 且 `heldConfig.audited`；`operationToken` 防过期 `finishPair`/`finishErase` | 已修复（§9 确认） |
| F-4 PIN 销毁竞态 | `showPinDialog` 遇 `destroyed` 会 `complete(null)`；`requestPinBlocking` 设置 `activePinPrompt` 后二次检查 `destroyed` | 已修复（§9 确认） |
| F-5 配对失败不强制重扫 | 新增 `rescanRequired`：失败/超时/取消/配置不匹配后原候选 Pair 禁用、`startPairCheck()` 拦截；N-3 后进一步收紧为改选另一个候选也不解除 | 已修复（§9 确认；N-3 为 §9 后追加） |
| F-7 旧配置显示 | 新增 `configReauditPending`：抹除开始徽标显示“正在复核配置”；预读失败且未发送时清空旧配置 | 已修复（§9 确认） |
| F-8 协议边界（部分） | 加密阶段跳过 `PS_CONFIG(8)`；`NeRDVersionKey` 只接受整数 2；OPACK 重复键保留第一个；SRP salt ≤ 64 字节 | 部分修复（§9 确认） |
| F-9 自测编码 | 测试类头与本文/README 命令使用 `-encoding UTF-8` / `-Dfile.encoding=UTF-8` | 已修复（§9 确认） |
| F-10 内存密钥 | 新增 `NearbySession.wipeSecrets()`；`MainActivity` 在关闭/结束会话时清零密钥与 nonce；Java 字符串（六位码、证明）仍无法可靠清零 | 部分修复（§9 确认） |

### 9.2 仍保留的协议/实现差异

这些是 §9 复核后仍保留的边界；其中 F-8 的 #2（错误帧判定）、#3（未预期状态归 `UNKNOWN`）、#6（空 TLV 7）、#7（帧上限 1 MiB）、#8（OPACK 深度/浮点）、#10（nonce 回绕）与审查时一致；其余为设计/环境边界。大多数只在异常/畸形设备或特定系统上才有意义，正常真实设备流量未触发：

1. **没有 PairVerify**：本工程只实现审阅过的 Pair-Setup → `main` 流路径；若目标要求 PairVerify，会失败在 M4 之后或加密阶段，不会发 EACS。【待确认】
2. **单帧大小上限**：本工程 1 MiB，上游 C 256 KiB；都受 24-bit 限制。超限直接报错，不尝试部分读取。【本工程离线】
3. **错误帧判定时机更早**：本工程在检查 `type`/`xid`/`event` 之前，只要顶层出现 `_ec`/`_em` 就按错误处理；上游 C 在 BasicConfig 只解码匹配事务的响应，在 EACS 等待时可能忽略无关错误帧。更保守；若真实设备发无关错误帧，本工程会提前终止。【公开/反编译；待确认】
4. **未预期 EACS 状态归 `UNKNOWN`**：上游 C 把任何非 Success 状态归失败；本工程对 `NeRDStateEACSFailed` 以外的未知字符串归 `UNKNOWN`（仍不重试）。【公开/反编译】
5. **状态事件的 xid 不校验**：本工程与上游 C 相同，只按事件类型/id/body 判定；若某系统要求严格匹配键 4，可能把状态事件当普通事件而超时（结果未知），不会误判成功。【公开/反编译；待确认】
6. **Pair-Setup 额外 TLV 与限流 flags**：M2/M4 出现未知 TLV 会被忽略；限流/提示 flags（反编译 `SKConnection` 的 `throttleSeconds` 等）本工程没有解析，遇到限流可能表现为不显示码或 M3/M4 失败。【公开/反编译；待确认】
7. **Pairing 错误码映射**：码 2–7 的语义沿用上游 Android 参考；不同固件的错误码可能不同。【待确认】
8. **空 TLV 7 与错误帧处理**：上游 C 把“TLV 7 存在但长度为 0”当无错误；本工程只要看到 TLV 7 就按错误处理（空值按错误码 1）。【本工程离线】
9. **OPACK 边界**：本工程深度上限 32（参考 C 为 16），解码支持并缓存 float/double（参考 C 不支持；本工程编码器也不输出 float）。【公开/反编译】【本工程离线】
10. **nonce 回绕**：上游 C 在 96-bit 溢出时报错；本工程回绕（实际会话远达不到）。【公开/反编译】【本工程离线】
11. **收到状态后立即关闭连接**：本工程收到 `EACSSuccess`/`EACSFailed`/错误后立即关闭 L2CAP socket；上游 macOS 原型 `nearby_eacs.m` 在 `EACSSuccess` 后等 3 秒再退出。是否影响设备后续重启/擦除未实机验证。【公开/反编译：`nearby_eacs.m`；本工程离线：代码核对】【待确认】
12. **`lastCycleEacsAttempted` 置位时机与无冷却**：进入抹除流程即置位，即使未发送也需重新扫描；重新扫描重置；App 没有强制冷却计时。属于本地安全策略，不是协议要求。【本工程离线】
13. **无设备侧日志/抓包**：本工程无法观察设备内部状态机；`NeRDState` 只是设备回传字符串。【待确认】
14. **Android 传输未验证**：扫描过滤、L2CAP、线程/超时/取消、权限、厂商 BLE 栈只有代码与离线验证，无真实数据传输。【本工程真机：无】

### 9.3 保留的运行边界（F-1、F-6）与未定论项（T-1）

- **F-1（保留，未改）**：一次性标记、会话、配置区、结果与日志都只在内存；旋转由 `configChanges` 保持、运行中 Back 在 busy/ERASING 被拦截，但系统杀进程、强制停止、“不保留活动”、后台回收、或结果出来后退出重开都会丢失。重开后没有“上次已尝试”提示；要再发必须重新扫描 → 配对 → 输码 → 勾选 + 输入 `ERASE`，不是自动重发，但“只发一次”只在单次运行 + 单扫描周期内成立。**UNKNOWN/FAILED 后不要靠重开再试；先复制日志。**
- **F-6（保留，未改）**：日志与结果仅内存；需要复盘时先“复制日志”（含 BLE 地址，分享前脱敏）。
- **T-1（未定论）**：`erase-tool` 的 README/VALIDATION 称 Android 客户端实机读取过 BasicConfig，其 Android `MainActivity.java` 注释却写 BLE/L2CAP glue 未在真机跑过；两者矛盾。本文不把上游 Android 传输当已验证证据；相对明确的上游实机路径是 C/macOS（CoreBluetooth + L2CAP）和 `nearby-recovery-eacs` 的 macOS SetupKit。见 §3.2 与 [independent-review.md](independent-review.md) T-1。
- reviewer §9/§9.6 未发现新的阻断/高危问题；上述修复与 N-1～N-6 均已复核；全部未实机验收。

### 9.4 §9 之后进一步处理的低风险残余（N-1～N-6）

reviewer §9.3 列出 N-1～N-6 后，lead 又对最新代码做了以下处理；reviewer 已在 §9.6 追加复核确认 **N-1～N-6 已修复**；N-4 的 token 校验在 §9.6 后进一步补上（见下）：

| 编号 | §9.3 中的残余 | 最新处理（14:13–14:16 源码；N-4 token 校验为 14:16 后追加） |
| --- | --- | --- |
| N-1 | `finishErase` 过期回调分支误擦当前 `heldSession` | `finishErase` 接收自己的 `session`；token 不匹配/销毁时只擦该会话；正常收尾分别擦 `heldSession` 与回调自己的 session，不再误擦新会话 |
| N-2 | `onDestroy` 与 erase worker 并发擦键 | `closeHeldSession` 只在 `!isBusy()` 时 `wipeSecrets()`；ERASING/配对中由 `finishErase`/`finishPair` 收尾时擦自己的会话 |
| N-3 | 旧代码改选候选可解除 `rescanRequired` | `selectDevice` 不再清除 `rescanRequired`；失败/超时/取消/配置不匹配后，改选另一个候选也不解除，**必须重新扫描** |
| N-4 | 配对成功后迟到看门狗误报超时 | 看门狗主线程 runnable 先检查 `isBusy()`；§9.6 指出“未校验 token”的残留后，又将整个超时动作放到主线程：`armWatchdog` 捕获 token，先比对 `token == operationToken` 且 `isBusy()` 才置 `watchdogFired`/关 socket；`operationToken` 改为 `volatile`（§9.6 后追加，lead 自检） |
| N-5 | `readEncrypted` 跳过循环无单次上限 | 跳过 NOOP/PS_CONFIG 的循环限制为 `MAX_FRAMES_PER_STEP`（64）次，超限报错 |
| N-6 | `finishErase` 未用当前 `watchdogFired` | `finishErase` 重算 `timedOutNow`（`timedOut` 与 `watchdogFired` 任一为真），用于 `UNKNOWN`/`NOT_SENT` 的分支与文案 |

这些处理改变的是运行时/文案边界，不改变门禁与一次性逻辑；reviewer §9.6 已追加复核确认 N-1～N-6 已修复，N-4 的 token 校验为 §9.6 后追加（lead 自检）；仍未真机验证。F-8 四处修复当时未加入 87 项自测（reviewer 用临时探针验证过）；**0.1.1 已补断言（§14，122 项），并新增跨进程 AttemptRecord（F-1/F-6）（§14，lead 自测，未经 reviewer 复核）**。

## 10. 离线测试

### 10.1 运行方式

在 `nearby-erase-android` 根目录，使用 JDK 17（本机可复用环境在 `%USERPROFILE%\android-build-env\jdk\jdk17.0.21_0`）：

```powershell
$jdk = "$env:USERPROFILE\android-build-env\jdk\jdk17.0.21_0"
New-Item -ItemType Directory -Force out | Out-Null
& "$jdk\bin\javac.exe" -encoding UTF-8 -d out `
  (Get-ChildItem app\src\main\java\com\papermo\nearbyerase\protocol\*.java, `
                app\src\main\java\com\papermo\nearbyerase\state\*.java).FullName `
  tools\ProtocolSelfTest.java
& "$jdk\bin\java.exe" '-Dfile.encoding=UTF-8' -cp out ProtocolSelfTest
```

本次运行结果（JDK 17.0.21，Windows，2026-12-23；0.1.1 版本）：

```text
122 passed, 0 failed
```

（0.1.0 版本在 2026-12-21 的运行结果为 `87 passed, 0 failed`；0.1.1 追加的 35 项见 §10.2 表与 §14。2026-12-26 追加 2 项：RFC 8439 §2.8.2 ChaCha20-Poly1305 已知答案向量、`randomBytes` 长度；当前基线为 `124 passed, 0 failed`。）

### 10.2 覆盖范围

测试文件里包含一个独立的模拟设备对端（`MockPeer`），用管道模拟字节流，实现了 SRP 服务端、M2/M4、`_bsCf` 响应、EACS 状态/错误以及单次发送检查。它**不**使用蓝牙、Android API 或真实设备。

| 测试组 | 覆盖内容 |
| --- | --- |
| TLV8 | 600 字节 value 分片/合并、短 value、截断拒绝 |
| OPACK | 字典/数组/整数/字符串/data/bool/null 往返；扩展整数；UID 引用、越界引用拒绝、尾随字节拒绝；内联与扩展整数编码 |
| SRP / HKDF / AEAD | 固定 SRP 向量（`A`、ClientProof、ServerProof、共享密钥）与独立 Python oracle 一致；HKDF 向量与独立 Python 计算一致且确定性；AEAD tag 长度、往返、篡改拒绝、错误 AAD 拒绝；nonce 小端递增与 96-bit 回绕 |
| BasicConfig 门禁 | 审阅配置通过；`EACS=true`、版本 3、非 RecoveryMenu、缺 OOB、null 配置拒绝；额外字段保留展示 |
| 帧层 | 帧头编码、24-bit 长度溢出拒绝、读写往返 |
| 会话成功路径 | 配对 + 配置通过；配对阶段 1 次 BasicConfig；监听器收到配置；EACS 成功；**恰好 1 次 EACS**；EACS 前**再次读取 BasicConfig**（共 2 次）；再次调用 `eraseOnce()` 返回 `NOT_SENT` 且对端不会收到第二个 EACS；模拟对端无协议错误且干净退出 |
| 配置不匹配 | 配对后门禁失败；EACS 不发送；对端收到 0 个 EACS |
| 错误验证码 | 配对失败；不读配置；不发 EACS |
| 错误服务端证明 | 配对失败；不发 EACS |
| EACS 失败 | 收到 `NeRDStateEACSFailed` → `REPORTED_FAILURE`；只发 1 次 EACS |
| 未知状态 | 收到其它 `NeRDState` → `UNKNOWN`；只发 1 次 EACS |
| 无回报 | 发送后对端断开 → `UNKNOWN`，`commandAttempted=true`；只发 1 次 EACS |
| EACS 错误响应 | 事件被拒绝（`_ec`/`_em`）→ `REPORTED_FAILURE`；只发 1 次 EACS |
| 配置读取错误 | 配对阶段 `_bsCf` 返回错误 → 抛出异常；不发 EACS |

共 87 个断言，全部通过。

**0.1.1 追加（2026-12-23）**：新增 35 个断言，共 **122 个断言，全部通过**：

| 新增组 | 数量 | 内容 |
| --- | --- | --- |
| F-8 协议边界（`testAuditEdgeCases`） | 6 | OPACK 重复键保留首值；SRP salt 65 字节被拒；`NeRDVersionKey` 整数 `2` 通过、浮点 `2.0` 拒绝、字符串 `"2"` 拒绝 |
| `AttemptRecord` 策略（`testAttemptRecord`） | 23 | `start()` 为 `IN_PROGRESS` 且阻断；`finish()` 写入终止阶段与时间戳；`SUCCESS/FAILURE/UNKNOWN` 阻断、`NOT_SENT` 不阻断；详情单行化/截断（≤160 字符、以 `…` 结尾）；空地址占位；`encode/decode` 无损往返；null/垃圾/未知阶段/非数字时间解码为 null；`finish(IN_PROGRESS)` 被拒；摘要时间/地址/阶段标签 |
| 加密阶段控制帧噪声（`testSessionSkipsControlNoiseInEncryptedPhase`） | 6 | 对端在 BasicConfig 响应前与 EACS 状态事件前各插入 NOOP(1) + PS_CONFIG(8)（不加密、不占 nonce）；客户端仍通过门禁、收到 `REPORTED_SUCCESS`、EACS 恰好 1 次、BasicConfig 读取 2 次、对端无协议错误且线程干净退出 |

独立复核另在临时目录写了 28 项补充测试（不在仓库内，覆盖“配对时配置通过、发送前重读变为不匹配 → 不发送”“同会话第二次 `eraseOnce()` 被拒”等），并用纯 Python 重算 SRP/HKDF、独立实现 RFC 8439 与 Java 输出逐字节比对，详见 [independent-review.md](independent-review.md) §5。这些是额外证据，不是真机验证。

### 10.3 测试没覆盖什么

- 真实 BLE 扫描与广播过滤（`MainActivity.isNearbyRecoveryAdvertisement` 仅有代码路径，没有单测；`ProtocolSelfTest` 不调用 `MainActivity`）。
- 真实 `BluetoothDevice.createInsecureL2capChannel`、socket 连接、流式分片、MTU/credits、连接取消与超时。
- Android 权限、定位开关、蓝牙开关、OEM BLE 栈差异。
- 真实设备的 M2/M4 字段细节、错误码、限流、地址轮换、状态事件形状。
- `MainActivity` 的 UI/弹窗/线程/watchdog 交互（只做了代码核对；测试运行的是 `NearbySession` 和协议类）。
- 真正的 EACS 发送、设备重启/擦除、版本保留、激活锁。
- 真实 SRP 握手（真实设备的 salt/B/证明）与真实加密会话的互操作。
- 跨 iOS/iPadOS 版本和机型的行为。

SRP 向量（A / ClientProof / ServerProof / 共享密钥）与 HKDF-SHA512 向量曾用独立 Python 计算核对，期望值完整写在 `tools/ProtocolSelfTest.java` 里；如果要复核来源，可以参考上游 `erase-tool/tools` 中的 Python 脚本自行重算。

注意：`MockPeer` 复用本工程的 `Crypto`/`Srp`/`Opack`/`FrameCodec`，属于同源往返；独立复核的 Python 交叉验证与 28 项补充测试提供额外独立证据（见 [independent-review.md](independent-review.md) §5）。审查后修复的 `operationToken`/`rescanRequired`/生命周期逻辑（F-2/F-3/F-5/F-7）不在原 87 项自测内，已由 reviewer §9 复核；F-8 四处修复当时未加入自测（临时探针验证），**0.1.1 已加入**（见上表与 §14）；N-1～N-6 为 §9 后追加修改，已由 reviewer §9.6 追加复核；N-4 的 token 校验为 §9.6 后追加（lead 自检）。上述均仍需运行时/真机验证。**0.1.1 新增的 `AttemptRecord` 只测试纯 Java 策略类；`MainActivity` 里 SharedPreferences 的读写、横幅/弹窗与锁定交互不在 JVM 自测内（仅编译、lint 与代码核对）。**

## 11. 待实机确认清单

按优先级排列，任何一项都建议先只做“配对 + 读配置”，最后才考虑 EACS：

1. **Android 传输**：本工程在真实 Android 10–15 设备上的扫描过滤、候选地址轮换、`createInsecureL2capChannel(0x82)` 连接、流读取与断开行为；不同厂商 BLE 栈差异。
2. **Pair-Setup 互操作**：真实目标是否接受 M1 的 method/flags；M2 的 salt/B 长度与额外 TLV；六位码提示与限流；M4 证明校验；错误码 2–7 是否与映射一致。
3. **是否需要 PairVerify**：目标 iOS/iPadOS 版本/机型在 Pair-Setup 后是否直接接受 `main` 加密流；若要求 PairVerify，本工程会失败在 M4 之后/加密阶段。
4. **加密会话与 BasicConfig**：真实设备对帧头 AAD、nonce 递增、OPACK 编码、BasicConfig 请求字段的接受程度；响应中是否存在键 3、状态事件是否带/校验键 4；加密阶段是否出现帧 8（审查后已改为跳过，§9 复核确认）。
5. **门禁字段**：真实设备上 `NeRDIntent`、`NeRDVersionKey`、Messaging/OOB、EACS 的具体值；`NeRDSupportsErase`、`NeRDEraseEnabled` 的实际值与含义（上游把 `NeRDEraseEnabled` 观察为 false）；这些字段在不同系统版本上的变化。
6. **EACS 实机路径**：独立 Android 实现能否收到 `NeRDStateEACSSuccess`；`NeRDStateEACSFailed` 或错误响应的实际形态；设备是否重启并真正擦除；擦除耗时；收到状态后立即关闭 L2CAP 是否影响设备后续处理（上游 macOS 原型会等 3 秒）。
7. **版本与设备矩阵**：哪些 iPhone/iPad 型号、哪些 iOS/iPadOS 版本会出现“附近恢复”菜单并接受此路径；是否保留系统版本；是否进入“锁定至所有者”；激活结果。
8. **重复尝试与失败语义**：EACSSuccess 后重复发送会怎样（本工程不重试，不做实验）；失败/超时后设备端是否会清理状态、限流多久；是否需要冷却或重启。
9. **设备端副作用**：仅配对、仅读 BasicConfig、发送失败后，设备是否记录日志、清理数据或改变状态；上游提醒“客户端限制自身命令不等于设备端零副作用”。
10. **非 EACS 假设**：`NeRDSupportsEACS=false` 不拦截命令，只是上游特定固件/单例观察；其它版本是否同样如此未知。
11. **MacBook 2014 / OCLP**：Intel + BCM20702 + L2CAP CoC、Sonoma/Sequoia/Tahoe 下的 SetupKit 私有 API 兼容性；详见 [MACBOOK-2014.md](MACBOOK-2014.md)。
12. **上游 Android 实机验证的矛盾（T-1）**：`erase-tool` README/VALIDATION 与 Android 源文件注释互相矛盾，需要上游作者或原始记录澄清；不能当成本工程 Android 传输的已验证依据。
13. **审查后修复项的复核**：F-2/F-3/F-4/F-5/F-7/F-9 已按 14:07–14:08 代码修复并由 reviewer §9 复核确认；F-8/F-10 部分修复；N-1～N-6 在 §9 后进一步处理，并由 reviewer §9.6 追加复核确认；N-4 的 token 校验为 §9.6 后追加（lead 自检）。F-1/F-6 已在 0.1.1 做了跨进程记录与日志快照（§14，lead 自测，未经独立复核），仍需要在真实进程生命周期/设备上确认操作影响（尤其是 UNKNOWN 后解锁再试的风险）。

## 12. 证据总表

| 项目 | 公开/反编译 | 上游实机 | 本工程离线 | 本工程真机 | 待确认点 |
| --- | --- | --- | --- | --- | --- |
| 广播 `0x004C` + `0x0F/0x25` | 是 | 是（`erase-tool` macOS） | 代码核对 | 无 | Android 厂商扫描差异 |
| L2CAP CoC PSM `0x82` | 是 | 是（macOS/C）；Android 说法矛盾（T-1） | 代码核对 | 无 | 本工程 Android 真机 |
| 帧头/帧类型 2/3/5/8 | 是 | 是（C/macOS 的 2/3/5 路径） | 是 | 无 | 真实设备是否会发 4/6/7 |
| Pair-Setup M1–M4 | 是 | 是（C/macOS 参考） | 是（模拟对端） | 无 | 真实 M2/M4 字段、限流 |
| SRP-6a 3072/g=5/SHA-512 | 是 | 是（C/macOS 参考） | 是（向量） | 无 | 真实设备互操作 |
| 无 PairVerify、直接 `main` 流 | 是 | 是（C/macOS + SetupKit 审阅流程） | 是 | 无 | 其它 OS/机型是否要求 |
| HKDF info / 空 salt | 是 | 是（C/macOS 参考） | 是（向量） | 无 | — |
| ChaCha20-Poly1305 / nonce / AAD | 是 | 是（C/macOS 参考） | 是 | 无 | 真实设备互操作 |
| OPACK 与消息键 1/2/3/4 | 是 | 是（C/macOS 参考） | 是 | 无 | 响应键 3、事件 xid |
| `_bsCf` + 五项门禁 | 是 | 是（C/macOS 配置值被观察） | 是 | 无 | 各系统字段变化 |
| `NeRDSupportsErase`/`NeRDEraseEnabled` 不参与放行 | 是 | 上游把 `NeRDSupportsEACS`/`NeRDEraseEnabled` 观察为 false；`NeRDSupportsErase` 不在审阅门禁 | 是 | 无 | 真实语义 |
| EACS 事件与状态字符串 | 是 | 是（macOS SetupKit 一例） | 是 | 无 | Android 独立实现 |
| `EACS=false` 不拦截（假设） | 是（特定固件研究） | 单例 | 不适用（按假设实现） | 无 | 其它固件/版本 |
| 设备侧擦除/重启/保版本 | 是（研究/状态机） | 个别案例 | 不适用 | 无 | 通用性 |
| 每轮一次/不重试/结果未知 | 本工程策略 | 上游建议不重试 | 是 | 无 | 真机超时与恢复行为 |
| 一次性/持久化/取消竞态（F-1/F-2/F-3） | 本工程策略 | 上游建议不重试 | 审查快照发现；F-2/F-3 审查后已修复（§9 确认）；F-1 原保留，0.1.1 已加跨进程 AttemptRecord（§14，lead 自测）；N-1～N-6 §9 后进一步处理（§9.6 确认；N-4 token 校验为 §9.6 后追加）；原 87 项自测不含 MainActivity，0.1.1 的 122 项仅覆盖纯 Java AttemptRecord 策略 | 无 | 运行时/进程重建验证 |
| 180s / 120s 超时 | 本工程策略 | 上游 120s 总超时 | 代码核对 | 无 | 实际耗时 |

> 本表的“上游实机”默认指 C/macOS 参考或 `nearby-recovery-eacs` 的 macOS SetupKit 路径；Android 参考的实机说法受 §3.2/T-1 影响，未定论。reviewer §9 已复核确认 F-2/F-3/F-4/F-5/F-7/F-9 已修复、F-8/F-10 部分修复、F-1/F-6 开放；N-1～N-6 为 §9 后追加处理，reviewer §9.6 追加复核确认；N-4 token 校验为 §9.6 后追加（lead 自检）。

## 13. 参考链接

- [独立复核报告](independent-review.md)（2026-12-21，14:05 快照 + §9 修复后复核 + §9.6 N-1～N-6 追加复核；N-4 token 校验为 §9.6 后追加；不是实机验收）
- [dreampiggy/nearby-recovery-eacs](https://github.com/dreampiggy/nearby-recovery-eacs)（原研究、macOS SetupKit 客户端、RESEARCH / VALIDATION）
- [rhcp011235/erase-tool](https://github.com/rhcp011235/erase-tool)（C 与 Android 参考实现、README / VALIDATION、`src/`、`android/`、`tools/`）
- [MchinaMd57764/version-safe-erase](https://github.com/MchinaMd57764/version-safe-erase)（可行性笔记、iOS/macOS 客户端、风险说明）
- [Apple：使用附近设备恢复 iPhone 或 iPad](https://support.apple.com/en-us/121133)
- [Apple：Activation Lock](https://support.apple.com/en-us/108794)
- 上游 RESEARCH 引用的公开反编译：[NeRDTapToManager.mm（26.1）](https://github.com/EthanArbuckle/iPhone18-3_26.1_23B85_Restore/blob/90aa0cfe59d9682b4265e1354c8b19ec3c7823ab/usr/libexec/nerd/NeRDTapToManager.mm#L1867)、[RecoverDeviceUI（18.2）](https://github.com/EthanArbuckle/iPhone17-1_18.2_22C152_Restore/blob/main/Applications/RecoverDeviceUI.app/RecoverDeviceUIExtensionRemoteViewController.m)、[SKSetupClient（18.2）](https://github.com/EthanArbuckle/iPhone17-1_18.2_22C152_Restore/blob/main/System/Library/PrivateFrameworks/SetupKit.framework/SKSetupClient.m)

## 14. 0.1.1-experimental 变更（2026-12-23，lead 自测，未经独立复核）

0.1.1 只改客户端状态持久化、构建/测试与文档；**协议帧格式、密码学、BasicConfig 门禁、EACS 消息均未改动**（`app/src/main/java/com/papermo/nearbyerase/protocol/` 包内没有改动任何文件）。

### 14.1 F-1：跨进程尝试记录与重启锁定

- **新类** `state/AttemptRecord.java`（纯 Java）：字段 `startedAt`、`finishedAt`、`address`、`phase`（`IN_PROGRESS / SUCCESS / FAILURE / UNKNOWN / NOT_SENT`）、`detail`（≤160 字符、单行）。`encode()/decode()` 为 6 行纯文本（`v1`），`decode` 对 null/损坏/未知阶段/非法时间返回 null 而不抛异常。不保存验证码、密钥、SRP 证明或协议负载。
- **写入时机**（`MainActivity`）：
  1. `startErase()`（用户勾选 + 输入 `ERASE` 并点“发送抹除命令”之后、worker 启动之前）：`AttemptRecord.start()` → `SharedPreferences.commit()` 写 `IN_PROGRESS`，并写入 `attempt history`。即使进程在此后任何时刻被杀/崩溃，下次启动也按“可能已送达”处理。
  2. `finishErase()` 各结果分支：`REPORTED_SUCCESS → SUCCESS`；`REPORTED_FAILURE → FAILURE`；`UNKNOWN`（含命令发送后异常/断线/超时）→ `UNKNOWN`；`NOT_SENT`（配置复核失败/发送前超时/异常，`attempted == false`）→ `NOT_SENT`。`finishErase` 若因 token 不匹配或 Activity 已销毁提前返回，记录保持 `IN_PROGRESS`（保守）。
- **重启门禁**：`onCreate()` 读取 `nearby_erase_attempt_history` 的 `last_attempt`。若记录存在且 `isBlocking()`（除 `NOT_SENT` 外的全部阶段），顶部警示横幅显示“上次抹除尝试尚未确认：…”，并**拦截 `startScan()` / `startPairCheck()` / `confirmErase()`**（`ensureAttemptGate()`），弹窗要求用户点“已确认设备状态，解锁”。解锁只改内存标志；**每次重新启动都会再次要求确认**。`NOT_SENT` 不锁定，仅显示信息横幅。非锁定状态下弹窗提供“清除记录”（同时删记录与日志快照）；锁定状态下不提供清除按钮，避免绕过确认。
- **实时状态不受影响**：本次运行内仍由原有 `lastCycleEacsAttempted` / `rescanRequired` / `phase` 状态机约束；启动横幅只展示上一次进程留下的记录；一旦本次运行进入抹除流程，横幅隐藏，`last_attempt` 被新记录覆盖。

### 14.2 F-6：抹除流程日志快照

- 进入抹除流程时与 `finishErase()` 结束时调用 `persistAttemptLog()`：取内存日志（`logLines`，上限 350 行）最后 ≤120 行、≤12000 字符，写入同一私有 SharedPreferences 的 `last_attempt_log`。
- 下次 `onCreate()` 若存在记录与快照，清空内存日志后先插入分隔行“—— 上次会话保存的抹除流程日志（N 行）——”，再载入快照；界面日志区继续追加本次运行日志。`recordAttemptStart()` 会先删除旧快照。
- 普通扫描/配对日志仍只在内存；不保存验证码。SharedPreferences 文件位于应用沙箱，`allowBackup=false` 且 `dataExtractionRules` 排除全部 cloud-backup / device-transfer 域。

### 14.3 F-8 断言与 Mock 整合

- `tools/ProtocolSelfTest.java`：新增 `testAuditEdgeCases`、`testAttemptRecord`、`testSessionSkipsControlNoiseInEncryptedPhase`（详见 §10.2 表）；自测编译需同时包含 `state/*.java`；总数 87 → **122 passed, 0 failed**（JDK 17，`-encoding UTF-8` / `-Dfile.encoding=UTF-8`）。`mock-target/tools/MockLoopbackTest.java` 仍为 **77 passed, 0 failed**。
- Mock 构建（上游 turn 5 遗留工作，本轮完成验证与整合）：`app/build.gradle.kts` 的 `mock` buildType（applicationId 后缀 `.mock`、`MOCK_BUILD=true`、默认目标 PSM `0x0081`，可在界面改）；debug/release 固定 `0x82`；`mock-target` 模块提供安卓假目标（动态 PSM、固定码 `123456`、配置/EACS 场景快照）。完整说明见 [../mock-target/README.md](../mock-target/README.md) 与根 README“无 Apple 设备：双机 Mock 测试”。
- 版本：`versionName 0.1.1-experimental`、`versionCode 2`；日志首行版本改用 `BuildConfig.VERSION_NAME`。
- 构建验证（2026-12-23）：`:app:assembleDebug`、`:app:assembleRelease`、`:app:assembleMock`、`:app:lintDebug`、`:mock-target:assembleDebug`、`:mock-target:lintDebug` 均 `BUILD SUCCESSFUL`。
- 复核状态：以上均未经过独立 reviewer 复核；`MainActivity` 的 SharedPreferences / 横幅 / 弹窗逻辑只做了代码核对与编译/lint，未在真机上执行。0.1.1 已作为正式 Release 上传 GitHub Releases（0.1.1 的 Release APK 为 PR #1 合入前构建；PR #1 的 Android 修复在 main，尚未包含在该 APK 中）；0.1.0-experimental 在 2026-12-23 有一例真机成功记录（iPhone 16 Pro / iOS 27.3）；**0.1.1-experimental 在 2026-12-26 也有一例真机成功记录（Android 12 Sharp SH-RM15 → iPhone 15 Pro / iOS 26.0.1）**，但 F-1/F-6 的跨进程异常路径尚未单独真机走查；不能用来绕过密码锁或激活锁。详见 [2026-12-23](REAL-DEVICE-TEST-2026-12-23.md) 与 [2026-12-26](REAL-DEVICE-TEST-2026-12-26.md) 记录。

---

最后更新：2026-12-23（0.1.1：F-1/F-6 持久化、F-8 断言补齐、Mock 双机测试整合；0.1.1 变更为 lead 自测，未经独立复核）。协议结论只对应当前公开资料、本工程代码与离线测试；实机结果可能改变其中若干条，尤其是 §11。
