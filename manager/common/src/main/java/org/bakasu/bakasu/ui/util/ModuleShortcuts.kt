package org.bakasu.bakasu.ui.util

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat

// Module shortcut helpers shared by the launcher icon switch in SettingsPlatformRepository and the
// shortcut code of the mobile app.

// ShortcutInfo.DISABLED_REASON_APP_CHANGED (API 28): the system disabled the shortcut because its
// launcher activity stopped being a main activity. Shortcuts the app disabled itself keep theirs.
private const val DISABLED_REASON_APP_CHANGED = 2

/**
 * Builds a shortcut intent that names no component.
 *
 * The alternative icon is an activity-alias, and switching icons disables one of
 * MainActivity and MainActivityAlias. Both declare the same ksu://action and ksu://webui
 * filters, so an intent limited to this package resolves to whichever one is enabled when
 * the shortcut is tapped.
 */
fun shortcutIntent(context: Context, uri: Uri, flags: Int): Intent = Intent(Intent.ACTION_VIEW, uri).apply {
    setPackage(context.packageName)
    addFlags(flags)
}

fun isModuleShortcutId(id: String): Boolean = id.startsWith("module_action_") || id.startsWith("module_webui_")

/** True when the system, not the app, disabled the shortcut after a launcher activity switch. */
fun disabledByActivitySwitch(enabled: Boolean, disabledReason: Int): Boolean = !enabled && disabledReason == DISABLED_REASON_APP_CHANGED

/**
 * Points every module shortcut at [launcher] and drops the fixed component older builds put in
 * the intent.
 *
 * The system disables a dynamic shortcut whose activity stops being a main activity, so an icon
 * switch must move the shortcuts to the new launcher activity while both are still enabled
 * (call between enabling the new one and disabling the old one). Shortcuts the system already
 * disabled after an earlier switch are enabled again; ones the app disabled stay disabled.
 */
fun retargetModuleShortcuts(context: Context, launcher: ComponentName) {
    try {
        val all = ShortcutManagerCompat.getShortcuts(
            context,
            ShortcutManagerCompat.FLAG_MATCH_PINNED or ShortcutManagerCompat.FLAG_MATCH_DYNAMIC,
        ).filter { isModuleShortcutId(it.id) }.distinctBy { it.id }
        val revive = all.filter { disabledByActivitySwitch(it.isEnabled, it.disabledReason) }
        val update = all.filter { info ->
            val data = info.intent.data
            data != null && (info.activity != launcher || info.intent.component != null || info in revive)
        }.map { info ->
            val old = info.intent
            // unset fields (icon) keep their stored value: updateShortcuts copies non-null fields only
            ShortcutInfoCompat.Builder(context, info.id)
                .setShortLabel(info.shortLabel)
                .setActivity(launcher)
                .setIntent(shortcutIntent(context, old.data!!, old.flags))
                .build()
        }
        if (revive.isNotEmpty()) ShortcutManagerCompat.enableShortcuts(context, revive)
        val updated = update.isEmpty() || ShortcutManagerCompat.updateShortcuts(context, update)
        Log.d("ModuleShortcut", "retargetModuleShortcuts: revived=${revive.size}, updated=${update.size}/$updated")
    } catch (t: Throwable) {
        Log.w("ModuleShortcut", "retargetModuleShortcuts: ${t.message}", t)
    }
}
