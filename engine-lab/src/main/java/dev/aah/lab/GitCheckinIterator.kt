package dev.aah.lab

import org.eclipse.jgit.dircache.DirCacheEntry
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.CoreConfig
import org.eclipse.jgit.lib.FileMode
import org.eclipse.jgit.lib.ObjectInserter
import org.eclipse.jgit.lib.ObjectReader
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.treewalk.TreeWalk
import org.eclipse.jgit.treewalk.WorkingTreeIterator
import org.eclipse.jgit.treewalk.WorkingTreeOptions
import org.eclipse.jgit.util.io.EolStreamTypeUtil
import java.io.UncheckedIOException

/** Resolve attributes in the same index-aware walk used to compare provider files. */
internal abstract class GitCheckinIterator : WorkingTreeIterator {
    private var walk: TreeWalk? = null

    constructor(repository: Repository, entries: Array<Entry>) : super(repository.config.get(WorkingTreeOptions.KEY)) {
        init(entries)
        initRootIterator(repository)
    }

    constructor(parent: GitCheckinIterator, entries: Array<Entry>) : super(parent) {
        walk = parent.walk
        init(entries)
    }

    override fun setDirCacheIterator(walk: TreeWalk?, index: Int) {
        // DiffFormatter creates a checkout walk by default. The first EOL lookup is
        // cached, so select check-in rules before reading attributes or comparing IDs.
        walk?.operationType = TreeWalk.OperationType.CHECKIN_OP
        super.setDirCacheIterator(walk, index)
        this.walk = walk
    }

    override fun compareMetadata(entry: DirCacheEntry): MetadataDiff = when {
        entry.isAssumeValid -> MetadataDiff.EQUAL
        (entry.rawMode and FileMode.TYPE_MASK) != (entryRawMode and FileMode.TYPE_MASK) -> MetadataDiff.DIFFER_BY_METADATA
        else -> MetadataDiff.DIFFER_BY_TIMESTAMP // SAF metadata cannot be compared to the repository's stat cache.
    }

    fun checkinUnavailable(): String? {
        val attributes = walk?.attributes
        val encoding = attributes?.getValue("working-tree-encoding")
        // Git decodes first. EOL conversion alone can delete bytes spanning two UTF-16 code units.
        if (attributes?.isSet("working-tree-encoding") == true ||
            (encoding != null && !encoding.equals("UTF-8", true) && !encoding.equals("UTF8", true))) {
            return "工作区使用不支持的 working-tree-encoding，请在外部 Git 客户端中暂存"
        }
        return if (super.getCleanFilterCommand() != null) "工作区需要外部内容过滤器" else null
    }

    override fun getCleanFilterCommand(): String? {
        checkinUnavailable()?.let { throw UncheckedIOException(ProjectAccessException("Git 文件 $entryPathString：$it")) }
        return null
    }

    // Above its 64 KiB buffer JGit skips even *forced* LF conversion for binary-looking
    // input. Compute the canonical length and ID as streams, keeping only one entry's ID.
    private class Normalized(val file: Entry, val length: Long, val id: ByteArray)
    private var normalized: Normalized? = null
    private fun currentBlob() = normalized?.takeIf { it.file === current() }

    override fun isModified(entry: DirCacheEntry?, forceContentCheck: Boolean, reader: ObjectReader?): Boolean {
        if (entry == null || entry.isAssumeValid || entry.isSkipWorkTree || entryFileMode == FileMode.TREE ||
            eolStreamType != CoreConfig.EolStreamType.TEXT_LF || entryLength <= 64 * 1024) {
            return super.isModified(entry, forceContentCheck, reader)
        }
        val blob = currentBlob() ?: normalizeText(current()).also { normalized = it }
        return entry.objectId.compareTo(blob.id, 0) != 0
    }

    private fun normalizeText(file: Entry): Normalized {
        getCleanFilterCommand()
        fun input() = EolStreamTypeUtil.wrapInputStream(file.openInputStream(), CoreConfig.EolStreamType.TEXT_LF)
        val length = input().use { stream ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var bytes = 0L
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                bytes += count
            }
            bytes
        }
        val id = input().use { stream ->
            val blob = ObjectInserter.Formatter().use { it.idFor(Constants.OBJ_BLOB, length, stream) }
            if (stream.read() != -1) throw ProjectAccessException("读取期间 Git 工作区文件发生变化：$entryPathString")
            blob
        }
        return Normalized(file, length, ByteArray(Constants.OBJECT_ID_LENGTH).also { id.copyRawTo(it, 0) })
    }

    override fun idBuffer(): ByteArray = currentBlob()?.id ?: super.idBuffer()
    override fun idOffset(): Int = if (currentBlob() != null) 0 else super.idOffset()
    override fun getEntryContentLength(): Long = currentBlob()?.length ?: super.getEntryContentLength()
}
