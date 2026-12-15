package dev.cubewhy.freefilemanager.archive

import dev.cubewhy.freefilemanager.task.ConflictSession
import dev.cubewhy.freefilemanager.task.ResolvedConflict
import dev.cubewhy.freefilemanager.vfs.VfsManager
import dev.cubewhy.freefilemanager.vfs.VfsNode
import dev.cubewhy.freefilemanager.vfs.VfsUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale

data class ArchiveEntryInfo(
    val path: String,
    val isDirectory: Boolean,
    val size: Long,
    val lastModified: Long
)

enum class CompressionAlgorithm(val label: String) {
    STORE("Store (No compression)"),
    DEFLATE("Deflate"),
    LZMA2("LZMA2"),
    LZMA("LZMA"),
    GZIP("Gzip"),
    BZIP2("Bzip2"),
    XZ("XZ"),
    ZSTD("Zstandard (zstd)"),
    LZ4("LZ4"),
}

data class CompressionLevelSpec(
    val min: Int,
    val max: Int,
    val defaultLevel: Int
) {
    init {
        require(min < max) { "min ($min) must be less than max ($max)" }
        require(defaultLevel in min..max) { "defaultLevel ($defaultLevel) must be within $min..$max" }
    }

    val steps: Int
        get() = (max - min - 1).coerceAtLeast(0)
}

data class CompressionCapabilities(
    val supportsPassword: Boolean,
    val supportsSplit: Boolean,
    val supportsMultipleEntries: Boolean = true,
    val supportedAlgorithms: List<CompressionAlgorithm>,
    val defaultAlgorithm: CompressionAlgorithm = supportedAlgorithms.first()
)

data class ArchiveCapabilities(
    val canRead: Boolean = false,
    val canModifyInPlace: Boolean = false,
    val compression: CompressionCapabilities? = null
) {
    val canCompress: Boolean get() = compression != null
}

data class CompressionRequest(
    val sources: List<VfsNode>,
    val targetDir: VfsUri,
    val baseName: String,
    val algorithm: CompressionAlgorithm,
    val compressionLevel: Int? = null,
    val workerThreads: Int = ArchiveUtils.defaultWorkerCount(),
    val password: String? = null,
    val splitSizeBytes: Long? = null,
    val conflictSession: ConflictSession = ConflictSession()
)

data class OperationProgress(
    val currentItem: String,
    val completedBytes: Long,
    val totalBytes: Long,
    val completedItems: Int = 0,
    val totalItems: Int = 0
)

interface ArchiveBackend {
    val id: String
    val displayName: String
    val supportedExtensions: Set<String>
    val capabilities: ArchiveCapabilities

    /**
     * Returns the compression level range and default level for [algorithm],
     * or null if [algorithm] does not support adjustable compression levels.
     */
    fun compressionLevelSpec(algorithm: CompressionAlgorithm): CompressionLevelSpec? = null

    /**
     * Returns a non-negative specificity score if [fileName] is recognized by this backend
     * (including format-specific split volume names), or -1 if unsupported.
     */
    fun matchFileNameScore(fileName: String): Int {
        val lower = fileName.lowercase(Locale.US)
        var best = -1
        for (ext in supportedExtensions) {
            val suffix = ".${ext.lowercase(Locale.US)}"
            if (lower.endsWith(suffix) && ext.length > best) {
                best = ext.length
            }
        }
        return best
    }

    /**
     * Returns true when [fileName] may belong to a multi-volume archive set so sibling
     * files in the same directory should be inspected.
     */
    fun isPotentialSplitVolume(fileName: String): Boolean = false

    /**
     * Resolves the ordered list of volume file names required to read [targetFileName]
     * from [siblingFileNames] in the same directory (starting with the primary/first volume).
     * Returns an empty list if [targetFileName] is a standalone single-file archive.
     */
    fun resolveVolumeNames(
        targetFileName: String,
        siblingFileNames: List<String>
    ): List<String> = emptyList()

