package com.example.socks5vpn.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {
    @Test
    fun comparesSemanticVersions() {
        assertTrue(UpdateChecker.isNewerVersion("v1.4.3", "1.4.2"))
        assertTrue(UpdateChecker.isNewerVersion("1.5", "1.4.9"))
        assertTrue(UpdateChecker.isNewerVersion("2.0.0", "1.9.9"))
        assertFalse(UpdateChecker.isNewerVersion("v1.4.2", "1.4.2"))
        assertFalse(UpdateChecker.isNewerVersion("1.4.1", "1.4.2"))
        assertFalse(UpdateChecker.isNewerVersion("1.4.2-beta1", "1.4.2"))
    }
}
