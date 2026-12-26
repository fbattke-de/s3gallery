package org.fossify.gallery.helpers

import org.fossify.commons.helpers.SORT_BY_COUNT
import org.fossify.commons.helpers.SORT_BY_DATE_MODIFIED
import org.fossify.commons.helpers.SORT_BY_DATE_TAKEN
import org.fossify.commons.helpers.SORT_BY_NAME
import org.fossify.commons.helpers.SORT_BY_PATH
import org.fossify.commons.helpers.SORT_BY_SIZE
import org.fossify.gallery.extensions.isSortingAscending
import org.fossify.gallery.models.Directory
import org.fossify.gallery.models.Medium
import java.util.concurrent.ConcurrentHashMap

/**
 * The oldest and newest dates in every folder. A [Directory] only has the one that the global order needs,
 * a folder with its own order can need the other one.
 */
object DirectoryDates {
    class Dates(val modified: LongRange, val taken: LongRange)

    private val dates = ConcurrentHashMap<String, Dates>()

    fun remember(path: String, media: List<Medium>) {
        if (media.isEmpty()) return
        dates[path] = Dates(
            modified = media.minOf { it.modified }..media.maxOf { it.modified },
            taken = media.minOf { it.taken }..media.maxOf { it.taken }
        )
    }

    fun of(dir: Directory) = dates[dir.path] ?: Dates(dir.modified..dir.modified, dir.taken..dir.taken)
}

/** Copies prepared for another order than the global one, [allDirs] are needed for folders without own media. */
fun List<Directory>.withSortValuesFor(sorting: Int, allDirs: List<Directory>): ArrayList<Directory> = mapTo(ArrayList()) { dir ->
    val members = if (dir.containsMediaFilesDirectly) emptyList() else allDirs.filter { it.path.startsWith("${dir.path}/", true) }
    val dates = members.ifEmpty { listOf(dir) }.map { DirectoryDates.of(it) }
    val ascending = sorting.isSortingAscending()
    val modified = if (ascending) dates.minOf { it.modified.first } else dates.maxOf { it.modified.last }
    val taken = if (ascending) dates.minOf { it.taken.first } else dates.maxOf { it.taken.last }
    dir.copy(
        modified = modified,
        taken = taken,
        sortValue = when {
            sorting and SORT_BY_NAME != 0 -> dir.name
            sorting and SORT_BY_PATH != 0 -> dir.path
            sorting and SORT_BY_SIZE != 0 -> dir.size.toString()
            sorting and SORT_BY_COUNT != 0 -> dir.mediaCnt.toString()
            sorting and SORT_BY_DATE_MODIFIED != 0 -> modified.toString()
            sorting and SORT_BY_DATE_TAKEN != 0 -> taken.toString()
            else -> ""
        }
    )
}
