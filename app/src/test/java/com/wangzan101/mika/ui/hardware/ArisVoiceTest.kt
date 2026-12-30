package com.wangzan101.mika.ui.hardware

import org.junit.Assert.*
import org.junit.Test

class ArisVoiceTest {
    @Test fun exactSiteNoPathOrIdentity() {
        assertEquals("https://aris.example:9443", voiceOrigin("https://aris.example:9443/"))
        for (bad in listOf("http://aris.example", "https://a:b@aris.example", "https://aris.example/p",
            "https://aris.example?token=x", "https://aris.example/#secret", "https://aris.example/../"))
            assertNull(voiceOrigin(bad))
    }

    @Test fun abortInvalidatesInFlightAndQueuedAudio() {
        val q = AudioQueue()
        q.start()
        repeat(4) { assertTrue(q.push(ByteArray(960))) }
        val held = q.poll()!!
        assertTrue(q.valid(held))
        q.clear()
        assertFalse(q.valid(held))
        q.push(ByteArray(960))
        assertNull(q.poll())
        q.start()
        assertTrue(q.push(ByteArray(960)))
        q.end()
        assertTrue(q.valid(q.poll()!!))
        assertFalse(q.valid(held))
    }

    @Test fun refusesWrongDurationAndLimitsLatency() {
        val q = AudioQueue()
        q.start()
        assertFalse(q.push(ByteArray(640)))
        repeat(16) { assertTrue(q.push(ByteArray(960))) }
        assertFalse(q.push(ByteArray(960)))
        q.clear()
        q.start()
        assertTrue(q.push(ByteArray(960)))
    }
}
