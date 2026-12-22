package com.wangzan101.mika.core.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CsfProjectionTest {
    private val initial = CsfCursor("brain", "epoch")
    private val frame = CsfFrame(CsfProjection.SCHEMA, "brain", "epoch", 1, 0, "event",
        "pc", "thinking", 1, mapOf("curiosity" to 0.5), listOf("memory"), listOf("task"), false)
    private val page = CsfPage(CsfProjection.SCHEMA, "brain", "epoch", 1, 1, false, false, listOf(frame))

    @Test fun validPageAdvances() {
        assertEquals(initial.copy(seq = 1, memoryRevision = 1), CsfProjection.accept(initial, page))
    }
    @Test fun rejectWrongAuthorityGapAndDispatch() {
        for (invalid in listOf(page.copy(epoch = "other"), page.copy(brainId = "other"),
            page.copy(frames = listOf(frame.copy(seq = 2))),
            page.copy(frames = listOf(frame.copy(shouldDispatchAction = true))),
            page.copy(shouldDispatchAction = true))) {
            assertThrows(IllegalArgumentException::class.java) { CsfProjection.accept(initial, invalid) }
        }
    }
}
