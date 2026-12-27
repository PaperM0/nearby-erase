# 参与贡献 · Fork & PR

欢迎 fork、开 issue、提 PR。这个项目还是个实验原型：本工程 Android 已有 2 例真机成功（0.1.0 / 0.1.1），但 macOS 原生版尚未真机验证；所以现在最值钱的贡献不是“多加功能”，而是**把证据补扎实**。

> **⛔ 不能用于绕过密码锁或激活锁。** 它只适用于已进入“附近恢复 / 两台设备靠近”界面、能看到目标屏幕六位验证码的自有设备；抹除后仍可能需要原绑定账户凭证激活。请不要拿它做解锁工具，也不要用别人的设备做测试。
>
> 先读 [README](README.md) 和 [docs/PROTOCOL.md](docs/PROTOCOL.md)。这是一个会清空设备数据的工具，只用于你拥有或有权管理的设备；也不要在 PR 里放任何真实设备敏感信息。

> **⛔ 反对滥用。** 不接受任何密码锁/激活锁/物主锁绕过、付费解锁、“无信号激活”或把本项目与第三方绕过工具串联的贡献、教程或服务；详见 [docs/ANTI-MISUSE.md](docs/ANTI-MISUSE.md)。

## 特别欢迎的贡献

1. **真机测试报告**（最需要）
   - Android 机型 / 系统版本 / OEM；
   - 目标 iPhone / iPad 型号与 iOS / iPadOS 版本；
   - 能否扫描到 `0x0F / 0x25` 广播；
   - 能否建立 L2CAP CoC（PSM `0x82`）；
   - 配对 + 六位码 + 读取 BasicConfig 是否成功；
   - 是否尝试过 EACS、设备回报了什么、重启后的实际状态；
   - 脱敏后的日志（见“隐私红线”）。
   - 只想做只读验证也可以：**“配对并检查”成功就已经很有价值**，不要为了测试去按抹除。
   - 如果连不上，也欢迎报告失败现象：是扫描不到、L2CAP 拒绝、Pair-Setup 错误、还是 OEM 权限/定位问题。
2. **协议证据**
   - 真实设备抓包、不同固件/系统版本的 BasicConfig 字段、`NeRDState` 形状、错误码、`NeRDSupportsEACS=false` / `NeRDEraseEnabled=false` 的实际语义；
   - 对 `SetupKit` / `Pairing` / `OPACK` / L2CAP 行为的新证据。请把证据等级标清楚（见下）。
3. **安全与状态机审查**
   - 并发、超时、取消、进程被杀、旋转/重建、错误重试路径；
   - 任何可能绕过“配置门禁 / 单次 EACS / 手动确认”的路径。
4. **兼容性**
   - 不同 Android 厂商的 BLE / L2CAP CoC / `neverForLocation` 权限行为；
   - 不同 iOS/iPadOS 版本的 Nearby Recovery 行为。
5. **界面、文档和可复现性**
   - 让流程更清楚、风险提示更准确、证据分级更严谨；修正文档里的错误或夸大。
   - 补离线测试（尤其是 F-8 修过的边界和 `MainActivity` 之外的纯逻辑）。

## 提 PR 前

1. **先开 issue** 简述问题、证据和打算改什么；涉及协议或安全门禁的改动，先讨论再写。
2. **从 `main` 开分支**，一个 PR 只做一件事；保持 diff 小而清楚。
3. **不要削弱安全设计**。以下变更默认不接受，除非有极强证据和讨论：
   - 去掉发送前重读/审计 BasicConfig；
   - 跳过手动确认（勾选 + 输入 `ERASE`）；
   - 允许同一轮扫描重复发送 EACS，或发送后自动重试；
   - 自动选择目标设备、自动重连并重发；
   - 增加 `NeRDCommandRecover` / 固件下载 / 系统更新 / 其它兜底命令；
   - 绕过配对验证、激活锁或 Apple 的权限模型；
   - 引入联网、遥测、分析 SDK、后台静默运行或保存验证码。
