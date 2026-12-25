package com.wangzan101.mika.core.remote

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

@Serializable
data class CsfCheckpoint(val cursor: CsfCursor, val latest: CsfFrame? = null)

interface CsfCheckpointStore {
    fun load(): CsfCheckpoint?
    fun save(checkpoint: CsfCheckpoint)
}

/** One owner per store; serialized reads. Commit projection before advancing cursor. */
class CsfSession(
    private val initial: CsfCursor,
    private val store: CsfCheckpointStore,
    private val fetch: suspend (CsfCursor) -> CsfPage,
) {
    private val lock = Mutex()
    private val mutable = MutableStateFlow(restore())
    val projection = mutable.asStateFlow()

    private fun restore(): CsfCheckpoint {
        require(initial.seq == 0L && initial.memoryRevision == 0L)
        val cp = store.load() ?: return CsfCheckpoint(initial)
        require(cp.cursor.brainId == initial.brainId && cp.cursor.epoch == initial.epoch)
        val f = cp.latest ?: return cp.also { require(it.cursor == initial) }
        val previous = initial.copy(seq = cp.cursor.seq - 1)
        val page = CsfPage(CsfProjection.SCHEMA, cp.cursor.brainId, cp.cursor.epoch,
            cp.cursor.seq, cp.cursor.seq, false, false, listOf(f))
        require(CsfProjection.accept(previous, page) == cp.cursor)
        return cp
    }

    suspend fun sync(): CsfCheckpoint = lock.withLock {
        val old = mutable.value
        val page = fetch(old.cursor)
        val cursor = CsfProjection.accept(old.cursor, page)
        val next = CsfCheckpoint(cursor, page.frames.lastOrNull() ?: old.latest)
        if (next != old) {
            store.save(next)
            mutable.value = next
        }
        next
    }
}
