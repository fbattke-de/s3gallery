package org.fossify.gallery.s3

import android.util.Log
import java.io.File
import java.io.IOException
import kotlin.concurrent.thread

/**
 * Thumbnail packs. They get downloaded once and stay on the phone. Packs with thumbnails on
 * the screen come first, the most recent request before all others; then the rest, newest photos first.
 */
class S3Thumbnails(
    private val folder: File,
    private val remote: () -> S3Remote,
    private val mayPrefetch: () -> Boolean,
    private val onProgress: () -> Unit
) {
    private class Request {
        var waiting = 0
        var done = false
        var error: Exception? = null
    }

    private val lock = Object()
    private var packs: List<S3Pack> = emptyList()
    private val present = HashSet<String>()
    private val requests = LinkedHashMap<String, Request>()
    private val running = HashSet<String>()
    private val failed = HashSet<String>()
    private var nextPrefetch = 0
    private var threads = 0

    val total get() = synchronized(lock) { packs.size }
    val downloaded get() = synchronized(lock) { packs.count { it.name in present } }

    fun setPacks(newPacks: List<S3Pack>) {
        synchronized(lock) {
            // The newest photos are in the last packs.
            packs = newPacks.asReversed()
            val names = packs.mapTo(HashSet()) { fileOf(it.name).name }
            val sizes = packs.associate { fileOf(it.name).name to it }
            present.clear()
            folder.listFiles()?.forEach { file ->
                val pack = sizes[file.name]
                if (file.name !in names || file.length() != pack!!.size.toLong()) file.delete() else present.add(pack.name)
            }
            failed.clear()
            nextPrefetch = 0
            startThreads()
        }
    }

    /** Tries failed packs again, for example when the network is back. */
    fun retry() {
        synchronized(lock) {
            failed.clear()
            nextPrefetch = 0
            startThreads()
        }
    }

    private fun fileOf(pack: String) = File(folder, pack.substringAfterLast('/'))

    /** Blocks until the pack is there. Interrupting the thread or [isCancelled] ends the wait. */
    fun load(item: S3Item, packs: List<S3Pack>, isCancelled: () -> Boolean): ByteArray {
        val pack = packs.getOrNull(item.pack) ?: throw IOException("No thumbnail")
        val file = fileOf(pack.name)
        synchronized(lock) {
            if (pack.name !in present) {
                await(pack.name, isCancelled)
            }
        }
        return file.readPart(item.offset, item.length)
    }

    private fun await(name: String, isCancelled: () -> Boolean) {
        val request = requests.remove(name) ?: Request()
        requests[name] = request // moves it to the end, which is served first
        request.waiting++
        startThreads()
        lock.notifyAll()
        try {
            while (!request.done) {
                if (isCancelled()) throw IOException("Cancelled")
                lock.wait(WAIT_MS)
            }
        } finally {
            request.waiting--
            if (request.waiting == 0 && requests[name] === request && name !in running) requests.remove(name)
        }
        request.error?.let { throw IOException(it) }
    }

    private fun startThreads() {
        while (threads < THREADS && hasWork()) {
            threads++
            thread(name = "s3-thumbnails") { work() }
        }
    }

    private fun hasWork() = requests.keys.any { it !in running } || peekPrefetch() != null

    private fun peekPrefetch(): String? {
        while (nextPrefetch < packs.size) {
            val name = packs[nextPrefetch].name
            if (name !in present && name !in running && name !in failed) return name
            nextPrefetch++
        }
        return null
    }

    private fun work() {
        while (true) {
            var name: String? = null
            var size = -1L
            val prefetch = mayPrefetch() // asks the system, so not inside the lock
            synchronized(lock) {
                name = requests.keys.lastOrNull { it !in running } ?: if (prefetch) peekPrefetch() else null
                if (name == null) {
                    threads--
                    return
                }
                running.add(name!!)
                size = packs.firstOrNull { it.name == name }?.size?.toLong() ?: -1L
            }
            var error: Exception? = null
            try {
                remote().fetchIndexFile(name!!, fileOf(name!!), size)
            } catch (e: Exception) {
                Log.w("S3Thumbnails", "Loading $name failed", e)
                error = e
            }
            synchronized(lock) {
                running.remove(name!!)
                if (error == null) present.add(name!!) else failed.add(name!!)
                requests.remove(name!!)?.let {
                    it.error = error
                    it.done = true
                }
                lock.notifyAll()
            }
            onProgress()
        }
    }

    private companion object {
        const val THREADS = 4
        const val WAIT_MS = 500L
    }
}
