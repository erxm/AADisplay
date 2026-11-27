package io.github.nitsuya.aa.display.ui.setting

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.View
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.duzhaokun123.template.bases.BaseActivity
import io.github.nitsuya.aa.display.R
import io.github.nitsuya.aa.display.databinding.ActivityRouteAuditBinding
import io.github.nitsuya.aa.display.util.RouteAuditLog

/**
 * App 内查看设备内路线审计日志（App 事件 + gearhead 钩子广播过来的事件）。
 * 原始 gearhead 文件路径在页面顶部提示，远程 adb 掉线时可下车后 pull。
 */
class RouteAuditActivity :
    BaseActivity<ActivityRouteAuditBinding>(ActivityRouteAuditBinding::class.java) {

    override fun initViews() {
        setTitle(R.string.route_audit_title)
        baseBinding.btnRefresh.setOnClickListener { refresh() }
        baseBinding.btnCopy.setOnClickListener { copyLog() }
        baseBinding.btnClear.setOnClickListener { confirmClear() }
        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        RouteAuditLog.install(this)
        val path = RouteAuditLog.filePath()
        val pathText = if (path.isNullOrBlank()) {
            getString(R.string.route_audit_path_unavailable)
        } else {
            getString(R.string.route_audit_path_fmt, path)
        }
        baseBinding.tvPath.text = if (RouteAuditLog.isEnabled()) {
            pathText
        } else {
            getString(R.string.route_audit_disabled_hint) + "\n" + pathText
        }
        Thread({
            val text = RouteAuditLog.readLog()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                baseBinding.tvLog.text = text.ifBlank { getString(R.string.route_audit_empty) }
                baseBinding.tvLog.post {
                    baseBinding.svLog.fullScroll(View.FOCUS_DOWN)
                }
            }
        }, "aad-route-audit-read").start()
    }

    private fun copyLog() {
        val text = baseBinding.tvLog.text?.toString().orEmpty()
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("AADisplay route audit", text))
        Toast.makeText(this, R.string.route_audit_copied, Toast.LENGTH_SHORT).show()
    }

    private fun confirmClear() {
        MaterialAlertDialogBuilder(this)
            .setMessage(R.string.route_audit_clear_confirm)
            .setPositiveButton(R.string.route_audit_clear) { _, _ ->
                RouteAuditLog.clear()
                refresh()
            }
            .setNegativeButton(R.string.aap_cancel, null)
            .show()
    }
}
