// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm.ui

import uk.jj.swarm.Kind
import uk.jj.swarm.engine.TFile

/** Swarm Pro 1.5: what a torrent's file is doing, for the status filter on the Files tab. */
enum class FileStatus(val label: String) { ALL("All"), DOWNLOADING("Downloading"), DONE("Done"), SKIPPED("Skipped"), NOT_STARTED("Not started") }

/** Swarm Pro 1.5: the ways the Files tab can be sorted. */
enum class FileSort(val label: String) { ORDER("Torrent order"), NAME("Name"), SIZE("Size"), PROGRESS("% downloaded"), TYPE("Type") }

/**
 * Swarm Pro 1.5: filtering and sorting a torrent's file list. Kept apart from the screen so it can be tested on its own.
 * The filters work on every file in the torrent; Download all and Skip all change only the files the list is showing.
 */
object FileList {
    /** The type chips, in the order they are shown. Only the types a torrent actually has are offered. */
    val TYPES = listOf("Video", "Music", "Pictures", "Books", "Archives", "Other")

    data class Query(val status: FileStatus = FileStatus.ALL, val type: String? = null, val text: String = "",
                     val sort: FileSort = FileSort.ORDER, val desc: Boolean = false)

    fun name(f: TFile): String = f.path.substringAfterLast('/')
    fun folder(f: TFile): String = f.path.substringBeforeLast('/', "")

    fun typeOf(path: String): String = when (Kind.typeOfFile(path)) {
        "Video" -> "Video"; "Audio" -> "Music"; "Images" -> "Pictures"; "Books" -> "Books"; "Archives" -> "Archives"; else -> "Other"
    }

    fun isPicture(path: String): Boolean = Kind.ext(path) in Kind.IMAGE

    fun status(f: TFile): FileStatus = when {
        f.priority == 0 -> FileStatus.SKIPPED
        f.size <= 0L || f.done >= f.size -> FileStatus.DONE
        f.done <= 0L -> FileStatus.NOT_STARTED
        else -> FileStatus.DOWNLOADING
    }

    /** All of the file is on the phone (even if it has since been unticked), so it can be shown. */
    fun complete(f: TFile): Boolean = f.gone == null && (f.size <= 0L || f.done >= f.size)

    fun percent(f: TFile): Int = if (f.size <= 0L) 100 else (f.done * 100 / f.size).toInt().coerceIn(0, 100)
    private fun fraction(f: TFile): Double = if (f.size <= 0L) 1.0 else f.done.toDouble() / f.size

    /** Every word typed has to appear in the file's name or folder, in any order, any case. */
    fun matches(f: TFile, text: String): Boolean {
        val words = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return words.all { f.path.contains(it, ignoreCase = true) }
    }

    /** The files the list shows for [q], in its order. */
    fun apply(files: List<TFile>, q: Query): List<TFile> {
        val kept = files.filter { f ->
            (q.status == FileStatus.ALL || status(f) == q.status) && (q.type == null || typeOf(f.path) == q.type) && matches(f, q.text)
        }
        val cmp: Comparator<TFile> = when (q.sort) {
            FileSort.ORDER -> compareBy { it.index }
            FileSort.NAME -> Comparator { a, b -> natural(name(a), name(b)).takeIf { it != 0 } ?: a.index.compareTo(b.index) }
            FileSort.SIZE -> compareBy<TFile> { it.size }.thenBy { it.index }
            FileSort.PROGRESS -> compareBy<TFile> { fraction(it) }.thenBy { it.index }
            FileSort.TYPE -> Comparator { a, b ->
                TYPES.indexOf(typeOf(a.path)).compareTo(TYPES.indexOf(typeOf(b.path))).takeIf { it != 0 }
                    ?: natural(name(a), name(b)).takeIf { it != 0 } ?: a.index.compareTo(b.index)
            }
        }
        return kept.sortedWith(if (q.desc) cmp.reversed() else cmp)
    }

    /** The direction a sort starts in when it is picked: biggest and most downloaded first, the rest A to Z. */
    fun startsDescending(s: FileSort): Boolean = s == FileSort.SIZE || s == FileSort.PROGRESS

    /** The sort in plain words, shown under the filters. */
    fun describe(s: FileSort, desc: Boolean): String = when (s) {
        FileSort.ORDER -> if (desc) "Torrent order, reversed" else "Torrent order"
        FileSort.NAME -> if (desc) "Name, Z to A" else "Name, A to Z"
        FileSort.SIZE -> if (desc) "Biggest first" else "Smallest first"
        FileSort.PROGRESS -> if (desc) "Most downloaded first" else "Least downloaded first"
        FileSort.TYPE -> if (desc) "Type, Z to A" else "Type, A to Z"
    }

    /** What Download all would change: skipped files, leaving out those sealed into the vault or deleted. */
    fun toDownload(shown: List<TFile>): List<TFile> = shown.filter { it.priority == 0 && it.gone == null }
    /** What Skip all would change. */
    fun toSkip(shown: List<TFile>): List<TFile> = shown.filter { it.priority != 0 }
    /** What Download first would change: wanted or skipped files that aren't finished, sealed and deleted ones left out. */
    fun toFirst(chosen: List<TFile>): List<TFile> = chosen.filter { it.gone == null && it.priority != 7 && status(it) != FileStatus.DONE }

    /** How many files each status chip would show, given the type and search filters already on. */
    fun statusCounts(files: List<TFile>, q: Query): Map<FileStatus, Int> {
        val base = files.filter { (q.type == null || typeOf(it.path) == q.type) && matches(it, q.text) }
        return FileStatus.entries.associateWith { s -> if (s == FileStatus.ALL) base.size else base.count { status(it) == s } }
    }

    /** How many files of each type the torrent has, given the status and search filters already on. Types with none are left out. */
    fun typeCounts(files: List<TFile>, q: Query): List<Pair<String, Int>> {
        val base = files.filter { (q.status == FileStatus.ALL || status(it) == q.status) && matches(it, q.text) }
        val present = files.map { typeOf(it.path) }.toSet()
        return TYPES.filter { it in present }.map { t -> t to base.count { typeOf(it.path) == t } }
    }

    /** "done", "64%", "skipped", "in vault" and so on, for one row. */
    fun stateText(f: TFile): String = when {
        f.gone == "sealed" -> "sealed in vault"
        f.gone != null -> "deleted"
        f.priority == 0 -> "skipped"
        status(f) == FileStatus.DONE -> "done"
        f.priority == 7 -> "${percent(f)}% · first"
        else -> "${percent(f)}%"
    }

    /** Compares names the way people read them: "Episode 2" before "Episode 10". */
    fun natural(a: String, b: String): Int {
        var i = 0; var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]; val cb = b[j]
            if (ca.isDigit() && cb.isDigit()) {
                val si = i; while (i < a.length && a[i].isDigit()) i++
                val sj = j; while (j < b.length && b[j].isDigit()) j++
                val na = a.substring(si, i).trimStart('0'); val nb = b.substring(sj, j).trimStart('0')
                if (na.length != nb.length) return na.length.compareTo(nb.length)
                val c = na.compareTo(nb); if (c != 0) return c
            } else {
                val c = ca.lowercaseChar().compareTo(cb.lowercaseChar()); if (c != 0) return c
                i++; j++
            }
        }
        return (a.length - i).compareTo(b.length - j)
    }
}
