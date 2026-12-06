package io.github.nitsuya.aa.display.shizuku

import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.os.Process

/**
 * shell(uid 2000) 进程里给系统服务看的 Context。
 *
 * Shizuku UserService 注入的 Context 仍带模块 App 的包名（io.github...），而进程 uid 是
 * 2000。Android 17 的 DisplayManager / AudioFlinger 都会校验“包名必须属于调用 uid”，
 * 直接用会报 packageName must match the owner uid / invalid AttributionSourceState。
 * 这里按 scrcpy FakeContext 的做法，把包名、op 包名、attribution 全部改成 com.android.shell。
 */
object ShellContexts {
    const val SHELL_PACKAGE = "com.android.shell"

    fun wrap(base: Context): Context {
        val shellBase = runCatching { base.createPackageContext(SHELL_PACKAGE, 0) }
            .getOrElse { base }
        return object : ContextWrapper(shellBase) {
            override fun getPackageName(): String = SHELL_PACKAGE

            override fun getOpPackageName(): String = SHELL_PACKAGE

            override fun getApplicationContext(): Context = this

            override fun getAttributionSource(): AttributionSource =
                AttributionSource.Builder(Process.SHELL_UID)
                    .setPackageName(SHELL_PACKAGE)
                    .build()
        }
    }
}
