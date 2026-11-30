package com.sandvault.app.core

/** How the app reaches a vault. */
enum class AppMode {
    /** A thin client: the vault runs on another machine, and the app shows its web interface. */
    REMOTE,

    /** The vault runs here, in the app's own native code (`core/vault`): no server, no web view. */
    ON_PHONE,
}

/**
 * Everything the person chose in Settings.
 *
 * Both modes' settings are kept side by side, so switching back and forth
 * keeps the server's address and the phone's vault rather than starting over.
 */
data class AppConfig(
    /** Null until the first-run screen has been answered. */
    val mode: AppMode? = null,

    /** REMOTE: the server, as typed; [Origin.parse] reads it. */
    val serverAddress: String = "",

    /**
     * ON_PHONE: the name this phone writes the vault's index under, which
     * the other machines list it as. Blank means the phone's own name.
     */
    val machineName: String = "",
) {
    val configured: Boolean get() = mode != null

    /** REMOTE: the origin the web view opens, or a reason it has none. */
    fun origin(): Result<Origin> = when (mode) {
        null -> Result.failure(IllegalStateException("Choose how to reach a vault first."))
        AppMode.REMOTE -> Origin.parse(serverAddress)
        AppMode.ON_PHONE -> Result.failure(IllegalStateException("The vault on this phone has no web address."))
    }

    /** The server's address as the switch names it ("Use pi.local"), or null when none is set. */
    fun serverLabel(): String? = Origin.parse(serverAddress).getOrNull()?.toString()
}
