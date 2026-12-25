package com.wangzan101.mika.core.remote

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class CsfSessionTest {
    @Test fun durableBeforePublishAndRestore() = runBlocking {
        val initial = CsfCursor("brain", "epoch")
        val frame = CsfFrame(CsfProjection.SCHEMA, "brain", "epoch", 1, 0, "event",
            "pc", "thinking", 1, mapOf("curiosity" to 0.5), emptyList(), emptyList(), false)
        var stored: CsfCheckpoint? = null
        var fail = true
        val store = object : CsfCheckpointStore {
            override fun load() = stored
            override fun save(checkpoint: CsfCheckpoint) {
                if (fail) throw IllegalStateException("disk")
                stored = checkpoint
            }
        }
        val page = CsfPage(CsfProjection.SCHEMA, "brain", "epoch", 1, 1, false, false, listOf(frame))
        val session = CsfSession(initial, store) { page }
        try { session.sync(); error("expected write failure") } catch (_: IllegalStateException) {}
        assertEquals(initial, session.projection.value.cursor)
        fail = false
        val next = session.sync()
        assertEquals(next, CsfSession(initial, store) { page }.projection.value)
        assertEquals(1L, next.cursor.seq)
    }
}
