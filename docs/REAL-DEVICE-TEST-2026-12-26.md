# 实机验证记录 · 2026-12-26（0.1.1）

> **⛔ 不能用于绕过密码锁或激活锁。** 本记录只证明：在目标已进入“附近恢复 / 两台设备靠近”界面、能看到六位验证码的前提下，工具可完成擦除。它不能解锁屏幕、破解或绕过锁屏密码，也不能绕过 Apple ID/激活锁；抹除后设备仍可能需要原绑定账户凭证才能激活。仅限自有设备。

## 结论

用户用 **`NearbyErase-0.1.1-experimental.apk`**（正式 Release 资产，97,762 字节，SHA-256 `e39e13fde7d39d28eeddb72c7e470c3c031d9c896b5019ace4673deb6ca6614f`）在 **Android 12 · Sharp AQUOS sense4 lite（SH-RM15）** 上，对 **iPhone 15 Pro / iOS 26.0.1** 完成了一次完整流程：

1. 扫描到 Apple `0x004C` / `0x0F` / `0x25` 候选；
2. 通过 BLE L2CAP CoC（PSM `0x82`）连接；
3. Pair-Setup + 六位验证码，加密会话建立；
4. 读取 BasicConfig，门禁通过；
5. 发送 `NeRDCommandEACS`；
6. 设备回报 `NeRDStateEACSSuccess`；
7. **用户确认：擦除完成，系统版本保留在 iOS 26.0.1。**

这是 **`0.1.1-experimental` 的第一条实机记录**（此前 0.1.1 只有离线/回环验证）；也是 0.1.0 之后的第二条本工程成功记录（不同 Android 版本/机型、不同 iPhone 型号/iOS 版本）。

## 脱敏后的时间线

```text
14:25:44  实验版 0.1.1-experimental：启动提示
14:26:37  开始扫描附近恢复广播（Apple 0x0F / 0x25）
14:26:37  发现候选（RSSI -24 dBm；BLE 地址已省略）
14:26:41  连接指定候选；PSM 0x0082（130）；不使用自动选择
14:26:41  正在打开 L2CAP 通道…
14:26:42  L2CAP 已连接，开始 Pair-Setup
14:26:42  目标设备应已显示六位验证码，请查看设备屏幕（验证码不记录）
14:26:50  配对成功，加密会话已建立
14:26:50  BasicConfig 校验通过：符合已审阅的恢复菜单配置
14:26:50  配对完成，会话保持中
14:27:02  用户已确认；重读并复核 BasicConfig 通过
14:27:02  正在发送一次性 EACS 抹除命令（不重试、无兜底命令）
14:27:05  设备状态：NeRDStateEACSSuccess
14:27:05  设备回报：EACS 标记成功
```

随后用户确认：**擦除完成，版本保住（iOS 26.0.1）**。

## 证据边界

- 本次成功的是 **`0.1.1-experimental` APK**（Release 资产，SHA-256 如上）；Android 端为 **Android 12 · Sharp AQUOS sense4 lite（SH-RM15）**，目标为 **iPhone 15 Pro / iOS 26.0.1**。
- 仅此一例 0.1.1 实机记录；**其它 Android 机型/系统、iPhone/iPad 型号/iOS 版本仍不保证**。
- 0.1.1 新增了 F-1 跨进程尝试记录、锁定横幅与 F-6 日志快照。本次正常流程（扫描/配对/配置门禁/EACS 回报/抹除完成）已走通；但**“发送中途强杀 App → 重开锁定 → 确认解锁”这一整套 F-1 异常路径**、以及 F-6 重启恢复日志，尚没有单独的真机走查记录。
- 用户确认了实际擦除完成与版本保留；**激活锁/最终激活结果、重复尝试后果、其它恢复入口**未记录。
- 原始日志含 BLE 地址与验证码；本记录省略地址、验证码及账号/唯一标识，不提交未脱敏原始截图。
- 两台真机上的 Mock 联调（`NearbyErase-*-mock.apk` + `NearbyMockTarget-0.1.0-mock.apk`）仍**未做**；离线 `ProtocolSelfTest` 122/122、`MockLoopbackTest` 77/77 仍只是离线验证。

## 与本工程 0.1.0 记录的对照

| | 0.1.0 记录（2026-12-23） | 0.1.1 记录（2026-12-26） |
| --- | --- | --- |
| 客户端 APK | `NearbyErase-0.1.0-experimental.apk` | `NearbyErase-0.1.1-experimental.apk` |
| Android 端 | Android 15 · Redmi Note 12 Turbo（23049RAD8C，OS 3.0.5.0VMRCNXM） | Android 12 · Sharp AQUOS sense4 lite（SH-RM15） |
| Apple 目标 | iPhone 16 Pro / iOS 27.3 | iPhone 15 Pro / iOS 26.0.1 |
| 结果 | EACSSuccess；用户确认擦除完成、版本保留 | EACSSuccess；用户确认擦除完成、版本保留 |
| 证据 | [REAL-DEVICE-TEST-2026-12-23.md](REAL-DEVICE-TEST-2026-12-23.md) | 本文件 |

两例合计仅两台 Android、两台 iPhone、两个 iOS 版本；**不是普遍兼容性证明**。首次使用仍只建议做“配对并检查”，不要在未知组合上直接抹除，更不要连续重试。

## 致谢

**特别感谢为本项目提供测试设备的各路同行！！！** 本记录用机（Android 12 · Sharp AQUOS sense4 lite（SH-RM15）与 iPhone 15 Pro（iOS 26.0.1））和真机验证机会由同行提供；谢谢你们愿意把设备拿出来折腾、把结果讲清楚。愿意公开署名/GitHub 昵称的同行随时说，我们会补上；想匿名的就继续匿名。
