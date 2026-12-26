package org.fossify.gallery.s3

import com.bumptech.glide.Priority
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.Options
import com.bumptech.glide.load.data.DataFetcher
import com.bumptech.glide.load.model.ModelLoader
import com.bumptech.glide.load.model.ModelLoaderFactory
import com.bumptech.glide.load.model.MultiModelLoaderFactory
import com.bumptech.glide.signature.ObjectKey
import java.io.ByteArrayInputStream
import java.io.InputStream

/** Glide model for the thumbnail of a photo or video on S3 */
data class S3Thumbnail(val path: String)

class S3ThumbnailLoader : ModelLoader<S3Thumbnail, InputStream> {
    override fun handles(model: S3Thumbnail) = true

    override fun buildLoadData(model: S3Thumbnail, width: Int, height: Int, options: Options): ModelLoader.LoadData<InputStream> {
        return ModelLoader.LoadData(ObjectKey(model), Fetcher(model.path))
    }

    private class Fetcher(private val path: String) : DataFetcher<InputStream> {
        @Volatile
        private var isCancelled = false

        override fun loadData(priority: Priority, callback: DataFetcher.DataCallback<in InputStream>) {
            try {
                callback.onDataReady(ByteArrayInputStream(S3Library.thumbnail(path) { isCancelled }))
            } catch (e: Exception) {
                callback.onLoadFailed(e)
            }
        }

        override fun cancel() {
            isCancelled = true
        }

        override fun cleanup() = Unit

        override fun getDataClass() = InputStream::class.java

        override fun getDataSource() = DataSource.LOCAL
    }

    class Factory : ModelLoaderFactory<S3Thumbnail, InputStream> {
        override fun build(multiFactory: MultiModelLoaderFactory) = S3ThumbnailLoader()
        override fun teardown() = Unit
    }
}
