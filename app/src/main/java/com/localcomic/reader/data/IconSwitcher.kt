package com.localcomic.reader.data

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

/**
 * 应用图标切换：每个图标对应一个 activity-alias，
 * 通过启用/禁用 alias 让桌面显示不同图标。
 */
object IconSwitcher {

    private const val PREFS = "library_prefs"
    private const val KEY_ICON_VARIANT = "icon_variant"
    private const val KEY_DEFAULT_MIGRATED = "icon_variant_default_v2"
    const val DEFAULT_VARIANT = 1

    val VARIANTS = (1..11).toList()

    fun current(context: Context): Int {
        val value = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_ICON_VARIANT, DEFAULT_VARIANT)
        return value.coerceIn(1, 11)
    }

    fun componentName(packageName: String, variant: Int): ComponentName =
        ComponentName(packageName, "$packageName.ui.LibraryAlias%02d".format(variant))

    /** 只记录选择，不立即修改 alias；真正切换在下次启动时由 [ensureApplied] 完成。 */
    fun select(context: Context, variant: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_ICON_VARIANT, variant.coerceIn(1, 11))
            .apply()
    }

    /** 立即切换 alias 并持久化选择，返回是否成功。 */
    fun applyNow(context: Context, variant: Int): Boolean = apply(context, variant)

    /** 先禁用其他图标再启用目标图标，避免桌面上同时出现两个入口。 */
    private fun apply(context: Context, variant: Int): Boolean {
        val target = variant.coerceIn(1, 11)
        return try {
            val manager = context.packageManager
            val packageName = context.packageName
            val targetComponent = componentName(packageName, target)
            if (manager.getComponentEnabledSetting(targetComponent) !=
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            ) {
                VARIANTS.filter { it != target }.forEach { other ->
                    val component = componentName(packageName, other)
                    if (manager.getComponentEnabledSetting(component) !=
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                    ) {
                        manager.setComponentEnabledSetting(
                            component,
                            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                            PackageManager.DONT_KILL_APP
                        )
                    }
                }
                manager.setComponentEnabledSetting(
                    targetComponent,
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP
                )
            }
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_ICON_VARIANT, target)
                .apply()
            true
        } catch (t: Throwable) {
            false
        }
    }

    /** 启动时校正 alias 状态（例如恢复备份或系统重置后）。 */
    fun ensureApplied(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // 首次运行本版本时把默认图标对齐到 1.jpg（旧版本默认值为 11）。
        if (!prefs.getBoolean(KEY_DEFAULT_MIGRATED, false)) {
            prefs.edit()
                .putInt(KEY_ICON_VARIANT, DEFAULT_VARIANT)
                .putBoolean(KEY_DEFAULT_MIGRATED, true)
                .apply()
        }
        apply(context, current(context))
    }
}
