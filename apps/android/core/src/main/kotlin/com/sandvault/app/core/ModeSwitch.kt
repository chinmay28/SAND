package com.sandvault.app.core

/** What happens when the person flips the app between its two modes. */
sealed interface ModeChange {
    /** Nothing stands in the way: save the new mode and open it. */
    data class Apply(val config: AppConfig) : ModeChange

    /**
     * To a server, with no usable address yet. Nothing is saved: the address
     * is asked for, and only a Continue there switches. Backing out leaves the
     * phone mode exactly as it was.
     */
    data object NeedsAddress : ModeChange

    /** Already there. */
    data object Same : ModeChange
}

/**
 * The one decision behind every mode switch — the app bar's, Settings',
 * the launcher shortcut's — kept here so it is the same wherever it is
 * offered. A switch never deletes or moves anything: the phone's vault file
 * and the server's address both stay where they are.
 */
object ModeSwitch {
    fun check(target: AppMode, config: AppConfig): ModeChange = when {
        config.mode == target -> ModeChange.Same
        target == AppMode.ON_PHONE -> ModeChange.Apply(config.copy(mode = AppMode.ON_PHONE))
        Origin.parse(config.serverAddress).isSuccess -> ModeChange.Apply(config.copy(mode = AppMode.REMOTE))
        else -> ModeChange.NeedsAddress
    }

    /** The other mode, for a one-tap switch. */
    fun other(config: AppConfig): AppMode = if (config.mode == AppMode.REMOTE) AppMode.ON_PHONE else AppMode.REMOTE

    /**
     * Saving the address screen: the server becomes the mode, the address is
     * remembered; the phone's settings are untouched.
     */
    fun withServer(config: AppConfig, typed: String): Result<AppConfig> =
        Origin.parse(typed).map { config.copy(mode = AppMode.REMOTE, serverAddress = it.toString()) }

    /** What the switch says, so every place that offers it says the same. */
    fun label(config: AppConfig): String = when (other(config)) {
        AppMode.ON_PHONE -> "Switch to this phone"
        AppMode.REMOTE -> config.serverLabel()?.let { "Use the server at $it" } ?: "Use a server"
    }

    /** The current mode, as the screen's subtitle shows it. */
    fun badge(config: AppConfig, machine: String): String = when (config.mode) {
        AppMode.ON_PHONE -> "On this phone · $machine"
        AppMode.REMOTE -> config.serverLabel() ?: "Server"
        null -> ""
    }
}
