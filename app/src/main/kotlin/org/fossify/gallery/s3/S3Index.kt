package org.fossify.gallery.s3

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream

private const val MAGIC = 0x53334958
private const val VERSION = 2
private const val MAX_COUNT = 50_000_000
private const val BUFFER_SIZE = 1 shl 16

const val S3_TYPE_VIDEO = 1
const val S3_TYPE_GIF = 2
const val S3_TYPE_RAW = 3

class S3Pack(val name: String, val size: Int, val count: Int)

class S3Item(
    val dir: String,
    val name: String,
    val size: Long,
    val modified: Long,
    val taken: Long,
    val width: Int,
    val height: Int,
    val type: Int,
    val duration: Int,
    val place: String,
    val latitude: Float,
    val longitude: Float,
    val pack: Int,
    val offset: Int,
    val length: Int,
    /** screen-sized version inside a pack, null when the original is small enough */
    val previewPack: S3Pack?,
    val previewOffset: Int,
    val previewLength: Int,
    val color: Int
) {
    /** path inside the library */
    val relativePath get() = if (dir.isEmpty()) name else "$dir/$name"
    val hasLocation get() = latitude != 0f || longitude != 0f
}

/** The index written by s3gallery-index, see index/index.go there for the format. Newest items first. */
class S3Index(val packs: List<S3Pack>, val items: List<S3Item>) {
    val byDir: Map<String, List<S3Item>> = items.groupBy { it.dir }
    private val byName = HashMap<String, Map<String, S3Item>>()

    @Synchronized
    fun find(relativePath: String): S3Item? {
        val dir = relativePath.substringBeforeLast('/', "")
        val names = byName.getOrPut(dir) { byDir[dir].orEmpty().associateBy { it.name } }
        return names[relativePath.substringAfterLast('/')]
    }

    companion object {
        fun read(file: File) = file.inputStream().use { read(it) }

        fun read(stream: InputStream): S3Index {
            val input = DataInputStream(BufferedInputStream(GZIPInputStream(stream, BUFFER_SIZE), BUFFER_SIZE))
            if (input.readInt() != MAGIC) throw IOException("Not an index file")
            if (input.readInt() != VERSION) throw IOException("This index needs a newer version of the app")
            input.readText() // library as seen by the indexer, only informative
            val dirs = input.readList { readText() }
            val places = input.readList { readText() }
            val packs = input.readList { S3Pack(readText(), readInt(), readInt()) }
            val previewPacks = input.readList { S3Pack(readText(), readInt(), readInt()) }
            val items = input.readList { readItem(dirs, places, previewPacks) }
            return S3Index(packs, items)
        }

        private fun DataInputStream.readItem(dirs: List<String>, places: List<String>, previewPacks: List<S3Pack>): S3Item {
            return S3Item(
                dir = dirs[readInt()],
                name = readText(),
                size = readLong(),
                modified = readLong(),
                taken = readLong(),
                width = readInt(),
                height = readInt(),
                type = readUnsignedByte(),
                duration = readInt(),
                place = places.getOrElse(readInt()) { "" },
                latitude = readFloat(),
                longitude = readFloat(),
                pack = readInt(),
                offset = readInt(),
                length = readInt(),
                previewPack = previewPacks.getOrNull(readInt()),
                previewOffset = readInt(),
                previewLength = readInt(),
                color = OPAQUE or (readUnsignedByte() shl 16) or (readUnsignedByte() shl 8) or readUnsignedByte()
            )
        }

        private const val OPAQUE = 0xFF shl 24

        private inline fun <T> DataInputStream.readList(readEntry: DataInputStream.() -> T): List<T> {
            val count = readInt()
            if (count !in 0..MAX_COUNT) throw IOException("Damaged index file")
            val list = ArrayList<T>(count)
            repeat(count) { list.add(readEntry()) }
            return list
        }

        private fun DataInputStream.readText(): String {
            val bytes = ByteArray(readUnsignedShort())
            readFully(bytes)
            return String(bytes, Charsets.UTF_8)
        }
    }
}
