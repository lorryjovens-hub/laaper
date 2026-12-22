package com.wangzan101.mika.remote.laap

import android.util.AtomicFile
import com.wangzan101.mika.core.remote.CsfCheckpoint
import com.wangzan101.mika.core.remote.CsfCheckpointStore
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/** Use an app-private, owner/body-specific file. No credentials or memory bodies. */
class AndroidCsfCheckpoint(file: File) : CsfCheckpointStore {
    private val atomic = AtomicFile(file)
    private val codec = Json { ignoreUnknownKeys = false }
    override fun load(): CsfCheckpoint? {
        val input = try { atomic.openRead() } catch (e: FileNotFoundException) {
            if (atomic.baseFile.exists()) throw e
            return null
        }
        return input.use {
            val bytes = it.readNBytes(262145)
            if (bytes.size > 262144) throw IOException("CSF checkpoint oversized")
            codec.decodeFromString(CsfCheckpoint.serializer(), bytes.toString(Charsets.UTF_8))
        }
    }

    override fun save(checkpoint: CsfCheckpoint) {
        val bytes = codec.encodeToString(CsfCheckpoint.serializer(), checkpoint).toByteArray(Charsets.UTF_8)
        require(bytes.size <= 262144)
        val out = atomic.startWrite()
        try {
            out.write(bytes)
            out.fd.sync()
            atomic.finishWrite(out)
        } catch (e: Exception) {
            atomic.failWrite(out)
            throw e
        }
    }
}
