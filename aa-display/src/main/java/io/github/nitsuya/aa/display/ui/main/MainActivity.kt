package io.github.nitsuya.aa.display.ui.main

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.topjohnwu.superuser.Shell
import io.github.duzhaokun123.template.bases.BaseActivity
import io.github.nitsuya.aa.display.BuildConfig
import io.github.nitsuya.aa.display.CoreApi
import io.github.nitsuya.aa.display.PrivilegeBackend
import io.github.nitsuya.aa.display.PrivilegeState
import io.github.nitsuya.aa.display.R
import io.github.nitsuya.aa.display.aap.AapConsts
import io.github.nitsuya.aa.display.aap.AapEgress
import io.github.nitsuya.aa.display.aap.AapEgressService
import io.github.nitsuya.aa.display.databinding.ActivityMainBinding
import io.github.nitsuya.aa.display.shizuku.ShizukuAaDisabler
import io.github.nitsuya.aa.display.shizuku.ShizukuConfigSnapshot
import io.github.nitsuya.aa.display.ui.setting.SettingsActivity
import io.github.nitsuya.aa.display.util.AABroadcastConst
import io.github.nitsuya.aa.display.util.AADisplayConfig
import io.github.nitsuya.aa.display.util.ProjectionState
import io.github.nitsuya.aa.display.util.RemoteConfigMirror
import io.github.nitsuya.aa.display.util.RouteAuditLog
import io.github.nitsuya.aa.display.util.SharedPreferencesAccess
import io.github.nitsuya.aa.display.xposed.CoreManager
import io.github.nitsuya.template.bases.getAttr
import io.github.nitsuya.template.bases.runIO
import io.github.nitsuya.template.bases.runMain

