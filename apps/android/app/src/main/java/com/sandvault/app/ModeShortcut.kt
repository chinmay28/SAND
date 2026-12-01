package com.sandvault.app

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import com.sandvault.app.core.AppConfig
import com.sandvault.app.core.ModeLabel
import com.sandvault.app.core.ModeSwitch

/**
 * The launcher's "Switch to …" shortcut (long-press the icon), beside the
 * static Settings one. Its label names the mode a tap goes to, so it is
 * rewritten whenever the mode or the remembered server changes; where
 * there is no switch to offer, it is taken away.
 */
object ModeShortcut {
    const val ACTION_SWITCH = "com.sandvault.app.SWITCH_MODE"
    private const val ID = "switch_mode"

    fun publish(context: Context, config: AppConfig) {
        val sm = context.getSystemService(ShortcutManager::class.java) ?: return
        val target = ModeSwitch.target(config, LocalServer.available(context))
        runCatching {
            if (target == null || !config.configured) {
                sm.removeDynamicShortcuts(listOf(ID))
                return
            }
            val intent = Intent(context, MainActivity::class.java)
                .setAction(ACTION_SWITCH)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            val info = ShortcutInfo.Builder(context, ID)
                .setShortLabel(context.getString(if (target == ModeLabel.Phone) R.string.switch_short_phone else R.string.switch_short_server))
                .setLongLabel(switchLabel(context, target))
                .setIcon(Icon.createWithResource(context, R.mipmap.ic_launcher))
                .setIntent(intent)
                .build()
            sm.dynamicShortcuts = listOf(info)
        }
    }

    /** "Switch to this phone" / "Switch to pi.local" / "Switch to a server". */
    fun switchLabel(context: Context, target: ModeLabel): String = when (target) {
        ModeLabel.Phone -> context.getString(R.string.switch_to_phone)
        is ModeLabel.Server -> context.getString(R.string.switch_to_server, target.name)
        ModeLabel.AnyServer -> context.getString(R.string.switch_to_any_server)
    }

    /** "On this phone" / "pi.local": where the app is now. */
    fun hereLabel(context: Context, here: ModeLabel): String = when (here) {
        ModeLabel.Phone -> context.getString(R.string.mode_here_phone)
        is ModeLabel.Server -> here.name
        ModeLabel.AnyServer -> context.getString(R.string.mode_here_no_server)
    }
}
