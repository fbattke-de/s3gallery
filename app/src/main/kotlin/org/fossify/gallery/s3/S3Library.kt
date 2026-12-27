package org.fossify.gallery.s3

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.fossify.gallery.helpers.TYPE_GIFS
import org.fossify.gallery.helpers.TYPE_IMAGES
import org.fossify.gallery.helpers.TYPE_RAWS
import org.fossify.gallery.helpers.TYPE_VIDEOS
import org.fossify.gallery.mobile.Mobile
import org.fossify.gallery.models.Medium
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors

/**
 * The photo library on S3. Its folders look like folders below [root]. An original gets downloaded to
 * exactly that place, so everything that works with a file path works with S3 photos, too.
 *
 * Index and thumbnails always stay on the phone. Opened pictures go to a cache with a size limit.
 */
@SuppressLint("StaticFieldLeak") // application context
object S3Library {
    private const val TAG = "S3Library"
    private const val INDEX_FILE = "index.bin.gz"
    private const val MIN_REFRESH_INTERVAL = 5 * 60 * 1000L
    private const val VIEW_THREADS = 5

    private lateinit var context: Context
    private lateinit var base: File
    lateinit var settings: S3Settings
        private set

    lateinit var root: String
        private set

    @Volatile
    private var index: S3Index? = null
    private var indexChecked = false

    @Volatile
    private var remote: S3Remote? = null

    @Volatile
    var isRefreshing = false
        private set

    @Volatile
    var lastError: String? = null
        private set

    /** Connected, but the indexer has not published anything yet. */
    val lacksIndex get() = isConfigured && index == null && lastError.let { it == null || Mobile.isNotFound(it) }
    private var lastRefresh = 0L

    private val background = Executors.newSingleThreadExecutor()
    private val viewers = Executors.newFixedThreadPool(VIEW_THREADS)
    private val mainThread = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    lateinit var cache: S3Cache
        private set
    lateinit var thumbnails: S3Thumbnails
        private set

    val configFile get() = File(base, "rclone.conf")

    /** Tests pass their own [testRemote]. */
    fun init(context: Context, testRemote: S3Remote? = null) {
        this.context = context.applicationContext
        base = File(context.noBackupFilesDir, "s3").apply { mkdirs() }
        settings = S3Settings(context)
        root = File(base, "library").path
        cache = S3Cache(File(root), File(base, "previews"), File(base, "access.log")) { settings.cacheLimit }
        thumbnails = S3Thumbnails(File(base, "packs"), { remote() }, ::mayDownloadInBackground) { notifyListeners() }
        index = null
        indexChecked = false
        lastRefresh = 0
        remote = testRemote
        if (isConfigured) background.execute { index() }
    }

    val isConfigured get() = settings.library.isNotEmpty() && (remote != null || configFile.exists())

    fun addListener(listener: () -> Unit) = listeners.add(listener)

    fun removeListener(listener: () -> Unit) = listeners.remove(listener)

    private fun notifyListeners() = mainThread.post { listeners.forEach { it() } }

    /** The current index without waiting, for the main thread. */
    fun indexOrNull() = index

    /** Loads the index from the phone's storage if necessary. */
    @Synchronized
    fun index(): S3Index? {
        if (!indexChecked && isConfigured) {
            indexChecked = true
            val file = File(base, INDEX_FILE)
            if (file.exists()) {
                try {
                    val loaded = S3Index.read(file)
                    index = loaded
                    thumbnails.setPacks(loaded.packs)
                } catch (e: IOException) {
                    Log.w(TAG, "Index unreadable, will be downloaded again", e)
                    settings.indexName = ""
                }
            }
        }
        return index
    }

    private fun remote(): S3Remote {
        return remote ?: synchronized(this) {
            remote ?: RcloneRemote(configFile, settings.library, indexFolder(settings.library)).also { remote = it }
        }
    }

    private fun indexFolder(library: String): String {
        val separator = if (library.endsWith(':') || library.endsWith('/')) "" else "/"
        return "$library$separator.s3gallery"
    }

