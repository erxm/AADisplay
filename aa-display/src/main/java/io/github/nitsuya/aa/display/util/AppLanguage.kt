package io.github.nitsuya.aa.display.util

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat

/**
 * App 界面语言。
 *
 * 只影响模块 App 自己的 Activity/Preference 文案，不进入 hook 进程，也不影响
 * AAP / Android Auto 协议、日志和车机行为。当前只提供中文和英文。
 *
 * 默认跟随系统：系统语言是中文或英文时使用对应资源；其他语言回落到中文。
 * 使用 AppCompat 的 per-app locale：Android 13+ 走系统 LocaleManager，
 * 低版本由 AppCompat 持久化并通过 attachBaseContext 应用。
 */
object AppLanguage {
    const val SYSTEM = "system"
    const val ZH = "zh"
    const val EN = "en"

    fun normalize(tag: String?): String = when (tag?.trim()?.lowercase(java.util.Locale.ROOT)) {
        EN, "en-us", "en-gb" -> EN
        ZH, "zh-cn", "zh-hans", "zh-hans-cn", "zh-sg" -> ZH
        else -> SYSTEM
    }

    /** 当前 App 显式设置的语言；空值表示跟随系统。 */
    fun current(): String {
        val tags = AppCompatDelegate.getApplicationLocales().toLanguageTags()
        return when {
            tags.startsWith(EN) -> EN
            tags.startsWith(ZH) -> ZH
            else -> ""
        }
    }

    fun apply(tag: String) {
        val normalized = normalize(tag)
        runCatching {
            if (normalized == SYSTEM) {
                // 清掉 per-app override，让系统语言生效。系统语言不是 zh/en 时，
                // Android 会回落到默认 values/（中文）。
                if (AppCompatDelegate.getApplicationLocales().toLanguageTags().isNotBlank()) {
                    AppCompatDelegate.setApplicationLocales(LocaleListCompat.getEmptyLocaleList())
                }
            } else {
                if (current() == normalized) return
                AppCompatDelegate.setApplicationLocales(
                    LocaleListCompat.forLanguageTags(normalized),
                )
            }
        }
    }

    fun applyFromConfig(context: Context) {
        val prefs = SharedPreferencesAccess.openForHooks(context, AADisplayConfig.ConfigName)
        apply(AADisplayConfig.AppLanguage.get(prefs) ?: SYSTEM)
    }
}
