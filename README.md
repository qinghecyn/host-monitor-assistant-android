# 主机监控小助手 · 安卓端（Host Monitor Assistant for Android）

<p align="center">
  <b>零探针 Linux 主机监控的安卓 App</b> —— 与桌面版同一套 Rust 后端，编译成 <code>libxmm_android.so</code> 经 JNI 在 App 进程内运行。<br>
  无子进程、无 Python/Chaquopy、明文流量不出手机。这是桌面主线的<b>独立分支工程</b>。
</p>

<p align="center">
  <a href="https://github.com/qinghecyn/host-monitor-assistant"><img src="https://img.shields.io/badge/主线仓库-host--monitor--assistent-blue" alt="main repo"></a>
  <img src="https://img.shields.io/badge/version-1.4.3-brightgreen" alt="version">
  <img src="https://img.shields.io/badge/platform-Android%2013%2B-lightgrey" alt="platform">
  <a href="https://github.com/qinghecyn/host-monitor-assistant/blob/main/LICENSE"><img src="https://img.shields.io/badge/License-BSD%203--Clause-blue.svg" alt="BSD 3-Clause"></a>
</p>

## 与主线的关系

- 后端源码是主线 `rs/xmm` 的**独立副本**（本仓库 `rust/`），为 Android 13~17 改造：
  静态资源用 rust-embed 内嵌进 .so、退出走 Java 桥、网络切换（Wi-Fi↔流量）秒级重连踢线。
- HTTP / WebSocket / JSON 帧 / config.toml 与桌面版**完全一致**，`web/` 前端零改动，
  两边功能已对齐（1.4.3：进程 Top / 连接概览 / 历史写时聚合 / UTF-8 与 TOML 修复）。
- 目录级隔离，不共用 path 依赖；同步上游改动时手工对照主线 `rs/xmm/src/`。

## 功能一览（与桌面 1.4.3 对齐）

- CPU / 内存 / 温度 / 风扇 / GPU / 磁盘 / 全部网卡 秒级曲线
- **进程与连接**：进程总数 / 运行 / 僵尸、按 CPU% 的进程 Top 8、ESTAB/TIME_WAIT/监听/UDP 概览
- Docker 容器负载、历史趋势（SQLite 写时聚合，`history.sample_s`）
- 阈值 + 持续型资源告警（Server酱 / Telegram / SMTP / WebHook）、TCP/HTTP/Ping 拨测
- SSH 只读采集：目标机**零安装**（只要有 SSH + POSIX sh），BusyBox/OpenWrt 原生支持

## 下载

Releases 提供 `xiaozhushou-monitor-android-x.y.z.apk`（Android 13+，arm64-v8a）。
直接安装；首次启动按引导把电池策略设为"无限制"，切后台/灭屏采集不断线。

## 从源码编译

前置：Rust stable + `cargo-ndk` + aarch64-linux-android target、Android SDK（platform 36）、NDK 27.3+、JDK 21。

```bat
scripts\build_android.bat
:: 产物：dist\xiaozhushou-monitor-android-x.y.z.apk
```

签名信息放在 `android/keystore.properties` 与 `android/app/monitor.keystore`
（两者都在 .gitignore 里，**绝不入库**）；开源构建者自备签名，或导出
`XMM_STORE_PASSWORD` / `XMM_KEY_PASSWORD` 环境变量。

本地验证（不依赖 Android 环境）：

```bat
cd rust && cargo test            :: 54 例
sh scripts\test_collect_segments.sh
```

## 目录结构

```
rust/            Rust 后端副本（cdylib + rlib，JNI 入口在 src/android.rs）
web/             前端（与主线一致，含安卓全面屏适配）
collector/       远端采集脚本（编译期内嵌）
android/         Gradle 壳工程（app/src/main/java 下是 WebView + 前台服务）
scripts/         一键打包 / 采集段回归
```

## 开源协议

[BSD 3-Clause](https://github.com/qinghecyn/host-monitor-assistant/blob/main/LICENSE)。
