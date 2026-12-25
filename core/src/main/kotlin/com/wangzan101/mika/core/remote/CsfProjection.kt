package com.wangzan101.mika.core.remote

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class CsfCursor(
    @SerialName("brain_id") val brainId: String,
    val epoch: String,
    val seq: Long = 0,
    @SerialName("memory_revision") val memoryRevision: Long = 0,
)

@Serializable
data class CsfFrame(
    val schema: String,
    @SerialName("brain_id") val brainId: String,
    val epoch: String,
    val seq: Long,
    @SerialName("parent_seq") val parentSeq: Long,
    @SerialName("event_id") val eventId: String,
    @SerialName("source_body_id") val sourceBodyId: String,
    val phase: String,
    @SerialName("memory_revision") val memoryRevision: Long,
    val state: Map<String, Double>,
    @SerialName("memory_refs") val memoryRefs: List<String>,
    @SerialName("task_refs") val taskRefs: List<String>,
    val shouldDispatchAction: Boolean,
)

@Serializable
data class CsfPage(
    val schema: String,
    @SerialName("brain_id") val brainId: String,
    val epoch: String,
    val head: Long,
    val cursor: Long,
    @SerialName("has_more") val hasMore: Boolean,
    val shouldDispatchAction: Boolean,
    val frames: List<CsfFrame>,
)

object CsfProjection {
    const val SCHEMA = "laap.csf.stream/1"
    const val MAX_SEQ = 9007199254740991L
    private val id = Regex("[A-Za-z0-9_-]{1,96}")
    private val phases = setOf("idle", "perceiving", "thinking", "executing",
        "waiting", "completed", "failed", "unconfirmed")
    private val codec = Json { ignoreUnknownKeys = false }
    fun decode(raw: String): CsfPage {
        require(raw.length <= 262144)
        return codec.decodeFromString(CsfPage.serializer(), raw)
    }

    /** Pure reduction. Rejected pages cannot mutate state or execute anything. */
    fun accept(previous: CsfCursor, page: CsfPage): CsfCursor {
        require(id.matches(previous.brainId) && id.matches(previous.epoch))
        require(previous.seq in 0..MAX_SEQ && previous.memoryRevision in 0..MAX_SEQ)
        require(page.schema == SCHEMA && page.brainId == previous.brainId && page.epoch == previous.epoch)
        require(!page.shouldDispatchAction && page.frames.size <= 64)
        require(page.head in 0..MAX_SEQ && page.cursor in 0..page.head)
        require(page.cursor == previous.seq + page.frames.size)
        require(page.hasMore == (page.cursor < page.head) && (!page.hasMore || page.frames.isNotEmpty()))
        var revision = previous.memoryRevision
        page.frames.forEachIndexed { index, f ->
            val expected = previous.seq + index + 1
            require(f.schema == SCHEMA && f.brainId == previous.brainId && f.epoch == previous.epoch)
            require(!f.shouldDispatchAction && f.seq == expected && f.parentSeq == expected - 1)
            require(id.matches(f.eventId) && id.matches(f.sourceBodyId) && f.phase in phases)
            require(f.memoryRevision in revision..MAX_SEQ)
            require(f.state.all { (k, v) -> k in setOf("self_presence", "curiosity") && v.isFinite() && v in 0.0..1.0 })
            require(listOf(f.memoryRefs, f.taskRefs).all { refs -> refs.size <= 16 && refs.all(id::matches) })
            revision = f.memoryRevision
        }
        return previous.copy(seq = page.cursor, memoryRevision = revision)
    }
}
