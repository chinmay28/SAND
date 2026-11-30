package com.sandvault.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.sandvault.app.core.AppMode
import com.sandvault.app.core.ModeChange
import com.sandvault.app.core.ModeSwitch
import com.sandvault.app.phone.PhoneActivity

/** The launcher's long-press switch, labelled for where it goes from the current mode. */
object Shortcuts {
    private const val ID = "switch_mode"

    fun update(context: Context) {
        val config = ConfigStore(context).load()
        if (!config.configured) return
        val label = ModeSwitch.label(config).let { if (it.length > 25) "Use the server" else it }
        val shortcut = ShortcutInfoCompat.Builder(context, ID)
            .setShortLabel(if (ModeSwitch.other(config) == AppMode.ON_PHONE) "Switch to phone" else "Switch to server")
            .setLongLabel(label)
            .setIcon(IconCompat.createWithResource(context, R.mipmap.ic_launcher))
            .setIntent(Intent(context, SwitchModeActivity::class.java).setAction(Intent.ACTION_VIEW))
            .build()
        runCatching { ShortcutManagerCompat.pushDynamicShortcut(context, shortcut) }
    }
}

/**
 * The shortcut's target: flips the mode through [ModeSwitch] and opens the
 * other one. Nothing is moved or deleted; with no server address yet it asks
 * for one, and Back from there leaves the phone mode as it was.
 */
class SwitchModeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val store = ConfigStore(this)
        val config = store.load()
        if (!config.configured) {
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            return
        }
        when (val change = ModeSwitch.check(ModeSwitch.other(config), config)) {
            is ModeChange.Apply -> {
                store.save(change.config)
                Shortcuts.update(this)
                val target = if (change.config.mode == AppMode.ON_PHONE) PhoneActivity.open(this) else Intent(this, MainActivity::class.java)
                startActivity(target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            }
            ModeChange.NeedsAddress -> startActivity(SetupActivity.askForServer(this).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            ModeChange.Same -> startActivity(Intent(this, MainActivity::class.java))
        }
        finish()
    }
}
