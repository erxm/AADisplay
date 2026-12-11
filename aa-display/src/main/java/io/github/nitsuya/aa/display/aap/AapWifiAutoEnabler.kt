package io.github.nitsuya.aa.display.aap

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.topjohnwu.superuser.Shell
import io.github.nitsuya.aa.display.util.RouteAuditLog
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 首次上车自动打开系统 Wi-Fi（只在 AAP 路线生效）。
 *
 * 规则：
 * - 已知车机的蓝牙事件开始一个“上车会话”；
 * - 会话内第一次需要 Wi-Fi 且当前关闭时，用 root 打开一次；
 * - 会话开始后 Wi-Fi 曾为开、之后被关掉（用户手动或系统策略），
 *   本次会话不再自动打开；
 * - 车机蓝牙断开 60 秒内重连仍算同一会话；超过 60 秒或换车机才重置。
 *
 * 这里不修改系统已保存的 Wi-Fi 网络，只切换 Wi-Fi 无线电开关。
 */
internal object AapWifiAutoEnabler {
    private const val TAG = "AADisplayWifiAuto"
    private const val PREFS = "aap_wifi_session"

    private const val KEY_PHASE = "phase"
    private const val KEY_ADDRESS = "address"
    private const val KEY_STARTED_AT = "started_at"
    private const val KEY_LAST_EVENT_AT = "last_event_at"
    private const val KEY_PENDING_DISCONNECT_AT = "pending_disconnect_at"
    private const val KEY_AUTO_ENABLED = "auto_enabled"
    private const val KEY_WIFI_WAS_ON_AT_START = "wifi_was_on_at_start"
    private const val KEY_USER_DISABLED = "user_disabled"
    private const val KEY_ENABLE_ATTEMPTS = "enable_attempts"

    private const val PHASE_NONE = "none"
    private const val PHASE_ACTIVE = "active"
    private const val PHASE_GRACE = "grace"

    /** 蓝牙抖动容忍：断开后 60 秒内重连仍算同一趟上车。 */
    private const val GRACE_MS = 60_000L
    private const val MAX_ENABLE_ATTEMPTS = 2

