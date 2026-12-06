package io.github.nitsuya.aa.display.ui.setting

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.annotation.XmlRes
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroup
import androidx.recyclerview.widget.RecyclerView
import io.github.duzhaokun123.template.bases.BaseActivity
import io.github.nitsuya.aa.display.R
import io.github.nitsuya.aa.display.aap.AapConsts
import io.github.nitsuya.aa.display.databinding.ActivitySettingsBinding
import io.github.nitsuya.aa.display.shizuku.ShizukuAaDisabler
import io.github.nitsuya.aa.display.shizuku.ShizukuCoreBootstrap
import io.github.nitsuya.aa.display.shizuku.ShizukuCoreClient
import io.github.nitsuya.aa.display.shizuku.ShizukuSupport
import io.github.nitsuya.aa.display.shizuku.ShizukuTestCode
import rikka.shizuku.Shizuku
import io.github.nitsuya.aa.display.util.AADisplayConfig
import io.github.nitsuya.aa.display.util.GoogleMapsOnAaManager
import io.github.nitsuya.aa.display.util.HeadUnitServerController
import io.github.nitsuya.aa.display.util.SharedPreferencesAccess
import io.github.nitsuya.aa.display.util.WazeOnAaManager

/**
 * 高级设置：把 AADisplayConfig 里的键位直接暴露成偏好项。
 *
 * 关键点是配置文件必须仍然能被 Xposed 侧读到 —— PreferenceManager 自己去
 * getSharedPreferences，所以这里提前探测出可用的 mode 交给它，并在每次改动后
 * 补一次 makeReadableForHooks（MODE_WORLD_READABLE 不可用时会退化成放宽文件权限）。
 */
class SettingsActivity : BaseActivity<ActivitySettingsBinding>(ActivitySettingsBinding::class.java) {

