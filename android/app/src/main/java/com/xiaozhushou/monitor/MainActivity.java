package com.xiaozhushou.monitor;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.UUID;

/**
 * 安卓壳（beta2.4 / Rust 版）：JNI 加载 libxmm_android.so + 全屏 WebView。
 *
 * 与旧 Chaquopy 壳的契约完全一致，只把「启动 Python 后端」换成「启动 Rust 后端」：
 *   1. startBackend(filesDir, token) 在 App 进程内起 tokio + axum，监听 127.0.0.1:8787；
 *   2. 轮询 /api/ping 就绪后 WebView 加载本地服务；
 *   3. 后端在 index.html 里注入 __XMM_BOOTSTRAP__ 一次性令牌，免登录进主界面；
 *   4. 返回键 = 退到后台（监控继续跑），XmmBridge.quit() = 真正退出。
 *
 * Android 13 (API 33) ~ Android 17 (API 37) 适配要点：
 *   - API 33+ 预测性返回：OnBackInvokedCallback 隔离在 BackInvokedCompat，
 *     MainActivity 本体不引用 API 33 类型，避免老系统类验证期 VerifyError；
 *   - API 35+ 强制 edge-to-edge：setContentView 之后才碰 Window/Insets，
 *     用 WindowInsets.Type 给根容器加状态栏/刘海/手势条/输入法内边距；
 *   - Android 17 / HyperOS 真机 NPE：绝不用 PhoneWindow.getInsetsController()，
 *     改走 getDecorView().getWindowInsetsController()，并整体 try-catch 降级；
 *   - 页面明文 HTTP 只指向 127.0.0.1，Manifest 开 usesCleartextTraffic；
 *     WebViewClient 拦截外跳，避免 addJavascriptInterface 暴露给不可信页面；
 *   - .so 按 16KB 页对齐（见 rust/.cargo/config.toml），满足 Android 15+ 设备要求。
 */
public class MainActivity extends Activity {

    private static final String TAG = "XMM";
    private static final String BASE_URL = "http://127.0.0.1:8787";
    private static final int BACKEND_PORT = 8787;

    static {
        System.loadLibrary("xmm_android");
    }

    /** 返回后端端口；重复调用（Activity 重建）只会启动一次。 */
    private native int startBackend(String dataDir, String token);

    /** 网络切换/恢复：通知 Rust 侧立即结束退避重连（Wi-Fi↔流量切换秒级恢复）。 */
    private native void netChanged();

