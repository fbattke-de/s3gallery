package org.fossify.gallery.s3

import org.fossify.gallery.mobile.Client
import org.fossify.gallery.mobile.Job
import org.fossify.gallery.mobile.Mobile
import org.fossify.gallery.mobile.Progress
import org.fossify.gallery.mobile.Stream
import java.io.Closeable
import java.io.File

/** What the app needs from the storage. Implemented by the embedded rclone, replaced in tests. */
interface S3Remote {
    fun manifest(): String
    fun fetchIndexFile(path: String, target: File, size: Long, cancel: S3Cancel? = null)

    /** loads only one picture of a pack */
    fun fetchPart(path: String, target: File, offset: Long, size: Long, cancel: S3Cancel? = null)
    fun fetchOriginal(path: String, target: File, size: Long, cancel: S3Cancel? = null, progress: ((Long) -> Unit)? = null)
    fun openOriginal(path: String, offset: Long): S3Stream
}

interface S3Stream : Closeable {
    /** next bytes, empty at the end of the file */
    fun read(max: Int): ByteArray
}

/** Lets a transfer be cancelled from another thread, also before it started. */
class S3Cancel {
    private var action: (() -> Unit)? = null

    @Volatile
    var isCancelled = false
        private set

    @Synchronized
    fun cancel() {
        isCancelled = true
        action?.invoke()
    }

    @Synchronized
    fun onCancel(newAction: () -> Unit) {
        action = newAction
        if (isCancelled) newAction()
    }
}

class RcloneRemote(config: File, library: String, indexFolder: String) : S3Remote {
    private val client: Client = Mobile.newClient(config.path, indexFolder).apply { setLibrary(library) }

    override fun manifest(): String = client.manifest()

    override fun fetchIndexFile(path: String, target: File, size: Long, cancel: S3Cancel?) {
        client.fetchIndexFile(path, target.path, size, job(cancel), null)
    }

    override fun fetchPart(path: String, target: File, offset: Long, size: Long, cancel: S3Cancel?) {
        client.fetchPart(path, target.path, offset, size, job(cancel))
    }

    override fun fetchOriginal(path: String, target: File, size: Long, cancel: S3Cancel?, progress: ((Long) -> Unit)?) {
        client.fetchOriginal(path, target.path, size, job(cancel), progress?.let { report -> Progress { done, _ -> report(done) } })
    }

    override fun openOriginal(path: String, offset: Long): S3Stream {
        val stream: Stream = client.openOriginal(path, offset)
        return object : S3Stream {
            override fun read(max: Int) = stream.read(max.toLong()) ?: ByteArray(0)
            override fun close() = stream.close()
        }
    }

    private fun job(cancel: S3Cancel?): Job {
        val job = Mobile.newJob()
        cancel?.onCancel { job.cancel() }
        return job
    }
}
