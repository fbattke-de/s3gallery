package org.fossify.gallery.s3

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PointF
import android.util.Log
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.toDrawable
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import kotlin.math.max

/** Keeps zoom and position while the original replaces the screen-sized version of the same photo. */
class S3ZoomKeeper(private val view: SubsamplingScaleImageView, item: S3Item?, rotation: Int) {
    private var scale = 0f
    private var center: PointF? = null

    init {
        val shown = max(view.sWidth, view.sHeight)
        val original = item?.let { max(it.width, it.height) } ?: 0
        // The position is lost when the user has rotated the photo, that's rare enough.
        if (shown > 0 && original > 0 && rotation == 0 && view.width > 0 && view.height > 0) {
            val factor = original / shown.toFloat()
            scale = view.scale / factor
            center = view.viewToSourceCoord(PointF(view.width / 2f, view.height / 2f))?.apply { set(x * factor, y * factor) }
            // hides the moment without a picture
            view.foreground = snapshot()?.toDrawable(view.resources)
        }
    }

    private fun snapshot(): Bitmap? = try {
        createBitmap(view.width, view.height).also { view.draw(Canvas(it)) }
    } catch (ignored: OutOfMemoryError) {
        null
    }

    /** Has to follow setImage, which resets both. The view has no public way to set a position. */
    fun restore() {
        val target = center ?: return
        try {
            set("pendingScale", scale)
            set("sPendingCenter", target)
        } catch (e: ReflectiveOperationException) {
            Log.w("S3ZoomKeeper", "Zoom gets lost", e)
        }
    }

    private fun set(name: String, value: Any) {
        SubsamplingScaleImageView::class.java.getDeclaredField(name).apply { isAccessible = true }.set(view, value)
    }

    fun done() {
        view.foreground = null
    }
}