    private WebView web;
    /** 预测性返回回调是否注册成功；onCreate 失败时 onResume 会再试一次。 */
    private boolean backCallbackRegistered = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);

        web = new WebView(this);
        web.setBackgroundColor(0xFF0D1117);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(false);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);

        // 只放行本机后端地址，其它链接丢给系统浏览器，绝不在这个 WebView 里加载。
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return !isLocal(request.getUrl());
            }
        });
        web.addJavascriptInterface(new XmmBridge(), "XmmBridge");

        // 必须先 setContentView 建好 DecorView，之后所有 Window / WindowInsets 操作才安全。
        setContentView(web);

        // 全面屏适配属于「锦上添花」：失败只降级成系统默认窗口，不能让 App 起不来。
        try {
            applyEdgeToEdge();
            applySystemBarInsets();
        } catch (Throwable t) {
            Log.e(TAG, "系统栏适配失败，降级为默认窗口", t);
        }
        registerBackCallback();

        try {
            String token = UUID.randomUUID().toString();
            int port = startBackend(getFilesDir().getAbsolutePath(), token);
            if (port > 0 && port != BACKEND_PORT) {
                Log.w(TAG, "后端返回的端口与预期不同: " + port);
            }
            // 保活核心：前台服务 + WakeLock/WifiLock，切走/灭屏后采集不被冻结
            MonitorService.start(this);
        } catch (Throwable t) {
            Log.e(TAG, "Rust 后端启动失败（libxmm_android.so 缺失或 ABI 不匹配）", t);
        }

        requestNotificationPermission();
        registerNetworkCallback();
        maybeShowKeepAliveGuide();

        waitBackendThenLoad();
    }

    /** Android 13+ 通知权限：拒绝则前台服务通知不可见（服务仍在，但建议允许）。 */
    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) return;
        if (checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 100);
        }
    }

    /** 网络切换/恢复回调 → Rust 立即重连；只在已验证网络上触发，避免风暴。 */
    private void registerNetworkCallback() {
        try {
            ConnectivityManager cm = getSystemService(ConnectivityManager.class);
            cm.registerDefaultNetworkCallback(new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    try { netChanged(); } catch (Throwable ignored) {}
                }

                @Override
                public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                    if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                        try { netChanged(); } catch (Throwable ignored) {}
                    }
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "网络回调注册失败（不影响采集，仅影响切换后的恢复速度）", t);
        }
    }

    /**
     * 首次启动引导：把电池策略设为"无限制"。
     * 澎湃OS/MIUI 对后台应用有自家省电管控，标准前台服务也可能被掉；
     * 系统电池优化白名单 + 厂商自启动是双保险。只弹一次，不骚扰。
     */
    private void maybeShowKeepAliveGuide() {
        SharedPreferences sp = getSharedPreferences("xmm", MODE_PRIVATE);
        if (sp.getBoolean("keepalive_guided", false)) return;
        PowerManager pm = getSystemService(PowerManager.class);
        if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) {
            sp.edit().putBoolean("keepalive_guided", true).apply();
            return;
        }
        sp.edit().putBoolean("keepalive_guided", true).apply();
        new AlertDialog.Builder(this)
                .setTitle("让监控切走不断线")
                .setMessage("已开启常驻通知保持采集。为避免澎湃OS/系统省电杀掉后台，建议再把本应用的电池策略设为“无限制”，并允许自启动。")
                .setPositiveButton("去设置", (d, w) -> openBatterySettings())
                .setNegativeButton("稍后", null)
                .show();
    }

    /** 优先跳厂商电池页（小米/澎湃），失败逐级回退到系统通用页。 */
    private void openBatterySettings() {
        Intent[] candidates = new Intent[]{
                new Intent().setComponent(new ComponentName("com.miui.powerkeeper",
                        "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"))
                        .putExtra("package_name", getPackageName())
                        .putExtra("package_label", "主机监控小助手"),
                new Intent("miui.intent.action.POWER_HIDE_MODE_APP_LIST"),
                new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName())),
        };
        for (Intent i : candidates) {
            try {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                return;
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean isLocal(Uri uri) {
        return uri != null
                && "127.0.0.1".equals(uri.getHost())
                && uri.getPort() == BACKEND_PORT;
    }

    /** 给前端的极窄 JS 桥：只暴露退出，避免 Rust 侧 exit() 导致任务被系统恢复。 */
    private final class XmmBridge {
        @JavascriptInterface
        public void quit() {
            runOnUiThread(() -> {
                // 真退出：先停前台服务（释放 WakeLock/WifiLock、撤通知），再摘任务杀进程
                try {
                    stopService(new Intent(MainActivity.this, MonitorService.class));
                } catch (Throwable ignored) {
                }
                // finishAndRemoveTask 把任务从最近任务里摘掉，防止进程被杀后系统又恢复 Activity
                try {
                    finishAndRemoveTask();
                } catch (Throwable t) {
                    finish();
                }
                new Handler(Looper.getMainLooper()).postDelayed(() -> {
                    android.os.Process.killProcess(android.os.Process.myPid());
                    System.exit(0);
                }, 200);
            });
        }
    }

    /** 显式开启 edge-to-edge，并让状态栏/手势条图标适配深色界面。 */
    private void applyEdgeToEdge() {
        Window w = getWindow();
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= 29) {
            w.setStatusBarContrastEnforced(false);
            w.setNavigationBarContrastEnforced(false);
        }
        if (Build.VERSION.SDK_INT >= 30) {
            // Android 15+ 已忽略该调用（强制 edge-to-edge），保留只为兼容 30~34。
            w.setDecorFitsSystemWindows(false);
            // 不要用 w.getInsetsController()：Android 17 的 PhoneWindow 在 Decor 未安装时
            // 会在方法内部直接 NPE。getDecorView() 会确保 Decor 已创建（API 30+）。
            View decor = w.getDecorView();
            WindowInsetsController c = decor != null ? decor.getWindowInsetsController() : null;
            if (c != null) {
                // 深色背景 → 用浅色图标（清除 LIGHT_* 标记）
                c.setSystemBarsAppearance(0,
                        WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
            }
        } else {
            w.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
    }

    /**
     * 给根容器加上状态栏/刘海/手势条/输入法高度的内边距。
     * API 30+ 用 WindowInsets.Type；老系统用 systemWindowInset。inset 为 0 时等于没改。
     */
    private void applySystemBarInsets() {
        final View root = findViewById(android.R.id.content);
        root.setBackgroundColor(0xFF0D1117);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int left = 0, top = 0, right = 0, bottom = 0;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                android.graphics.Insets ime = insets.getInsets(WindowInsets.Type.ime());
                left = bars.left;
                top = bars.top;
                right = bars.right;
                bottom = Math.max(bars.bottom, ime.bottom);
            } else {
                left = insets.getSystemWindowInsetLeft();
                top = insets.getSystemWindowInsetTop();
                right = insets.getSystemWindowInsetRight();
                bottom = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(Math.max(0, left), Math.max(0, top),
                    Math.max(0, right), Math.max(0, bottom));
            if (Build.VERSION.SDK_INT >= 30) return WindowInsets.CONSUMED;
            return insets;
        });
        root.requestApplyInsets();
    }

    private void waitBackendThenLoad() {
        final Thread t = new Thread(() -> {
            boolean ok = false;
            for (int i = 0; i < 120; i++) {          // 最多等 60 秒
                if (pingOk()) { ok = true; break; }
                try { Thread.sleep(500); } catch (InterruptedException ignored) { return; }
            }
            if (!ok) Log.e(TAG, "后端 60 秒内未就绪，仍尝试加载页面");
            runOnUiThread(() -> web.loadUrl(BASE_URL + "/"));
        });
        t.setDaemon(true);
        t.start();
    }

    private static boolean pingOk() {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(BASE_URL + "/api/ping")
                    .openConnection();
            c.setConnectTimeout(1500);
            c.setReadTimeout(1500);
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[256];
                int n = in.read(buf);
                return n > 0 && new String(buf, 0, n, "UTF-8").contains("\"ok\":true");
            } finally {
                c.disconnect();
            }
        } catch (Exception e) {
            return false;
        }
    }

    /** API 33+ 走系统预测性返回；低版本由 onBackPressed 兜底。 */
    private void registerBackCallback() {
        if (backCallbackRegistered || Build.VERSION.SDK_INT < 33) return;
        try {
            BackInvokedCompat.register(this, this::handleBack);
            backCallbackRegistered = true;
        } catch (Throwable t) {
            // 启用预测性返回后系统不会再调 onBackPressed，注册失败就等于侧滑返回失效，
            // 因此 onResume 会重试，而不是静默降级。
            Log.e(TAG, "预测性返回注册失败，onResume 将重试", t);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        registerBackCallback();
    }

    /** 先让页面关掉面板/表单，关无可关才把 App 收到后台。 */
    private void handleBack() {
        if (web == null) {
            moveTaskToBack(true);
            return;
        }
        web.evaluateJavascript(
                "(window.__xmmHandleBack && window.__xmmHandleBack()) || 'default'",
                result -> {
                    if (result == null || !result.contains("closed")) {
                        moveTaskToBack(true);
                    }
                });
    }

    @Override
    public void onBackPressed() {
        handleBack();
    }

    @Override
    protected void onDestroy() {
        if (web != null) web.destroy();
        super.onDestroy();
    }
}