4. **补测试**：协议/加密/帧/门禁改动请补 `tools/ProtocolSelfTest.java` 的离线断言，并贴运行结果。当前基线是 `124 passed, 0 failed`（0.1.1 的 122 项 + 2026-12-26 新增 2 项；Mock 回环 77 项另计）。
   ```powershell
   & "$env:USERPROFILE\android-build-env\jdk\jdk17.0.21_0\bin\javac.exe" -encoding UTF-8 -d out `
     (Get-ChildItem app\src\main\java\com\papermo\nearbyerase\protocol\*.java).FullName `
     tools\ProtocolSelfTest.java
   & "$env:USERPROFILE\android-build-env\jdk\jdk17.0.21_0\bin\java.exe" '-Dfile.encoding=UTF-8' -cp out ProtocolSelfTest
   ```
   构建：`.\gradlew.bat :app:assembleDebug :app:lintDebug`（JDK 17 + Android SDK 35）。
5. **更新文档**：行为、界面、协议或验证状态变了，请同步 README / PROTOCOL / MACBOOK / 复核报告，别让文档比代码乐观。
6. **不要提交**：
   - 真实 BLE 地址 / UUID、六位码、UDID、ECID、序列号、Apple ID、邮箱、Wi-Fi、未脱敏的现场日志或截图；
   - Apple 固件、私有框架二进制、整份反编译代码、设备备份；
   - 个人 keystore / 签名密钥 / token；
   - 别人的设备数据或来源不明的文件。
7. **不要用 PR 修改 `dist/` 里的 APK/源码包**，除非是在做发布；维护者会在发版时重新构建并更新 `SHA256SUMS.txt`。调试用的 keystore 不要进仓库。
8. **提交信息**：简短说明“改了什么、为什么、证据是什么”。中英文都可以。

## 证据等级（请沿用）

写文档、issue、PR 描述时，尽量沿用 [docs/PROTOCOL.md](docs/PROTOCOL.md) 的标签：

- **【公开/反编译】**：来自公开仓库/文档/反编译观察；
- **【上游实机】**：别的实现在真实设备上验证过（注明平台/路径，不要把上游结果算成本工程结果）；
- **【本工程离线】**：本仓库代码 + 离线自测，不涉及真实蓝牙/设备；
- **【本工程真机】**：本工程在真实设备上验证过（目前仍为空，欢迎你补第一手记录）；
- **【待确认】**：需要真机/抓包才能定论。

“能配对、能读配置”不等于“能抹除”；“收到 `NeRDStateEACSSuccess`”也只代表标记阶段成功。别把推测写成结论。

## 真机测试报告模板（可直接贴 issue）

```text
Android 机型 / 系统 / OEM：
目标机型 / iOS 或 iPadOS 版本：
目标是否在“附近恢复 / 两台设备靠近”界面：
扫描：成功 / 失败（候选地址已脱敏，仅保留 RSSI 范围）
L2CAP PSM 0x82：成功 / 失败（报错）
Pair-Setup + 六位码：成功 / 失败（错误码/提示）
BasicConfig：成功 / 失败；门禁是否通过；派生出哪些字段（已脱敏）
EACS：未尝试 / 已尝试（结果：Success / Failed / 未知）
设备最终状态（重启后屏幕、系统版本是否保留）：
脱敏日志：
```

如果涉及“结果未知/失败后再次尝试”，请写清尝试次数和间隔；**不要为了复现反复连续发送**。

## 隐私红线

- 扫描输出、日志、截图里都可能有 BLE 地址、设备名、时间。发之前**手动删掉**。
- 六位验证码只用于当次配对，不要写进 issue、PR、聊天记录或截图。
- 不要上传目标设备的完整日志、备份或能定位到具体设备的元数据。
- 不确定某段内容能不能发，就只发现象和脱敏后的字段名/错误码。

## 许可

- 本工程自己的代码、文档和构建脚本采用 **MIT License**，见 [LICENSE](LICENSE)。提交 PR 即表示你同意你的贡献按 MIT 许可发布，并且你有权这样做。
- 上游参考仓库（`nearby-recovery-eacs`、`erase-tool`、`version-safe-erase` 等）的许可状态各自独立；本仓库不包含它们的源代码或二进制。引用/链接它们的资料不等于改变它们的许可。
- 不要把他人的代码以本仓库名义提交，除非你确认许可兼容并在 PR 里注明来源。

## 行为

- 对事不对人；不确定就标记“不确定 / 待确认”。
- 不允许用本项目协助未经授权的设备擦除、绕过激活锁或骚扰他人；这类 PR/issue 会被拒绝。
- 没有真机验证就直说；不夸大、不带节奏。

---

谢谢愿意一起把这套东西验扎实。哪怕只是一份“配对成功/失败”的脱敏报告，也比十个玄学功能有用。
