# 实机验证记录 · 2026-12-23

> **⛔ 不能用于绕过密码锁或激活锁。** 本记录只证明：在目标已进入“附近恢复 / 两台设备靠近”界面、能看到六位验证码的前提下，工具可完成擦除。它不能解锁屏幕、破解或绕过锁屏密码，也不能绕过 Apple ID/激活锁；抹除后设备仍可能需要原绑定账户凭证才能激活。仅限自有设备。

## 结论

用户用 **`NearbyErase-0.1.0-experimental.apk`**（GitHub Release 资产，84,970 字节，SHA-256 `da991dac604d0154b881b3964ec0ea65a6a8a495668f1c48f516d0b9ecc94284`）在 **Android 15 · Redmi Note 12 Turbo（23049RAD8C，OS 3.0.5.0VMRCNXM）** 上，对 **iPhone 16 Pro / iOS 27.3** 完成了一次完整流程：

1. 扫描到 Apple `0x004C` / `0x0F` / `0x25` 候选；
2. 通过 BLE L2CAP CoC（PSM `0x82`）连接；
3. Pair-Setup M1–M4 + 六位验证码，加密会话建立；
4. 读取 BasicConfig，五项门禁通过；
5. 发送 `NeRDCommandEACS`；
6. 设备回报 `NeRDStateEACSSuccess`；
7. **用户确认：设备擦除完成，系统版本保留在 iOS 27.3。**

前 6 项有用户提供的 App 截图与运行日志；第 7 项为用户文字确认。**这是本工程第一条完整实机成功记录**；测试设备为 Android 15 · Redmi Note 12 Turbo（23049RAD8C，OS 3.0.5.0VMRCNXM） + iPhone 16 Pro（iOS 27.3）。

## 脱敏后的时间线

```text
17:25:10  开始扫描附近恢复广播（Apple 0x0F / 0x25）…
17:25:10  发现候选（RSSI -38 dBm；BLE 地址已省略）
17:25:27  连接指定候选；正在打开 L2CAP 通道…
17:25:28  L2CAP 已连接，开始 Pair-Setup
17:25:28  目标设备应已显示六位验证码（验证码不记录）
17:25:32  配对成功，加密会话已建立
17:25:32  BasicConfig 校验通过；配对完成，会话保持中
17:25:42  用户已确认；重读并复核 BasicConfig 通过
17:25:42  正在发送一次性 EACS 抹除命令（重试/兜底命令均无）
17:25:44  设备状态：NeRDStateEACSSuccess
17:25:44  设备回报：EACS 标记成功
```

随后用户确认：**擦除完成，系统版本保住（iOS 27.3）**。

## 这次看到的 BasicConfig 字段

截图里设备返回（`NeRDSupportsEACS=false` 仍未阻止 EACS 处理）：

```text
NeRDIntent               = NeRDIntentRecoveryMenu
NeRDVersionKey           = 2
NeRDSupportsMessaging    = true
NeRDSupportsOOBMessaging = true
NeRDSupportsEACS         = false
NeRDSupportsErase        = true
NeRDEraseEnabled         = false
NeRDRecoveryDisabled     = false
NeRDSupportsSlowRoll     = true
```

门禁仍按已审阅的五项执行：`NeRDIntentRecoveryMenu` / `NeRDVersionKey=2` / Messaging=true / OOB=true / EACS=false。`NeRDSupportsErase`、`NeRDEraseEnabled`、`NeRDRecoveryDisabled`、`NeRDSupportsSlowRoll` 只展示，不参与放行；这与 0.1.0 实现一致。新看到的 `NeRDRecoveryDisabled=false`、`NeRDSupportsSlowRoll=true` 是这一组合的额外观察，语义仍待更多固件/抓包确认。

## 证据边界

- **成功的是 `0.1.0-experimental` APK**（本次 Release 资产）。本地 `0.1.1-experimental`（增加跨进程尝试记录、日志快照、Mock 测试等）**没有做这次真机验证**，不能把本记录算到 0.1.1 头上。
- 仅此一台目标（iPhone 16 Pro / iOS 27.3）+ 一台 Android 15 · Redmi Note 12 Turbo（23049RAD8C，OS 3.0.5.0VMRCNXM）、一次观测；**其它 iPhone/iPad 型号、iOS/iPadOS 版本、Android 厂商/系统组合仍不保证**。
- 用户确认已实际擦除且版本保留；但**激活锁/最终进入桌面的结果、重复尝试的后果、不同恢复入口**等仍未验证。
- 原始截图含 BLE 地址；本记录刻意省略地址、验证码及任何账号/设备唯一标识，不提交原始未脱敏截图。
- 0.1.1 文档中其它“尚无本工程真机记录”的段落形成于这次测试之前；以本记录和 README 的“当前验证边界”为准。

## 与上游的对照

- 上游 `nearby-recovery-eacs`（macOS 私有 SetupKit）在 iPad mini（A17 Pro，iPadOS 18.6.2）有一例同类记录：配对、配置校验、单次 EACS、`NeRDStateEACSSuccess`、重启擦除、版本仍为 18.6.2。
- 本记录是**独立 Android 实现**（不调用 SetupKit，走 BLE L2CAP + 自己的 SRP/加密/OPACK 栈）的第一条完整成功记录，目标组合为 iPhone 16 Pro / iOS 27.3。
- 上游 `erase-tool` 的 Android 参考实现只公开到配对/读配置，且其“Android 实机读过配置”的说法与源码注释存在矛盾；本记录不依赖那条说法。

## 复现提醒

- **不要因为这一例成功就连续重试或拿别人的设备试。** 需要目标归你所有/有权管理、能看目标屏幕上的六位码；首次仍建议只做“配对并检查”。
- 不要公开原始日志/截图中的 BLE 地址、验证码、序列号或账号信息。
- 其它组合请先只读验证（扫描 → 配对并检查 → 看 BasicConfig），确认无误后再决定是否发送 EACS。

## 致谢

**特别感谢为本项目提供测试设备的各路同行！！！** 本记录用机（Android 15 · Redmi Note 12 Turbo（23049RAD8C，OS 3.0.5.0VMRCNXM）与 iPhone 16 Pro（iOS 27.3））和真机验证机会由同行提供；谢谢你们愿意把设备拿出来折腾、把结果讲清楚。愿意公开署名/GitHub 昵称的同行随时说，我们会补上；想匿名的就继续匿名。