class MainActivity :
    BaseActivity<ActivityMainBinding>(
        ActivityMainBinding::class.java,
        Config.NO_BACK,
        Config.LAYOUT_MATCH_HORI
    ) {
    companion object {
        const val TAG = "AADisplay_MainActivity"
        private const val AA_PACKAGE = "com.google.android.projection.gearhead"
        private const val REQ_WIRELESS = 42
    }

    private data class LauncherOption(
        val packageName: String,
        val label: String
    ) {
        val displayName: String
            get() = if (label.equals(packageName, ignoreCase = true)) {
                packageName
            } else {
                "$label ($packageName)"
            }
    }

    private data class DelayOption(
        val seconds: Int,
        val label: String
    )

    private val appConfig by lazy {
        SharedPreferencesAccess.openForHooks(this, AADisplayConfig.ConfigName)
    }

    private var launcherOptions: List<LauncherOption> = emptyList()
    private var launcherDisplayToPackage: Map<String, String> = emptyMap()
    private var displayAppOptions: List<LauncherOption> = emptyList()
    private var displayAppDisplayToPackage: Map<String, String> = emptyMap()
    private var displayAppPackageToDisplay: Map<String, String> = emptyMap()
    private var delayOptions: List<DelayOption> = emptyList()
    private var delayDisplayToSeconds: Map<String, Int> = emptyMap()
    private var defaultHomePackage: String? = null
    private var savedLauncherPackage: String? = null
    private var savedCarDisplayAppPackage: String = ""
    private var savedDelayDestroyTime: Int = 180
    private var savedAutoOpen: Boolean = false

    /** 程序化设置单选/开关时不要回写配置或触发连接。 */
    private var suppressRouteCallbacks = false

    /** AAP 连接状态每秒刷新一次（服务在同进程，可直接读 AapEgress）。 */
    private val routeHandler = Handler(Looper.getMainLooper())
    private val routeStatusTick = object : Runnable {
        override fun run() {
            refreshAapStatus()
            routeHandler.postDelayed(this, 1_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        ActivityMainBinding.inflate(LayoutInflater.from(this))
        super.onCreate(savedInstanceState)
        SharedPreferencesAccess.makeReadableForHooks(this, AADisplayConfig.ConfigName)
    }

    override fun initViews() {
        super.initViews()
        setupBottomNav()
        setupSettingControls()
        setupRouteControls()
        baseBinding.tvAboutVersion.text =
            getString(R.string.about_version_fmt, BuildConfig.VERSION_NAME)
    }

    override fun initData() {
        refreshBackendStatus()

        if (Build.VERSION.PREVIEW_SDK_INT != 0) {
            baseBinding.systemVersion.text =
                "${Build.VERSION.CODENAME} Preview (API ${Build.VERSION.SDK_INT})"
        } else {
            baseBinding.systemVersion.text = "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
        }
        // Shell.getShell() 会阻塞到 su 授权完成，放到 IO 线程，避免启动/返回时卡主线程。
        baseBinding.rootPrivilege.setText(R.string.info_no)
        runIO {
            val isRoot = runCatching { Shell.getShell().isRoot }.getOrDefault(false)
            runMain {
                if (!isFinishing && !isDestroyed) {
                    baseBinding.rootPrivilege.setText(
                        if (isRoot) R.string.info_yes else R.string.info_no
                    )
                }
            }
        }
        warmShellLaunchers()
        refreshSettingControls()
        refreshRouteCard()
    }

    /**
     * 主页状态卡：按实际可用的后端显示。
     *
     * - 模块/system_server 可用 → 模块已激活
     * - 仅 Shizuku 可用 → Shizuku 已激活
     * - 都不可用 → 未激活
     *
     * 每次都重新探测：用户可能在设置页刚授权 Shizuku，返回时状态需要立即变化。
     */
    private fun refreshBackendStatus() {
        PrivilegeState.invalidate()
        val snapshot = PrivilegeState.snapshot()
        val backend = snapshot.backend
        val buildTime = snapshot.moduleBuildTime
        Log.d(TAG, "buildtime: $buildTime ${BuildConfig.BUILD_TIME} privilege=$backend")
        baseBinding.tvPrivilege.text = when (backend) {
            PrivilegeBackend.ROOT, PrivilegeBackend.SYSTEM -> getString(R.string.privilege_root)
            PrivilegeBackend.SHIZUKU -> getString(R.string.privilege_shizuku)
            PrivilegeBackend.NONE -> getString(R.string.privilege_none)
        }
        when {
            backend == PrivilegeBackend.SHIZUKU -> applyActivatedCard(
                R.string.activated_shizuku,
                "${BuildConfig.VERSION_NAME}\n${aaVersionText()}",
            )

            (backend == PrivilegeBackend.ROOT || backend == PrivilegeBackend.SYSTEM) &&
                buildTime == BuildConfig.BUILD_TIME -> applyActivatedCard(
                R.string.activated,
                "${CoreApi.versionName}\n${aaVersionText()}",
            )

            backend == PrivilegeBackend.ROOT || backend == PrivilegeBackend.SYSTEM ->
                applyWarningCard()

            else -> applyErrorCard()
        }
    }

    /** 主色卡：模块或 Shizuku 后端可用。 */
    private fun applyActivatedCard(titleRes: Int, versionText: String) {
        val primary = MaterialColors.getColor(
            baseBinding.mcvStatus,
            androidx.appcompat.R.attr.colorPrimary,
        )
        val onPrimary = MaterialColors.getColor(
            baseBinding.mcvStatus,
            com.google.android.material.R.attr.colorOnPrimary,
        )
        baseBinding.ivIcon.setImageResource(R.drawable.ic_round_check_circle_24)
        baseBinding.ivIcon.imageTintList = ColorStateList.valueOf(onPrimary)
        baseBinding.tvActive.setText(titleRes)
        baseBinding.tvVersion.text = versionText
        baseBinding.tvActive.setTextColor(onPrimary)
        baseBinding.tvVersion.setTextColor(onPrimary)
        baseBinding.tvPrivilege.setTextColor(onPrimary)
        baseBinding.mcvStatus.setCardBackgroundColor(primary)
        baseBinding.mcvStatus.outlineAmbientShadowColor = Color.BLACK
        baseBinding.mcvStatus.outlineSpotShadowColor = Color.BLACK
        baseBinding.mcvStatus.setOnClickListener(null)
    }

    /** 模块在跑但版本不一致：需要重启。 */
    @SuppressLint("SetTextI18n")
    private fun applyWarningCard() {
        baseBinding.ivIcon.setImageResource(R.drawable.ic_warning_amber_24)
        baseBinding.tvActive.setText(R.string.need_reboot)
        baseBinding.tvVersion.text = "${BuildConfig.VERSION_NAME}\n${aaVersionText()}"
        baseBinding.mcvStatus.setCardBackgroundColor(
            MaterialColors.harmonizeWithPrimary(this, getColor(R.color.color_warning))
        )
        // 黄色底上用深色文字/图标，保证对比度。
        val onWarning = getColor(R.color.miuix_text_primary)
        baseBinding.tvActive.setTextColor(onWarning)
        baseBinding.tvVersion.setTextColor(onWarning)
        baseBinding.tvPrivilege.setTextColor(onWarning)
        baseBinding.ivIcon.imageTintList = ColorStateList.valueOf(onWarning)
        baseBinding.mcvStatus.outlineAmbientShadowColor = Color.BLACK
        baseBinding.mcvStatus.outlineSpotShadowColor = Color.BLACK
        baseBinding.mcvStatus.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.need_reboot)
                .setPositiveButton(R.string.reboot) { _, _ ->
                    Shell.getShell().newJob().add("reboot").exec()
                }
                .show()
        }
    }

    /** 两种后端都不可用。 */
    private fun applyErrorCard() {
        val colorError = MaterialColors.getColor(
            baseBinding.mcvStatus,
            android.R.attr.colorError,
        )
        val onError = MaterialColors.getColor(
            baseBinding.mcvStatus,
            com.google.android.material.R.attr.colorOnError,
        )
        baseBinding.ivIcon.setImageResource(R.drawable.ic_error_outline_24)
        baseBinding.ivIcon.imageTintList = ColorStateList.valueOf(onError)
        baseBinding.tvActive.setText(R.string.not_activated)
        baseBinding.tvVersion.text = aaVersionText()
        baseBinding.tvActive.setTextColor(onError)
        baseBinding.tvVersion.setTextColor(onError)
        baseBinding.tvPrivilege.setTextColor(onError)
        baseBinding.mcvStatus.setCardBackgroundColor(colorError)
        baseBinding.mcvStatus.outlineAmbientShadowColor = colorError
        baseBinding.mcvStatus.outlineSpotShadowColor = colorError
        baseBinding.mcvStatus.setOnClickListener(null)
    }

    override fun onResume() {
        super.onResume()
        // 授权 Shizuku 后从设置页返回时，状态卡要立即从“未激活”切到“Shizuku 已激活”。
        refreshBackendStatus()
        ShizukuAaDisabler.sync(this)
        refreshSettingControls()
        refreshRouteCard()
        routeHandler.removeCallbacks(routeStatusTick)
        routeHandler.post(routeStatusTick)
    }

    override fun onPause() {
        routeHandler.removeCallbacks(routeStatusTick)
        super.onPause()
    }

    /**
     * 状态卡第二行显示手机上装的 Android Auto 版本。
     *
     * gearhead 的 versionName 形如 17.3.662854-release，尾巴上的 channel 后缀对用户没
     * 意义，截掉只留版本号。包名已经写在 manifest 的 <queries> 里，所以 targetSdk 30+
     * 的包可见性限制不会挡住这次查询。
     */
    private fun aaVersionText(): String {
        val versionName = try {
            packageManager.getPackageInfo(AA_PACKAGE, 0).versionName
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
        return if (versionName.isNullOrBlank()) {
            getString(R.string.status_aa_not_installed)
        } else {
            getString(R.string.status_aa_version, versionName.substringBefore('-'))
        }
    }

    private fun setupBottomNav() {
        // 底部导航要避开手势导航条：背景继续铺到底，内容上移。
        ViewCompat.setOnApplyWindowInsetsListener(baseBinding.bottomNav) { view, insets ->
            // 手势导航下部分 ROM 的 navigationBars 为 0，退回 mandatorySystemGestures。
            // 本 ROM 的 gesture nav inset 全为 0；按 HyperIsland 参考，兜底置 0，
            // 底栏图标/文字直接贴到屏幕底部（背景仍由 BottomNavigationView 铺到底）。
            val minBottom = 0
            val bottomInset = maxOf(
                insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom,
                insets.getInsets(WindowInsetsCompat.Type.mandatorySystemGestures()).bottom,
                minBottom,
            )
            Log.d(TAG, "bottom nav inset: $bottomInset")
            view.updatePadding(bottom = bottomInset)
            insets
        }
        // 首次分发可能早于监听器注册，主动再要一次，确保手势导航条留白生效。
        ViewCompat.requestApplyInsets(baseBinding.bottomNav)
        baseBinding.bottomNav.post {
            val windowInsets = getSystemService(WindowManager::class.java).currentWindowMetrics.windowInsets
            val nav = windowInsets.getInsets(WindowInsets.Type.navigationBars()).bottom
            val mandatory = windowInsets.getInsets(WindowInsets.Type.mandatorySystemGestures()).bottom
            val gestures = windowInsets.getInsets(WindowInsets.Type.systemGestures()).bottom
            Log.d(TAG, "window insets: nav=$nav mandatory=$mandatory gestures=$gestures")
            val minBottom = 0
            baseBinding.bottomNav.updatePadding(bottom = maxOf(nav, mandatory, gestures, minBottom))
        }
        baseBinding.bottomNav.setOnItemSelectedListener { item ->
            showPage(item.itemId)
            true
        }
        baseBinding.bottomNav.selectedItemId = R.id.nav_home

        // edge-to-edge 下 adjustResize 不会自动收缩窗口，自定义延迟输入框需要手动避让 IME。
        ViewCompat.setOnApplyWindowInsetsListener(baseBinding.pageContainer) { view, insets ->
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            baseBinding.bottomNav.visibility = if (imeBottom > 0) View.GONE else View.VISIBLE
            view.updatePadding(bottom = imeBottom)
            insets
        }
        ViewCompat.requestApplyInsets(baseBinding.pageContainer)

        baseBinding.rowAboutGithub.setOnClickListener {
            openGithub()
        }

        // targetSdk 36 下系统走 predictive back，重写 onBackPressed 不一定会被调用。
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (baseBinding.bottomNav.selectedItemId != R.id.nav_home) {
                    baseBinding.bottomNav.selectedItemId = R.id.nav_home
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun showPage(itemId: Int) {
        baseBinding.pageHome.visibility = if (itemId == R.id.nav_home) View.VISIBLE else View.GONE
        baseBinding.pageProjection.visibility =
            if (itemId == R.id.nav_projection) View.VISIBLE else View.GONE
        baseBinding.pageSettings.visibility =
            if (itemId == R.id.nav_settings) View.VISIBLE else View.GONE
        baseBinding.pageAbout.visibility = if (itemId == R.id.nav_about) View.VISIBLE else View.GONE
        when (itemId) {
            R.id.nav_home -> setTitle(R.string.app_name)
            R.id.nav_projection -> {
                setTitle(R.string.title_projection_params)
                ensureFragment(R.id.projection_container, R.xml.pref_projection)
            }
            R.id.nav_settings -> {
                setTitle(R.string.nav_settings)
                ensureFragment(R.id.settings_container, R.xml.pref_settings)
            }
            R.id.nav_about -> setTitle(R.string.nav_about)
        }
    }

    private fun ensureFragment(containerId: Int, xmlRes: Int) {
        if (supportFragmentManager.findFragmentById(containerId) == null) {
            supportFragmentManager.beginTransaction()
                .replace(containerId, SettingsActivity.SettingsFragment.newInstance(xmlRes))
                .commit()
        }
    }

    private fun openGithub() {
        startActivity(Intent(Intent.ACTION_VIEW).apply {
            data = "https://github.com/erxm/AADisplay".toUri()
        })
    }

    private fun setupSettingControls() {
        baseBinding.switchAutoOpen.setOnCheckedChangeListener { _, _ ->
            updateSaveButtonState()
        }

        baseBinding.actvLauncherPackage.apply {
            inputType = InputType.TYPE_NULL
            keyListener = null
            threshold = 0
            isCursorVisible = false
            isLongClickable = false
            showSoftInputOnFocus = false
            setTextIsSelectable(false)
            setOnClickListener {
                showAllLauncherOptions()
            }
            setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) {
                    showAllLauncherOptions()
                }
                if (!hasFocus) {
                    validateLauncherSelection()
                }
            }
            setOnItemClickListener { _, _, _, _ ->
                validateLauncherSelection()
                updateSaveButtonState()
            }
        }

        baseBinding.actvCarDisplayApp.apply {
            inputType = InputType.TYPE_NULL
            keyListener = null
            threshold = 0
            isCursorVisible = false
            isLongClickable = false
            showSoftInputOnFocus = false
            setTextIsSelectable(false)
            setOnClickListener {
                showAllCarDisplayAppOptions()
            }
            setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) showAllCarDisplayAppOptions()
            }
            setOnItemClickListener { _, _, _, _ ->
                updateSaveButtonState()
            }
        }

        baseBinding.actvDelayDestroyTime.apply {
            inputType = InputType.TYPE_NULL
            keyListener = null
            threshold = 0
            isCursorVisible = false
            isLongClickable = false
            showSoftInputOnFocus = false
            setTextIsSelectable(false)
            setOnClickListener {
                showAllDelayOptions()
            }
            setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) {
                    showAllDelayOptions()
                }
                if (!hasFocus) {
                    validateDelaySelection(showError = true)
                }
            }
            setOnItemClickListener { _, _, position, _ ->
                val label = (adapter as? ArrayAdapter<*>)?.getItem(position)?.toString()
                val custom = label == getString(R.string.delay_custom)
                updateCustomDelayVisibility(focus = custom)
                validateDelaySelection(showError = false)
                updateSaveButtonState()
            }
        }

        baseBinding.etCustomDelay.doAfterTextChanged {
            validateDelaySelection(showError = false)
            updateSaveButtonState()
        }
        baseBinding.etCustomDelay.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                // 直接点输入框时也要在 IME 弹出后滚进可视区域。
                baseBinding.etCustomDelay.postDelayed({
                    baseBinding.etCustomDelay.requestRectangleOnScreen(
                        Rect(0, 0, baseBinding.etCustomDelay.width, baseBinding.etCustomDelay.height + 120),
                        true,
                    )
                    Log.d(TAG, "custom delay focus scrollY=${baseBinding.pageHome.scrollY}")
                }, 350)
            } else {
                validateDelaySelection(showError = true)
            }
        }

        baseBinding.btnApplyCustomDelay.setOnClickListener {
            persistSettings()
            getSystemService(InputMethodManager::class.java)
                .hideSoftInputFromWindow(baseBinding.etCustomDelay.windowToken, 0)
            baseBinding.etCustomDelay.clearFocus()
        }

        baseBinding.rowLauncher.setOnClickListener {
            showAllLauncherOptions()
        }
        baseBinding.rowCarDisplayApp.setOnClickListener {
            showAllCarDisplayAppOptions()
        }
        baseBinding.rowDelay.setOnClickListener {
            showAllDelayOptions()
        }

        baseBinding.btnSave.setOnClickListener {
            persistSettings()
        }
    }

    // ------------------------------------------------------------ 投屏路线 / AAP

    private fun setupRouteControls() {
        baseBinding.toggleRoute.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || suppressRouteCallbacks) return@addOnButtonCheckedListener
            val route = if (checkedId == R.id.btn_route_aap) {
                AapConsts.ROUTE_AAP
            } else {
                AapConsts.ROUTE_LEGACY
            }
            applyRouteSelection(route, fromUser = true)
        }

        baseBinding.switchAapAuto.setOnCheckedChangeListener { _, checked ->
            if (suppressRouteCallbacks) return@setOnCheckedChangeListener
            appConfig.edit().putBoolean(AADisplayConfig.AapEnabled.key, checked).commit()
            SharedPreferencesAccess.makeReadableForHooks(this, AADisplayConfig.ConfigName)
            if (checked && AapEgressService.route(this) == AapConsts.ROUTE_AAP) {
                if (ensureWirelessPermissions()) AapEgressService.start(this)
            } else if (!checked) {
                AapEgressService.stop(this)
            }
            io.github.nitsuya.aa.display.aap.AapRootKeeper.sync(this)
            refreshAapStatus()
        }

        baseBinding.btnAapConnect.setOnClickListener {
            // 无线 AAP 需要蓝牙/附近设备权限；缺什么就请求什么，USB 不受影响。
            // 手动连接不受「自动连接」开关限制（开关只管蓝牙 ACL 自动拉起）。
            if (ensureWirelessPermissions()) {
                AapEgressService.start(this, manual = true)
                io.github.nitsuya.aa.display.aap.AapRootKeeper.sync(this)
                Toast.makeText(this, R.string.aap_connect_requested, Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, R.string.aap_permission_needed, Toast.LENGTH_SHORT).show()
            }
            refreshAapStatus()
        }

        baseBinding.btnAapStop.setOnClickListener {
            AapEgressService.stop(this)
            // 用户主动停止时不要让 root keeper 立刻把它拉回来；下次启动/切路线会重新部署。
            io.github.nitsuya.aa.display.aap.AapRootKeeper.stopNow(this)
            Toast.makeText(this, R.string.aap_stop_requested, Toast.LENGTH_SHORT).show()
            refreshAapStatus()
        }
    }

    private fun refreshRouteCard() {
        val aap = AADisplayConfig.AapRoute.get(appConfig) == AapConsts.ROUTE_AAP
        // Shizuku 后端只实现 AAP；原版 AA 依赖 LSPosed/system_server，切换过去也没有后端。
        val shizukuOnly = PrivilegeState.isShizuku()
        suppressRouteCallbacks = true
        baseBinding.switchAapAuto.isChecked = AADisplayConfig.AapEnabled.get(appConfig)
        suppressRouteCallbacks = false
        baseBinding.btnRouteLegacy.isEnabled = !shizukuOnly
        baseBinding.btnRouteLegacy.alpha = if (shizukuOnly) 0.5f else 1f
        updateRouteUi(aap)
    }

    /** 路线切换立即落盘；正在投屏时先确认，确认后先拆旧路线再启新路线。 */
    private fun applyRouteSelection(route: String, fromUser: Boolean) {
        // 双保险：即使按钮被程序/无障碍触发，Shizuku 模式也不允许落到原版路线。
        if (fromUser && route == AapConsts.ROUTE_LEGACY && PrivilegeState.isShizuku()) {
            refreshRouteCard()
            Toast.makeText(this, R.string.route_legacy_unavailable_shizuku, Toast.LENGTH_SHORT).show()
            return
        }
        val current = AADisplayConfig.AapRoute.get(appConfig)
        if (fromUser && route != current && isAnyRouteProjecting()) {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.route_switch_title)
                .setMessage(R.string.route_switch_message)
                .setPositiveButton(R.string.route_switch_confirm) { _, _ -> performRouteSwitch(route) }
                .setNegativeButton(R.string.aap_cancel) { _, _ -> refreshRouteCard() }
                .show()
            return
        }
        if (fromUser) {
            performRouteSwitch(route)
        } else {
            updateRouteUi(route == AapConsts.ROUTE_AAP)
        }
    }

    /** 原版投屏（Settings.Global 状态位）或 AAP 会话任一活跃，都算正在投屏。 */
    private fun isAnyRouteProjecting(): Boolean =
        AapEgress.isRunning || ProjectionState.isActive(this)

    /**
     * 先落盘，再通知两条路线清理，最后才启动新路线：
     * - system_server 立即拆掉仍在运行的原版虚拟屏（不等延迟销毁）；
     * - gearhead 主进程停掉进行中的 AA 无线 setup，把车机让给 AAP。
     * 顺序反过来会让两条路线短暂同时抢 RFCOMM / 车机 Wi-Fi。
     */
    private fun performRouteSwitch(route: String) {
        val aap = route == AapConsts.ROUTE_AAP
        val previous = AADisplayConfig.AapRoute.get(appConfig)
        val wasProjecting = isAnyRouteProjecting()
        RouteAuditLog.install(this)
        RouteAuditLog.log("route switch $previous -> $route projecting=$wasProjecting")
        appConfig.edit()
            .putString(AADisplayConfig.AapRoute.key, route)
            .commit()
        SharedPreferencesAccess.makeReadableForHooks(this, AADisplayConfig.ConfigName)
        // 门禁在 hook 进程读远端配置；异步镜像可能慢一拍，路线必须先同步落远端，
        // 否则切换瞬间 AA 仍可能按旧路线启动无线 setup。
        RemoteConfigMirror.pushKeyNow(AADisplayConfig.AapRoute.key)
        if (previous != route) {
            notifyRouteChanged(route)
        }
        if (!aap) {
            // 两条路线不要同时占用车机：切回原版时结束 AAP 会话并中止在途握手。
            AapEgressService.stop(this)
        }
        Toast.makeText(
            this,
            if (aap) R.string.route_switched_to_aap else R.string.route_switched_to_legacy,
            Toast.LENGTH_SHORT,
        ).show()
        updateRouteUi(aap)
        // 路线变化后同步 Shizuku 模式的 AA 避让状态（切到 AAP 禁用，切回原版恢复）。
        ShizukuAaDisabler.sync(this)
        if (aap && AADisplayConfig.AapEnabled.get(appConfig) && ensureWirelessPermissions()) {
            // 从原版投屏热切到 AAP 时，gearhead 的 WSEM 停止是异步的：给它一点时间
            // 释放 RFCOMM/WPP/车机 Wi-Fi，否则 AAP 的第一次握手容易撞上还在收尾的 AA。
            // root keeper 也要等这个窗口再部署，否则它会在 grace 内抢先拉起服务。
            val graceMs = if (previous == AapConsts.ROUTE_LEGACY && wasProjecting) 1_500L else 0L
            if (graceMs > 0) {
                routeHandler.postDelayed({
                    AapEgressService.start(this)
                    io.github.nitsuya.aa.display.aap.AapRootKeeper.sync(this)
                }, graceMs)
            } else {
                AapEgressService.start(this)
                io.github.nitsuya.aa.display.aap.AapRootKeeper.sync(this)
            }
        } else {
            io.github.nitsuya.aa.display.aap.AapRootKeeper.sync(this)
        }
    }

    private fun updateRouteUi(aap: Boolean) {
        suppressRouteCallbacks = true
        baseBinding.toggleRoute.check(if (aap) R.id.btn_route_aap else R.id.btn_route_legacy)
        suppressRouteCallbacks = false
        baseBinding.llAapControls.visibility = if (aap) View.VISIBLE else View.GONE
        baseBinding.tvRouteHint.setText(if (aap) R.string.route_aap_hint else R.string.route_legacy_hint)
        refreshAapStatus()
    }

    /**
     * system_server 走 AIDL（同一版本，直接拆屏）；gearhead 走签名权限广播
     * （它不在 system_server 进程，且 AA 的无线 setup 在 gearhead 主进程里）。
     */
    private fun notifyRouteChanged(route: String) {
        runCatching { CoreManager.notifyRouteChanged(route) }
            .onFailure { Log.w(TAG, "notifyRouteChanged failed", it) }
        runCatching {
            sendBroadcast(
                Intent(AABroadcastConst.ACTION_ROUTE_CHANGED).apply {
                    setPackage(AA_PACKAGE)
                    putExtra(AABroadcastConst.EXTRA_ROUTE, route)
                }
            )
        }.onFailure { Log.w(TAG, "send route change broadcast failed", it) }
    }

    private fun refreshAapStatus() {
        val running = AapEgress.isRunning
        // 服务在“等待车机”时没有会话，但仍是前台服务；停止按钮必须可用，
        // 否则用户只能去关自动连接/切路线才能结束等待。
        val serviceActive = AapEgressService.isForegroundActive
        baseBinding.tvAapStatus.text = when {
            running -> getString(R.string.aap_status_connected, AapEgress.transportName ?: "AAP")
            serviceActive -> getString(R.string.aap_status_waiting)
            else -> getString(R.string.aap_status_disconnected)
        }
        val statusColor = ContextCompat.getColor(
            this,
            if (running) R.color.miuix_success else R.color.miuix_text_secondary,
        )
        baseBinding.aapStatusDot.backgroundTintList = ColorStateList.valueOf(statusColor)
        baseBinding.tvAapStatus.setTextColor(statusColor)
        baseBinding.btnAapConnect.isEnabled = !running
        baseBinding.btnAapStop.isEnabled = running || serviceActive
        refreshRouteActualStatus()
    }

    /** 实际生效的路线，不只是配置值：原版看 Settings.Global，AAP 看会话状态。 */
    private fun refreshRouteActualStatus() {
        val aap = AADisplayConfig.AapRoute.get(appConfig) == AapConsts.ROUTE_AAP
        val legacyActive = ProjectionState.isActive(this)
        val active = (aap && AapEgress.isRunning) || (!aap && legacyActive)
        val textRes = when {
            aap && AapEgress.isRunning -> R.string.route_actual_aap_connected
            aap -> R.string.route_actual_aap_idle
            legacyActive -> R.string.route_actual_legacy_active
            else -> R.string.route_actual_legacy_idle
        }
        baseBinding.tvRouteActual.text = getString(R.string.route_actual_fmt, getString(textRes))
        baseBinding.tvRouteActual.setTextColor(
            ContextCompat.getColor(
                this,
                if (active) R.color.miuix_success else R.color.miuix_text_secondary,
            )
        )
    }

    /** 返回 true 表示权限已齐全，可以立刻发起 AAP 连接；false 表示已弹授权框。 */
    private fun ensureWirelessPermissions(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val missing = AapEgressService.missingWirelessPermissions(this)
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQ_WIRELESS)
            return false
        }
        return true
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_WIRELESS) {
            // 用户可能拒绝或只给了一部分权限；这时起服务只会进入“缺权限→重试”循环。
            val stillMissing = AapEgressService.missingWirelessPermissions(this)
            if (stillMissing.isEmpty() &&
                AapEgressService.route(this) == AapConsts.ROUTE_AAP
            ) {
                // 权限请求本身就来自用户点「连接」/开自动连接/切路线，按手动会话发起，
                // 避免「自动连接」关闭时把用户明确的连接请求丢掉。
                AapEgressService.start(this, manual = true)
                io.github.nitsuya.aa.display.aap.AapRootKeeper.sync(this)
            } else if (stillMissing.isNotEmpty()) {
                Toast.makeText(this, R.string.aap_permission_needed, Toast.LENGTH_SHORT).show()
            }
            refreshAapStatus()
        }
    }

    private fun refreshSettingControls() {
        savedAutoOpen = AADisplayConfig.AutoOpen.get(appConfig)
        savedLauncherPackage = AADisplayConfig.LauncherPackage.get(appConfig)?.trim().orEmpty()
        savedCarDisplayAppPackage =
            AADisplayConfig.CarDisplayAppPackage.get(appConfig)?.trim().orEmpty()
        savedDelayDestroyTime = AADisplayConfig.DelayDestroyTime.get(appConfig)
        baseBinding.switchAutoOpen.isChecked = savedAutoOpen

        detectLauncherEnvironment()
        bindLauncherDropdown()
        bindCarDisplayAppDropdown()
        bindDelayDropdown()

        val configuredLauncher = savedLauncherPackage.orEmpty()
        val selected = launcherOptions.firstOrNull { it.packageName == configuredLauncher }
            ?: launcherOptions.firstOrNull { it.packageName != defaultHomePackage }
            ?: launcherOptions.firstOrNull()
        if (selected != null) {
            baseBinding.actvLauncherPackage.setText(selected.displayName, false)
        } else {
            baseBinding.actvLauncherPackage.setText("", false)
        }

        val displayAppText = if (savedCarDisplayAppPackage.isEmpty()) {
            getString(R.string.car_display_app_none)
        } else {
            displayAppPackageToDisplay[savedCarDisplayAppPackage] ?: savedCarDisplayAppPackage
        }
        baseBinding.actvCarDisplayApp.setText(displayAppText, false)
        Log.d(
            TAG,
            "car display app: saved=$savedCarDisplayAppPackage text=$displayAppText options=${displayAppOptions.size}",
        )

        val selectedDelay = delayOptions.firstOrNull { it.seconds == savedDelayDestroyTime }
        if (selectedDelay != null) {
            baseBinding.actvDelayDestroyTime.setText(selectedDelay.label, false)
        } else {
            baseBinding.actvDelayDestroyTime.setText(getString(R.string.delay_custom), false)
            baseBinding.etCustomDelay.setText(savedDelayDestroyTime.toString())
        }
        updateCustomDelayVisibility(focus = false)

        validateLauncherSelection()
        validateDelaySelection(showError = false)
        updateSaveButtonState()
    }

    private fun detectLauncherEnvironment() {
        val pm = packageManager
        launcherOptions = queryLauncherOptions(pm)
        displayAppOptions = queryDisplayAppOptions(pm)

        defaultHomePackage = resolveDefaultHomePackageFallback(pm)
    }

    private fun bindLauncherDropdown() {
        launcherDisplayToPackage = launcherOptions.associate { it.displayName to it.packageName }
        val adapter = ArrayAdapter(
            this,
            android.R.layout.simple_list_item_1,
            launcherOptions.map { it.displayName }
        )
        baseBinding.actvLauncherPackage.setAdapter(adapter)
    }

    /** 所有带启动入口的应用，供「车机显示应用」选择；不限定 HOME 桌面。 */
    private fun queryDisplayAppOptions(pm: PackageManager): List<LauncherOption> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val candidates = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(
                intent,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong()),
            )
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        }
        return candidates.mapNotNull { resolveInfo ->
            val activityInfo = resolveInfo.activityInfo ?: return@mapNotNull null
            val pkg = activityInfo.packageName?.trim().orEmpty()
            if (pkg.isBlank() || pkg == packageName || pkg == "android" ||
                pkg == "com.android.systemui"
            ) {
                return@mapNotNull null
            }
            val label = resolveInfo.loadLabel(pm)?.toString()?.trim().orEmpty().ifBlank { pkg }
            LauncherOption(pkg, label)
        }.distinctBy { it.packageName }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })
    }

    private fun bindCarDisplayAppDropdown() {
        // 应用名可能重复，统一带包名，避免下拉选项无法区分。
        val entries = displayAppOptions.map { option ->
            val display = "${option.label} (${option.packageName})"
            display to option.packageName
        }
        displayAppDisplayToPackage = entries.toMap()
        displayAppPackageToDisplay = entries.associate { (display, pkg) -> pkg to display }
        val labels = listOf(getString(R.string.car_display_app_none)) + entries.map { it.first }
        baseBinding.actvCarDisplayApp.setAdapter(
            ArrayAdapter(this, android.R.layout.simple_list_item_1, labels),
        )
    }

    private fun bindDelayDropdown() {
        delayOptions = listOf(
            DelayOption(60, getString(R.string.delay_60_seconds)),
            DelayOption(120, getString(R.string.delay_120_seconds)),
            DelayOption(180, getString(R.string.delay_180_seconds))
        )
        delayDisplayToSeconds = delayOptions.associate { it.label to it.seconds }
        val adapter = ArrayAdapter(
            this,
            android.R.layout.simple_list_item_1,
            delayOptions.map { it.label } + getString(R.string.delay_custom),
        )
        baseBinding.actvDelayDestroyTime.setAdapter(adapter)
    }

    private fun showAllLauncherOptions() {
        @Suppress("UNCHECKED_CAST")
        val adapter = baseBinding.actvLauncherPackage.adapter as? ArrayAdapter<String> ?: return
        // Force-reset filtering so the popup always shows all launcher choices.
        adapter.filter.filter(null)
        val actv = baseBinding.actvLauncherPackage
        actv.dropDownWidth = baseBinding.rowLauncher.width.takeIf { it > 0 }
            ?: (resources.displayMetrics.widthPixels - (64 * resources.displayMetrics.density).toInt())
        if (!actv.isFocused) actv.requestFocus()
        actv.showDropDown()
    }

    private fun showAllCarDisplayAppOptions() {
        @Suppress("UNCHECKED_CAST")
        val adapter = baseBinding.actvCarDisplayApp.adapter as? ArrayAdapter<String> ?: return
        adapter.filter.filter(null)
        val actv = baseBinding.actvCarDisplayApp
        actv.dropDownWidth = baseBinding.rowCarDisplayApp.width.takeIf { it > 0 }
            ?: (resources.displayMetrics.widthPixels - (64 * resources.displayMetrics.density).toInt())
        if (!actv.isFocused) actv.requestFocus()
        actv.showDropDown()
    }

    private fun showAllDelayOptions() {
        @Suppress("UNCHECKED_CAST")
        val adapter = baseBinding.actvDelayDestroyTime.adapter as? ArrayAdapter<String> ?: return
        adapter.filter.filter(null)
        val actv = baseBinding.actvDelayDestroyTime
        actv.dropDownWidth = baseBinding.rowDelay.width.takeIf { it > 0 }
            ?: (resources.displayMetrics.widthPixels - (64 * resources.displayMetrics.density).toInt())
        if (!actv.isFocused) actv.requestFocus()
        actv.showDropDown()
    }

    private fun queryLauncherOptions(pm: PackageManager): List<LauncherOption> {
        val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val pmCandidates = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(homeIntent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(homeIntent, PackageManager.MATCH_ALL)
        }

        val pmOptions = pmCandidates
            .mapNotNull { resolveInfo ->
                val activityInfo = resolveInfo.activityInfo ?: return@mapNotNull null
                val pkg = activityInfo.packageName?.trim().orEmpty()
                val cls = activityInfo.name?.trim().orEmpty()
                if (!isLauncherCandidateAllowed(pkg, cls)) return@mapNotNull null
                val label = resolveInfo.loadLabel(pm)?.toString()?.trim().orEmpty().ifBlank { pkg }
                LauncherOption(pkg, label)
            }
            .distinctBy { it.packageName }

        val mergedByPackage = linkedMapOf<String, LauncherOption>()
        pmOptions.forEach { mergedByPackage[it.packageName] = it }

        queryLauncherPackagesViaShell().forEach { pkg ->
            if (mergedByPackage.containsKey(pkg)) return@forEach
            val label = runCatching {
                val appInfo = pm.getApplicationInfo(pkg, 0)
                pm.getApplicationLabel(appInfo).toString().trim().ifBlank { pkg }
            }.getOrDefault(pkg)
            mergedByPackage[pkg] = LauncherOption(pkg, label)
        }

        return mergedByPackage.values.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })
    }

    private fun isLauncherCandidateAllowed(pkg: String, cls: String): Boolean {
        if (pkg.isBlank()) return false
        if (
            pkg == "android" ||
            pkg == "com.android.internal.app" ||
            pkg == "com.android.settings" ||
            cls.contains("FallbackHome", ignoreCase = true) ||
            cls.contains("ResolverActivity", ignoreCase = true)
        ) {
            return false
        }
        return true
    }

    /** root shell 查询结果缓存：查询本身会阻塞等 su，不能放在主线程。 */
    @Volatile
    private var cachedShellLaunchers: List<String>? = null
    @Volatile
    private var shellLauncherWarmInFlight = false

    private fun queryLauncherPackagesViaShell(): List<String> = cachedShellLaunchers ?: emptyList()

    private fun warmShellLaunchers() {
        if (cachedShellLaunchers != null || shellLauncherWarmInFlight) return
        shellLauncherWarmInFlight = true
        runIO {
            val list = queryLauncherPackagesViaShellBlocking()
            cachedShellLaunchers = list
            shellLauncherWarmInFlight = false
            runMain {
                // 结果回来后重建一次下拉框；期间用户可能已经离开页面。
                if (!isFinishing && !isDestroyed) refreshSettingControls()
            }
        }
    }

    private fun queryLauncherPackagesViaShellBlocking(): List<String> {
        if (!Shell.getShell().isRoot) return emptyList()

        val output = runCatching {
            Shell.getShell().newJob()
                .add("cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.HOME")
                .exec()
                .out
        }.getOrDefault(emptyList())

        val packageNames = linkedSetOf<String>()
        for (line in output) {
            val trimmed = line.trim()
            if (!trimmed.contains("/")) continue
            val parts = trimmed.split("/", limit = 2)
            if (parts.size != 2) continue
            val pkg = parts[0].trim()
            val cls = parts[1].trim()
            if (!isLauncherCandidateAllowed(pkg, cls)) continue
            packageNames.add(pkg)
        }
        return packageNames.toList()
    }

    private fun resolveDefaultHomePackageFallback(pm: PackageManager): String? {
        val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolveInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.resolveActivity(homeIntent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
        } ?: return null

        val pkg = resolveInfo.activityInfo?.packageName ?: return null
        val cls = resolveInfo.activityInfo?.name.orEmpty()
        return if (
            pkg == "android" ||
            pkg == "com.android.internal.app" ||
            cls.contains("ResolverActivity", ignoreCase = true)
        ) {
            null
        } else {
            pkg
        }
    }

    private fun resolveSelectedLauncherPackage(): String? {
        val raw = baseBinding.actvLauncherPackage.text?.toString()?.trim().orEmpty()
        if (raw.isBlank()) return null
        launcherDisplayToPackage[raw]?.let { return it }
        return launcherOptions.firstOrNull { it.packageName == raw }?.packageName
    }

    private fun isCustomDelaySelected(): Boolean =
        baseBinding.actvDelayDestroyTime.text?.toString()?.trim() == getString(R.string.delay_custom)

    private fun updateCustomDelayVisibility(focus: Boolean) {
        val custom = isCustomDelaySelected()
        baseBinding.llCustomDelay.visibility = if (custom) View.VISIBLE else View.GONE
        val imm = getSystemService(InputMethodManager::class.java)
        if (custom) {
            if (baseBinding.etCustomDelay.text.isNullOrBlank()) {
                baseBinding.etCustomDelay.setText(savedDelayDestroyTime.toString())
            }
            if (focus) {
                baseBinding.etCustomDelay.requestFocus()
                baseBinding.etCustomDelay.post {
                    imm.showSoftInput(baseBinding.etCustomDelay, InputMethodManager.SHOW_IMPLICIT)
                }
                // IME 弹出后窗口会收缩，确保输入框滚进可视区域。
                baseBinding.etCustomDelay.postDelayed({
                    baseBinding.etCustomDelay.requestRectangleOnScreen(
                        Rect(0, 0, baseBinding.etCustomDelay.width, baseBinding.etCustomDelay.height + 120),
                        true,
                    )
                    Log.d(TAG, "custom delay visible, scrollY=${baseBinding.pageHome.scrollY}")
                }, 350)
            }
        } else {
            baseBinding.etCustomDelay.clearFocus()
            imm.hideSoftInputFromWindow(baseBinding.etCustomDelay.windowToken, 0)
        }
    }

    private fun resolveSelectedCarDisplayAppPackage(): String {
        val raw = baseBinding.actvCarDisplayApp.text?.toString()?.trim().orEmpty()
        if (raw.isEmpty() || raw == getString(R.string.car_display_app_none)) return ""
        // 已卸载但仍是已保存值时才回退到原包名，避免静默清空。
        return displayAppDisplayToPackage[raw] ?: savedCarDisplayAppPackage
    }

    private fun resolveSelectedDelaySeconds(): Int? {
        val raw = baseBinding.actvDelayDestroyTime.text?.toString()?.trim().orEmpty()
        if (raw.isBlank()) return null
        if (raw == getString(R.string.delay_custom)) {
            return baseBinding.etCustomDelay.text?.toString()?.trim()?.toIntOrNull()
        }
        delayDisplayToSeconds[raw]?.let { return it }
        return delayOptions.firstOrNull { it.label == raw }?.seconds
    }

    private fun validateLauncherSelection(): Boolean {
        val selectedPackage = resolveSelectedLauncherPackage()

        if (launcherOptions.isEmpty()) {
            showValidationMessage(getString(R.string.launcher_list_missing), false)
            return false
        }

        if (launcherOptions.size <= 1) {
            showValidationMessage(getString(R.string.single_launcher_warning), false)
            return false
        }

        if (selectedPackage.isNullOrBlank()) {
            showValidationMessage(getString(R.string.default_launch_package_empty), false)
            return false
        }

        if (selectedPackage == defaultHomePackage) {
            showValidationMessage(getString(R.string.package_same_error), false)
            return false
        }

        showValidationMessage(getString(R.string.package_validation_ok), true)
        return true
    }

    private fun validateDelaySelection(showError: Boolean): Boolean {
        val value = resolveSelectedDelaySeconds()
        val valid = value != null && value in 10..86400
        if (!valid && showError) {
            baseBinding.tvDelayError.visibility = View.VISIBLE
        } else if (valid) {
            baseBinding.tvDelayError.visibility = View.GONE
        }
        return valid
    }

    private fun persistSettings() {
        val launcherValid = validateLauncherSelection()
        val delayValid = validateDelaySelection(showError = true)
        if (!launcherValid || !delayValid) {
            updateSaveButtonState()
            return
        }

        val launcherPackage = resolveSelectedLauncherPackage() ?: return
        val carDisplayApp = resolveSelectedCarDisplayAppPackage()
        val delay = resolveSelectedDelaySeconds() ?: return

        val settingsSaved = appConfig.edit()
            .putBoolean(AADisplayConfig.AutoOpen.key, baseBinding.switchAutoOpen.isChecked)
            .putString(AADisplayConfig.LauncherPackage.key, launcherPackage)
            .putString(AADisplayConfig.HomePackage.key, launcherPackage)
            .putString(AADisplayConfig.CarDisplayAppPackage.key, carDisplayApp)
            .putString(AADisplayConfig.DelayDestroyTime.key, delay.toString())
            .commit()

        val readableForHooks = SharedPreferencesAccess.makeReadableForHooks(this, AADisplayConfig.ConfigName)
        if (!settingsSaved || !readableForHooks) {
            Toast.makeText(this, getString(R.string.settings_saved_pref_access_failed), Toast.LENGTH_LONG).show()
            updateSaveButtonState()
            return
        }

        // Shizuku UserService 读的是外部快照文件，不是 App 私有 SharedPreferences。
        // 保存后必须立即刷新，否则要等 App 重启/切路线才会生效。
        ShizukuConfigSnapshot.write(this)

        savedAutoOpen = baseBinding.switchAutoOpen.isChecked
        savedLauncherPackage = launcherPackage
        savedCarDisplayAppPackage = carDisplayApp
        savedDelayDestroyTime = delay
        Toast.makeText(this, getString(R.string.settings_saved_successfully), Toast.LENGTH_SHORT).show()
        updateSaveButtonState()
    }

    private fun updateSaveButtonState() {
        val hasChanges = hasPendingChanges()
        val enabled = hasChanges &&
            validateLauncherSelection() &&
            validateDelaySelection(showError = false)
        baseBinding.btnSave.isEnabled = enabled
        baseBinding.btnSave.alpha = if (enabled) 1f else 0.6f
    }

    private fun hasPendingChanges(): Boolean {
        val currentAutoOpen = baseBinding.switchAutoOpen.isChecked
        val currentLauncher = resolveSelectedLauncherPackage()
        val currentCarDisplayApp = resolveSelectedCarDisplayAppPackage()
        val currentDelay = resolveSelectedDelaySeconds()
        return currentAutoOpen != savedAutoOpen ||
            currentLauncher != savedLauncherPackage ||
            currentCarDisplayApp != savedCarDisplayAppPackage ||
            currentDelay != savedDelayDestroyTime
    }

    private fun showValidationMessage(message: String, success: Boolean) {
        val color = if (success) {
            getColor(android.R.color.holo_green_dark)
        } else {
            MaterialColors.getColor(baseBinding.tvPackageValidation, android.R.attr.colorError)
        }
        baseBinding.tvPackageValidation.visibility = View.VISIBLE
        baseBinding.tvPackageValidation.text = message
        baseBinding.tvPackageValidation.setTextColor(color)
    }

    private fun hideValidationMessage() {
        baseBinding.tvPackageValidation.visibility = View.GONE
    }

}
