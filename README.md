# 极简电视 · Simple Live TV

[![License: MITNC-1.0](https://img.shields.io/badge/License-MITNC--1.0-crimson.svg)](LICENSE)
[![Platform](https://img.shields.io/badge/Platform-Android%20TV%20%2F%20TV%20Box-3DDC84.svg)](#)
[![ABI](https://img.shields.io/badge/ABI-armeabi--v7a%20%7C%20arm64--v8a-blue.svg)](#)
[![MinSDK](https://img.shields.io/badge/Android-5.0%2B%20(API%2021%2B)-informational.svg)](#)

一款专为 **安卓智能电视 & 电视盒子** 打造的极简、纯净、无广告直播电视播放器（约 4 MB 轻量包，专为长辈与 1 GB 低内存老旧电视/盒子深度优化，同时支持 2 GB+ 机型自适应大缓冲）。

> **A lightweight, ad-free Android TV / TV Box live IPTV player** built with AndroidX Media3 + Jellyfin FFmpeg audio decoding, 1 GB RAM optimization, zero-root cold-boot auto-launch, and remote playlist management.

---

## 核心特性 / Highlights

- **极简长辈友好交互**：超大字体台标与频道抽屉、防误按返回退出、自动记忆上次观看频道、支持纯数字键直达换台。
- **硬件视频硬解 + FFmpeg 全频宽音频解码**：
  - 视频 100% 走电视芯片原生硬解（H.264 / HEVC，锁定 `1080P` 最高码率，拒绝自动降糊）；
  - 音频优先走内置 Jellyfin `media3-ffmpeg-decoder`（`FfmpegAudioRenderer`）+ `AUDIO_CONTENT_TYPE_MUSIC`，原生完美解码广电 `MP2 (mpeg-L2)` / `AC-3` / `E-AC-3` / `AAC`，绕开旧安卓自带解码器 DRC 压扁高频发闷的问题。
- **自适应内存缓冲（1 GB 老电视也稳如狗）**：
  - 自动读取物理内存：`1 GB` 设备走 `64 MB / 45s` 安全缓冲（播放 1080P 时总内存仅占 ~40–62 MB）；`2 GB+` 设备自动提升至 `128 MB / 60s`。
  - 智能区分外接盒子（0–15 刻度）与内置电视扬声器（0–100 刻度），绝不误调电视音量。
- **稳态真测速 + 后台静默自愈**：
  - 跳过前 384 KB 突发缓存，按持续真实吞吐自动排序官方广电/运营商高速源，自动过滤海外广告源与卡顿限流源；
  - 播放中自动处理 `BEHIND_LIVE_WINDOW` 追帧与卡顿风暴无感切线，支持每 12 小时静默拉取远程总控配置。
- **独立「动画」分组隔离**：
  - 左侧抽屉「全部」与遥控器上下键换台**严格锁定常规央视 + 卫视**，绝不打扰长辈日常换台；
  - 独立「动画」分组收纳精选动画/少儿台，手动切入后仅在动画台内循环。
- **免刷机 / 免 Root 三重开机自启**：
  - 结合 `BOOT_COMPLETED` + `NotificationListenerService (BootWatchService)` + `JobScheduler (BootJobService)`，实测在锁死固件的电视盒子与海信 VIDAA 电视上冷重启 30 秒内自动直进直播，零变砖风险。

---

## 实机验证设备 / Verified Hardware

| 设备 | 芯片 / 架构 | 系统 / 内存 | 实测表现 |
|---|---|---|---|
| **腾讯极光盒子 7SE** | Allwinner H618 · 4 核 A53 (`armeabi-v7a`) | Android 10 · 1 GB RAM | 0.4–0.9s 秒开 1080P、0 丢帧、冷重启自启稳定 |
| **海信智能电视 (VIDAA)** | MTK9255 (`mt5862`) · 4 核 A53 (`armeabi-v7a`) | Android 9 · 1 GB RAM | 0.4–0.5s 秒开 1080P、App 仅占 40–62 MB、冷重启 33s 自动直进直播 |

*(APK 同时打包 `armeabi-v7a` 与 `arm64-v8a` 双架构，兼容绝大多数 32 位/64 位安卓电视与电视盒子。)*

---

## 遥控器按键说明 / Remote Controls

| 按键 | 功能 |
|---|---|
| **上 / 下键** 或 **频道 +/-** | 切换上/下一个频道（常规台与动画台互不串台） |
| **左 / 右键** | 切换当前频道的备用直播线路 |
| **确认键 (OK)** | 打开左侧超大字体频道列表（`全部` / `央视` / `卫视` / `动画`） |
| **数字键 `0–9`** | 直接输入频道号跳转 |
| **菜单键** / **长按确认键** / **`左 右 左 右 确认`** | 打开隐藏维护菜单（Wi-Fi 设置、刷新源、自定义 M3U 链接、画面比例、换台方向、返回原厂桌面） |
| **返回键** | 播放页防误退（显示当前台标），菜单/抽屉页关闭返回 |

---

## 快速安装与开机自启 / Quick Install

1. 前往 [Releases](https://github.com/ZeroXenith/simple-live-tv/releases) 下载最新通用包 `SimpleTV-v1.7.5-universal.apk`（支持 U 盘安装或局域网 ADB 安装）。
2. 通过 ADB 安装并开启免 Root 开机自启权限：

```bash
adb connect <TV_IP>:5555
adb install -r -g SimpleTV-v1.7.5-universal.apk

# 授予开机自启所需的官方系统权限（免 Root、不改原厂固件）
adb shell cmd appops set com.simple.livetv SYSTEM_ALERT_WINDOW allow
adb shell cmd appops set com.simple.livetv RUN_IN_BACKGROUND allow
adb shell cmd appops set com.simple.livetv RUN_ANY_IN_BACKGROUND allow
adb shell dumpsys deviceidle whitelist +com.simple.livetv
adb shell cmd notification allow_listener com.simple.livetv/com.simple.livetv.BootWatchService
```

---

## 自定义直播源 / Custom Playlists

支持 3 种方式自由配置你自己的 `.m3u` / `.txt` 直播源：
1. **App 内维护菜单**：按菜单键（或 `左 右 左 右 确认`）→ 选择「输入自定义直播源链接」；
2. **远程总控清单**：Fork 或托管自己的 `sources.txt`（支持 `#BLOCK_HOST:域名或IP` 远程拉黑失效/广告节点），修改 `PlaylistRepository.kt` 中的 `REMOTE_MASTER_CONFIG_URLS` 后自行编译；
3. **ADB 本地覆盖**：将你的源 URL 写入 `/sdcard/livetv_url.txt` 即刻生效。

> 本项目本身**不包含任何盗版或受版权保护的视频流媒体内容**，仅为通用开源 IPTV 播放器框架。

---

## 本地编译 / Build from Source

需要 **JDK 17** 与 **Android SDK (API 34 / 35)**：

```bash
# 配置 Android SDK 路径（创建 local.properties: sdk.dir=...）
gradle assembleRelease
# 产物位置：app/build/outputs/apk/release/app-release.apk
```

---

## 开源协议 / License

本项目采用 **[MIT + NO CLAUDE License (MITNC-1.0)](LICENSE)**（`SPDX-License-Identifier: LicenseRef-MITNC-1.0`）：
- 对所有独立开发者、个人用户、高校研究者与其他公司/机构：**完全遵循 MIT 自由许可**（可自由使用、修改、分发与商用）；
- 明确排除 **Anthropic, PBC** 及其关联实体、爬虫与模型训练/评估管线对本项目源码、文档与衍生品的任何使用权限（详见 [LICENSE](LICENSE) 第 2 条）。

### 第三方依赖致谢
- [AndroidX Media3](https://github.com/androidx/media)（Apache-2.0）
- [Jellyfin Media3 FFmpeg Decoder](https://github.com/jellyfin/jellyfin-androidtv)
