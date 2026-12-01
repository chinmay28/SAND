package com.sandvault.app.core

/** What happens when the person flips the app between its two modes in Settings. */
sealed interface ModeChange {
    /** Nothing stands in the way: save the new mode. */
    data object Apply : ModeChange

    /** The vault cannot run here: this build or this processor has no server. */
    data object Unavailable : ModeChange

    /**
     * Thin client with no usable server address yet. The mode is still
     * saved — the other mode's settings are kept either way — but the
     * address has to be asked for before the app can open anything.
     */
    data object NeedsAddress : ModeChange
}

/**
 * What one tap on **Switch** (the strip above the vault, or the launcher
 * shortcut) does. Unlike the switch in Settings, nothing is saved until the
 * other mode can actually open: a switch that needs an address asks for one
 * first, and backing out of that leaves the app exactly where it was.
 */
sealed interface QuickSwitch {
    /** Save [to] as the mode and reopen in it. */
    data class Apply(val to: AppMode) : QuickSwitch

    /** To a server, but none is remembered: show the address screen, save nothing yet. */
    data object AskAddress : QuickSwitch

    /** To the phone, which cannot run the vault: there is no switch to offer. */
    data object Unavailable : QuickSwitch
}

/** A mode as the strip and the launcher shortcut name it. */
sealed interface ModeLabel {
    /** "On this phone" / "Switch to this phone". */
    data object Phone : ModeLabel

    /** A server, by its host (and port, when it is not one a person leaves out). */
    data class Server(val name: String) : ModeLabel

    /** A server not chosen yet: "Switch to a server". */
    data object AnyServer : ModeLabel
}

/**
 * The decisions behind switching modes, kept here so they are the same
 * wherever a switch is offered — Settings, the strip, the launcher — and
 * can be tested without Android.
 */
object ModeSwitch {
    fun check(target: AppMode, config: AppConfig, canRunHere: Boolean): ModeChange = when (target) {
        AppMode.ON_PHONE -> if (canRunHere) ModeChange.Apply else ModeChange.Unavailable
        AppMode.REMOTE -> if (Origin.parse(config.serverAddress).isSuccess) ModeChange.Apply else ModeChange.NeedsAddress
    }

    /** The mode a switch goes to. An app with no mode yet is treated as a thin client. */
    fun other(current: AppMode?): AppMode =
        if (current == AppMode.ON_PHONE) AppMode.REMOTE else AppMode.ON_PHONE

    /** What one tap on Switch does from [config]. */
    fun toggle(config: AppConfig, canRunHere: Boolean): QuickSwitch {
        val target = other(config.mode)
        return when (check(target, config, canRunHere)) {
            ModeChange.Apply -> QuickSwitch.Apply(target)
            ModeChange.NeedsAddress -> QuickSwitch.AskAddress
            ModeChange.Unavailable -> QuickSwitch.Unavailable
        }
    }

    /** Whether a Switch should be offered at all from [config]. */
    fun offered(config: AppConfig, canRunHere: Boolean): Boolean =
        toggle(config, canRunHere) != QuickSwitch.Unavailable

    /** The mode the app is in, as the strip shows it. */
    fun current(config: AppConfig): ModeLabel = label(config.mode ?: AppMode.REMOTE, config)

    /** The mode a switch would go to, as the shortcut names it; null when there is none. */
    fun target(config: AppConfig, canRunHere: Boolean): ModeLabel? =
        if (offered(config, canRunHere)) label(other(config.mode), config) else null

    private fun label(mode: AppMode, config: AppConfig): ModeLabel = when (mode) {
        AppMode.ON_PHONE -> ModeLabel.Phone
        AppMode.REMOTE -> serverName(config.serverAddress)?.let { ModeLabel.Server(it) } ?: ModeLabel.AnyServer
    }

    /**
     * A server's short name: its host, plus the port only when it is not the
     * one its scheme or SAND implies — "pi.local", "vault.example.com",
     * "192.168.1.20:9000". Null when [address] is not an address.
     */
    fun serverName(address: String): String? {
        val o = Origin.parse(address).getOrNull() ?: return null
        val host = if (o.host.contains(':')) "[${o.host}]" else o.host
        val implied = o.port == Origin.SAND_DEFAULT_PORT || o.port == (if (o.secure) 443 else 80)
        return if (implied) host else "$host:${o.port}"
    }
}
