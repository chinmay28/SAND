package com.sandvault.app.core

/** What a phone gets called when the person has not named it. */
object MachineName {
    /**
     * A name from the phone's own: the name the person gave the device, else
     * its maker and model ("Pixel 9"), else "phone". Reduced to what reads
     * well in a list and travels in an environment variable.
     */
    fun of(deviceName: String?, manufacturer: String?, model: String?): String {
        val chosen = deviceName?.takeIf { it.isNotBlank() }
            ?: listOfNotNull(manufacturer?.takeIf { it.isNotBlank() }, model?.takeIf { it.isNotBlank() })
                .let { parts ->
                    // "Google Pixel 9" reads oddly when the model already says it.
                    if (parts.size == 2 && parts[1].startsWith(parts[0], ignoreCase = true)) parts[1] else parts.joinToString(" ")
                }
                .takeIf { it.isNotBlank() }
            ?: "phone"
        val cleaned = chosen.filter { !it.isISOControl() }.trim().replace(Regex("\\s+"), " ")
        return cleaned.take(48).ifBlank { "phone" }
    }
}
