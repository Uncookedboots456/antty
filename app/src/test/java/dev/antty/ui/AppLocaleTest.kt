package dev.antty.ui

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

class AppLocaleTest {
    private fun r(s: String, tag: String) = AppLocale.resolveTag(s, Locale.forLanguageTag(tag))

    @Test fun explicitSettingWins() {
        assertEquals("en", r("en", "zh-TW"))
        assertEquals("zh-Hans", r("zh-Hans", "en-US"))
        assertEquals("zh-Hant", r("zh-Hant", "en-US"))
    }

    @Test fun systemChineseVariants() {
        assertEquals("zh-Hans", r("system", "zh-CN"))
        assertEquals("zh-Hans", r("system", "zh-SG"))
        assertEquals("zh-Hans", r("system", "zh"))
        assertEquals("zh-Hant", r("system", "zh-TW"))
        assertEquals("zh-Hant", r("system", "zh-HK"))
        assertEquals("zh-Hant", r("system", "zh-MO"))
        assertEquals("zh-Hant", r("system", "zh-Hant"))
        assertEquals("zh-Hant", r("system", "zh-Hant-CN"))
        assertEquals("zh-Hans", r("system", "zh-Hans-HK"))
    }

    @Test fun systemOthersAreEnglish() {
        assertEquals("en", r("system", "en-US"))
        assertEquals("en", r("system", "ja-JP"))
        assertEquals("en", r("bogus", "fr"))
    }
}
