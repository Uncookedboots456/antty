package dev.antty.ui

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import dev.antty.session.SessionManager
import java.util.Locale

/**
 * 界面语言（English / 简体中文 / 繁體中文，见 architecture.md 第 3 节）。
 *
 * - Android 13+：交给系统的 LocaleManager，系统会自己重建 Activity。
 * - Android 10–12：Activity 和 Service 在 attachBaseContext 里用 [wrap] 套一层选定语言的 Context，换语言后界面自己 recreate。
 * 取字符串的代码别缓存翻译后的值（顶层 val / object 初始化里会冻结在旧语言）。
 */
object AppLocale {
    const val EN = "en"
    const val ZH_HANS = "zh-Hans"
    const val ZH_HANT = "zh-Hant"

    /** 把设置值（system / en / zh-Hans / zh-Hant）换成实际语言标签；纯函数。 */
    fun resolveTag(setting: String, system: Locale): String = when (setting) {
        EN -> EN
        ZH_HANS -> ZH_HANS
        ZH_HANT -> ZH_HANT
        else -> if (system.language == "zh") {
            val region = system.country
            if (system.script == "Hant" || (system.script != "Hans" && region in HANT_REGIONS)) ZH_HANT else ZH_HANS
        } else EN
    }

    private val HANT_REGIONS = setOf("TW", "HK", "MO")

    /** 当前实际使用的语言标签：en / zh-Hans / zh-Hant。 */
    fun effectiveTag(context: Context): String {
        val setting = SessionManager.get(context.applicationContext).settings.settings.value.appearance.language
        return resolveTag(setting, systemLocale(context))
    }

    /** 低版本用：按设置套上语言；跟随系统（或 API 33+）时原样返回。 */
    fun wrap(base: Context): Context {
        if (Build.VERSION.SDK_INT >= 33) return base
        val setting = SessionManager.get(base.applicationContext ?: base).settings.settings.value.appearance.language
        return wrap(base, setting)
    }

    /** 纯包装：显式传入语言设置，不反向读取 [SessionManager]（避免构造期递归）。 */
    fun wrap(base: Context, setting: String): Context {
        if (Build.VERSION.SDK_INT >= 33 || setting == "system") return base
        val tag = resolveTag(setting, Locale.getDefault())
        val locale = Locale.forLanguageTag(tag)
        val config = Configuration(base.resources.configuration)
        config.setLocales(LocaleList(locale))
        return base.createConfigurationContext(config)
    }

    /** 设置里的语言变了：API 33+ 交给系统（system 时清空列表）；低版本什么也不做，界面自己 recreate。 */
    fun apply(context: Context, setting: String) {
        if (Build.VERSION.SDK_INT < 33) return
        val lm = context.applicationContext.getSystemService(LocaleManager::class.java) ?: return
        val list = if (setting == "system") LocaleList.getEmptyLocaleList()
        else LocaleList(Locale.forLanguageTag(resolveTag(setting, Locale.getDefault())))
        if (lm.applicationLocales != list) lm.applicationLocales = list
    }

    /** 给 Service、通知等非界面代码取字符串用：`AppLocale.localized(ctx, lang).getString(R.string.x)`。 */
    fun localized(context: Context, setting: String): Context = wrap(context.applicationContext ?: context, setting)

    /** 给已有 [SessionManager] 的非界面代码用；不要在 [SessionManager] 构造期调用。 */
    fun localized(context: Context): Context = wrap(context.applicationContext ?: context)

    private fun systemLocale(context: Context): Locale =
        // 系统语言：API 33+ 的资源配置已含应用语言，所以取系统配置
        android.content.res.Resources.getSystem().configuration.locales.get(0) ?: Locale.getDefault()
}
