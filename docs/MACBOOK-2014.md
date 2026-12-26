# MacBook Air 2014 兼容性结论

> 面向 2014 款 MacBook Air（`MacBookAir6,1` / `MacBookAir6,2`）：这台机器能不能跑 Nearby Recovery 的 macOS 客户端？  
> **结论先行：如果你只是想用手机做客户端，不需要 Mac。** 想在这台机器上原生 Big Sur 跑依赖 SetupKit 的原版 macOS 客户端，不行——Big Sur 没有 SetupKit，`dlopen` 会失败；这不是蓝牙芯片的问题。OCLP 可以把机器升到 Sonoma / Sequoia（以及 Tahoe），属于“折腾选项”，但 Intel + BCM20702 + L2CAP CoC 没有公开实机验证，**不保证**能跑通。
>
> **2026-12-26 补充：** 本仓库新增了不依赖 SetupKit 的 macOS 原生移植版（[macos/README.md](../macos/README.md)，CoreBluetooth + L2CAP CoC）。它当前部署目标为 macOS 13.0，**不能直接在 Big Sur 上运行**（且本机 Xcode 27 SDK 最低部署目标为 macOS 12）；原理上可降级适配到 macOS 11，但需要旧版 Xcode 并替换 macOS 12/13 的 SwiftUI API，且 Big Sur / Intel / BCM20702 的蓝牙路径仍未验证。下文关于 Big Sur、OCLP 与上游客户端的结论仍然成立。

本文最后更新：2026-12-21。OCLP、TheAppleWiki 和上游仓库的状态会变化，动手前请看链接里的当前内容。

## 速查表

| 路线 | 结论 | 说明 |
| --- | --- | --- |
| **Android 手机 + 本工程** | 推荐给“只想用手机做客户端”的人；**不需要 Mac** | Android 10+ 真机；本工程 EACS 尚未实机验证，见 [README](../README.md) |
| **MacBook 2014 原生 Big Sur + 原版 macOS SetupKit 客户端** | **不可行** | Big Sur 没有 SetupKit（14.2+ 才有）；`nearby_eacs` 的 `dlopen` 会失败；不是蓝牙芯片的锅 |
| **MacBook 2014 原生 Big Sur + `erase-tool` 的 C 客户端** | **未验证** | 它不依赖 SetupKit，macOS 版有 x86_64 构建；但上游只在 Apple Silicon 实机跑过，Intel / BCM20702 / L2CAP CoC 都没验证，EACS 也没实机触发 |
| **OCLP → Sonoma / Sequoia（或 Tahoe）+ 原版 macOS 客户端** | **折腾选项，不保证** | 系统里会有 SetupKit（14.2+ 范围），但上游只在 Apple Silicon 上实机验证（`version-safe-erase` 笔记环境为 macOS 26.6.2）；Intel + 蓝牙栈 + 私有 API ABI 都未知；OCLP 本身有成本和风险 |
| **上游 iOS 客户端（手机内 `dlopen` SetupKit）** | 上游路线，不依赖 Mac | 需要自签 / sideload；自述只在个别机型 / 系统成功；不是本工程，也未由本工程复核 |
| **只是想抹掉自己的 iPhone / iPad** | 优先走 Apple 官方路径 | 官方“使用附近设备恢复”有支持范围（据上游摘录需要另一台 iOS 18 / iPadOS 18+ 设备，具体以 Apple 支持页为准）；本工具是研究路径，不是首选 |

## 1. 你的机器与官方上限

2014 款 MacBook Air 对应：

| 型号 | 标识符 | 屏幕 | 官方最后支持的 macOS | 蓝牙 |
| --- | --- | --- | --- | --- |
| MacBook Air (11-inch, Mid 2013 / Early 2014) | `MacBookAir6,1` | 11 英寸 | **macOS Big Sur**（11.x） | Bluetooth 4.0（Broadcom BCM20702 系列） |
| MacBook Air (13-inch, Mid 2013 / Early 2014) | `MacBookAir6,2` | 13 英寸 | **macOS Big Sur**（11.x） | Bluetooth 4.0（Broadcom BCM20702 系列） |

依据：

