package io.github.nitsuya.aa.display.xposed

import android.util.Log

/**
 * 模块日志。
 *
 * 这些工具同时会被 App 进程（Shizuku 后端）使用；App 进程没有加载 Xposed API，
 * 直接引用 XposedBridge 会 ClassNotFoundException。这里用反射探测：hook 进程里
 * 照常写 LSPosed 日志，App 进程里只用 logcat。
 */
private val xposedLogString: ((String) -> Unit)? by lazy {
    runCatching {
        val cls = Class.forName("de.robv.android.xposed.XposedBridge")
        val method = cls.getMethod("log", String::class.java)
        val fn: (String) -> Unit = { message: String -> method.invoke(null, message) }
        fn
    }.getOrNull()
}

private val xposedLogThrowable: ((Throwable) -> Unit)? by lazy {
    runCatching {
        val cls = Class.forName("de.robv.android.xposed.XposedBridge")
        val method = cls.getMethod("log", Throwable::class.java)
        val fn: (Throwable) -> Unit = { t: Throwable -> method.invoke(null, t) }
        fn
    }.getOrNull()
}

fun log(tag: String, message: String) {
    Log.i(tag, message)
    xposedLogString?.invoke("[$tag] $message")
}

fun log(tag: String, message: String, t: Throwable?) {
    Log.e(tag, message, t)
    xposedLogString?.invoke("[$tag] $message")
    if (t != null) {
        xposedLogThrowable?.invoke(t)
    }
}

/**
 * Hot-path / no-op diagnostics. Logcat only — never [XposedBridge.log]
 * (LSPosed module log IO was hitching system_server during connect/stack storms).
 */
fun logDebug(tag: String, message: String) {
    Log.d(tag, message)
}
