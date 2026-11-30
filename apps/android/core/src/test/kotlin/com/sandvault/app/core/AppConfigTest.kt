package com.sandvault.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppConfigTest {
    @Test
    fun unconfiguredHasNoOrigin() {
        assertFalse(AppConfig().configured)
        assertTrue(AppConfig().origin().isFailure)
    }

    @Test
    fun remoteOpensTheTypedServer() {
        val c = AppConfig(mode = AppMode.REMOTE, serverAddress = "pi.local")
        assertEquals("http://pi.local:8123", c.origin().getOrThrow().toString())
        assertTrue(AppConfig(mode = AppMode.REMOTE, serverAddress = "").origin().isFailure)
    }

    @Test
    fun onPhoneHasNoWebAddressButKeepsTheServers() {
        val c = AppConfig(mode = AppMode.ON_PHONE, serverAddress = "pi.local")
        assertTrue(c.origin().isFailure)
        assertEquals("http://pi.local:8123", c.serverLabel())
        assertNull(AppConfig(mode = AppMode.ON_PHONE).serverLabel())
    }
}
