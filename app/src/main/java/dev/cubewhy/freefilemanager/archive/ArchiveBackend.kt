package dev.cubewhy.freefilemanager.archive

import dev.cubewhy.freefilemanager.vfs.VfsManager
import dev.cubewhy.freefilemanager.vfs.VfsNode
import dev.cubewhy.freefilemanager.vfs.VfsUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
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
    val password: String? = null,
    val splitSizeBytes: Long? = null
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
    ): VfsUri {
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
        val lower = fileNameOrPath.lowercase(Locale.US)
        var bestMatch: ArchiveBackend? = null
        var bestExtLength = -1

        for (backend in backends.values) {
            if (!backend.capabilities.canRead) continue
            for (ext in backend.supportedExtensions) {
                val suffix = ".${ext.lowercase(Locale.US)}"
                if (lower.endsWith(suffix) && ext.length > bestExtLength) {
                    bestMatch = backend
                    bestExtLength = ext.length
                }
            }
        }
        return bestMatch
    }

    fun findReadableFor(uri: VfsUri): ArchiveBackend? = findReadableFor(uri.path)

    fun findReadableByMagic(file: File): ArchiveBackend? {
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
        vfsManager: VfsManager
    ): VfsUri {
        if (splitSizeBytes == null || splitSizeBytes <= 0L || sourceFile.length() <= splitSizeBytes) {
            val targetUri = vfsManager.resolve(targetDir, archiveFileName)
            withContext(Dispatchers.IO) {
                FileInputStream(sourceFile).use { input ->
                    vfsManager.openOutputStream(targetUri).use { output ->
                        copyStreamCancellable(input, output)
                    }
                }
            }
            return targetUri
        }

        val buffer = ByteArray(64 * 1024)
        var partIndex = 1
        var firstPartUri: VfsUri? = null
        withContext(Dispatchers.IO) {
            FileInputStream(sourceFile).use { input ->
                var remaining = sourceFile.length()
                while (remaining > 0L) {
                    currentCoroutineContext().ensureActive()
                    val partSuffix = (partIndex++).toString().padStart(3, '0')
                    val partName = "$archiveFileName.$partSuffix"
                    val partUri = vfsManager.resolve(targetDir, partName)
                    if (firstPartUri == null) firstPartUri = partUri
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
        }
        return firstPartUri ?: vfsManager.resolve(targetDir, archiveFileName)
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
}