    private val lock = Any()
    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "aad-wifi-auto").apply { isDaemon = true }
    }
    private val toggleInFlight = AtomicBoolean(false)

    @Volatile
    private var installed = false

    private var receiver: BroadcastReceiver? = null
    private var graceRunnable: Runnable? = null

    private var phase = PHASE_NONE
    private var sessionAddress = ""
    private var startedAt = 0L
    private var lastEventAt = 0L
    private var pendingDisconnectAt = 0L
    private var autoEnabled = false
    private var wifiWasOnAtStart = false
    private var userDisabled = false
    private var enableAttempts = 0

    /** Application.onCreate 调用；只注册监听并恢复状态，不会主动打开 Wi-Fi。 */
    @Synchronized
    fun install(context: Context) {
        if (installed) return
        val app = context.applicationContext
        synchronized(lock) { loadLocked(app) }
        registerReceiver(app)
        installed = true
        reconcileOnProcessStart(app)
    }

    /**
     * 已知车机蓝牙事件：开始/续期会话。
     *
     * 在 [AapAutoStartReceiver] 确认车机之后、以及 [AapEgressService] 解析出
     * 无线目标之后调用。只更新状态，不执行 root 命令。
     */
    fun onHeadUnitEvent(
        context: Context,
        address: String,
        source: String,
        newAcl: Boolean = false,
    ) {
        val addr = address.trim()
        if (addr.isEmpty()) return
        ensureInstalled(context)
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        var started = false
        var wifiOn = false
        synchronized(lock) {
            val sameAddress = addr.equals(sessionAddress, ignoreCase = true)
            val graceExpired = phase == PHASE_GRACE &&
                pendingDisconnectAt > 0 &&
                now - pendingDisconnectAt > GRACE_MS
            // 进程没看到断开、下一次 ACL 连接在 60 秒后才出现：按新一趟处理。
            val aclNewTrip = newAcl &&
                lastEventAt > 0 &&
                now - lastEventAt > GRACE_MS
            if (phase == PHASE_NONE || !sameAddress || graceExpired || aclNewTrip) {
                phase = PHASE_ACTIVE
                sessionAddress = addr
                startedAt = now
                lastEventAt = now
                pendingDisconnectAt = 0L
                autoEnabled = false
                wifiWasOnAtStart = isWifiEnabled(app)
                userDisabled = false
                enableAttempts = 0
                started = true
                wifiOn = wifiWasOnAtStart
            } else {
                // 同地址、仍在 60 秒 grace 内：保持“用户手动关闭”等状态。
                phase = PHASE_ACTIVE
                lastEventAt = now
                pendingDisconnectAt = 0L
            }
            cancelGraceLocked()
            persistLocked(app)
        }
        if (started) {
            audit("wifi-auto: session start addr=$addr source=$source wifiWasOn=$wifiOn")
        } else {
            audit("wifi-auto: session refresh addr=$addr source=$source")
        }
    }

    /** ACL 断开：进入 60 秒 grace，不立即清除用户关闭状态。 */
    fun onAclDisconnected(context: Context, address: String) {
        val addr = address.trim()
        if (addr.isEmpty()) return
        ensureInstalled(context)
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        val matched = synchronized(lock) {
            if (phase == PHASE_NONE || !addr.equals(sessionAddress, ignoreCase = true)) {
                false
            } else {
                if (pendingDisconnectAt == 0L) pendingDisconnectAt = now
                phase = PHASE_GRACE
                lastEventAt = now
                cancelGraceLocked()
                persistLocked(app)
                true
            }
        }
        if (!matched) return
        scheduleGrace(app)
        audit("wifi-auto: head unit ACL disconnected, grace ${GRACE_MS / 1000}s addr=$addr")
    }

    /**
     * Wi-Fi 状态变化：会话内一旦 Wi-Fi 从“开”变成“关”，就视为用户意图，
     * 本次会话不再自动打开。
     */
    fun onWifiStateChanged(context: Context, state: Int) {
        ensureInstalled(context)
        val app = context.applicationContext
        var changed = false
        var suppressed = false
        synchronized(lock) {
            if (phase == PHASE_NONE) return
            when (state) {
                WifiManager.WIFI_STATE_ENABLED -> {
                    if (!wifiWasOnAtStart) {
                        wifiWasOnAtStart = true
                        changed = true
                    }
                }
                WifiManager.WIFI_STATE_DISABLED -> {
                    if (!userDisabled && (wifiWasOnAtStart || autoEnabled)) {
                        userDisabled = true
                        changed = true
                        suppressed = true
                    }
                }
            }
            if (changed) persistLocked(app)
        }
        if (suppressed) {
            audit("wifi-auto: suppressed by user for this session")
        }
    }

    /**
     * 在无线握手前确保 Wi-Fi 已打开。只允许在后台线程调用。
     *
     * @return true 表示 Wi-Fi 已开；false 表示不需要/不能打开（route、用户关闭、root 失败等）。
     */
    fun ensureEnabledBlocking(context: Context, address: String, timeoutMs: Long): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            audit("wifi-auto: ensure skipped on main thread")
            return false
        }
        val addr = address.trim()
        if (addr.isEmpty()) return false
        ensureInstalled(context)
        val app = context.applicationContext
        if (AapEgressService.route(app) != AapConsts.ROUTE_AAP) return false
        if (!AapEgressService.autoConnectEnabled(app)) return false

        var attempt = 0
        synchronized(lock) {
            if (phase == PHASE_NONE || !addr.equals(sessionAddress, ignoreCase = true)) {
                audit("wifi-auto: ensure skipped: no matching session for $addr")
                return false
            }
            if (userDisabled) {
                audit("wifi-auto: ensure skipped: user disabled Wi-Fi this session")
                return false
            }
            if (isWifiEnabled(app)) {
                if (!wifiWasOnAtStart) {
                    wifiWasOnAtStart = true
                    persistLocked(app)
                }
                return true
            }
            // 会话里 Wi-Fi 曾经是开的（用户开的或模块开的），现在却关着：
            // 视为用户在本会话内关闭。覆盖动态接收器没看到/进程刚重启的情况。
            if (autoEnabled || wifiWasOnAtStart) {
                userDisabled = true
                persistLocked(app)
                audit("wifi-auto: Wi-Fi off after it was on; treat as user-disabled")
                return false
            }
            if (enableAttempts >= MAX_ENABLE_ATTEMPTS) {
                audit("wifi-auto: ensure skipped: attempts=${enableAttempts}/${MAX_ENABLE_ATTEMPTS}")
                return false
            }
            if (!toggleInFlight.compareAndSet(false, true)) {
                audit("wifi-auto: ensure skipped: another toggle in flight")
                return false
            }
            enableAttempts += 1
            attempt = enableAttempts
            persistLocked(app)
        }

        audit("wifi-auto: enable start attempts=$attempt")
        return try {
            val future = executor.submit<Boolean> {
                try {
                    enableWifi(app)
                } finally {
                    toggleInFlight.set(false)
                }
            }
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            audit("wifi-auto: enable timeout after ${timeoutMs}ms; command may still complete")
            false
        } catch (e: Throwable) {
            toggleInFlight.set(false)
            audit("wifi-auto: enable failed", e)
            false
        }
    }

    private fun enableWifi(context: Context): Boolean {
        val blocked = synchronized(lock) { userDisabled }
        if (blocked) {
            audit("wifi-auto: enable skipped: user disabled before command")
            return false
        }
        val wifi = context.getSystemService(WifiManager::class.java) ?: return false
        if (wifi.isWifiEnabled) {
            markEnabled(context)
            return true
        }
        val shell = runCatching { Shell.getShell() }.getOrNull()
        if (shell == null || !shell.isRoot) {
            audit("wifi-auto: root unavailable")
            return false
        }

        val start = SystemClock.elapsedRealtime()
        runCommand(shell, "svc wifi enable")
        if (waitForEnabled(wifi, 2_000L)) {
            markEnabled(context)
            audit("wifi-auto: enable verified after ${SystemClock.elapsedRealtime() - start}ms (svc)")
            return true
        }

        runCommand(shell, "cmd wifi set-wifi-enabled enabled")
        if (waitForEnabled(wifi, 3_000L)) {
            markEnabled(context)
            audit("wifi-auto: enable verified after ${SystemClock.elapsedRealtime() - start}ms (cmd)")
            return true
        }

        audit("wifi-auto: enable failed (wifi still off)")
        return false
    }

    private fun runCommand(shell: Shell, command: String) {
        val result = runCatching { shell.newJob().add(command).exec() }.getOrNull()
        if (result == null) {
            audit("wifi-auto: cmd=\"$command\" exec failed")
            return
        }
        val output = (result.out + result.err)
            .joinToString(" | ")
            .take(200)
        audit(
            "wifi-auto: cmd=\"$command\" ok=${result.isSuccess} " +
                "code=${result.code} out=$output",
        )
    }

    private fun waitForEnabled(wifi: WifiManager, timeoutMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (wifi.isWifiEnabled) return true
            try {
                Thread.sleep(200L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return wifi.isWifiEnabled
            }
        }
        return wifi.isWifiEnabled
    }

    private fun markEnabled(context: Context) {
        synchronized(lock) {
            autoEnabled = true
            wifiWasOnAtStart = true
            persistLocked(context)
        }
    }

    /**
     * 进程重启时：蓝牙仍连接且 Wi-Fi 已被关掉，不能因为服务/进程重启就重新打开。
     * 只恢复/纠正状态，不主动打开 Wi-Fi。
     */
    private fun reconcileOnProcessStart(context: Context) {
        val now = System.currentTimeMillis()
        var scheduleGrace = false
        var logMessage: String? = null
        synchronized(lock) {
            if (phase == PHASE_NONE) return
            if (phase == PHASE_GRACE &&
                pendingDisconnectAt > 0 &&
                now - pendingDisconnectAt > GRACE_MS
            ) {
                clearLocked()
                persistLocked(context)
                logMessage = "wifi-auto: session expired after process restart"
            } else {
                when (isAclConnected(context, sessionAddress)) {
                    false -> {
                        if (phase == PHASE_ACTIVE) {
                            if (lastEventAt > 0 && now - lastEventAt > GRACE_MS) {
                                clearLocked()
                                persistLocked(context)
                                logMessage = "wifi-auto: stale session expired after process restart"
                            } else {
                                phase = PHASE_GRACE
                                pendingDisconnectAt = now
                                lastEventAt = now
                                persistLocked(context)
                                scheduleGrace = true
                                logMessage = "wifi-auto: process restart, head unit ACL not connected; grace"
                            }
                        }
                    }
                    true -> {
                        if (phase == PHASE_GRACE) {
                            phase = PHASE_ACTIVE
                            pendingDisconnectAt = 0L
                            lastEventAt = now
                            persistLocked(context)
                            logMessage = "wifi-auto: process restart, head unit ACL still connected"
                        }
                        if (!isWifiEnabled(context) &&
                            (autoEnabled || wifiWasOnAtStart) &&
                            !userDisabled
                        ) {
                            // 本会话之前已经开过 Wi-Fi，现在却是关闭状态：
                            // 保守地视为用户关闭，避免 keeper 拉起服务后重新打开。
                            userDisabled = true
                            persistLocked(context)
                            logMessage = "wifi-auto: process restart with Wi-Fi off; treat as user-disabled"
                        }
                    }
                    null -> {
                        // 拿不到 ACL 状态时不主动改变会话，避免误判。
                        logMessage = "wifi-auto: process restart, ACL state unknown"
                    }
                }
            }
        }
        if (scheduleGrace) scheduleGrace(context)
        logMessage?.let { audit(it) }
    }

    @SuppressLint("MissingPermission")
    private fun isAclConnected(context: Context, address: String): Boolean? {
        if (address.isBlank()) return null
        val manager = context.getSystemService(BluetoothManager::class.java) ?: return null
        val adapter = runCatching { manager.adapter }.getOrNull() ?: return null
        val device = runCatching { adapter.getRemoteDevice(address) }.getOrNull() ?: return null
        // 与 WirelessConnector 保持一致：隐藏 API 读 ACL 状态；读不到返回 null，调用方保守处理。
        return runCatching {
            BluetoothDevice::class.java.getMethod("isConnected").invoke(device) as? Boolean
        }.getOrNull()
    }

    private fun registerReceiver(context: Context) {
        if (receiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context?, intent: Intent?) {
                when (intent?.action) {
                    WifiManager.WIFI_STATE_CHANGED_ACTION -> {
                        val state = intent.getIntExtra(
                            WifiManager.EXTRA_WIFI_STATE,
                            WifiManager.WIFI_STATE_UNKNOWN,
                        )
                        onWifiStateChanged(context, state)
                    }
                    BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                        val device = IntentCompat.getParcelableExtra(
                            intent,
                            BluetoothDevice.EXTRA_DEVICE,
                            BluetoothDevice::class.java,
                        )
                        if (device != null) onAclDisconnected(context, device.address)
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        }
        runCatching {
            ContextCompat.registerReceiver(
                context,
                r,
                filter,
                ContextCompat.RECEIVER_EXPORTED,
            )
            receiver = r
        }.onFailure {
            Log.w(TAG, "register receiver failed", it)
            audit("wifi-auto: receiver register failed", it)
        }
    }

    private fun scheduleGrace(context: Context) {
        val runnable = Runnable {
            handleGraceExpiry(context)
        }
        synchronized(lock) {
            cancelGraceLocked()
            graceRunnable = runnable
        }
        handler.postDelayed(runnable, GRACE_MS + 500L)
    }

    private fun handleGraceExpiry(context: Context) {
        val now = System.currentTimeMillis()
        val cleared = synchronized(lock) {
            graceRunnable = null
            if (phase == PHASE_GRACE &&
                pendingDisconnectAt > 0 &&
                now - pendingDisconnectAt >= GRACE_MS
            ) {
                clearLocked()
                persistLocked(context)
                true
            } else {
                false
            }
        }
        if (cleared) audit("wifi-auto: session ended after grace")
    }

    private fun cancelGraceLocked() {
        graceRunnable?.let { handler.removeCallbacks(it) }
        graceRunnable = null
    }

    private fun clearLocked() {
        phase = PHASE_NONE
        sessionAddress = ""
        startedAt = 0L
        lastEventAt = 0L
        pendingDisconnectAt = 0L
        autoEnabled = false
        wifiWasOnAtStart = false
        userDisabled = false
        enableAttempts = 0
        cancelGraceLocked()
    }

    private fun ensureInstalled(context: Context) {
        if (!installed) install(context)
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun loadLocked(context: Context) {
        val p = prefs(context)
        phase = p.getString(KEY_PHASE, PHASE_NONE) ?: PHASE_NONE
        sessionAddress = p.getString(KEY_ADDRESS, "") ?: ""
        startedAt = p.getLong(KEY_STARTED_AT, 0L)
        lastEventAt = p.getLong(KEY_LAST_EVENT_AT, 0L)
        pendingDisconnectAt = p.getLong(KEY_PENDING_DISCONNECT_AT, 0L)
        autoEnabled = p.getBoolean(KEY_AUTO_ENABLED, false)
        wifiWasOnAtStart = p.getBoolean(KEY_WIFI_WAS_ON_AT_START, false)
        userDisabled = p.getBoolean(KEY_USER_DISABLED, false)
        enableAttempts = p.getInt(KEY_ENABLE_ATTEMPTS, 0)
    }

    private fun persistLocked(context: Context) {
        prefs(context).edit()
            .putString(KEY_PHASE, phase)
            .putString(KEY_ADDRESS, sessionAddress)
            .putLong(KEY_STARTED_AT, startedAt)
            .putLong(KEY_LAST_EVENT_AT, lastEventAt)
            .putLong(KEY_PENDING_DISCONNECT_AT, pendingDisconnectAt)
            .putBoolean(KEY_AUTO_ENABLED, autoEnabled)
            .putBoolean(KEY_WIFI_WAS_ON_AT_START, wifiWasOnAtStart)
            .putBoolean(KEY_USER_DISABLED, userDisabled)
            .putInt(KEY_ENABLE_ATTEMPTS, enableAttempts)
            .commit()
    }

    private fun isWifiEnabled(context: Context): Boolean =
        context.getSystemService(WifiManager::class.java)?.isWifiEnabled == true

    private fun audit(message: String) {
        Log.i(TAG, message)
        runCatching { RouteAuditLog.log(message) }
    }

    private fun audit(message: String, throwable: Throwable) {
        Log.w(TAG, message, throwable)
        runCatching { RouteAuditLog.log(message, throwable) }
    }
}