    suspend fun readEntries(
        archiveFile: File,
        archiveName: String = archiveFile.name,
        password: String? = null
    ): List<ArchiveEntryInfo> {
        throw UnsupportedOperationException("Archive backend '$id' does not support reading")
    }

    fun openEntryStream(
        archiveFile: File,
        innerPath: String,
        password: String? = null
    ): InputStream {
        throw UnsupportedOperationException("Archive backend '$id' does not support reading")
    }

    fun writeEntry(archiveFile: File, innerPath: String, content: ByteArray) {
        throw UnsupportedOperationException("Archive backend '$id' does not support in-place modification")
    }

    fun createDirectory(archiveFile: File, innerPath: String) {
        throw UnsupportedOperationException("Archive backend '$id' does not support in-place modification")
    }

    fun deleteEntry(archiveFile: File, innerPath: String) {
        throw UnsupportedOperationException("Archive backend '$id' does not support in-place modification")
    }

    fun resolveOutputExtension(algorithm: CompressionAlgorithm): String {
        throw UnsupportedOperationException("Archive backend '$id' does not support compression")
    }

    suspend fun compress(
        request: CompressionRequest,
        vfsManager: VfsManager,
        onProgress: (OperationProgress) -> Unit
    ): VfsUri? {
        throw UnsupportedOperationException("Archive backend '$id' does not support compression")
    }

    fun canModify(archiveFile: File): Boolean = capabilities.canModifyInPlace

    fun matchesMagic(header: ByteArray, length: Int, file: File): Boolean = false
}

internal class ProbedEntryInputStream(
    private val prefix: ByteArray,
    private val prefixLength: Int,
    private val delegate: InputStream,
    private val onClose: () -> Unit
) : InputStream() {
    private var prefixOffset = 0
    private var closed = false

    override fun read(): Int {
        if (prefixOffset < prefixLength) {
            return prefix[prefixOffset++].toInt() and 0xFF
        }
        return delegate.read()
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (prefixOffset < prefixLength) {
            val count = minOf(len, prefixLength - prefixOffset)
            System.arraycopy(prefix, prefixOffset, b, off, count)
            prefixOffset += count
            return count
        }
        return delegate.read(b, off, len)
    }

    override fun available(): Int =
        (prefixLength - prefixOffset).coerceAtLeast(0) + delegate.available()

    override fun close() {
        if (closed) return
        closed = true
        try {
            delegate.close()
        } finally {
            runCatching { onClose() }
        }
    }
}

class ArchiveRegistry {
    private val backends = linkedMapOf<String, ArchiveBackend>()

    fun register(backend: ArchiveBackend) {
        backends[backend.id] = backend
    }

    fun unregister(id: String) {
        backends.remove(id)
    }

    fun allBackends(): List<ArchiveBackend> = backends.values.toList()

    fun readableBackends(): List<ArchiveBackend> =
        backends.values.filter { it.capabilities.canRead }

    fun compressibleBackends(sources: List<VfsNode> = emptyList()): List<ArchiveBackend> {
        val isSingleFile = sources.size == 1 && !sources.first().isDirectory
        return backends.values.filter { backend ->
            val comp = backend.capabilities.compression ?: return@filter false
            sources.isEmpty() || isSingleFile || comp.supportsMultipleEntries
        }
    }

    fun allReadableExtensions(): Set<String> =
        readableBackends().flatMapTo(linkedSetOf()) { it.supportedExtensions }

    fun findById(id: String): ArchiveBackend? = backends[id]

    fun findReadableFor(fileNameOrPath: String): ArchiveBackend? {
        val fileName = fileNameOrPath.substringAfterLast('/').substringAfterLast('\\')
        if (fileName.isEmpty()) return null

        var bestMatch: ArchiveBackend? = null
        var bestScore = -1

        for (backend in backends.values) {
            if (!backend.capabilities.canRead) continue
            val score = backend.matchFileNameScore(fileName)
            if (score > bestScore) {
                bestMatch = backend
                bestScore = score
            }
        }
        return bestMatch
    }

    fun findReadableFor(uri: VfsUri): ArchiveBackend? = findReadableFor(uri.path)

