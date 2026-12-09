package com.pico.ps5stream.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PsnAccountIdHelperTest {
    @Test
    fun extractCodeFromRedirect_validUrl_returnsCode() {
        val url = "https://remoteplay.dl.playstation.net/remoteplay/redirect?code=v3.ABCDEF123456&cid=xyz"
        assertEquals("v3.ABCDEF123456", PsnAccountIdHelper.extractCodeFromRedirect(url))
    }

    @Test
    fun extractCodeFromRedirect_otherUrl_returnsNull() {
        assertNull(PsnAccountIdHelper.extractCodeFromRedirect("https://auth.api.sonyentertainmentnetwork.com/login"))
        assertNull(PsnAccountIdHelper.extractCodeFromRedirect(null))
    }
}
