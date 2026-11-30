package com.sandvault.app.core

import org.junit.Assert.assertEquals
import org.junit.Test

class MachineNameTest {
    @Test
    fun machineNames() {
        assertEquals("Chinmay's phone", MachineName.of("Chinmay's phone", "Google", "Pixel 9"))
        assertEquals("Google Pixel 9", MachineName.of(null, "Google", "Pixel 9"))
        assertEquals("Samsung SM-S921B", MachineName.of("", "Samsung", "SM-S921B"))
        assertEquals("Google Pixel", MachineName.of(null, "Google", "Google Pixel"))
        assertEquals("phone", MachineName.of(null, null, null))
        assertEquals("a b", MachineName.of("a\n  b\u0007", null, null))
        assertEquals(48, MachineName.of("x".repeat(100), null, null).length)
    }
}
