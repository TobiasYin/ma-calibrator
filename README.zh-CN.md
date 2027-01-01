# MA Calibrator（MA 音箱校准）

> [English](README.md) | **简体中文**

[![Build & Test](https://github.com/TobiasYin/ma-calibrator/actions/workflows/ci.yml/badge.svg)](https://github.com/TobiasYin/ma-calibrator/actions/workflows/ci.yml)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)

**面向官方原版 [Music Assistant](https://music-assistant.io/)（`2.11+`）的多协议音箱声学同步延迟校准 Android App。**

当你把不同协议的音箱（例如 **AirPlay** Apple TV / 回音壁 / HomePod、**Squeezelite** 树莓派或改造智能音箱、原生 **Sendspin** 音箱）编组同步播放时，不同设备的 DAC、无线缓冲与电视/功放 DSP 延迟各不相同，靠人耳几乎无法对齐。

**MA Calibrator** 将你的 Android 手机变成一台亚毫秒级声学测量探针：拿着手机依次走到每台音箱面前采集 20 次脉冲，即可一键将精确延迟补偿直接写回**未经任何修改的官方 Music Assistant 服务器**。

---

## 核心特性

- **100% 仅依赖官方原版 Music Assistant 2.11+**：只调用 MA 内置 HTTP 接口（`/auth/login`、`sendspin/calibration/*`、`config/players/*`），不依赖 Home Assistant、无需插件、无需电脑或脚本中转。
- **零网络指令抖动**：复用 Music Assistant 内置的一路连续不断流的 **1.000 s 周期 500–8000 Hz 汉宁窗对数扫频脉冲（Chirp）**，所有参测音箱同步挂载到隐藏 Sendspin 虚拟锚点；切换音箱仅调整静音/音量，音频时钟全程不重启。
- **两种校准模式**：
  - **全组校准**：一次性把同一组的所有音箱从零统一对齐。
  - **跟随基准（新增音箱）**：已有音箱组已经校准过，只想新加一台音箱？无需全屋重测！只需勾选离得最近的 **1 台已校准音箱**设为 `★ 基准`（原值保持不动）+ 新音箱，App 会自动算出新音箱的补偿值并只写入新音箱！
- **跨协议全自动写回**：
  - **原生 Sendspin** 音箱（`adjustable: true`）：通过 `sendspin/calibration/apply_measurements` 写入 `sendspin_static_delay`（`0 .. 5000 ms`）。
  - **桥接 AirPlay / Squeezelite** 音箱：MA 内置校准会把它们标记为 `manual`（因为延迟参数位于底层协议而非 Sendspin 桥接器上）。本 App 会自动识别每台音箱底层的 `sync_adjust` 配置键（`sync_adjust` 或 `<protocol_id>||protocol||sync_adjust`，`-500 .. +500 ms`），在结束校准会话后通过 `config/players/save` 自动写入并回读校验！
- **高精度本地信号处理（DSP）**：
  - 整次校准仅启动一路连续 48 kHz `AudioRecord`，配合 `AudioRecord.getTimestamp(TIMEBASE_MONOTONIC)` 硬件单调时间戳（自动免疫录音缓冲丢帧）。
  - 65,536 点 Radix-2 FFT 匹配滤波 + **频域 Hilbert 包络**（完全免疫音箱极性反相）。
  - 1 秒窗口重叠切片（`48000 + 2880` 采样），脉冲落在 0 / 1000 ms 边界也不截断。
  - 早期直达声优先寻峰（避免在有混响的房间里错锁到更响的墙面反射波）+ 抛物线亚采样插值（合成信号误差 `< 0.05 ms`）。
  - 自动剔除环境杂音离群点（偏离圆周中位数 `> 12 ms`）+ 联合线性回归补偿**手机与服务端晶振漂移（ppm）**，在屋里走动几分钟也不会积累时钟偏差。
  - 圆周相位最大缺口解缠，不会在 0 / 1000 ms 处发生折叠。
- **中英双语界面**：默认英文，中文系统自动显示简体中文。
- **极致轻量零依赖**：纯 Android SDK Java（约 66 KB APK），无需 Gradle 与任何第三方库，离线 2 秒完成编译。

---

## 工作原理

```text
┌───────────────────────────┐       1 Hz 同步扫频脉冲流 (48 kHz PCM)
│  Music Assistant 2.11+    ├──────────┬──────────────────┬──────────────────┐
│  (隐藏 Sendspin 虚拟锚点)  │          ▼                  ▼                  ▼
└─────────────▲─────────────┘   [AirPlay 音箱]     [Squeezelite 音箱]   [Sendspin 音箱]
              │                  (通过静音/音量隔离，每次仅一台单独发声)
   HTTP API:  │                                    │
   • solo     │                                    ▼  采集 20 次脉冲
   • keepalive│                         ┌──────────────────────┐
   • apply    │                         │    Android 手机麦     │
   • save     └─────────────────────────┤  48 kHz 连续单流采集  │
     sync_adjust & static_delay         │  FFT Hilbert + 漂移补偿│
                                        └──────────────────────┘
```

### 支持的协议与符号约定

已在 Music Assistant `2.11.3` 源码实测验证：

| 协议类型 | 校准链路 | 写入配置键 | 取值范围 | 正值含义 |
| --- | --- | --- | --- | --- |
| **原生 Sendspin**（`adjustable: true`） | 直连 Sendspin | `sendspin_static_delay` | `0 .. 5000 ms` | **提前发声**（补偿更慢的硬件） |
| **AirPlay**（Apple TV、回音壁等） | Sendspin 桥接（`spb_*`） | `sync_adjust` | `-500 .. +500 ms` | **提前发声** |
| **Squeezelite**（Slimproto） | Sendspin 桥接（`spb_*`） | `sync_adjust` | `-500 .. +500 ms` | **提前发声** |
| **固定/不可写设备** | 直连 Sendspin | 提示设备端手调 | — | 自动作为基准锚点，其余可写音箱向它对齐 |

---

## 使用前提

- **Music Assistant Server `2.11.0+`**，且已启用内置 **Sendspin** 播放器提供程序。
- 一台 **Android 8.0+（API 26+）** 手机，能访问 Music Assistant 地址（局域网 HTTP 或公网 HTTPS 反代均可）。
- 待校准音箱在线、出现在 `sendspin/calibration/eligible_players` 列表中，且**未静音且音量大于 0**。

---

## 安装方式

### 方式一：直接下载预编译 APK
前往 [GitHub Releases](https://github.com/TobiasYin/ma-calibrator/releases) 下载最新 APK 并安装到 Android 手机即可。

### 方式二：从源码编译
需要 JDK 17+（`javac`）与 Android SDK 命令行工具（`platforms/android-*`、`build-tools/*`）。

```bash
git clone https://github.com/TobiasYin/ma-calibrator.git
cd ma-calibrator

# 运行 7 项宿主机 JVM DSP 与延迟求解单元测试
./build.sh --test

# 编译并签名 Debug APK -> ./build/ma-calibrator-debug.apk
./build.sh

# 编译并通过 ADB 安装到已连接的 Android 手机
./build.sh --install
```

*（如果 ADB Server 监听在自定义端口，可执行 `ADB_PORT=5038 ./build.sh --install`。）*

---

## 现场校准步骤

1. **登录**：
   打开 **MA 音箱校准**，填写 Music Assistant 地址（如 `http://192.168.1.100:8095`），使用**管理员**账号密码登录（写入播放器延迟需要 `config.players.write` 权限），或在 MA「设置 → 个人资料」中生成 Long-Lived Access Token 粘贴登录。
2. **选择模式与音箱**：
   - **全组校准**：勾选需要一起多房间同步播放的所有在线音箱。
   - **跟随基准（新增音箱）**：切换到「跟随基准」，点「全不选」，只勾选 **1 台离得近的已校准音箱**（点击 `设为基准` 标为 `★ 基准`）+ **新加入的音箱**，基准音箱的配置不会被修改！
   - 确认每台音箱均未静音且音量适中；
   - 选择每台采集次数（推荐默认 **20 次**，含前 3 秒稳定期共约 23 秒/台）；
   - 点击 **开始校准会话**，MA 会自动快照并静音所有参测音箱，同时锁定 1 Hz 同步脉冲流。
3. **逐个走到音箱面前测量**：
   - 走到任意一台音箱前 **20–40 cm** 处（各音箱尽量保持相近距离；空气中每 34 cm ≈ 1 ms），点击该音箱的 **发声测量**。
   - 此时只有这台音箱会发出每秒一次的清脆扫频声；界面示波器会实时显示匹配滤波包络（`● 已锁定` 及 SNR），采满 20 次有效脉冲后手机震动提示完成。
   - 依次测完所有音箱。若中途有人说话或关门杂音，可随时点击该音箱的 **重测**；随时点顶部 **中止恢复** 可立即停止并还原所有音箱状态。
4. **核对并一键写入**：
   - 点击 **查看延迟计算与写入方案**，查看全屋最大延迟差、自动补偿的晶振漂移（ppm）、每台音箱的抖动（±ms）以及 `原值 → 目标值`。
   - 点击 **一键写入 Music Assistant 并恢复音箱**，App 会自动写回全部 Sendspin `static_delay` 与 AirPlay/Squeezelite `sync_adjust`，安全结束会话恢复音箱状态，并回读确认写入成功。

---

## 常见问题（FAQ）

- **已校准好整屋音箱后，新加一台音箱怎么免去全屋重测？**
  使用 **跟随基准（新增音箱）** 模式即可！只需选中任意 1 台离得最近的已校准音箱作为 `★ 基准` 以及新音箱进行测量。算法会自动区分基准音箱是 Sendspin（会话期间被归零）还是 AirPlay/Squeezelite（会话期间生效），保持基准音箱原值不动，仅将新音箱写入对齐基准实际发声时刻的延迟值。*（注：若新音箱是原生 Sendspin 且硬件比现有整组基准更快，因 Sendspin `static_delay` 不能为负数，界面会提示并支持一键切换为全组校准。）*
- **某台音箱显示灰色的「已静音/音量0」无法勾选？**
  Music Assistant 会拒绝把静音或音量为 0 的音箱加入校准会话（避免单独发声时听不到）。请先在 MA 里取消静音并调到合适音量，再点 **刷新音箱**。
- **一直显示「寻找脉冲」或 SNR 较低？**
  将手机靠近音箱发声单元 20–30 cm、稍微调大音箱音量，或避开空调/电视/人声等强干扰源。
- **校准中途 App 闪退或断网，音箱还处于静音怎么办？**
  Music Assistant 内置 180 秒无活动看门狗，超时会自动终止会话并恢复所有音箱；也可以重新打开本 App，首页会自动检测到残留会话并提供 **立即停止残留会话并恢复音箱** 按钮。
- **为什么要在停止会话后再写入 AirPlay / Squeezelite 的 `sync_adjust`？**
  在 Music Assistant 中 `sync_adjust` 带有 `requires_reload=True` 标记，如果在校准会话进行中保存会触发播放器重载并中断流。因此本 App 先写入原生 Sendspin `static_delay`，正常关闭会话恢复设备，再逐一写入并回读验证每台桥接音箱的 `sync_adjust`。

---

## 目录结构

```text
ma-calibrator/
├── AndroidManifest.xml
├── build.sh                          零 Gradle 跨平台测试与构建脚本
├── LICENSE                           Apache License 2.0 开源协议
├── NOTICE                            Music Assistant 致谢与规格声明
├── .github/workflows/ci.yml          GitHub Actions：自动单测 + 编译 APK
├── res/
│   ├── drawable/ic_launcher.xml      矢量应用图标
│   ├── values/strings.xml            英文文案（默认）
│   └── values-zh/strings.xml         简体中文文案
├── src/io/github/tobiasyin/macalibrator/
│   ├── ChirpDetector.java            65536 点 FFT 匹配滤波 + Hilbert 包络 + 直达声寻峰
│   ├── DelayMath.java                圆周统计、晶振漂移回归、相位解缠与跨协议求解器
│   ├── AudioCaptureEngine.java       48 kHz 连续 AudioRecord + CLOCK_MONOTONIC 时间戳
│   ├── MaApiClient.java              Music Assistant 2.11+ HTTP JSON-RPC 客户端
│   ├── WaveformView.java             实时匹配滤波包络示波器控件
│   └── MainActivity.java             四步暗色校准流程界面（中英双语）
└── test/
    └── CalibrationSelfTest.java      7 项宿主机 JVM DSP 与求解器单元测试
```

---

## 开源协议

本项目采用 **[Apache License 2.0](LICENSE)** 开源协议，与 [Music Assistant](https://github.com/music-assistant/server) 保持一致。详见 [NOTICE](NOTICE)。
