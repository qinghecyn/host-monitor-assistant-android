//! 凭据管理（安卓版）：密码不写日志、不进前端。
//!
//! 桌面版用 Windows 凭据管理器（keyring crate）；keyring 3.x 在
//! `target_os = "android"` 上会退化成 **mock backend**（编译能过，但存不住任何东西），
//! 因此这里改成 App 私有目录下的 `secrets.json`：
//!   - 目录由 JNI 入口写入 `XMM_ANDROID_DATA_DIR`（getFilesDir，仅本 App 可读）；
//!   - 文件权限 0600，配合 Android 应用沙箱做隔离；
//!   - 不引入 JNI/Keystore 依赖，保证交叉编译链路简单可靠。
//!
//! SSH 密码来源优先级（与桌面版一致）：
//!   1) 目标配置里的 password
//!   2) 环境变量（password_env / MON_PASSWORD）
//!   3) 私有目录 secrets.json
//!   4) 全局 auth.password
//! Web 登录密码：MON_WEB_PASSWORD > config [auth].password。

use serde_json::{json, Value};
use std::path::PathBuf;
use std::sync::Mutex;

static LOCK: Mutex<()> = Mutex::new(());

fn store_path() -> PathBuf {
    let dir = std::env::var("XMM_ANDROID_DATA_DIR").unwrap_or_default();
    if dir.is_empty() {
        PathBuf::from("secrets.json")
    } else {
        PathBuf::from(dir).join("secrets.json")
    }
}

fn read_store() -> Value {
    let _guard = LOCK.lock();
    std::fs::read_to_string(store_path())
        .ok()
        .and_then(|s| serde_json::from_str::<Value>(&s).ok())
        .unwrap_or_else(|| json!({}))
}

fn target_key(tcfg: &Value) -> String {
    format!(
        "{}@{}:{}",
        tcfg.get("username").and_then(|v| v.as_str()).unwrap_or(""),
        tcfg.get("host").and_then(|v| v.as_str()).unwrap_or(""),
        tcfg.get("port").and_then(|v| v.as_i64()).unwrap_or(22),
    )
}

pub fn get_ssh_password(tcfg: &Value, global_auth: Option<&Value>) -> String {
    if let Some(pw) = tcfg.get("password").and_then(|v| v.as_str()) {
        if !pw.is_empty() {
            return pw.to_string();
        }
    }
    let env_name = tcfg
        .get("password_env")
        .and_then(|v| v.as_str())
        .filter(|s| !s.is_empty())
        .map(|s| s.to_string())
        .or_else(|| {
            global_auth
                .and_then(|a| a.get("password_env"))
                .and_then(|v| v.as_str())
                .filter(|s| !s.is_empty())
                .map(|s| s.to_string())
        })
        .unwrap_or_else(|| "MON_PASSWORD".into());
    if let Ok(pw) = std::env::var(&env_name) {
        if !pw.is_empty() {
            return pw;
        }
    }
    if tcfg.get("host").is_some() {
        let store = read_store();
        if let Some(pw) = store.get(&target_key(tcfg)).and_then(|v| v.as_str()) {
            if !pw.is_empty() {
                return pw.to_string();
            }
        }
    }
    global_auth
        .and_then(|a| a.get("password"))
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .to_string()
}

/// 写入私有目录；失败返回 false，由调用方决定是否落到 config.toml。
pub fn save_ssh_password(tcfg: &Value, password: &str) -> bool {
    let _guard = match LOCK.lock() {
        Ok(g) => g,
        Err(_) => return false,
    };
    let path = store_path();
    let mut store = std::fs::read_to_string(&path)
        .ok()
        .and_then(|s| serde_json::from_str::<Value>(&s).ok())
        .unwrap_or_else(|| json!({}));
    let Some(obj) = store.as_object_mut() else {
        return false;
    };
    obj.insert(target_key(tcfg), Value::String(password.to_string()));
    let Ok(text) = serde_json::to_string_pretty(&store) else {
        return false;
    };
    if let Some(parent) = path.parent() {
        let _ = std::fs::create_dir_all(parent);
    }
    if std::fs::write(&path, text).is_err() {
        return false;
    }
    // Android 是 unix：收紧到仅属主可读写
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o600));
    }
    true
}

pub fn get_web_password(auth_cfg: &Value) -> String {
    if let Ok(pw) = std::env::var("MON_WEB_PASSWORD") {
        if !pw.is_empty() {
            return pw;
        }
    }
    auth_cfg
        .get("password")
        .and_then(|v| v.as_str())
        .filter(|s| !s.is_empty())
        .unwrap_or("admin123")
        .to_string()
}