    fun findReadableByMagic(file: File): ArchiveBackend? {
        matchFileMagic(file)?.let { return it }

        // If the user opened a subsequent numeric volume (e.g., archive.002),
        // probe the first volume (archive.001) in the same directory for magic bytes.
        val baseName = ArchiveUtils.stripNumericVolumeSuffix(file.name) ?: return null
        val parentDir = file.parentFile ?: return null
        val firstVolume = parentDir.listFiles()
            ?.firstOrNull { candidate ->
                candidate.isFile &&
                        ArchiveUtils.stripNumericVolumeSuffix(candidate.name)
                            ?.equals(baseName, ignoreCase = true) == true &&
                        ArchiveUtils.parseNumericVolumeIndex(candidate.name) == 1
            }
            ?: return null
        return if (firstVolume != file) matchFileMagic(firstVolume) else null
    }

    private fun matchFileMagic(file: File): ArchiveBackend? {
        if (!file.isFile || !file.canRead()) return null
        val header = ByteArray(512)
        val length = runCatching {
            FileInputStream(file).use { input ->
                var total = 0
                while (total < header.size) {
                    val n = input.read(header, total, header.size - total)
                    if (n == -1) break
                    total += n
                }
                total
            }
        }.getOrDefault(0)
        if (length <= 0) return null

        return backends.values.firstOrNull { backend ->
            backend.capabilities.canRead &&
                    runCatching { backend.matchesMagic(header, length, file) }.getOrDefault(false)
        }
    }

    fun resolveReadable(file: File, fileNameOrPath: String = file.name): ArchiveBackend? =
        findReadableByMagic(file) ?: findReadableFor(fileNameOrPath)

    companion object {
        fun createDefault(cacheDir: File): ArchiveRegistry = ArchiveRegistry().apply {
            register(ZipArchiveBackend(cacheDir))
            register(SevenZArchiveBackend(cacheDir))
            register(TarArchiveBackend(cacheDir))
            register(RarArchiveBackend())
            register(SingleStreamArchiveBackend.gzip(cacheDir))
            register(SingleStreamArchiveBackend.zstd(cacheDir))
            register(SingleStreamArchiveBackend.xz(cacheDir))
            register(SingleStreamArchiveBackend.bzip2(cacheDir))
            register(SingleStreamArchiveBackend.lz4(cacheDir))
            register(SingleStreamArchiveBackend.brotli())
        }
    }
}

internal object ArchiveUtils {
    fun maxWorkerCount(): Int =
        (Runtime.getRuntime().availableProcessors() - 1).coerceAtLeast(1)

    fun defaultWorkerCount(): Int = maxWorkerCount()

    fun cancellableOutputStream(delegate: OutputStream, job: Job?): OutputStream {
        if (job == null) return delegate
        return object : FilterOutputStream(delegate) {
            override fun write(b: Int) {
                if (job.isCancelled) throw IOException("Compression cancelled")
                out.write(b)
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                if (job.isCancelled) throw IOException("Compression cancelled")
                out.write(b, off, len)
            }

            override fun flush() {
                if (job.isCancelled) throw IOException("Compression cancelled")
                out.flush()
            }
        }
    }


    suspend fun collectFiles(
        vfsManager: VfsManager,
        sources: List<VfsNode>
    ): Pair<List<Pair<VfsNode, String>>, Long> {
        val result = mutableListOf<Pair<VfsNode, String>>()
        var totalBytes = 0L

        suspend fun walk(node: VfsNode, relativePath: String) {
            currentCoroutineContext().ensureActive()
            if (node.isDirectory) {
                result.add(node to "${relativePath.trimEnd('/')}/")
                val children = vfsManager.list(node.uri).filterNot { it.isParentEntry }
                for (child in children) {
                    walk(child, "${relativePath.trimEnd('/')}/${child.name}")
                }
            } else {
                result.add(node to relativePath)
                totalBytes += node.size.coerceAtLeast(0L)
            }
        }

        for (src in sources) {
            walk(src, src.name)
        }
        return result to totalBytes
    }

