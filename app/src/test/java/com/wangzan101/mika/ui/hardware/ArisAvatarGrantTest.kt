package com.wangzan101.mika.ui.hardware

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ArisAvatarGrantTest {
    private val fixture = "a".repeat(43)
    @Test fun acceptsSingleScopedHttpsLink() {
        assertEquals("https://avatar.example:8443/v1" to fixture,
            avatarGrant("https://avatar.example:8443/avatar#$fixture"))
    }

    @Test fun rejectsUntrustedShapes() {
        listOf("http://avatar.example/avatar#$fixture",
            "https://avatar.example/avatar?secret=test#$fixture",
            "https://user@avatar.example/avatar#$fixture",
            "https://avatar.example/avatar#short",
            "https://avatar.example/change#$fixture",
            "https://avatar.example/avatar").forEach { assertNull(avatarGrant(it)) }
    }

    @Test fun serializesOnlyVerifiedMotionFields() {
        assertEquals("2,68,70,15", motionCsv(2, 68, 70, 15))
        assertEquals("0,0,0,0", motionCsv(0, 0, 0, 0))
        assertEquals("3,100,100,15", motionCsv(3, 100, 100, 15))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnknownProfile() { motionCsv(4, 68, 70, 15) }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnknownFlags() { motionCsv(1, 68, 70, 16) }
}
