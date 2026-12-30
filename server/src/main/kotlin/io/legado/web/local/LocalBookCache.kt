package io.legado.web.local

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

/**
 * 解析好的本地书（UMD 整本解压在内存里、MOBI 持有打开的文件）的小型 LRU 缓存：
 * 读一章不必重新解析整本书。文件被替换（修改时间变化）或被挤出缓存时关闭旧对象。
 */
object LocalBookCache {

    private const val MAX = 4

    private data class FileVersion(val modified: FileTime, val size: Long, val fileKey: Any?)

    private class Entry(val version: FileVersion, val value: Any) {
        var users = 0
        var retired = false
    }

    private class Opening(val version: FileVersion)

    // Guard both maps and entry lease counts with the map monitor. Only published entries use LRU slots.
    private val map = LinkedHashMap<String, Entry>(8, 0.75f, true)
    private val openings = mutableMapOf<String, Opening>()

    private fun fileVersion(file: File): FileVersion = try {
        val attributes = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
        FileVersion(attributes.lastModifiedTime(), attributes.size(), attributes.fileKey())
    } catch (_: IOException) {
        // Let the parser report missing or unreadable files as before.
        FileVersion(FileTime.fromMillis(file.lastModified()), file.length(), null)
    }

    private fun Entry.close() {
        runCatching { (value as? AutoCloseable)?.close() ?: (value as? io.legado.app.lib.mobi.MobiBook)?.close() }
    }

    private fun retire(entry: Entry): Entry? {
        entry.retired = true
        return entry.takeIf { it.users == 0 }
    }

    private fun acquire(file: File, open: (File) -> Any): Entry {
        val key = file.absolutePath
        while (true) {
            val (seenEntry, seenOpening) = synchronized(map) { map[key] to openings[key] }
            val version = fileVersion(file)
            var retired: Entry? = null
            val opening = synchronized(map) {
                // A filesystem observation must not invalidate an entry published while we were taking it.
                if (map[key] !== seenEntry || openings[key] !== seenOpening) return@synchronized null
                if (seenEntry != null && seenEntry.version == version) {
                    seenEntry.users++
                    return seenEntry
                }
                retired = map.remove(key)?.let(::retire)
                seenOpening?.takeIf { it.version == version }
                    ?: Opening(version).also { openings[key] = it }
            }
            retired?.close()
            if (opening != null) openEntry(file, key, opening, open)?.let { return it }
        }
    }

    private fun openEntry(file: File, key: String, opening: Opening, open: (File) -> Any): Entry? = synchronized(opening) {
        if (synchronized(map) { openings[key] !== opening }) return null
        var candidate: Entry? = null
        var published = false
        try {
            val entry = Entry(opening.version, open(file)).apply { users = 1 }
            candidate = entry
            val version = fileVersion(file)
            val retired = synchronized(map) {
                if (openings[key] !== opening || opening.version != version) return null
                openings.remove(key)
                map[key] = entry
                published = true
                trimCache()
            }
            retired?.close()
            entry
        } finally {
            if (!published) {
                synchronized(map) { if (openings[key] === opening) openings.remove(key) }
                candidate?.close()
            }
        }
    }

    private fun trimCache(): Entry? {
        if (map.size <= MAX) return null
        val iterator = map.values.iterator()
        val eldest = iterator.next()
        iterator.remove()
        return retire(eldest)
    }

    /** Keep the entry alive and serialize access to its parser for the duration of [read]. */
    @Suppress("UNCHECKED_CAST")
    fun <T : Any, R> read(file: File, open: (File) -> T, read: (T) -> R): R {
        val entry = acquire(file, open)
        try {
            return synchronized(entry) { read(entry.value as T) }
        } finally {
            val retired = synchronized(map) {
                entry.users--
                entry.takeIf { it.retired && it.users == 0 }
            }
            retired?.close()
        }
    }

    /** 删除书籍文件前调用 */
    fun evict(file: File) {
        val key = file.absolutePath
        val retired = synchronized(map) {
            openings.remove(key)
            map.remove(key)?.let(::retire)
        }
        retired?.close()
    }
}
