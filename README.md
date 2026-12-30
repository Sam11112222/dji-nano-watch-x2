# ⌚ Nano 取景器 — 在 OPPO Watch X2 上实时看 DJI Osmo Nano 画面

> **把 Osmo Nano 的实时画面，搬到你的手腕上。** 不用掏手机、不用打开 DJI Mimo，
> 抬腕就能取景、看电量、开始/停止录制。
>
> 💖 **如果这个项目帮到了你，欢迎请作者喝杯咖啡：[👉 点这里捐赠支持 👈](https://wise.com/pay/me/augustinec105)**
> 你的支持是持续维护和适配更多机型的动力，感谢！

专为国行 **OPPO Watch X2**（ColorOS Watch，无 Wear OS / Google 服务，466×466 圆屏）打造，
纯原生安卓实现、零第三方依赖，不依赖任何 Wear OS 专属 API，minSdk 29 / targetSdk 34。

> ⚠️ 非官方项目，与 DJI 无关。基于开源社区公开的协议文档做原创互操作实现，
> 不包含、不反编译、不再分发任何 DJI 专有代码。详见 [NOTICE](NOTICE)。

---

## ✨ 功能

- **实时取景**：BLE 配对 → 自动获取相机 Wi-Fi → 加入相机热点 → UDP DUML 数据链路 →
  H.264（1280×720）硬解显示，低延迟模式。
- **圆屏优化**：默认完整显示 16:9 画面、四角都在圆内；**双击**切换放大裁切，放大后可**拖动**画面；
  单击隐藏/显示控制栏；取景时保持屏幕常亮。
- **状态显示**：连接状态、相机电量（协议推送）、录制状态与已录时长。
- **录制控制**：开始/停止录制按钮（相机在拍照模式时变为拍照按钮），状态以相机推送为准，
  被相机拒绝时会明确提示错误码，不做假按钮。
- **断线自愈**：画面卡住自动请求新关键帧，多次无果自动重启链路；连接中断自动重连；
  未确认的数据包按协议重发。
- **一键重连**：保存上次相机（名称/地址/Wi-Fi），下次打开直接点「连接相机」。
- **清晰报错**：蓝牙没开、没找到相机、配对被拒/超时、Wi-Fi 连接失败、解码失败分别提示，
  自动连 Wi-Fi 失败时会把 Wi-Fi 名称和密码显示在手表上，引导手动连接后继续。

## 📦 两个版本（可同时安装）

| 版本 | 包名 | 流程 | 适用 |
|---|---|---|---|
| **V1 直连版** `NanoWatch-V1-direct.apk` | `com.sam11112222.nanowatch.v1` | BLE 扫描配对 → 自动连相机 Wi-Fi（系统确认弹窗）→ 取流 | **推荐先测这个** |
| **V2 手动 Wi-Fi 版** `NanoWatch-V2-manual-wifi.apk` | `com.sam11112222.nanowatch.v2` | 跳过 BLE，先在手表设置里手动连相机热点，应用直接连 192.168.2.1 取流 | BLE/自动 Wi-Fi 在国行系统上不通时的兜底 |

两版共用同一套核心代码（DUML 协议、数据链路、组帧、解码、UI），差异只在连接流程。

## 🚀 使用步骤

### V1 直连版
1. 相机开机，**关闭手机上的 DJI Mimo**（相机同时只能连一个客户端）。
2. 手表打开蓝牙，打开「Nano取景器」，允许蓝牙/定位权限，点「连接相机」。
3. 第一次连接时，在相机 / Vision Dock 屏幕上确认「**OSMO**」配对。
4. 系统弹出 Wi-Fi 连接确认时点「连接」。
5. 等待几秒出现实时画面。双击放大/还原，底部按钮开始/停止录制。

### V2 手动 Wi-Fi 版
1. 相机开机，关闭手机 DJI Mimo。相机热点名称以相机「无线信息」里显示的为准
   （改过设备名称就不是 `OsmoNano-XXXX` 开头；密码也可在那里查看，
   或先用 V1 连一次，V1 会显示并保存）。
2. 在手表「设置 → Wi-Fi」里手动连接相机热点。
3. 打开「Nano取景器手动版」，点「连接相机」，等待画面出现。

## 📲 安装方法（手表侧载）

任选其一：
- **无线 ADB**：手表开启开发者选项与无线调试后，
  `adb connect <手表IP>:<端口>`，然后 `adb install NanoWatch-V1-direct.apk`。
- **手机传文件**：把 APK 通过蓝牙/文件传输发到手表，在手表文件管理器里点击安装
  （需允许「安装未知应用」）。

## 🔧 原理

```
手表                                        Osmo Nano
 │  BLE 扫描（厂商 ID 0x08AA，型号 0x19）      │
 │  GATT fff4/fff5，MTU 500，写 01 00 武装     │
 │  会话唤醒 00/2B → 配对 07/45（确认 OSMO）──▶│
 │  唤醒 53/10，读 SSID 07/07 / 密码 07/0E ◀──│
 │  WifiNetworkSpecifier 加入相机 AP           │  192.168.2.1，WPA2-PSK
 │  TCP 7001 发送配对帧（poke）──────────────▶│
 │  UDP 9004 握手 → 注册 00/81 → 02/09 →      │
 │    09/A8 开启实时画面 ────────────────────▶│
 │  ◀── H.264 码流（图片头组帧，去私有 SEI）   │
 │  ──▶ 每 25ms ACK，未确认命令包重发          │
 │  ◀── 状态推送 02/80、电量推送 0D/02         │
 │  ──▶ 录制 02/02、拍照 02/01                 │
```

协议细节全部来自开源项目文档（见致谢），本仓库为原创 Java 实现。

## 🛠️ 从源码构建

零第三方依赖、构建不需要联网。需要 JDK 17+ 与 Android SDK（platform 34、build-tools 36/34）：

```bash
export JAVA_HOME=/path/to/jdk
export ANDROID_SDK=/path/to/android-sdk
./run-tests.sh   # 协议单元测试 + 模拟相机集成测试
./build.sh       # 生成 dist/NanoWatch-V1-direct.apk 与 dist/NanoWatch-V2-manual-wifi.apk
```

`build.sh` 使用 aapt2 + javac + d8 + zipalign + apksigner 手工构建；
首次运行会在 `dist/` 生成本地签名 keystore（已 git-ignore，请自行保管，
后续升级安装需要同一签名）。

## ✅ 验证情况（诚实版）

### 1.1 版修复（针对真机 UDP 握手无回应）

首版真机实测：手表已连上相机 Wi-Fi，但一直报「相机没有回应 UDP 握手（9004）」，
且底部按钮与中心面板按钮重叠、顶部文字被圆屏裁切。1.1 版针对性修复：

- **网络绑定**：手动连 Wi-Fi 后点「已连上，继续」和 V2 手动版此前没有把应用绑定到
  相机 Wi-Fi 网络，数据包可能走手表默认网络（手机蓝牙等）发不到 192.168.2.1。
  现在开始连接前先枚举网络、按 192.168.2.x 网段/网关 192.168.2.1 找到相机 Wi-Fi
  （不按名称前缀判断，改过设备名也认），`bindProcessToNetwork` 检查返回值，
  并对 TCP 唤醒包和 UDP 套接字逐个 `Network.bindSocket` 绑定；V1 自动连接路径同样处理。
- **去掉 07/47**：BLE 流程不再发送 ConnectToWiFi（不在 DJI Mimo 流程里，
  开源项目实测与相机断链相关），会话唤醒 + 53/10 已足够。
- **诊断显示**：连接/失败界面小字显示当前 Wi-Fi 名称、本机 IP、网关、绑定结果、
  TCP 7001 唤醒包成功/失败、UDP 端口与已收包数；不在相机网段时明确提示，
  不再只报握手失败。9004 无回应时还会自动尝试备用端口 10004 并在诊断中注明。
- **状态订阅**：补上 00/99 状态 topic 订阅（与 osmo-client 在 Nano 上一致）。
- **圆屏 UI**：中心面板收进圆屏安全区、文本可滚动，Wi-Fi 按钮与底部按钮不再重叠。

已验证：
- 41 项协议单元测试全部通过（`./run-tests.sh`）：DUML 帧编码与开源文档中的已知向量逐字节一致、
  CRC、分片重组、握手/ACK/路由头、图片头组帧、私有 SEI 去除、关键帧判定、丢包恢复、
  topic 订阅载荷向量等。
- 两个 APK 均通过 `aapt2 dump badging`（包名/versionCode 2/versionName 1.1/minSdk 29/
  targetSdk 34/启动 Activity 全限定名）、`dexdump`（启动类确实在 dex 中）、
  `apksigner verify` 检查；与首版同签名，可覆盖安装。

尚未验证（需要真机 + 真相机）：
- **1.1 版修复后真机连 Nano 取流仍待复测**：绑定修复是否让 UDP 握手通过、
  实时画面延迟/流畅度、电量与录制状态推送、录制按钮实机效果。
- 模拟相机集成测试（`tests/FakeCameraTest.java`）在无 UDP 权限的沙箱环境中被跳过，
  在普通电脑上运行 `./run-tests.sh` 会完整执行。

**复测步骤建议**：覆盖安装 1.1 版 V1 → 相机开机并关 Mimo → 连接并确认配对与 Wi-Fi 弹窗 →
看画面是否出现；若仍失败，把界面下方诊断小字（Wi-Fi 名称/IP/网关/绑定/唤醒包/收包数）
拍照反馈。再测 V2：先在手表设置连相机 Wi-Fi，再打开手动版点「连接相机」。

## 🙏 致谢

本项目站在开源社区的肩膀上，协议事实来自：

- [KonradIT/osmosis](https://github.com/KonradIT/osmosis)（MIT）— BLE/GATT、配对、DUML、Wi-Fi 凭据
- [luisreysan/osmocam](https://github.com/luisreysan/osmocam) 与
  [muhammedaksam/osmo-client](https://github.com/muhammedaksam/osmo-client)（MIT）—
  UDP 数据链路、实时画面、组帧、状态/电量、录制命令
- [erik-sutton95/OpenPocketCine](https://github.com/erik-sutton95/OpenPocketCine)（Apache-2.0）—
  BLE → SoftAP → UDP 实时画面流程佐证

许可证说明见 [NOTICE](NOTICE)，本项目代码为 MIT 许可证（[LICENSE](LICENSE)）。

---

> 💖 **觉得好用？[点这里捐赠支持作者](https://wise.com/pay/me/augustinec105)，让这个项目走得更远！**
