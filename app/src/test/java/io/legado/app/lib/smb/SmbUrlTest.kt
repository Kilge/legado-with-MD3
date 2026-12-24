package io.legado.app.lib.smb

import org.junit.Assert.assertEquals
import org.junit.Test

class SmbUrlTest {

    @Test
    fun `host-only and legacy host paths normalize to smb urls`() {
        assertEquals("smb://192.168.100.2", Smb.normalizeUrl("smb://192.168.100.2"))
        assertEquals("smb://192.168.100.2", Smb.normalizeUrl("192.168.100.2"))
        assertEquals("smb://192.168.100.2/HDD/图书", Smb.normalizeUrl(" smb://192.168.100.2/HDD\\图书 "))
        assertEquals("smb://192.168.100.2/HDD", Smb.normalizeUrl("//192.168.100.2/HDD"))
    }
}
