package org.fossify.gallery.s3

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import java.io.File
import java.io.IOException
import kotlin.math.min

/** Lets ExoPlayer play a video while it is loading. */
@OptIn(UnstableApi::class)
class S3DataSource : BaseDataSource(true) {
    private var uri: Uri? = null
    private var stream: S3Stream? = null
    private var chunk = ByteArray(0)
    private var chunkPosition = 0
    private var remaining = 0L
    private var isOpen = false

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        val path = dataSpec.uri.path ?: throw IOException("No path")
        val item = S3Library.find(path) ?: throw IOException("Not in the library")
        transferInitializing(dataSpec)
        try {
            stream = S3Library.openOriginal(path, dataSpec.position)
        } catch (e: Exception) {
            throw IOException(e)
        }
        remaining = item.size - dataSpec.position
        if (dataSpec.length != C.LENGTH_UNSET.toLong()) remaining = min(remaining, dataSpec.length)
        chunk = ByteArray(0)
        chunkPosition = 0
        isOpen = true
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining <= 0) return C.RESULT_END_OF_INPUT
        if (chunkPosition == chunk.size) {
            chunk = try {
                stream!!.read(CHUNK_SIZE)
            } catch (e: Exception) {
                throw IOException(e)
            }
            chunkPosition = 0
            if (chunk.isEmpty()) return C.RESULT_END_OF_INPUT
        }
        val count = min(min(length, chunk.size - chunkPosition).toLong(), remaining).toInt()
        chunk.copyInto(buffer, offset, chunkPosition, chunkPosition + count)
        chunkPosition += count
        remaining -= count
        bytesTransferred(count)
        return count
    }

    override fun getUri() = uri

    override fun close() {
        stream?.close()
        stream = null
        uri = null
        if (isOpen) {
            isOpen = false
            transferEnded()
        }
    }

    companion object {
        private const val CHUNK_SIZE = 128 * 1024

        fun isNeededFor(path: String) = path.isS3Path() && !File(path).exists()
    }
}
