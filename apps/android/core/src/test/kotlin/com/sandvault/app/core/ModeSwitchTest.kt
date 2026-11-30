package com.sandvault.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModeSwitchTest {
    private val withServer = AppConfig(mode = AppMode.ON_PHONE, serverAddress = "pi.local")
    private val noServer = AppConfig(mode = AppMode.ON_PHONE, serverAddress = "")

    @Test
    fun onPhoneNeedsAServerInTheBuild() {
        assertEquals(ModeChange.Apply, ModeSwitch.check(AppMode.ON_PHONE, noServer, canRunHere = true))
        assertEquals(ModeChange.Unavailable, ModeSwitch.check(AppMode.ON_PHONE, noServer, canRunHere = false))
    }

    @Test
    fun remoteWithAKnownAddressApplies() {
        assertEquals(ModeChange.Apply, ModeSwitch.check(AppMode.REMOTE, withServer.copy(mode = AppMode.ON_PHONE), canRunHere = true))
        // Whether the phone could run a server has no bearing on leaving it.
        assertEquals(ModeChange.Apply, ModeSwitch.check(AppMode.REMOTE, withServer, canRunHere = false))
    }

    @Test
    fun remoteWithoutAnAddressAsksForOne() {
        assertEquals(ModeChange.NeedsAddress, ModeSwitch.check(AppMode.REMOTE, noServer, canRunHere = true))
        assertEquals(ModeChange.NeedsAddress, ModeSwitch.check(AppMode.REMOTE, noServer.copy(serverAddress = "   "), canRunHere = true))
    }

    // --- one tap: the strip and the launcher shortcut ---

    @Test
    fun aTapGoesToTheOtherMode() {
        assertEquals(QuickSwitch.Apply(AppMode.REMOTE), ModeSwitch.toggle(withServer, canRunHere = true))
        assertEquals(QuickSwitch.Apply(AppMode.ON_PHONE), ModeSwitch.toggle(withServer.copy(mode = AppMode.REMOTE), canRunHere = true))
    }

    @Test
    fun fromThePhoneWithNoAddressItAsksAndSavesNothing() {
        assertEquals(QuickSwitch.AskAddress, ModeSwitch.toggle(noServer, canRunHere = true))
        assertEquals(QuickSwitch.AskAddress, ModeSwitch.toggle(noServer.copy(serverAddress = "ftp://pi.local"), canRunHere = true))
    }

    @Test
    fun aPhoneThatCannotRunTheVaultOffersNoSwitchFromAServer() {
        val remote = withServer.copy(mode = AppMode.REMOTE)
        assertEquals(QuickSwitch.Unavailable, ModeSwitch.toggle(remote, canRunHere = false))
        assertFalse(ModeSwitch.offered(remote, canRunHere = false))
        assertNull(ModeSwitch.target(remote, canRunHere = false))
        // ...but leaving the phone is always possible, address or not.
        assertTrue(ModeSwitch.offered(withServer, canRunHere = false))
        assertTrue(ModeSwitch.offered(noServer, canRunHere = false))
    }

    @Test
    fun switchingKeepsBothModesSettings() {
        // A switch changes the mode and nothing else: the address and the
        // phone's own settings ride along untouched.
        val c = AppConfig(mode = AppMode.ON_PHONE, serverAddress = "http://pi.local:8123", localPort = 9000, shareOnNetwork = true, machineName = "pocket")
        val to = (ModeSwitch.toggle(c, canRunHere = true) as QuickSwitch.Apply).to
        val back = c.copy(mode = to)
        assertEquals(c, back.copy(mode = (ModeSwitch.toggle(back, canRunHere = true) as QuickSwitch.Apply).to))
    }

    @Test
    fun anUnconfiguredAppCountsAsAThinClient() {
        assertEquals(AppMode.ON_PHONE, ModeSwitch.other(null))
        assertEquals(ModeLabel.AnyServer, ModeSwitch.current(AppConfig()))
    }

    @Test
    fun labelsNameWhereYouAreAndWhereATapGoes() {
        assertEquals(ModeLabel.Phone, ModeSwitch.current(withServer))
        assertEquals(ModeLabel.Server("pi.local"), ModeSwitch.target(withServer, canRunHere = true))
        assertEquals(ModeLabel.AnyServer, ModeSwitch.target(noServer, canRunHere = true))

        val remote = withServer.copy(mode = AppMode.REMOTE)
        assertEquals(ModeLabel.Server("pi.local"), ModeSwitch.current(remote))
        assertEquals(ModeLabel.Phone, ModeSwitch.target(remote, canRunHere = true))
    }

    @Test
    fun aServerIsNamedByItsHostAndAnUnusualPort() {
        assertEquals("pi.local", ModeSwitch.serverName("pi.local"))
        assertEquals("pi.local", ModeSwitch.serverName("http://pi.local:8123"))
        assertEquals("pi.local", ModeSwitch.serverName("http://pi.local"))
        assertEquals("vault.example.com", ModeSwitch.serverName("https://vault.example.com"))
        assertEquals("vault.example.com:8443", ModeSwitch.serverName("https://vault.example.com:8443"))
        assertEquals("192.168.1.20:9000", ModeSwitch.serverName("192.168.1.20:9000"))
        assertEquals("[fe80::1]", ModeSwitch.serverName("http://[fe80::1]:8123"))
        assertNull(ModeSwitch.serverName(""))
        assertNull(ModeSwitch.serverName("ftp://pi.local"))
    }
}
