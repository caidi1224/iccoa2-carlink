# ICCOA2 CarLink (`iccoa2-carlink`)

基于 **[Bigcaibird/lynkco-carlink](https://github.com/Bigcaibird/lynkco-carlink)** 二次开发的纯 Kotlin **ICCOA 2.0 / 3.0** 车机端手机互联接收器，在保留原项目完整无线协议栈的基础上，新增**纯 Kotlin USB AOA 有线传输层**并重点修复了 **OPPO / 一加（Car+ 车联）** 在无线与有线场景下的兼容性问题。

[![License: CC BY-NC-SA 4.0](https://img.shields.io/badge/License-CC%20BY--NC--SA%204.0-lightgrey.svg)](LICENSE)

> **上游来源与署名（Upstream Attribution）**
> - 原项目：[Bigcaibird/lynkco-carlink](https://github.com/Bigcaibird/lynkco-carlink)
> - 原作者：**Bigcaibird**
> - 原项目许可协议：**CC BY-NC-SA 4.0（署名-非商业性使用-相同方式共享 4.0 国际）**
> - 本仓库严格继承原项目的 `CC BY-NC-SA 4.0` 开源协议，完整公开本分支的 ICCOA 2.0 协议与 USB AOA 实现源码，仅供个人学习与非商业研究测试。

---

## 相比原项目（`Bigcaibird/lynkco-carlink`）的新增与改动

### 1. 纯 Kotlin USB AOA 有线传输层（`IccoaAoaTransport.kt`）
- 零闭源 SDK / `.so` 依赖，直接基于 Android `UsbManager` 实现标准 ICCOA USB AOA 握手（`GET_PROTOCOL 51` / `SEND_STRING 52` / `START_ACCESSORY 53`）与 USB Bulk 多路复用帧隧道（`127.0.0.1` 本地代理），透明承载 `IccoaSessionServer`（`57249/57209/57219`）、`WfdStreamSink`（`7236/15550`）与 `UibcInputClient`（`4321`）。
- **AOA 握手与身份修正**：
  - `SEND_STRING` 严格按 6 段格式生成序列号（`carIdHex12;00010001;shortName;carIdBase64;1.5;0000`），其中 `modelId` 与 `ccd.data` 对齐、`vendorData` 固定为非空 `"0000"`，避免手机侧 `String.split(";")` 字段缺失。
  - 有线配对 PIN 采用 AOA 序列号第 4 段 `Base64(carId[0..5])`，匹配手机端校验逻辑。
- **USB Bulk 读取稳定性**：Bulk IN 缓冲区使用 16 KB（满足高速 Bulk 最大包长 512B 边界要求）并采用阻塞等待（`timeout = 0`），避免 `EOVERFLOW` 与高通 xHCI 控制器在等待手机确认弹窗期间超时取消 URB。
- **端口冲突与环回修复**：当手机端通过 AOA 声明托管 `CONTROL 57219` 时，自动释放车机侧的 `ServerSocket(57219)`（`releaseControlServerForAoa()`），消除 `EADDRINUSE` 与本地环回断链；有线会话自动协商 **RFC 4571 TCP-RTP (`15550`)** 且跳过重复 `CERT` 客户端连接。
- **免拔线自动恢复**：进程重启或配置变更后若检测到设备已停留在 AOA 配件态（`18d1:2d01`），自动执行一次 `UsbDeviceConnection.resetDevice()` 软复位并重新触发 AOA 握手，无需手动拔插数据线。

### 2. 一加 / OPPO（Car+ 车联）兼容性修复
- **`AuthResponse.workModes` 单比特协商（`IccoaSessionServer.selectAuthWorkMode`）**：修复 OPPO / 一加手机收到多比特位掩码 `workModes` 时拒绝继续进入投屏流程的问题，对 `PhoneVendor.OPPO` 精确返回重叠的单工作模式位（同时保留可选 `authWorkModeOverrideProvider` 调试覆写能力）。
- **有线 AOA 协议版本协商**：针对 `127.0.0.1` 有线 AOA 会话返回 `ver = 1281`（ICCOA 1.5/1.6 兼容），确保一加 / OPPO 手机在用户点击确认后立即发送 `AUTH_CONFIRM`。
- **异常 `quickReconnect` 自动恢复**：当手机侧发起快速重连（`authPk` 为空）但车机端旧密钥已失效、超时未收到 `AUTH_CONFIRM` 时，自动标记 `forceNormalPairingOnNextQuickReconnect`，下次连接以 `resultCode = 1` 且空密钥字段引导手机重新走完整配对流程。
- **BLE 看门狗超时放宽（`BleDiscoveryServer`）**：将 `WATCHDOG_MS` 从 `30s` 调整为 `180s`，避免 OPPO / 一加用户在手机端确认 Car+ 弹窗期间被车机过早重启 BLE 广播打断。

### 3. 视频画面比例与通用解码修复（`WfdStreamSink`）
- 移除 `dispW/dispH` 与 `MediaCodec` 初始化中对主通道 `1920×1080` 的硬编码限制，改为按实际协商与解码分辨率（`640..2560 × 480..1600`）动态配置，修复非 16:9 画面（如一加 / OPPO 或自定义画幅）被强制拉伸变形的问题。
- 为 `connectToPhoneRtsp()` 增加 `portOverride` 参数，便于非默认 RTSP 端口接入。

### 4. 范围说明
- 本仓库仅保留通用 **ICCOA 2.0 / 3.0 协议栈、USB AOA 有线传输与 OPPO/一加兼容修复**，以及原项目的领克车机工程结构；**不包含** NevoDesk 桌面卡片适配与长安启源 A07 HUD 联动代码。

---

## 原项目核心特性（继承自 `Bigcaibird/lynkco-carlink`）

- **纯 Kotlin 自研协议栈**：完整实现 BLE 发现广播、ECDH/ECDSA + HKDF AES-128-GCM 认证、ICCOA 2.0 双屏通道（`7236` + `7246`）、WFD RTSP/RTP H.264 硬解、UIBC 触控回传与 TCP `57229` 音频流，零闭源 SDK 依赖。
- **双屏布局方案自由切换**：支持「车载桌面 + 仪表导航卡」与「融合桌面 + 仪表独立高德」。
- **5G 高帧率与防花屏解码引擎**：支持 5GHz 信道 149 + 60 FPS、500ms 深输入队列、`FrameReleasePacer` VSync 帧节拍器与 `KeyframeRepairTracker` 关键帧修复确认。
- 详细使用说明请参考原项目文档：[USER_GUIDE.md](USER_GUIDE.md)。

---

## 本地构建与测试

```bash
# 运行单元测试并构建 Release APK
./gradlew testDebugUnitTest assembleRelease
```

---

## 开源协议（License）

本项目（包含全部源代码、界面设计、资源文件与文档内容）继续采用与原项目一致的 **[Creative Commons Attribution-NonCommercial-ShareAlike 4.0 International（CC BY-NC-SA 4.0，知识共享 署名-非商业性使用-相同方式共享 4.0 国际）](LICENSE)** 协议开源：

- **必须署名（Attribution / BY）**：使用、修改或再分发本项目源码或内容时，必须保留原作者（**Bigcaibird**）与本衍生分支署名、原始版权声明以及原仓库（`https://github.com/Bigcaibird/lynkco-carlink`）与本仓库链接，并说明所做的修改。
- **禁止商业使用与获利（NonCommercial / NC）**：除商业使用和任何形式的获利外无限制；**严禁**将本项目源码、编译产物或衍生作品用于任何直接或间接的商业用途与营利行为。
- **传染性强制开源（ShareAlike / SA）**：任何基于本项目源码或内容进行修改、融合或二次开发的衍生项目，**必须**以相同的 **CC BY-NC-SA 4.0** 协议完整公开源代码并遵循同等限制。

详见 [LICENSE](LICENSE) 全文。
