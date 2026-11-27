//! 主机监控小助手 beta1.4.3 —— 安卓端独立 Rust 后端。
//!
//! 这份源码是桌面版 `rs/xmm` 的**独立副本**，为 Android 13~17 改造过：
//!   - 产物是 `libxmm_android.so`（cdylib），由 Java 壳经 JNI 在 App 进程内拉起；
//!   - 不启子进程、不依赖 Python / Chaquopy / 系统密钥环 / Windows 服务；
//!   - HTTP / WebSocket / JSON 帧 / config.toml 与桌面版完全一致，`web/` 前端零改动。
//!
//! 与主工程的关系：目录级隔离，不共用 `rs/xmm` 的 path 依赖。
//! 同步上游改动时请手工对照 `D:/xiaozhushou_monitor_rust/rs/xmm/src/`。

pub mod alerts;
pub mod android;
pub mod api;
pub mod auth;
pub mod config;
pub mod history;
pub mod mock;
pub mod notify;
pub mod parser;
pub mod probes;
pub mod secrets;
pub mod service;
pub mod ssh;
pub mod state;
pub mod store;
pub mod ws;

/// 版本号与桌面 / 独立服务保持一致（前端徽标、/api/ping、WS hello 都用它）
pub const VERSION: &str = "beta1.4.3";
/// 供 /api/ping 标识运行平台，方便排查"连到哪一端"
pub const PLATFORM: &str = "android";

/// Unix 时间戳（秒，带小数）
pub fn now_ts() -> f64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs_f64())
        .unwrap_or(0.0)
}

/// Python round(x, 1) 的近似（四舍五入到 1 位小数）
pub fn r1(v: f64) -> f64 {
    (v * 10.0).round() / 10.0
}

/// Python round(x, 2)
pub fn r2(v: f64) -> f64 {
    (v * 100.0).round() / 100.0
}

/// Python round(x, 3)
pub fn r3(v: f64) -> f64 {
    (v * 1000.0).round() / 1000.0
}
