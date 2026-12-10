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
 * 使用 AppCompat 的 per-app locale：Android 13+ 走系统 LocaleManager，
 * 低版本由 AppCompat 持久化并通过 attachBaseContext 应用。
 */
object AppLanguage {
    const val ZH = "zh"
    const val EN = "en"

    fun normalize(tag: String?): String = when (tag?.trim()?.lowercase(java.util.Locale.ROOT)) {
        EN, "en-us", "en-gb" -> EN
        else -> ZH
    }

    /** 当前生效的 App 语言；空值表示尚未设置。 */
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
        val current = current()
        if (current == normalized) return
        runCatching {
            AppCompatDelegate.setApplicationLocales(
                LocaleListCompat.forLanguageTags(normalized),
            )
        }
    }

    fun applyFromConfig(context: Context) {
        val prefs = SharedPreferencesAccess.openForHooks(context, AADisplayConfig.ConfigName)
        apply(AADisplayConfig.AppLanguage.get(prefs) ?: ZH)
    }
}
