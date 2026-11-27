package io.github.nitsuya.aa.display.aap

import android.content.Context

/**
 * 部分 ROM（本机 HyperOS 16）不定义 `ACCESS_LOCAL_NETWORK` 这类新权限：
 * `checkSelfPermission` 恒为 DENIED，`requestPermissions` 会拉起一个无法授予的
 * 空权限页。只把系统实际定义了的权限纳入「必须授予」的判断，避免误弹框、误拦截 AAP。
 */
internal object PermissionSupport {
    fun isDefined(context: Context, permission: String): Boolean =
        runCatching { context.packageManager.getPermissionInfo(permission, 0) }.isSuccess
}
