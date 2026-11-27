//! 安卓端 JNI 入口与内嵌静态资源。
//!
//! 调用链（与旧 Chaquopy 壳保持同一契约，Java 侧只需换掉启动那两行）：
//!   MainActivity.startBackend(filesDir, token)
//!     → 设置 XMM_DESKTOP_TOKEN / XMM_ANDROID_DATA_DIR
//!     → 专用线程起 tokio + axum，只监听 127.0.0.1:8787
//!   WebView loadUrl("http://127.0.0.1:8787/")
//!     → / 返回注入了 __XMM_BOOTSTRAP__ 的 index.html（免登录）
//!     → /api、/ws、其余静态资源全部由本 .so 提供
//!
//! 不启动任何子进程：Android 10+ 禁止执行 app 私有目录里的 ELF 可执行文件，
//! 且 WebView 与后端同进程才能让 127.0.0.1 的明文 HTTP 不暴露给局域网。

use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, OnceLock};

use axum::body::Body;
use axum::http::{header, StatusCode, Uri};
use axum::response::{IntoResponse, Response};
use jni::objects::{JClass, JString};
use jni::sys::jint;
use jni::JNIEnv;
use rust_embed::RustEmbed;

use crate::config;
use crate::state::State;

/// 固定端口：Java 侧 BASE_URL 与之一致，避免每次启动重新协商
pub const PORT: u16 = 8787;

/// Java 前台服务把"N 台在线 / M 台主机"写进共享内存，Rust 广播 status 时读它更新通知。
/// 用文件而不是 JNI 回调：不持有 JavaVM，不跨线程 attach，零崩溃面。
fn stats_path() -> Option<PathBuf> {
    let dir = std::env::var("XMM_ANDROID_DATA_DIR").ok()?;
    if dir.is_empty() {
        return None;
    }
    Some(PathBuf::from(dir).join("monitor_stats.txt"))
}

fn write_stats(st: &State) {
    let Some(path) = stats_path() else { return };
    let names = st.target_names();
    let online = names
        .iter()
        .filter(|n| st.meta(n).get("status").and_then(|v| v.as_str()) == Some("online"))
        .count();
    let _ = std::fs::write(path, format!("{} {}", online, names.len()));
}

/// web/ 编译期内嵌进 .so；debug-embed 特性保证 debug 包也不读磁盘
#[derive(RustEmbed)]
#[folder = "../web/"]
struct WebAssets;

static STARTED: OnceLock<()> = OnceLock::new();

// ---------------------------------------------------------------- 日志

#[derive(Clone)]
struct FileWriter(Arc<Mutex<std::fs::File>>);

impl Write for FileWriter {
    fn write(&mut self, buf: &[u8]) -> std::io::Result<usize> {
        match self.0.lock() {
            Ok(mut f) => f.write(buf),
            Err(_) => Ok(buf.len()),
        }
    }
    fn flush(&mut self) -> std::io::Result<()> {
        match self.0.lock() {
            Ok(mut f) => f.flush(),
            Err(_) => Ok(()),
        }
    }
}

/// 日志写 App 私有目录的 server.log，1MB 轮转（与桌面版口径一致）。
fn setup_logging(data_dir: &Path) {
    let _ = std::fs::create_dir_all(data_dir);
    let path = data_dir.join("server.log");
    if let Ok(m) = std::fs::metadata(&path) {
        if m.len() > 1_000_000 {
            let _ = std::fs::rename(&path, data_dir.join("server.log.1"));
        }
    }
    let Ok(f) = std::fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(&path)
    else {
        return;
    };
    let writer = FileWriter(Arc::new(Mutex::new(f)));
    let _ = tracing_subscriber::fmt()
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| tracing_subscriber::EnvFilter::new("info")),
        )
        .with_writer(move || writer.clone())
        .with_ansi(false)
        .try_init();
}

// ---------------------------------------------------------------- 静态资源

/// index.html 注入一次性令牌，并覆写 window.close 走 Java 的 XmmBridge.quit()。
/// 这样不依赖 WebView 的 initialization_script，桌面/安卓共用同一套前端代码。
fn injected_index(original: &[u8]) -> Vec<u8> {
    let token = std::env::var("XMM_DESKTOP_TOKEN").unwrap_or_default();
    injected_index_with(original, &token)
}

fn injected_index_with(original: &[u8], token: &str) -> Vec<u8> {
    if token.is_empty() {
        return original.to_vec();
    }
    let script = format!(
        "<script>window.__XMM_BOOTSTRAP__={{token:'{}',port:{},desktop:true,close:true}};\
window.close=function(){{if(window.XmmBridge&&window.XmmBridge.quit)window.XmmBridge.quit();}};</script>",
        token, PORT
    );
    let mut html = String::from_utf8_lossy(original).into_owned();
    if let Some(pos) = html.find("<head>") {
        html.insert_str(pos + 6, &script);
    } else {
        html.insert_str(0, &script);
    }
    html.into_bytes()
}