    override fun initViews() {
        setTitle(R.string.more_settings_title)
        if (isFirstCreate) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.fl_root, SettingsFragment.newInstance(R.xml.pref_settings))
                .commit()
        }
    }

    class SettingsFragment : PreferenceFragmentCompat(),
        SharedPreferences.OnSharedPreferenceChangeListener {

        companion object {
            private const val ARG_XML = "pref_xml"

            /** 只在原版（gearhead）路线生效。 */
            private val legacyOnlyKeys = arrayOf(
                "DisableWazeOnAa",
                "DisableGoogleMapsOnAa",
                "HideAaUiControls",
                "ForceRightAngle",
                "CloseLauncherDashboard",
                "AndroidAutoDpi",
                "VoiceAssistShell",
                "ComGoogleAndroidProjectionGearheadProps",
                "ComGoogleAndroidGmsCarProps",
                "HeadUnitServerStart",
                "HeadUnitServerStop",
            )

            /** 只在 AAP 路线生效。 */
            private val aapOnlyKeys = arrayOf(
                "AapCertManage",
                "AapRootKeepAlive",
                "AapVideoCodec",
                "AapMaxResolution",
                "AapVideoWidth",
                "AapVideoHeight",
                "AapVideoFps",
                "AapVideoBitrate",
                "AapVideoProfile",
                "AapIFrameInterval",
                "AapDensitySource",
                "AapAdaptiveBitrate",
                "AapLowLatencyEncode",
                "AapAudioEnabled",
                "AapAudioPacketMs",
                "AapAudioGainDb",
                "AapAudioFocusGate",
                "AapWirelessHandshake",
                "AapRootWifiApproval",
                "AapProbeBondedHeadUnit",
                "ShizukuAuthorize",
                "OverlayAuthorize",
                "ShizukuDisableAa",
            )

            fun newInstance(@XmlRes resId: Int): SettingsFragment =
                SettingsFragment().apply {
                    arguments = Bundle().apply { putInt(ARG_XML, resId) }
                }
        }

        private val shizukuPermissionListener =
            Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
                if (requestCode == ShizukuSupport.REQUEST_CODE) {
                    refreshShizukuSummary()
                    if (grantResult == PackageManager.PERMISSION_GRANTED) {
                        context?.let { ctx ->
                            ShizukuCoreBootstrap.onPermissionGranted(ctx)
                            ShizukuCoreClient.ensureBound(ctx) { message ->
                                toast(message)
                                refreshShizukuSummary()
                            }
                        }
                    } else {
                        toast("Shizuku 授权被拒绝")
                    }
                }
            }

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            // preferenceTheme 由 Theme.AADisplay 提供（PreferenceFragmentCompat 在
            // onCreate 阶段就解析完了，这里再 applyStyle 已经来不及）
            preferenceManager.apply {
                sharedPreferencesName = AADisplayConfig.ConfigName
                sharedPreferencesMode =
                    SharedPreferencesAccess.resolveModeForHooks(requireContext(), AADisplayConfig.ConfigName)
            }
            val xmlRes = arguments?.getInt(ARG_XML) ?: R.xml.pref_settings
            setPreferencesFromResource(xmlRes, rootKey)
            bindAppProjectionSwitches()
            bindHeadUnitServerActions()
            // ListPreference 自带的单选对话框在本 ROM 上列表项点不动。
            // 选项移到独立的 ChoiceActivity 页面。
            bindChoicePages()
            findPreference<Preference>("AapCertManage")?.setOnPreferenceClickListener {
                startActivity(
                    android.content.Intent(requireContext(), io.github.nitsuya.aa.display.aap.AapCertActivity::class.java)
                )
                true
            }
            findPreference<Preference>("ViewRouteAudit")?.setOnPreferenceClickListener {
                startActivity(
                    android.content.Intent(requireContext(), RouteAuditActivity::class.java)
                )
                true
            }
            findPreference<Preference>("ShizukuAuthorize")?.setOnPreferenceClickListener {
                val ctx = context ?: return@setOnPreferenceClickListener false
                when {
                    !ShizukuSupport.isRunning() -> {
                        toast(getString(R.string.pref_shizuku_not_running))
                        true
                    }
                    !ShizukuSupport.isGranted() -> {
                        ShizukuSupport.requestPermission()
                        true
                    }
                    else -> {
                        // 已授权：绑定一次 UserService，确认 shell 身份和进程可用。
                        ShizukuCoreClient.ensureBound(ctx) { message ->
                            toast(message)
                            refreshShizukuSummary()
                        }
                        true
                    }
                }
            }
            findPreference<Preference>("OverlayAuthorize")?.setOnPreferenceClickListener {
                val ctx = context ?: return@setOnPreferenceClickListener false
                tryOverlayGrant(ctx)
                true
            }
            refreshShizukuSummary()
            refreshOverlaySummary()
            findPreference<Preference>(AADisplayConfig.AapRootKeepAlive.key)
                ?.setOnPreferenceChangeListener { _, _ ->
                    // preference 会在 listener 返回后才落盘；post 保证 sync 读到新值。
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        io.github.nitsuya.aa.display.aap.AapRootKeeper.sync(requireContext())
                    }
                    true
                }
            applyRouteVisibility()
        }

        /**
         * 车机服务器是纯动作项（不落盘）：点击后由 [HeadUnitServerController]
         * 通过 gearhead 进程内的 hook 启动/停止 AA 的 5277 服务。
         */
        private fun bindHeadUnitServerActions() {
            bindHeadUnitAction("HeadUnitServerStart", stop = false)
            bindHeadUnitAction("HeadUnitServerStop", stop = true)
        }

        private fun bindHeadUnitAction(key: String, stop: Boolean) {
            val preference = findPreference<Preference>(key) ?: return
            preference.setOnPreferenceClickListener {
                val ctx = context ?: return@setOnPreferenceClickListener false
                HeadUnitServerController.request(ctx, stop) { message ->
                    if (isAdded) {
                        runCatching {
                            Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                true
            }
        }

        /**
         * 「禁止 Waze / Google 地图投屏」不是纯配置项：真正生效靠 root 去
         * pm disable 对应的投屏组件。这里在写入前先执行，失败就把开关退回原位、
         * 返回 false 让 preference 不落盘，免得配置和实际组件状态脱节。
         */
        private fun bindAppProjectionSwitches() {
            bindShellBackedSwitch(AADisplayConfig.DisableWazeOnAa.key, R.string.disable_waze_on_aa_apply_failed) {
                WazeOnAaManager.apply(it)
            }
            bindShellBackedSwitch(
                AADisplayConfig.DisableGoogleMapsOnAa.key,
                R.string.disable_google_maps_on_aa_apply_failed
            ) {
                GoogleMapsOnAaManager.apply(it)
            }
        }

        private fun bindShellBackedSwitch(
            key: String,
            @StringRes failedMessage: Int,
            apply: (Boolean) -> Boolean
        ) {
            val preference = findPreference<Preference>(key) ?: return
            preference.setOnPreferenceChangeListener { pref, newValue ->
                val enabled = newValue as? Boolean ?: return@setOnPreferenceChangeListener false
                val ctx = context ?: return@setOnPreferenceChangeListener false
                // root shell 是阻塞操作（最多 8 条命令），绝不能跑在 UI 线程上。
                // 先让开关落盘，失败后再回滚 UI 与配置。
                io.github.nitsuya.template.bases.runIO {
                    val ok = runCatching { apply(enabled) }.getOrDefault(false)
                    if (!ok) {
                        io.github.nitsuya.template.bases.runMain {
                            (pref as? androidx.preference.TwoStatePreference)?.let {
                                it.isChecked = !enabled
                            }
                            runCatching {
                                Toast.makeText(ctx, ctx.getString(failedMessage), Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
                true
            }
        }

        override fun onCreateRecyclerView(
            inflater: LayoutInflater,
            parent: ViewGroup,
            savedInstanceState: Bundle?
        ): RecyclerView {
            return super.onCreateRecyclerView(inflater, parent, savedInstanceState).apply {
                // 卡片由 MiuixCardDecoration 画，靠 RecyclerView 的左右 padding 内缩
                val side = (16 * resources.displayMetrics.density).toInt()
                val bottom = (28 * resources.displayMetrics.density).toInt()
                setPadding(side, 0, side, bottom)
                clipToPadding = false
                isVerticalScrollBarEnabled = false
                addItemDecoration(MiuixCardDecoration(requireContext()))
            }
        }

        override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
            super.onViewCreated(view, savedInstanceState)
            // 关掉 preference 库自带的分割线，改由 MiuixCardDecoration 绘制
            setDivider(null)
            setDividerHeight(0)
        }

        override fun onResume() {
            super.onResume()
            ShizukuAaDisabler.sync(requireContext())
            preferenceManager.sharedPreferences?.registerOnSharedPreferenceChangeListener(this)
            ShizukuSupport.addPermissionListener(shizukuPermissionListener)
            applyRouteVisibility()
            refreshChoiceSummaries()
            refreshShizukuSummary()
            refreshOverlaySummary()
        }

        override fun onPause() {
            preferenceManager.sharedPreferences?.unregisterOnSharedPreferenceChangeListener(this)
            ShizukuSupport.removePermissionListener(shizukuPermissionListener)
            super.onPause()
        }

        override fun onSharedPreferenceChanged(sp: SharedPreferences?, key: String?) {
            if (key == AADisplayConfig.AapRoute.key) {
                applyRouteVisibility()
                if (AADisplayConfig.AapRoute.get(sp) == AapConsts.ROUTE_AAP) {
                    context?.let { ShizukuCoreBootstrap.maybeStart(it) }
                }
            }
            if (key == AADisplayConfig.ShizukuDisableAa.key) {
                context?.let { ShizukuAaDisabler.sync(it) }
            }
            SharedPreferencesAccess.makeReadableForHooks(requireContext(), AADisplayConfig.ConfigName)
        }

        /** 只在当前投屏路线上有意义的设置项，切路线后实时显示/隐藏。 */
        private fun applyRouteVisibility() {
            val aap = AADisplayConfig.AapRoute.get(preferenceManager.sharedPreferences) ==
                AapConsts.ROUTE_AAP
            legacyOnlyKeys.forEach { findPreference<Preference>(it)?.isVisible = !aap }
            aapOnlyKeys.forEach { findPreference<Preference>(it)?.isVisible = aap }
            // 子项全部隐藏的类别一起收起，避免留下空标题。
            val root = preferenceScreen ?: return
            for (i in 0 until root.preferenceCount) {
                val category = root.getPreference(i) as? PreferenceGroup ?: continue
                category.isVisible = (0 until category.preferenceCount)
                    .any { category.getPreference(it).isVisible }
            }
        }

        private data class ChoiceSpec(
            val key: String,
            val entriesRes: Int,
            val valuesRes: Int,
            val default: String,
        )

        private val choiceSpecs = listOf(
            ChoiceSpec(
                "DisplayImePolicy", R.array.ime_policy_keys, R.array.ime_policy_values, "1",
            ),
            ChoiceSpec(
                "AapVideoCodec", R.array.aap_video_codec_keys, R.array.aap_video_codec_values, "h264",
            ),
            ChoiceSpec(
                "AapMaxResolution",
                R.array.aap_max_resolution_keys,
                R.array.aap_max_resolution_values,
                "auto",
            ),
            ChoiceSpec(
                "AapVideoFps", R.array.aap_video_fps_keys, R.array.aap_video_fps_values, "auto",
            ),
            ChoiceSpec(
                "AapVideoBitrate",
                R.array.aap_video_bitrate_keys,
                R.array.aap_video_bitrate_values,
                "auto",
            ),
            ChoiceSpec(
                "AapVideoProfile",
                R.array.aap_video_profile_keys,
                R.array.aap_video_profile_values,
                "compat",
            ),
            ChoiceSpec(
                "AapIFrameInterval",
                R.array.aap_iframe_keys,
                R.array.aap_iframe_values,
                "1",
            ),
            ChoiceSpec(
                "AapDensitySource",
                R.array.aap_density_keys,
                R.array.aap_density_values,
                "density",
            ),
            ChoiceSpec(
                "AapAudioPacketMs",
                R.array.aap_audio_packet_keys,
                R.array.aap_audio_packet_values,
                "20",
            ),
            ChoiceSpec(
                "AapAudioGainDb",
                R.array.aap_audio_gain_keys,
                R.array.aap_audio_gain_values,
                "0",
            ),
            ChoiceSpec(
                "AapWirelessHandshake",
                R.array.aap_wireless_handshake_keys,
                R.array.aap_wireless_handshake_values,
                "auto",
            ),
        )

        private fun bindChoicePages() {
            // 本 ROM 上 ListPreference/AlertDialog 的单选列表点不动（对话框能弹出、
            // 外部点击能取消，但条目没有点击响应）。选项改由 [ChoiceActivity] 承载。
            choiceSpecs.forEach { spec ->
                val pref = findPreference<Preference>(spec.key) ?: return@forEach
                updateChoiceSummary(pref, spec)
                pref.setOnPreferenceClickListener {
                    val entries = resources.getStringArray(spec.entriesRes)
                    val values = resources.getStringArray(spec.valuesRes)
                    startActivity(
                        android.content.Intent(requireContext(), ChoiceActivity::class.java)
                            .putExtra(ChoiceActivity.EXTRA_KEY, spec.key)
                            .putExtra(ChoiceActivity.EXTRA_TITLE, pref.title)
                            .putStringArrayListExtra(ChoiceActivity.EXTRA_ENTRIES, ArrayList(entries.toList()))
                            .putStringArrayListExtra(ChoiceActivity.EXTRA_VALUES, ArrayList(values.toList()))
                            .putExtra(ChoiceActivity.EXTRA_DEFAULT, spec.default)
                    )
                    true
                }
            }
        }

        private fun refreshChoiceSummaries() {
            choiceSpecs.forEach { spec ->
                val pref = findPreference<Preference>(spec.key) ?: return@forEach
                updateChoiceSummary(pref, spec)
            }
        }

        private fun refreshShizukuSummary() {
            val pref = findPreference<Preference>("ShizukuAuthorize") ?: return
            pref.summary = buildString {
                append(ShizukuSupport.statusText())
                if (ShizukuCoreClient.service != null) {
                    append("；UserService 已连接")
                } else {
                    ShizukuCoreClient.lastError?.let { append("；$it") }
                }
            }
        }

        private fun refreshOverlaySummary() {
            val pref = findPreference<Preference>("OverlayAuthorize") ?: return
            val ctx = context ?: return
            val granted = runCatching { Settings.canDrawOverlays(ctx) }.getOrDefault(false)
            pref.summary = getString(
                if (granted) R.string.pref_overlay_summary_granted
                else R.string.pref_overlay_summary_missing
            )
        }

        /**
         * 悬浮窗授权：优先用 Shizuku 的 shell 身份执行 `appops set SYSTEM_ALERT_WINDOW allow`；
         * 执行后仍被 ROM 拦住（或 Shizuku 不可用）就跳到系统授权页。
         */
        private fun tryOverlayGrant(ctx: Context) {
            if (runCatching { Settings.canDrawOverlays(ctx) }.getOrDefault(false)) {
                toast(getString(R.string.pref_overlay_summary_granted))
                refreshOverlaySummary()
                return
            }
            val viaShizuku: () -> Unit = {
                io.github.nitsuya.template.bases.runIO {
                    val ok = runCatching {
                        val svc = ShizukuCoreClient.service ?: return@runCatching false
                        svc.testCode(ShizukuTestCode.overlayAllow(ctx.packageName))
                        true
                    }.getOrDefault(false)
                    io.github.nitsuya.template.bases.runMain {
                        val granted = runCatching { Settings.canDrawOverlays(ctx) }.getOrDefault(false)
                        refreshOverlaySummary()
                        if (granted) {
                            toast(getString(R.string.pref_overlay_granted_by_shizuku))
                        } else {
                            toast(
                                getString(
                                    if (ok) R.string.pref_overlay_shizuku_failed_system
                                    else R.string.pref_overlay_shizuku_unavailable
                                )
                            )
                            openOverlaySettings(ctx)
                        }
                    }
                }
            }
            if (ShizukuCoreClient.service != null) {
                viaShizuku()
            } else {
                ShizukuCoreClient.bindCore(ctx) { svc ->
                    if (svc != null) {
                        viaShizuku()
                    } else {
                        toast(getString(R.string.pref_overlay_shizuku_unavailable))
                        openOverlaySettings(ctx)
                    }
                }
            }
        }

        private fun openOverlaySettings(ctx: Context) {
            runCatching {
                startActivity(
                    android.content.Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:${ctx.packageName}"),
                    )
                )
            }.onFailure {
                toast("无法打开悬浮窗授权页：${it.javaClass.simpleName}")
            }
        }

        private fun toast(message: String) {
            if (!isAdded) return
            runCatching {
                Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
            }
        }

        private fun updateChoiceSummary(pref: Preference, spec: ChoiceSpec) {
            val entries = resources.getStringArray(spec.entriesRes)
            val values = resources.getStringArray(spec.valuesRes)
            val current = preferenceManager.sharedPreferences
                ?.getString(spec.key, spec.default) ?: spec.default
            val index = values.indexOf(current).takeIf { it >= 0 } ?: 0
            pref.summary = entries.getOrNull(index)
        }
    }
}