- Apple 的 [macOS Big Sur 兼容机型列表](https://support.apple.com/en-us/103111) 包含 MacBook Air (11-inch, Early 2014) 和 (13-inch, Early 2014)；[macOS Monterey 兼容列表](https://support.apple.com/en-us/103260) 已经不包含 `MacBookAir6,x`，所以 Big Sur 是官方上限。
- Apple 技术规格：[MacBook Air (11-inch, Early 2014)](https://support.apple.com/en-us/112032)、[MacBook Air (13-inch, Early 2014)](https://support.apple.com/en-us/111944) 均标注 Bluetooth 4.0；OCLP 的硬件数据把 `MacBookAir6,2` 的蓝牙列为 `BRCM20702` 系列（`BRCM20702_v2`）。

> 小提醒：如果你想折腾 OCLP，OCLP 官方文档建议先把机器升到它能支持的最高原生版本（对这台就是 Big Sur），以保证固件是最新的，再上 OpenCore。若机器还停在更老的系统，先做这一步。

## 2. 为什么 Big Sur 原生跑不了“原版 macOS 客户端”

这里说的“原版 macOS 客户端”指依赖 Apple 私有 **SetupKit** 框架的客户端：

- [dreampiggy/nearby-recovery-eacs](https://github.com/dreampiggy/nearby-recovery-eacs) 的 `nearby_eacs` 直接调用：

  ```objc
  dlopen("/System/Library/PrivateFrameworks/SetupKit.framework/SetupKit", RTLD_LAZY | RTLD_LOCAL)
  ```

  然后通过运行时找 `SKSetupClient` 等私有类和方法。
- [MchinaMd57764/version-safe-erase](https://github.com/MchinaMd57764/version-safe-erase) 的 macOS 应用包装并运行 `nearby-recovery-eacs` 的二进制；它的 iOS 客户端则是在 iPhone 自己的进程里 `dlopen` SetupKit。

关键事实：

- 按 [TheAppleWiki 的私有框架版本表](https://theapplewiki.com/wiki/Filesystem:/System/Library/PrivateFrameworks)，**SetupKit 标示为 14.2+**，即 macOS 14.2 及之后的系统才有。TheAppleWiki 是社区资料，不是 Apple 官方文档，但这是目前公开可查的版本依据。
- **Big Sur（11.x）里没有 SetupKit。** 所以原版 macOS 客户端在 Big Sur 上 `dlopen` 会直接失败，程序报“Cannot load SetupKit”或类似错误。Monterey（12.x）、Ventura（13.x）也不在 14.2+ 范围内，同样没有。
- 这是**框架缺失**的问题，**不是蓝牙芯片本身的问题**。`BCM20702` 支持 Bluetooth 4.0；Big Sur 不支持的是这套私有框架，不是“蓝牙 4.0 不能做 Nearby Recovery”。

为什么这和“蓝牙芯片没问题”要分开说：

- 不依赖 SetupKit 的实现（例如 [rhcp011235/erase-tool](https://github.com/rhcp011235/erase-tool) 的 C 客户端）走的是 macOS 的 CoreBluetooth + L2CAP CoC，不需要 `dlopen` SetupKit。理论上，Big Sur 不会被“缺 SetupKit”这一条卡住。
- 但这只是“没有这一条障碍”，并不等于“能跑”。上游明确说过：Intel Mac 执行**未验证**；`erase-tool` 的 macOS 构建是 universal（arm64 + x86_64），但只在 Apple Silicon 上实际跑过。
- 所以结论是两句话：
  1. 依赖 SetupKit 的原版客户端在 Big Sur 上**确定跑不了**（缺框架）；
  2. 不依赖 SetupKit 的 C 客户端在 Big Sur + Intel + BCM20702 上**没人验证过**，不能当作可行方案推荐。

## 3. 上游到底验证过什么

这一节只列公开记录，避免把“上游在别的机器上成功”误读成“这台 2014 也能”。

| 上游项目 | 公开验证环境 | 验证到哪一步 | 没验证什么 |
| --- | --- | --- | --- |
| `nearby-recovery-eacs`（macOS，SetupKit） | 首次案例在 **Apple Silicon Mac**；`version-safe-erase` 的可行性笔记记录的环境是 **macOS 26.6.2 / Apple Silicon** | 一台 iPad mini（A17 Pro，iPadOS 18.6.2）上的 Pair-Setup、配置校验、单次 EACS、成功后重启擦除、版本保留、停在激活锁界面 | **Intel Mac**、其它 macOS 版本、其它设备组合 |
| `erase-tool`（macOS / Windows / Android） | 其 macOS/C 客户端在真实 iPhone 上验证发现、L2CAP、Pair-Setup、加密会话、BasicConfig；README 称 Android 客户端也读到了配置，但其 Android 源文件注释又写 BLE/L2CAP glue 未在真机跑过（说法矛盾，未定论） | 配对与状态读取；**EACS 命令故意未触发** | **Intel Mac 执行**、Windows 的 HCI/USB 传输、其它 iPhone 型号 / iOS 版本、EACS 实际效果；Android 传输是否真机验证过存疑 |
| `version-safe-erase`（macOS + iOS） | macOS 应用复用 `nearby-recovery-eacs` 二进制；iOS 客户端自述在 iPhone 16 Pro Max / iOS 27.2.1 上完成 EACS | iOS 自签客户端路径的 EACS | Intel Mac、OCLP / 旧 macOS、本工程 Android 独立实现；本工程也未复核其记录 |

来源：`nearby-recovery-eacs` README / RESEARCH；`erase-tool` README / VALIDATION；`version-safe-erase` README / feasibility-notes。链接见 §7。

**对 MacBook 2014 的直接含义：**

- 想在 Big Sur 上用 `nearby-recovery-eacs`：不行（没 SetupKit）。
- 想在 OCLP Sonoma / Sequoia / Tahoe 上用它：系统层面有 SetupKit，但**没有任何公开记录**证明 Intel Mac、mini 或这台 2014 能 `dlopen` 成功并走通私有 API 调用；private API 的 selector / ABI 在 macOS 14.x、15.x 和 26.x 之间也可能不同。上游的 `nearby_eacs.m` 里虽然有 `checkMethods()` 之类的检查，但那不是兼容性保证。
- 想用 `erase-tool` 的 C 客户端：不依赖 SetupKit，Big Sur 理论上少一个障碍；但 Intel + BCM20702 + L2CAP CoC 的实机路径同样没人验证过。

## 4. OCLP 路线（折腾选项）

OCLP（OpenCore Legacy Patcher）不是 Apple 官方工具；它通过 OpenCore 和 root patch 让老 Intel Mac 装更新的 macOS。**这是折腾路线，不是稳定方案。**

### 4.1 支持情况

- OCLP 官方 [Supported Models](https://dortania.github.io/OpenCore-Legacy-Patcher/MODELS.html) 列出了 `MacBookAir6,1` 和 `MacBookAir6,2`；也就是说 OCLP 支持这两款机器。
- OCLP 3.0.0 的 [CHANGELOG](https://github.com/dortania/OpenCore-Legacy-Patcher/blob/main/CHANGELOG.md) 写明实现了 **macOS 26 Tahoe** 支持。也就是说 Big Sur 之后，这台机器在 OCLP 下可以尝试 Sonoma（14.x）、Sequoia（15.x），以及 Tahoe（26.x）。
- 独立的 OCLP 资料站 [oclp.dev 的 MacBook Air 2013–2014 页面](https://oclp.dev/macs/macbook-air-2013-2014/)（**非 Dortania 官方**，但其称按 OCLP 3.0.0 源码整理）给的建议是：**大多数人选 Sequoia**；Tahoe 是“能上，但补丁更多”的选项。

### 4.2 这台机器上 OCLP 需要打哪些补丁

按 OCLP 资料（MODELS、CHANGELOG 与上述独立资料站）：

- Sonoma（14.x）：Intel Haswell 核显（Legacy Metal/3802 类）、Modern Wireless、PCIe FaceTime Camera 等 root patch；**macOS 14.4 之后还需要给 MacBookAir6,x 打 SPI 键盘/触控板补丁**（OCLP 1.4.1 的 changelog 明确提到 “Resolve Keyboard/Trackpad support for MacBookAir6,x running macOS 14.4 and newer”）。
- Sequoia（15.x）：继承 Haswell、Modern Wireless、PCIe FaceTime Camera 等补丁，另外还需要 `MetallibSupportPkg`；独立资料站也把 Sequoia 列为当前最稳的选择。
- Tahoe（26.x）：OCLP 3.0.0 才加入，还需要 Modern Audio、KDK 等；补丁数量和不确定性都更多。
- 每次 macOS 更新都可能覆盖/移除 root patch，需要重新 `Post-Install Root Patch`；这不是一劳永逸的改造。
- OCLP 文档要求安装 Sonoma 及更新版本至少 3 GB 内存（MacBookAir6,x 原装 4 GB 起，通常满足）。

### 4.3 上了 OCLP 之后，原版 macOS 客户端就能用吗？

**不能保证，甚至不能说是“很可能”。** 分两层看：

1. **框架层**：OCLP 的 Sonoma 14.2+ / Sequoia / Tahoe 系统里，SetupKit 作为系统私有框架应当存在（符合 14.2+ 版本表）。这解决了 Big Sur 上“没有框架”的硬障碍。
2. **兼容层**：
   - 原版客户端的公开实机记录是 **Apple Silicon**（`version-safe-erase` 的可行性笔记环境为 macOS 26.6.2）；没有 Intel Mac、没有 macOS 14.x / 15.x、没有 OCLP 的运行记录。
   - SetupKit 是私有框架，不是公开 API；不同 macOS 版本的类名、selector、方法签名、参数 ABI 和行为都可能变化。上游也提醒过私有 API 在其它 macOS 上可能改变，原型没有做跨版本 ABI 兼容。
   - 即使能 `dlopen` 并通过 selector 检查，底层还要走 BLE 扫描和 L2CAP CoC。**Intel + BCM20702 + macOS 14/15/26 这套组合的扫描、L2CAP CoC、Pair-Setup 没有任何公开实机记录。**
   - 即使配对 + BasicConfig 都成功，EACS 这一步也只在特定上游案例上成功过；本工程 Android 独立路径更是没有实机验证。

**所以：OCLP 路线的真实成功率未知。** 它值得作为一个“我有时间、有备份、想折腾”的选项，但不要把它当作唯一可行方案，更不要先拿它去冲 EACS。如果只是想让手机当客户端，直接走 Android（或上游 iOS）路线，MacBook 2014 完全不用参与。

### 4.4 如果还是要折腾 OCLP，建议的顺序

1. 备份这台 Mac 上需要的东西（OCLP 刷机/改分区/root patch 都有风险）；确认机器能正常进 Big Sur、固件已更新。
2. 按 Dortania 官方文档准备 USB 安装盘、构建 OpenCore、安装 Sonoma / Sequoia；第一次建议选 Sonoma 或 Sequoia，不要直接冲 Tahoe。
3. 装完先确认键盘/触控板、Wi-Fi、蓝牙、睡眠等基本功能正常；更新后记得重新打 root patch。
4. 用只读/只配对的方式验证客户端：`erase-tool` 的 `recovery_scan`、`recovery_cli config`；或 `nearby-recovery-eacs` 的 `nearby_probe` / `nearby_basicconfig`。先确认能扫描、能连接、能看到六位码、能读 BasicConfig。
5. 只有前面全部稳定、且你明确接受风险后，才考虑 EACS。EACS 的注意事项和 Android 版一样：只发一次、不重试、结果未知就停、失败后冷却。
6. 如果卡在 `dlopen`、selector、连接、配对或配置阶段：这就是“未验证”的现实，不要反复重试，也不要强行改系统去绕；记录现象即可。

## 5. 如果只是想用手机做客户端：不需要 Mac

- **Android 10+ 手机 + 本工程**：不用 Mac，不用 OCLP，不用开发机。装 APK 就能扫描、配对、读取配置；EACS 的实机边界见 [README](../README.md) 和 [PROTOCOL](PROTOCOL.md)。**本工程本身也没有实机验证**，请把“配对/读配置”和“EACS”分开看。
- **上游 `version-safe-erase` 的 iOS 客户端**：在 iPhone 自己的进程里 `dlopen` SetupKit，不需要 Mac；但需要自签/sideload，而且公开记录只覆盖极少数机型/系统。它是上游项目，不是本工程；本工程没有复核它的实机说法。
- **MacBook 2014 在这两条路线里都可以不参与。** 它最多是台用来查资料、写文档、或者折腾 OCLP 的机器；不要为了“必须有个 Mac”去折腾它。

如果你只是想把自己的 iPhone / iPad 恢复出厂，**先看 Apple 官方路径**：[使用附近设备恢复 iPhone 或 iPad](https://support.apple.com/en-us/121133)。官方功能有明确的支持范围（按上游摘录，辅助设备需要 iOS 18 / iPadOS 18 或更新，具体以 Apple 支持页为准），也比研究工具更适合普通场景。官方路径不保证保留旧系统；EACS 研究路径也不保证，两者都不要把“保留版本”当成默认结果。

## 6. 待确认清单（MacBook 2014 部分）

1. **Big Sur + BCM20702 + `erase-tool` C 客户端**：CoreBluetooth 扫描能否看到 `0x0F/0x25` 广播；L2CAP CoC 能否连上；配对与 BasicConfig 是否走通。
2. **OCLP Sonoma 14.2+ / Sequoia / Tahoe + `nearby-recovery-eacs`**：`dlopen` 是否成功；`checkMethods()` 是否通过；私有 API 的 selector/ABI 是否兼容；BLE 传输是否正常。
3. **Intel + BCM20702 的 BLE 行为**：广播地址轮换、连接时序、L2CAP credits/MTU、睡眠/蓝牙共存。
4. **OCLP 稳定性**：Sonoma/Sequoia/Tahoe 在 `MacBookAir6,1/6,2` 上的键盘/触控板、Wi-Fi、蓝牙、睡眠、更新后再打补丁；Tahoe 的 KDK/Metallib 等额外要求。
5. **EACS 实机**：即使 Mac 上配对/读配置成功，EACS 仍只在特定上游组合上有一例成功；本工程 Android 路径与 OCLP 路线都未实机验证。
6. **上游环境的具体 macOS 版本**：公开实机记录只到 Apple Silicon，可行性笔记的环境是 macOS 26.6.2；没有 Intel 或 macOS 14.x/15.x 的实机数据，不要把“Apple Silicon 能跑”外推到 Sonoma/Sequoia 或 Intel。
7. **OCLP / TheAppleWiki 信息时效性**：OCLP 版本、支持机型与 macOS 版本表会更新；本文引用的是 2026-12 的资料。

## 7. 参考链接

Apple：

- [macOS Big Sur 兼容机型](https://support.apple.com/en-us/103111)
- [macOS Monterey 兼容机型](https://support.apple.com/en-us/103260)
- [MacBook Air (11-inch, Early 2014) 技术规格](https://support.apple.com/en-us/112032)
- [MacBook Air (13-inch, Early 2014) 技术规格](https://support.apple.com/en-us/111944)
- [使用附近设备恢复 iPhone 或 iPad](https://support.apple.com/en-us/121133)
- [Activation Lock](https://support.apple.com/en-us/108794)

第三方资料：

- [TheAppleWiki：System/Library/PrivateFrameworks](https://theapplewiki.com/wiki/Filesystem:/System/Library/PrivateFrameworks)（SetupKit 14.2+）
- [OpenCore Legacy Patcher：Supported Models](https://dortania.github.io/OpenCore-Legacy-Patcher/MODELS.html)
- [OpenCore Legacy Patcher：CHANGELOG](https://github.com/dortania/OpenCore-Legacy-Patcher/blob/main/CHANGELOG.md)
- [OCLP Field Guide：MacBook Air 2013–2014](https://oclp.dev/macs/macbook-air-2013-2014/)（独立资料站，非 Dortania 官方）

上游项目：

- [dreampiggy/nearby-recovery-eacs](https://github.com/dreampiggy/nearby-recovery-eacs)（README、`docs/RESEARCH.md`、`src/nearby_eacs.m`）
- [rhcp011235/erase-tool](https://github.com/rhcp011235/erase-tool)（README、`VALIDATION.md`、`src/`、`android/`）
- [MchinaMd57764/version-safe-erase](https://github.com/MchinaMd57764/version-safe-erase)（README、`docs/feasibility-notes.md`、`macos/`、`ios/`）

相关文档：[README](../README.md)、[协议说明](PROTOCOL.md)、[独立复核](independent-review.md)。本工程 Android 传输尚未真机验证；审查后修复、§9 复核（F-2/F-3/F-4/F-5/F-7/F-9 已修；F-8/F-10 部分；F-1/F-6 开放）与 N-1～N-6 后续处理（§9.6 追加复核；N-4 token 校验为 §9.6 后追加）见 README 和 PROTOCOL。
