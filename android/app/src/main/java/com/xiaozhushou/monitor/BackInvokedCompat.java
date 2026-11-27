package com.xiaozhushou.monitor;

import android.app.Activity;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

/**
 * API 33+ 预测性返回的隔离类（beta2.3 闪退修复附带）。
 *
 * 只为兼容 Android 12/13（API 31/32）而拆出来：如果直接在 MainActivity 里引用
 * OnBackInvokedCallback / OnBackInvokedDispatcher，ART 在验证 MainActivity 时
 * 可能因为找不到这两个 API 33 才有的类而抛 VerifyError / NoClassDefFoundError，
 * 表现就是「一打开就闪退」。独立类只有在 SDK_INT >= 33 时才会被加载。
 * 该类自身不实现接口，只把一个 Runnable 适配成 OnBackInvokedCallback。
 */
final class BackInvokedCompat {

    private BackInvokedCompat() {
    }

    static void register(Activity activity, Runnable onBack) {
        OnBackInvokedCallback callback = onBack::run;
        activity.getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback);
    }
}