    suspend fun writeFileToVfsWithOptionalSplit(
        sourceFile: File,
        targetDir: VfsUri,
        archiveFileName: String,
        splitSizeBytes: Long?,
        vfsManager: VfsManager,
        conflictSession: ConflictSession = ConflictSession()
    ): VfsUri? {
        val totalSize = sourceFile.length()
        val isSplit = splitSizeBytes != null && splitSizeBytes > 0L && totalSize > splitSizeBytes

        if (!isSplit) {
            val resolvedName = resolveSingleArchiveTargetName(
                sourceFile = sourceFile,
                targetDir = targetDir,
                initialName = archiveFileName,
                vfsManager = vfsManager,
                conflictSession = conflictSession
            ) ?: return null

            val targetUri = vfsManager.resolve(targetDir, resolvedName)
            val existing = vfsManager.stat(targetUri)
            if (existing != null && existing.isDirectory && !existing.isSymlink) {
                throw IOException("Cannot overwrite directory with archive: $resolvedName")
            }

            withContext(Dispatchers.IO) {
                FileInputStream(sourceFile).use { input ->
                    vfsManager.openOutputStream(targetUri).use { output ->
                        copyStreamCancellable(input, output)
                    }
                }
            }
            return targetUri
        }

        val resolved = resolveSplitArchiveTarget(
            sourceFile = sourceFile,
            targetDir = targetDir,
            initialBaseName = archiveFileName,
            vfsManager = vfsManager,
            conflictSession = conflictSession
        ) ?: return null

        val resolvedBaseName = resolved.baseName
        val existingParts = resolved.existingParts
        val buffer = ByteArray(64 * 1024)
        var partIndex = 1
        var firstPartUri: VfsUri? = null
        val writtenPartNames = hashSetOf<String>()

        withContext(Dispatchers.IO) {
            FileInputStream(sourceFile).use { input ->
                var remaining = totalSize
                while (remaining > 0L) {
                    currentCoroutineContext().ensureActive()
                    val partSuffix = (partIndex++).toString().padStart(3, '0')
                    val partName = "$resolvedBaseName.$partSuffix"
                    val partUri = vfsManager.resolve(targetDir, partName)
                    val existing = vfsManager.stat(partUri)
                    if (existing != null && existing.isDirectory && !existing.isSymlink) {
                        throw IOException("Cannot overwrite directory with archive part: $partName")
                    }
                    if (firstPartUri == null) firstPartUri = partUri
                    writtenPartNames.add(partName)

                    var partWritten = 0L
                    vfsManager.openOutputStream(partUri).use { out ->
                        while (partWritten < splitSizeBytes && remaining > 0L) {
                            currentCoroutineContext().ensureActive()
                            val toRead =
                                minOf(buffer.size.toLong(), splitSizeBytes - partWritten).toInt()
                            val read = input.read(buffer, 0, toRead)
                            if (read == -1) {
                                remaining = 0L
                                break
                            }
                            out.write(buffer, 0, read)
                            partWritten += read
                            remaining -= read
                        }
                    }
                }
            }

            // Remove stale split volumes from a previous larger archive
            for (oldPart in existingParts) {
                if (oldPart.name !in writtenPartNames && !(oldPart.isDirectory && !oldPart.isSymlink)) {
                    runCatching { vfsManager.delete(oldPart.uri) }
                }
            }
        }
        return firstPartUri ?: vfsManager.resolve(targetDir, resolvedBaseName)
    }

    private data class ResolvedSplitTarget(
        val baseName: String,
        val existingParts: List<VfsNode>
    )