    /**
     * Connects to a library and loads its index. Throws when it can't be read; the old library then stays.
     * Without an index, it only stores the connection and returns false.
     */
    fun connect(newConfig: File, library: String): Boolean {
        val newRemote = RcloneRemote(newConfig, library, indexFolder(library))
        val manifest = try {
            newRemote.manifest()
        } catch (e: Exception) {
            if (!Mobile.isNotFound(e.message.orEmpty())) throw e
            // also the result of a wrong password, so find out
            Mobile.checkLibrary(newConfig.path, library)
            null
        }
        synchronized(this) {
            if (library != settings.library) clearFiles()
            if (newConfig != configFile) {
                newConfig.copyTo(configFile, overwrite = true)
                newConfig.delete()
            }
            settings.library = library
            settings.indexName = ""
            remote = null
            indexChecked = true
        }
        if (manifest != null) apply(JSONObject(manifest)) else notifyListeners()
        lastError = null
        return manifest != null
    }

    /** Lists the top folder and reads one file. Returns the number of entries and some names. */
    fun checkConnection(): String = Mobile.checkLibrary(configFile.path, settings.library)

    @Synchronized
    fun disconnect() {
        settings.library = ""
        remote = null
        clearFiles()
        configFile.delete()
        notifyListeners()
    }

    private fun clearFiles() {
        index = null
        settings.indexName = ""
        thumbnails.setPacks(emptyList())
        cache.clear()
        File(base, INDEX_FILE).delete()
    }

