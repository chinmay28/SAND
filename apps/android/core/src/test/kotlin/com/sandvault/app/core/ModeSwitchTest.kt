package com.sandvault.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModeSwitchTest {
    private val phoneWithServer = AppConfig(mode = AppMode.ON_PHONE, serverAddress = "pi.local", machineName = "pocket")
    private val phoneNoServer = AppConfig(mode = AppMode.ON_PHONE, serverAddress = "")

    @Test
    fun toThePhoneAlwaysApplies() {
        val remote = AppConfig(mode = AppMode.REMOTE, serverAddress = "pi.local")
        assertEquals(ModeChange.Apply(remote.copy(mode = AppMode.ON_PHONE)), ModeSwitch.check(AppMode.ON_PHONE, remote))
    }

    @Test
    fun toAKnownServerKeepsThePhonesSettings() {
        val change = ModeSwitch.check(AppMode.REMOTE, phoneWithServer)
        assertEquals(ModeChange.Apply(phoneWithServer.copy(mode = AppMode.REMOTE)), change)
        assertEquals("pocket", (change as ModeChange.Apply).config.machineName)
    }

    @Test
    fun toAServerWithoutAnAddressAsksAndSavesNothing() {
        assertEquals(ModeChange.NeedsAddress, ModeSwitch.check(AppMode.REMOTE, phoneNoServer))
        assertEquals(ModeChange.NeedsAddress, ModeSwitch.check(AppMode.REMOTE, phoneNoServer.copy(serverAddress = "   ")))
        val saved = ModeSwitch.withServer(phoneNoServer, "192.168.1.20").getOrThrow()
        assertEquals(AppMode.REMOTE, saved.mode)
        assertEquals("http://192.168.1.20:8123", saved.serverAddress)
        assertTrue(ModeSwitch.withServer(phoneNoServer, "").isFailure)
    }

    @Test
    fun sameModeIsNoChange() {
        assertEquals(ModeChange.Same, ModeSwitch.check(AppMode.ON_PHONE, phoneWithServer))
    }

    @Test
    fun theSwitchAndTheBadgeNameWhereTheyGo() {
        assertEquals("Use the server at http://pi.local:8123", ModeSwitch.label(phoneWithServer))
        assertEquals("Use a server", ModeSwitch.label(phoneNoServer))
        assertEquals("Switch to this phone", ModeSwitch.label(phoneWithServer.copy(mode = AppMode.REMOTE)))
        assertEquals("On this phone · pocket", ModeSwitch.badge(phoneWithServer, "pocket"))
        assertEquals("http://pi.local:8123", ModeSwitch.badge(phoneWithServer.copy(mode = AppMode.REMOTE), "pocket"))
        assertEquals(AppMode.REMOTE, ModeSwitch.other(phoneWithServer))
    }
}
