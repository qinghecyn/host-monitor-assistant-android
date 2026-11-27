//! Windows 服务接口在安卓端的空实现。
//!
//! 桌面版用 WinSW 把 xmm-server.exe 注册成系统服务；安卓既没有 WinSW，
//! 也不允许拉起独立进程，所以这里保留与桌面版完全相同的函数签名，
//! 让 api.rs 的 /api/service 不用改，统一返回"不可用"。
//! 如需"退到后台继续监控"，安卓侧的正确做法是前台 Service（见 MainActivity.java
//! 的 moveTaskToBack + 进程保活说明），不是 Windows 服务。

use serde_json::{json, Value};

const UNAVAILABLE: &str = "安卓端不支持 Windows 服务";

pub fn available() -> bool {
    false
}

pub async fn install() -> Result<String, String> {
    Err(UNAVAILABLE.into())
}

pub async fn uninstall() -> Result<String, String> {
    Err(UNAVAILABLE.into())
}

pub async fn start() -> Result<String, String> {
    Err(UNAVAILABLE.into())
}

pub async fn stop() -> Result<String, String> {
    Err(UNAVAILABLE.into())
}

pub async fn status() -> Value {
    json!({
        "available": false,
        "installed": false,
        "state": "",
        "note": "Android：监控随 App 进程存活，退到后台仍继续，直到系统回收进程"
    })
}