    private suspend fun resolveSingleArchiveTargetName(
        sourceFile: File,
        targetDir: VfsUri,
        initialName: String,
        vfsManager: VfsManager,
        conflictSession: ConflictSession
    ): String? {
        var candidateName = initialName
        while (true) {
            val candidateUri = vfsManager.resolve(targetDir, candidateName)
            if (!vfsManager.exists(candidateUri)) return candidateName

            val existingNode = vfsManager.stat(candidateUri) ?: VfsNode(
                uri = candidateUri,
                name = candidateName,
                isDirectory = false
            )
            val sourceNode = VfsNode(
                uri = VfsUri.local(sourceFile.absolutePath),
                name = candidateName,
                isDirectory = false,
                size = sourceFile.length(),
                lastModified = sourceFile.lastModified()
            )
            val suggested = vfsManager.generateAutoRenameName(
                parent = targetDir,
                originalName = candidateName,
                isDirectory = false
            )
            when (
                val decision = conflictSession.resolve(
                    source = sourceNode,
                    destination = existingNode,
                    suggestedAutoRename = suggested,
                    allowSkipIfIdentical = false,
                    allowKeepNewer = false,
                    isIdentical = { false }
                )
            ) {
                ResolvedConflict.Skip -> return null
                ResolvedConflict.Overwrite -> return candidateName
                is ResolvedConflict.Rename -> {
                    candidateName = decision.newName
                }
            }
        }
    }

    private suspend fun resolveSplitArchiveTarget(
        sourceFile: File,
        targetDir: VfsUri,
        initialBaseName: String,
        vfsManager: VfsManager,
        conflictSession: ConflictSession
    ): ResolvedSplitTarget? {
        var candidateBase = initialBaseName
        while (true) {
            val existingParts = findExistingSplitParts(targetDir, candidateBase, vfsManager)
            if (existingParts.isEmpty()) {
                return ResolvedSplitTarget(candidateBase, emptyList())
            }

            val firstConflict = existingParts.first()
            val sourceNode = VfsNode(
                uri = VfsUri.local(sourceFile.absolutePath),
                name = "$candidateBase.001",
                isDirectory = false,
                size = sourceFile.length(),
                lastModified = sourceFile.lastModified()
            )
            val suggestedBase = generateSplitAutoRenameBase(targetDir, candidateBase, vfsManager)
            when (
                val decision = conflictSession.resolve(
                    source = sourceNode,
                    destination = firstConflict,
                    suggestedAutoRename = suggestedBase,
                    allowSkipIfIdentical = false,
                    isIdentical = { false }
                )
            ) {
                ResolvedConflict.Skip -> return null
                ResolvedConflict.Overwrite -> {
                    return ResolvedSplitTarget(candidateBase, existingParts)
                }
                is ResolvedConflict.Rename -> {
                    candidateBase = decision.newName.replace(SPLIT_SUFFIX_REGEX, "")
                }
            }
        }
    }

    private suspend fun findExistingSplitParts(
        targetDir: VfsUri,
        baseName: String,
        vfsManager: VfsManager
    ): List<VfsNode> {
        val pattern = Regex("^${Regex.escape(baseName)}\\.\\d{3,}$")
        return runCatching { vfsManager.listLight(targetDir) }
            .getOrDefault(emptyList())
            .filter { !it.isParentEntry && pattern.matches(it.name) }
            .sortedBy { it.name }
    }

    private suspend fun generateSplitAutoRenameBase(
        targetDir: VfsUri,
        originalBase: String,
        vfsManager: VfsManager
    ): String {
        val dot = originalBase.lastIndexOf('.')
        val (rawStem, ext) = if (dot > 0) {
            originalBase.substring(0, dot) to originalBase.substring(dot)
        } else {
            originalBase to ""
        }

        val match = AUTO_RENAME_SUFFIX_REGEX.matchEntire(rawStem)
        val parsedIndex = match?.groupValues?.get(2)?.toIntOrNull()
        val (baseStem, startIndex) = if (match != null && parsedIndex != null) {
            match.groupValues[1] to (parsedIndex + 1)
        } else {
            rawStem to 1
        }

        var index = startIndex
        while (true) {
            val candidate = "$baseStem ($index)$ext"
            if (findExistingSplitParts(targetDir, candidate, vfsManager).isEmpty()) {
                return candidate
            }
            index++
        }
    }

