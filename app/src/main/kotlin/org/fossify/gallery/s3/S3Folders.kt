package org.fossify.gallery.s3

import android.content.Context
import org.fossify.commons.helpers.SORT_BY_COUNT
import org.fossify.commons.helpers.SORT_BY_DATE_MODIFIED
import org.fossify.commons.helpers.SORT_BY_DATE_TAKEN
import org.fossify.commons.helpers.SORT_BY_NAME
import org.fossify.commons.helpers.SORT_BY_PATH
import org.fossify.commons.helpers.SORT_BY_SIZE
import org.fossify.gallery.extensions.config
import org.fossify.gallery.extensions.getFolderNameFromPath
import org.fossify.gallery.extensions.getPathLocation
import org.fossify.gallery.extensions.isSortingAscending
import org.fossify.gallery.models.Directory

/**
 * "Group direct subfolders" for the library: one folder on the main screen, below it the same levels as on
 * the computer. Unlike the grouping of local folders, it keeps levels without own photos and is fast with
 * thousands of folders.
 */
fun Context.groupS3Directories(dirs: List<Directory>, currentPathPrefix: String): List<Directory> {
    if (dirs.isEmpty()) return emptyList()
    if (currentPathPrefix.isEmpty()) return listOf(s3Parent(S3Library.root, dirs))

    val start = currentPathPrefix.length + 1
    val grouped = dirs.filter { it.path.startsWith("$currentPathPrefix/") }
        .groupBy { it.path.substring(0, it.path.indexOf('/', start).takeIf { end -> end > 0 } ?: it.path.length) }
        .mapTo(ArrayList()) { (path, members) -> s3Parent(path, members) }
    // its own photos are next to the subfolders
    dirs.firstOrNull { it.path == currentPathPrefix }?.let {
        grouped += it.copy(subfoldersCount = 1, subfoldersMediaCount = it.mediaCnt)
    }
    return grouped
}

/** The folder [path] standing for [members], which are itself and everything below. */
private fun Context.s3Parent(path: String, members: List<Directory>): Directory {
    val count = members.sumOf { it.mediaCnt }
    members.firstOrNull { it.path == path }?.let {
        return it.copy(subfoldersCount = members.size, subfoldersMediaCount = count)
    }

    val ascending = config.directorySorting.isSortingAscending()
    val name = getFolderNameFromPath(path)
    val size = members.sumOf { it.size }
    val modified = if (ascending) members.minOf { it.modified } else members.maxOf { it.modified }
    val taken = if (ascending) members.minOf { it.taken } else members.maxOf { it.taken }
    val cover = config.parseAlbumCovers().firstOrNull { it.path == path && doesMediaPathExist(it.tmb) }?.tmb
    val sorting = config.directorySorting
    return Directory(
        id = null,
        path = path,
        tmb = cover ?: members.maxBy { it.taken }.tmb,
        name = name,
        mediaCnt = count,
        modified = modified,
        taken = taken,
        size = size,
        location = getPathLocation(path),
        types = members.fold(0) { types, dir -> types or dir.types },
        sortValue = when {
            sorting and SORT_BY_NAME != 0 -> name
            sorting and SORT_BY_PATH != 0 -> path
            sorting and SORT_BY_SIZE != 0 -> size.toString()
            sorting and SORT_BY_COUNT != 0 -> count.toString()
            sorting and SORT_BY_DATE_MODIFIED != 0 -> modified.toString()
            sorting and SORT_BY_DATE_TAKEN != 0 -> taken.toString()
            else -> ""
        },
        subfoldersCount = members.size,
        subfoldersMediaCount = count,
        containsMediaFilesDirectly = false
    )
}
