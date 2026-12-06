package com.dkapp

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import com.dkapp.ui.AppIconPreview

data class AppIconSpec(
    val key: String,
    val aliasRelativeName: String,
    val zhName: String,
    val enName: String
)

/**
 * 纯 Kotlin 7 款丹麦风桌面图标目录与无空窗切换计划生成器（可直接运行 JVM 单测）。
 */
object AppIconCatalog {
    const val DEFAULT_KEY = "MERMAID"

    val entries: List<AppIconSpec> = listOf(
        AppIconSpec(
            key = "MERMAID",
            aliasRelativeName = ".icon.IconMermaidAlias",
            zhName = "美人鱼铜像声环",
            enName = "Mermaid"
        ),
        AppIconSpec(
            key = "GUARD",
            aliasRelativeName = ".icon.IconGuardAlias",
            zhName = "皇家卫兵熊皮帽",
            enName = "Royal Guard"
        ),
        AppIconSpec(
            key = "ANDERSEN",
            aliasRelativeName = ".icon.IconAndersenAlias",
            zhName = "安徒生折纸羽毛笔",
            enName = "Andersen"
        ),
        AppIconSpec(
            key = "PH_LAMP",
            aliasRelativeName = ".icon.IconPhAlias",
            zhName = "PH 经典吊灯",
            enName = "PH Lamp"
        ),
        AppIconSpec(
            key = "NYHAVN",
            aliasRelativeName = ".icon.IconNyhavnAlias",
            zhName = "新港彩色运河",
            enName = "Nyhavn"
        ),
        AppIconSpec(
            key = "SWAN",
            aliasRelativeName = ".icon.IconSwanAlias",
            zhName = "丹麦国鸟天鹅",
            enName = "Mute Swan"
        ),
        AppIconSpec(
            key = "VIKING",
            aliasRelativeName = ".icon.IconVikingAlias",
            zhName = "维京声浪红帆",
            enName = "Viking Sail"
        )
    )

    fun normalizeKey(raw: String?): String {
        val candidate = raw?.trim()?.uppercase().orEmpty()
        return if (entries.any { it.key == candidate }) candidate else DEFAULT_KEY
    }

    fun specFor(raw: String?): AppIconSpec {
        val norm = normalizeKey(raw)
        return entries.first { it.key == norm }
    }

    /**
     * 生成无空窗切换操作序列：
     * 第 0 项必然是先启用目标 Alias (`true`)，随后再依次禁用其余 6 个 Alias (`false`)，
     * 确保任何瞬间 `getLaunchIntentForPackage` 都不会返回 null。
     */
    fun buildSwitchPlan(packageName: String, targetKey: String?): List<Pair<String, Boolean>> {
        val target = specFor(targetKey)
        val result = ArrayList<Pair<String, Boolean>>(entries.size)
        result += "$packageName${target.aliasRelativeName}" to true
        entries.forEach { spec ->
            if (spec.key != target.key) {
                result += "$packageName${spec.aliasRelativeName}" to false
            }
        }
        return result
    }
}

object AppIconManager {

    val previews: List<AppIconPreview> by lazy {
        listOf(
            AppIconPreview("MERMAID", "美人鱼铜像声环", "Mermaid", R.drawable.ic_icon_mermaid_bg, R.drawable.ic_icon_mermaid_fg),
            AppIconPreview("GUARD", "皇家卫兵熊皮帽", "Royal Guard", R.drawable.ic_icon_guard_bg, R.drawable.ic_icon_guard_fg),
            AppIconPreview("ANDERSEN", "安徒生折纸羽毛笔", "Andersen", R.drawable.ic_icon_andersen_bg, R.drawable.ic_icon_andersen_fg),
            AppIconPreview("PH_LAMP", "PH 经典吊灯", "PH Lamp", R.drawable.ic_icon_ph_bg, R.drawable.ic_icon_ph_fg),
            AppIconPreview("NYHAVN", "新港彩色运河", "Nyhavn", R.drawable.ic_icon_nyhavn_bg, R.drawable.ic_icon_nyhavn_fg),
            AppIconPreview("SWAN", "丹麦国鸟天鹅", "Mute Swan", R.drawable.ic_icon_swan_bg, R.drawable.ic_icon_swan_fg),
            AppIconPreview("VIKING", "维京声浪红帆", "Viking Sail", R.drawable.ic_icon_viking_bg, R.drawable.ic_icon_viking_fg)
        )
    }

    fun applyIcon(context: Context, rawKey: String?): String {
        val target = AppIconCatalog.specFor(rawKey)
        val pm = context.applicationContext.packageManager
        val pkg = context.packageName
        val plan = AppIconCatalog.buildSwitchPlan(pkg, target.key)
        for ((className, enable) in plan) {
            val component = ComponentName(pkg, className)
            val desired = if (enable) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            if (pm.getComponentEnabledSetting(component) != desired) {
                pm.setComponentEnabledSetting(component, desired, PackageManager.DONT_KILL_APP)
            }
        }
        return target.key
    }
}