    /** Looks for a new index. Without [force], at most once every few minutes. */
    fun refresh(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!isConfigured || isRefreshing || (!force && now - lastRefresh < MIN_REFRESH_INTERVAL)) return
        isRefreshing = true
        lastRefresh = now
        background.execute {
            try {
                index()
                apply(JSONObject(remote().manifest()))
                lastError = null
            } catch (e: Exception) {
                Log.w(TAG, "Refresh failed", e)
                lastError = e.message ?: e.toString()
                lastRefresh = 0
            }
            isRefreshing = false
            thumbnails.retry()
            notifyListeners()
        }
    }

    private fun apply(manifest: JSONObject) {
        val name = manifest.getString("index")
        if (name != settings.indexName || index == null) {
            // Download completely first: during an unfinished sync the old index stays in use.
            val download = File(base, "index.new")
            remote().fetchIndexFile(name, download, manifest.optLong("index_size", -1))
            val fresh = S3Index.read(download)
            index?.let { old -> cache.removeOutdated(old, fresh) }
            if (!download.renameTo(File(base, INDEX_FILE))) throw IOException("Could not store the index")
            index = fresh
            settings.indexName = name
            thumbnails.setPacks(fresh.packs)
        }
        settings.lastUpdate = System.currentTimeMillis()
        notifyListeners()
    }

    private fun mayDownloadInBackground(): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        return manager.activeNetwork != null && (!settings.onlyUnmetered || !manager.isActiveNetworkMetered)
    }

    // ---- folders and media ----

    fun folders(): List<String> = index()?.byDir?.keys?.map { toPath(it) }.orEmpty()

    fun hasFolder(path: String) = index()?.byDir?.containsKey(toRelative(path)) == true

    fun media(folder: String): ArrayList<Medium> {
        val items = index()?.byDir?.get(toRelative(folder)).orEmpty()
        return items.mapTo(ArrayList(items.size)) { toMedium(it, folder) }
    }

    fun allMedia(): ArrayList<Medium> {
        val all = ArrayList<Medium>(index()?.items?.size ?: 0)
        index()?.byDir?.forEach { (dir, items) ->
            val folder = toPath(dir)
            items.mapTo(all) { toMedium(it, folder) }
        }
        return all
    }

    fun medium(path: String): Medium? = index()?.find(toRelative(path))?.let { toMedium(it, path.substringBeforeLast('/')) }

    fun find(path: String): S3Item? = index()?.find(toRelative(path))

    fun findOrNull(path: String): S3Item? = index?.find(toRelative(path))

    fun toPath(relative: String) = if (relative.isEmpty()) root else "$root/$relative"

    private fun toRelative(path: String) = path.removePrefix(root).trimStart('/')

    private fun toMedium(item: S3Item, folder: String) = Medium(
        id = null,
        name = item.name,
        path = "$folder/${item.name}",
        parentPath = folder,
        modified = item.modified,
        taken = item.taken,
        size = item.size,
        type = when (item.type) {
            S3_TYPE_VIDEO -> TYPE_VIDEOS
            S3_TYPE_GIF -> TYPE_GIFS
            S3_TYPE_RAW -> TYPE_RAWS
            else -> TYPE_IMAGES
        },
        videoDuration = item.duration,
        isFavorite = false,
        deletedTS = 0L,
        mediaStoreId = 0L
    )

    /** Blocks until the thumbnail is there. */
    fun thumbnail(path: String, isCancelled: () -> Boolean): ByteArray {
        val current = index() ?: throw IOException("No index")
        val item = current.find(toRelative(path)) ?: throw IOException("Not in the library: $path")
        if (item.length == 0) throw IOException("No thumbnail: $path")
        return thumbnails.load(item, current.packs, isCancelled)
    }

    // ---- opening pictures ----

    fun hasOriginal(path: String) = File(path).exists()

    /** The best version on the phone: the original, else the screen-sized one. */
    fun localVersion(path: String): File? {
        val original = File(path)
        if (original.exists()) return original.also { cache.touch(it) }
        return findOrNull(path)?.let(::previewFile)?.takeIf { it.exists() }?.also { cache.touch(it) }
    }

    /** Where the screen-sized version goes, null when there is none. Packs never change, so the name is unique. */
    private fun previewFile(item: S3Item): File? {
        val pack = item.previewPack ?: return null
        return cache.previewFile("${pack.name.substringAfterLast('/').removeSuffix(".pack")}-${item.previewOffset}")
    }

    /** Fetches what is needed for viewing. Calls back on the main thread unless cancelled. */
    fun fetchForViewing(path: String, cancel: S3Cancel, callback: (File?, Exception?) -> Unit) {
        fetch(path, cancel, callback) {
            localVersion(path) ?: run {
                val item = find(path) ?: throw IOException("Not in the library: $path")
                val file = previewFile(item)
                val pack = item.previewPack
                if (file == null || pack == null) {
                    downloadOriginal(path, cancel, null)
                } else {
                    remote().fetchPart(pack.name, file, item.previewOffset.toLong(), item.previewLength.toLong(), cancel)
                    file.also { cache.added(it) }
                }
            }
        }
    }

    fun fetchOriginal(path: String, cancel: S3Cancel, callback: (File?, Exception?) -> Unit) {
        fetch(path, cancel, callback) { downloadOriginal(path, cancel, null) }
    }

    private fun fetch(path: String, cancel: S3Cancel, callback: (File?, Exception?) -> Unit, download: () -> File) {
        viewers.execute {
            if (cancel.isCancelled) return@execute
            var file: File? = null
            var error: Exception? = null
            try {
                file = download()
            } catch (e: Exception) {
                Log.w(TAG, "Loading $path failed", e)
                error = e
            }
            mainThread.post { if (!cancel.isCancelled) callback(file, error) }
        }
    }

    /** Blocks until the original is on the phone. */
    fun downloadOriginal(path: String, cancel: S3Cancel?, progress: ((Long) -> Unit)?): File {
        val file = File(path)
        if (!file.exists()) {
            val item = find(path) ?: throw IOException("Not in the library: $path")
            remote().fetchOriginal(item.relativePath, file, item.size, cancel, progress)
            file.setLastModified(item.modified.coerceAtLeast(0)) // Java does not accept dates before 1970
        }
        cache.added(file)
        return file
    }

    fun openOriginal(path: String, offset: Long): S3Stream = remote().openOriginal(toRelative(path), offset)
}

/** Reads a part of a file, for example one thumbnail of a pack. */
internal fun File.readPart(offset: Int, length: Int): ByteArray {
    RandomAccessFile(this, "r").use {
        val bytes = ByteArray(length)
        it.seek(offset.toLong())
        it.readFully(bytes)
        return bytes
    }
}