/// 所有静态资源都从 .so 内存里返回；未知路径 404。
pub async fn assets_handler(uri: Uri) -> Response {
    let mut path = uri.path().trim_start_matches('/').to_string();
    if path.is_empty() || path.ends_with('/') {
        path.push_str("index.html");
    }
    if path.contains("..") {
        return (StatusCode::NOT_FOUND, "not found").into_response();
    }
    match WebAssets::get(&path) {
        Some(file) => {
            let mime = mime_guess::from_path(&path).first_or_octet_stream();
            let bytes = if path == "index.html" {
                injected_index(&file.data)
            } else {
                file.data.to_vec()
            };
            Response::builder()
                .status(StatusCode::OK)
                .header(header::CONTENT_TYPE, mime.as_ref())
                .header(header::CACHE_CONTROL, "no-cache")
                .body(Body::from(bytes))
                .unwrap_or_else(|_| (StatusCode::INTERNAL_SERVER_ERROR, "error").into_response())
        }
        None => (StatusCode::NOT_FOUND, "not found").into_response(),
    }
}

// ---------------------------------------------------------------- 后端线程

fn start_internal(data_dir: String, token: String) {
    // State::new 会读取 XMM_DESKTOP_TOKEN，必须在创建 State 之前设置
    std::env::set_var("XMM_DESKTOP_TOKEN", &token);
    std::env::set_var("XMM_ANDROID_DATA_DIR", &data_dir);
    let dir = PathBuf::from(&data_dir);
    setup_logging(&dir);
    tracing::info!(
        "安卓后端启动：{} v{}（Android 13~17），数据目录 {}",
        crate::VERSION,
        env!("CARGO_PKG_VERSION"),
        dir.display()
    );

    let _ = std::thread::Builder::new()
        .name("xmm-android-backend".into())
        .stack_size(2 * 1024 * 1024)
        .spawn(move || {
            let rt = match tokio::runtime::Builder::new_multi_thread()
                .worker_threads(2)
                .enable_all()
                .build()
            {
                Ok(rt) => rt,
                Err(e) => {
                    tracing::error!("tokio runtime 启动失败：{}", e);
                    return;
                }
            };
            rt.block_on(async move {
                let cfg_path = dir.join("config.toml");
                let cfg = config::load_or_create(&cfg_path);
                // 采集器在 State::new 里 spawn，必须位于 tokio runtime 内
                let (st, rx) = State::new(cfg, &cfg_path, Some(&dir));
                st.spawn_dispatcher(rx);
                st.start_background();
                write_stats(&st);
                // 状态广播后同步刷新通知栏统计（前台服务每 5s 读一次文件）
                {
                    let st = st.clone();
                    let mut sub = st.hub.subscribe();
                    tokio::spawn(async move {
                        while let Ok(msg) = sub.recv().await {
                            if msg.contains("\"type\":\"status\"") || msg.contains("\"type\":\"targets\"") {
                                write_stats(&st);
                            }
                        }
                    });
                }
                let app = crate::api::router(st);
                let listener = match tokio::net::TcpListener::bind(("127.0.0.1", PORT)).await {
                    Ok(l) => l,
                    Err(e) => {
                        tracing::error!("监听 127.0.0.1:{} 失败：{}", PORT, e);
                        return;
                    }
                };
                tracing::info!("Rust 后端已就绪：127.0.0.1:{}", PORT);
                if let Err(e) = axum::serve(listener, app).await {
                    tracing::error!("后端异常退出：{}", e);
                }
            });
        });
}

/// JNI：由 MainActivity.onCreate 调用，返回后端端口。重复调用（Activity 重建）只会启动一次。
#[no_mangle]
pub extern "system" fn Java_com_xiaozhushou_monitor_MainActivity_startBackend<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    data_dir: JString<'local>,
    token: JString<'local>,
) -> jint {
    let dir: String = env.get_string(&data_dir).map(|s| s.into()).unwrap_or_default();
    let tok: String = env.get_string(&token).map(|s| s.into()).unwrap_or_default();
    if dir.is_empty() {
        tracing::error!("startBackend 收到空的 dataDir");
        return -1;
    }
    STARTED.get_or_init(|| start_internal(dir, tok));
    PORT as jint
}

/// JNI：网络切换/恢复（ConnectivityManager 回调）时由 Java 调用，
/// 所有采集器立即结束退避重连，Wi-Fi↔流量切换后秒级恢复。
#[no_mangle]
pub extern "system" fn Java_com_xiaozhushou_monitor_MainActivity_netChanged<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) {
    crate::ssh::kick_reconnect();
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn web_assets_are_embedded() {
        assert!(WebAssets::get("index.html").is_some(), "index.html 必须内嵌");
        assert!(WebAssets::get("js/app.js").is_some(), "js/app.js 必须内嵌");
        assert!(WebAssets::get("css/main.css").is_some(), "css/main.css 必须内嵌");
    }

    #[test]
    fn bootstrap_is_injected_into_head() {
        let html = b"<html><head><title>x</title></head><body></body></html>";
        let out = String::from_utf8(injected_index_with(html, "tok-123")).unwrap();
        assert!(out.contains("window.__XMM_BOOTSTRAP__"));
        assert!(out.contains("token:'tok-123'"));
        assert!(out.contains(&format!("port:{}", PORT)));
        assert!(out.contains("XmmBridge.quit()"));
        assert!(out.find("__XMM_BOOTSTRAP__").unwrap() < out.find("<title>").unwrap());
    }

    #[test]
    fn no_bootstrap_without_token() {
        let html = b"<html><head></head></html>";
        assert_eq!(injected_index_with(html, ""), html.to_vec());
    }
}
