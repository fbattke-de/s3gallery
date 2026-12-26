package org.fossify.gallery.s3

import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** Originals and screen-sized pictures. When the limit is reached, what was not viewed for longest goes first. */
class S3Cache(private val originals: File, private val previews: File, private val log: File, private val limit: () -> Long) {
    // File times can't be used for this, originals keep their own.
    private val lastAccess = ConcurrentHashMap<String, Long>()
    private var loaded = false
    private var size = -1L

    fun previewFile(key: String) = File(previews, "${key.take(2)}/$key.jpg")

    @Synchronized
    fun touch(file: File) {
        load()
        val now = System.currentTimeMillis()
        lastAccess[file.path] = now
        log.appendText("$now\t${file.path}\n")
    }

    @Synchronized
    fun added(file: File) {
        val isNew = !lastAccess.containsKey(file.path)
        touch(file)
        if (size < 0) size = files().sumOf { it.length() } else if (isNew) size += file.length()
        if (size > limit()) trim(file)
    }

    @Synchronized
    fun size(): Long {
        if (size < 0) size = files().sumOf { it.length() }
        return size
    }

    fun trimToLimit() {
        if (size() > limit()) trim()
    }

    /** Deletes the oldest files, but never [keep], which is about to be shown. */
    @Synchronized
    fun trim(keep: File? = null) {
        load()
        val target = limit() / 10 * 9
        val byAge = files().sortedBy { lastAccess[it.path] ?: 0L }
        size = byAge.sumOf { it.length() }
        for (file in byAge) {
            if (size <= target) break
            if (file == keep) continue
            val length = file.length()
            if (file.delete()) {
                size -= length
                lastAccess.remove(file.path)
            }
        }
        log.writeText(lastAccess.entries.joinToString("") { "${it.value}\t${it.key}\n" })
    }

    @Synchronized
    fun clear() {
        originals.deleteRecursively()
        previews.deleteRecursively()
        log.delete()
        lastAccess.clear()
        size = 0
    }

    /** Removes cached originals that were changed or deleted in the library. */
    @Synchronized
    fun removeOutdated(old: S3Index, new: S3Index) {
        originals.walkTopDown().filter { it.isFile }.forEach { file ->
            val path = file.path.removePrefix(originals.path).trimStart('/')
            val before = old.find(path)
            val now = new.find(path)
            if (now == null || before == null || now.size != before.size || now.modified != before.modified) {
                file.delete()
                lastAccess.remove(file.path)
            }
        }
        size = -1
    }

    private fun files() = (originals.walkTopDown() + previews.walkTopDown()).filter { it.isFile }.toList()

    private fun load() {
        if (loaded) return
        loaded = true
        if (log.exists()) {
            log.forEachLine { line ->
                val time = line.substringBefore('\t').toLongOrNull()
                if (time != null) lastAccess[line.substringAfter('\t')] = time
            }
        }
    }
}
