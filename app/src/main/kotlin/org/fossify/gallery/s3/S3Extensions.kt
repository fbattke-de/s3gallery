package org.fossify.gallery.s3

import android.app.Activity
import android.content.Context
import android.graphics.Point
import android.view.Menu
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.fossify.commons.extensions.formatAsResolution
import org.fossify.commons.extensions.formatDate
import org.fossify.commons.extensions.formatSize
import org.fossify.commons.extensions.getDoesFilePathExist
import org.fossify.commons.extensions.showErrorToast
import org.fossify.commons.helpers.*
import org.fossify.gallery.R
import org.fossify.gallery.extensions.config
import org.fossify.gallery.helpers.*
import org.fossify.gallery.models.Medium
import kotlin.concurrent.thread

fun String.isS3Path() = this == S3Library.root || startsWith("${S3Library.root}/")

private val anyS3Root = Regex("/data/(user/\\d+|data)/[^/,\"]+/no_backup/s3/library(?=[/,\"]|$)")

/** Settings of an app with another id contain its data folder in the paths of the S3 library. */
fun String.withOwnS3Root() = replace(anyS3Root) { S3Library.root }

/** The name of the top folder of the library, which can be changed in the settings. */
val Context.s3DisplayName get() = S3Library.settings.displayName.ifEmpty { getString(R.string.s3_library) }

/** Only for showing: S3 paths start with the name of the library instead of the folder inside the app. */
fun Context.getDisplayPath(path: String) = if (path.isS3Path()) s3DisplayName + path.removePrefix(S3Library.root) else path

fun Medium.isS3() = path.isS3Path()

/** What Glide should load for the thumbnail of this path */
fun String.toThumbnailModel(): Any = if (isS3Path()) S3Thumbnail(this) else this

fun Context.doesMediaPathExist(path: String, otgPath: String? = null): Boolean {
    return if (path.isS3Path()) S3Library.find(path) != null || S3Library.hasFolder(path) else getDoesFilePathExist(path, otgPath)
}

/** S3 photos are also found by place and by folder. */
fun Medium.matchesSearch(text: String): Boolean {
    if (name.contains(text, true)) return true
    if (!isS3()) return false
    val item = S3Library.findOrNull(path) ?: return false
    return item.place.contains(text, true) || item.dir.contains(text, true)
}

/** From the index, because the original is usually not on the phone. */
fun Context.getS3ExtendedDetails(medium: Medium): String {
    val item = S3Library.find(medium.path) ?: return ""
    val flags = config.extendedDetails
    val details = ArrayList<String>()
    if (flags and EXT_NAME != 0) details += item.name
    if (flags and EXT_PATH != 0) details += "$s3DisplayName/${item.dir}"
    if (flags and EXT_SIZE != 0) details += item.size.formatSize()
    if (flags and EXT_RESOLUTION != 0 && item.width > 0) details += Point(item.width, item.height).formatAsResolution()
    if (flags and EXT_LAST_MODIFIED != 0) details += item.modified.formatDate(this)
    if (flags and EXT_DATE_TAKEN != 0) details += item.taken.formatDate(this)
    if (flags and EXT_GPS != 0 && item.hasLocation) details += "${item.latitude},  ${item.longitude}"
    if (flags and EXT_GPS != 0 && item.place.isNotEmpty()) details += item.place
    return details.joinToString("\n")
}

/** The app only reads from S3, so everything that would change a file is hidden. */
fun Menu.hideItems(vararg ids: Int) = ids.forEach { findItem(it)?.isVisible = false }

/** Downloads the originals of S3 photos before [action], which then finds them at their paths. */
fun Activity.withOriginals(paths: List<String>, action: () -> Unit) {
    val missing = paths.filter { it.isS3Path() && !S3Library.hasOriginal(it) }
    if (missing.isEmpty()) {
        action()
        return
    }

    val cancel = S3Cancel()
    val dialog: AlertDialog = MaterialAlertDialogBuilder(this)
        .setTitle(R.string.s3_loading_originals)
        .setMessage(" ")
        .setNegativeButton(org.fossify.commons.R.string.cancel) { _, _ -> cancel.cancel() }
        .setCancelable(false)
        .show()

    thread {
        var error: Exception? = null
        try {
            missing.forEachIndexed { i, path ->
                if (cancel.isCancelled) return@forEachIndexed
                val total = S3Library.find(path)?.size ?: 0L
                fun show(done: Long) = runOnUiThread {
                    if (dialog.isShowing) dialog.setMessage("${i + 1}/${missing.size}: ${done.formatSize()} / ${total.formatSize()}")
                }
                show(0)
                S3Library.downloadOriginal(path, cancel, ::show)
            }
        } catch (e: Exception) {
            error = e
        }
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            dialog.dismiss()
            when {
                cancel.isCancelled -> Unit
                error != null -> showErrorToast(error)
                else -> action()
            }
        }
    }
}
