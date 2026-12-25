package dev.antty.ui.settings

import android.content.Intent
import android.net.Uri
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.Toast
import dev.antty.R
import dev.antty.ui.Icon
import dev.antty.ui.Palette
import dev.antty.ui.UiType
import dev.antty.ui.dp

/** 代码仓库（公开，GPLv3） */
internal const val REPO_URL = "https://github.com/Uncookedboots456/antty"

/** 关于：名字、版本、代码仓库、许可证。X 主页以后补（2026-12-21 用户定先留空）。 */
internal fun SettingsActivity.buildAbout(body: LinearLayout) {
    val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "?"
    val head = column().apply {
        gravity = Gravity.CENTER_HORIZONTAL
        addView(text("antty", 28f, Palette.TEXT).apply { typeface = UiType.weight(600) }, lp(WRAP, WRAP))
        addView(text(getString(R.string.about_version, version), 14f, Palette.TEXT_3), lp(WRAP, WRAP, top = dp(4)))
    }
    body.addView(head, lp(MATCH, WRAP, top = dp(24), bottom = dp(12)))

    group(body).let { g ->
        addRow(g, row(getString(R.string.about_repo), icon = Icon.Kind.CODE, value = "GitHub",
            key = "row:about_repo") { openUrl(REPO_URL) })
        addRow(g, row(getString(R.string.about_license), icon = Icon.Kind.FILE, value = "GPL-3.0",
            key = "row:about_license") { openUrl("$REPO_URL/blob/main/LICENSE") })
        addRow(g, row(getString(R.string.about_roadmap), icon = Icon.Kind.LAYOUT, value = "GitHub",
            key = "row:about_roadmap") { openUrl("$REPO_URL#roadmap") })
    }
}

private fun SettingsActivity.openUrl(url: String) {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)
    runCatching { startActivity(intent) }.onFailure {
        Toast.makeText(this, getString(R.string.main_link_no_app), Toast.LENGTH_SHORT).show()
    }
}