    suspend fun copyStreamCancellable(
        input: InputStream,
        output: OutputStream,
        onBytes: (Long) -> Unit = {}
    ) = withContext(Dispatchers.IO) {
        val buffer = ByteArray(64 * 1024)
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = input.read(buffer)
            if (read == -1) break
            output.write(buffer, 0, read)
            onBytes(read.toLong())
        }
    }

    fun hasPrefix(header: ByteArray, length: Int, vararg expected: Int): Boolean {
        if (length < expected.size) return false
        for (i in expected.indices) {
            if ((header[i].toInt() and 0xFF) != expected[i]) return false
        }
        return true
    }

    fun stripNumericVolumeSuffix(fileName: String): String? {
        val match = NUMERIC_VOLUME_REGEX.matchEntire(fileName) ?: return null
        return match.groupValues[1].takeIf { it.isNotEmpty() }
    }

    fun parseNumericVolumeIndex(fileName: String): Int? {
        val match = NUMERIC_VOLUME_REGEX.matchEntire(fileName) ?: return null
        return match.groupValues[2].toIntOrNull()
    }

    /**
     * Collects and validates a 1-based contiguous numeric split volume set
     * (`<baseName>.001`, `<baseName>.002`, ...) from [siblingNames].
     */
    fun collectNumericVolumes(
        baseName: String,
        siblingNames: List<String>
    ): List<String> {
        val pattern = Regex("^${Regex.escape(baseName)}\\.(\\d{3,})$", RegexOption.IGNORE_CASE)
        val matched = siblingNames.mapNotNull { name ->
            val m = pattern.matchEntire(name) ?: return@mapNotNull null
            val digits = m.groupValues[1]
            val index = digits.toIntOrNull() ?: return@mapNotNull null
            Triple(index, digits.length, name)
        }.sortedBy { it.first }

        if (matched.isEmpty()) {
            throw IOException("No archive volumes found for: $baseName")
        }

        val padWidth = matched.first().second
        val byIndex = matched.associateBy { it.first }
        if (1 !in byIndex) {
            throw IOException("Missing first archive volume: $baseName.${"1".padStart(padWidth, '0')}")
        }

        val maxIndex = matched.last().first
        val ordered = ArrayList<String>(maxIndex)
        for (idx in 1..maxIndex) {
            val item = byIndex[idx]
                ?: throw IOException(
                    "Missing archive volume: $baseName.${idx.toString().padStart(padWidth, '0')}"
                )
            ordered.add(item.third)
        }
        return ordered
    }

    /**
     * Opens a sequential [InputStream] over [files], keeping at most one file descriptor
     * open at a time.
     */
    fun openMultiFileInputStream(files: List<File>): InputStream {
        require(files.isNotEmpty()) { "At least one volume file is required" }
        if (files.size == 1) {
            return FileInputStream(files.first())
        }
        return LazyMultiFileInputStream(files)
    }

    private class LazyMultiFileInputStream(
        private val files: List<File>
    ) : InputStream() {
        private var currentIndex = 0
        private var currentStream: FileInputStream? = FileInputStream(files[0])
        private var closed = false
        private val singleByte = ByteArray(1)

        override fun read(): Int {
            val n = read(singleByte, 0, 1)
            return if (n == -1) -1 else (singleByte[0].toInt() and 0xFF)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (closed) throw IOException("Stream closed")
            if (len == 0) return 0

            while (true) {
                val stream = currentStream ?: return -1
                val count = stream.read(b, off, len)
                if (count >= 0) return count

                runCatching { stream.close() }
                currentIndex++
                currentStream = if (currentIndex < files.size) {
                    FileInputStream(files[currentIndex])
                } else {
                    null
                }
            }
        }

        override fun available(): Int =
            if (closed) 0 else (currentStream?.available() ?: 0)

        override fun close() {
            if (closed) return
            closed = true
            runCatching { currentStream?.close() }
            currentStream = null
        }
    }

    private val NUMERIC_VOLUME_REGEX = Regex("""^(.+)\.(\d{3,})$""")
    private val SPLIT_SUFFIX_REGEX = Regex("""\.\d{3,}$""")
    private val AUTO_RENAME_SUFFIX_REGEX = Regex("""^(.+) \((\d+)\)$""")
}