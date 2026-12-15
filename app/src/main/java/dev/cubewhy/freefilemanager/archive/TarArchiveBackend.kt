package dev.cubewhy.freefilemanager.archive

import com.github.luben.zstd.ZstdInputStream
import com.github.luben.zstd.ZstdOutputStream
import dev.cubewhy.freefilemanager.vfs.VfsManager
import dev.cubewhy.freefilemanager.vfs.VfsUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.apache.commons.compress.compressors.lz4.FramedLZ4CompressorInputStream
import org.apache.commons.compress.compressors.lz4.FramedLZ4CompressorOutputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.InputStream
import java.util.Date

class TarArchiveBackend(private val cacheDir: File) : ArchiveBackend {
    override val id: String = "tar"
    override val displayName: String = "TAR Archive (.tar.*)"
    override val supportedExtensions: Set<String> = setOf(
        "tar",
        "tar.gz", "tgz",
        "tar.zst", "tzst",
        "tar.lz4", "tlz4",
        "tar.bz2", "tbz2",
        "tar.xz", "txz"
    )
    override val capabilities = ArchiveCapabilities(
        canRead = true,
        canModifyInPlace = false,
        compression = CompressionCapabilities(
            supportsPassword = false,
            supportsSplit = true,
            supportsMultipleEntries = true,
            supportedAlgorithms = listOf(
                CompressionAlgorithm.GZIP,
                CompressionAlgorithm.ZSTD,
                CompressionAlgorithm.LZ4,
                CompressionAlgorithm.XZ,
                CompressionAlgorithm.BZIP2,
                CompressionAlgorithm.STORE
            ),
            defaultAlgorithm = CompressionAlgorithm.ZSTD
        )
    )

    override fun matchFileNameScore(fileName: String): Int {
        val candidate = ArchiveUtils.stripNumericVolumeSuffix(fileName) ?: fileName
        return super.matchFileNameScore(candidate)
    }

    override fun isPotentialSplitVolume(fileName: String): Boolean =
        ArchiveUtils.stripNumericVolumeSuffix(fileName) != null

    override fun resolveVolumeNames(
        targetFileName: String,
        siblingFileNames: List<String>
    ): List<String> {
        val baseName = ArchiveUtils.stripNumericVolumeSuffix(targetFileName) ?: return emptyList()
        return ArchiveUtils.collectNumericVolumes(baseName, siblingFileNames)
    }

    private fun resolveLocalVolumeFiles(archiveFile: File): List<File> {
        if (!isPotentialSplitVolume(archiveFile.name)) return listOf(archiveFile)
        val parentDir = archiveFile.parentFile ?: return listOf(archiveFile)
        val siblings = parentDir.listFiles()?.filter { it.isFile }?.map { it.name }.orEmpty()
        val volumeNames = resolveVolumeNames(archiveFile.name, siblings)
        return if (volumeNames.isEmpty()) {
            listOf(archiveFile)
        } else {
            volumeNames.map { File(parentDir, it) }
        }
    }

    override suspend fun readEntries(
        archiveFile: File,
        archiveName: String,
        password: String?
    ): List<ArchiveEntryInfo> {
        val list = mutableListOf<ArchiveEntryInfo>()
        openTarStream(archiveFile).use { tar ->
            var e = tar.nextEntry
            while (e != null) {
                currentCoroutineContext().ensureActive()
                val normalized = normalizeEntryPath(e.name)
                if (normalized != null) {
                    list.add(
                        ArchiveEntryInfo(
                            path = if (e.isDirectory) "$normalized/" else normalized,
                            isDirectory = e.isDirectory,
                            size = e.size.coerceAtLeast(0L),
                            lastModified = e.modTime.time
                        )
                    )
                }
                e = tar.nextEntry
            }
        }
        return list
    }

    override fun openEntryStream(
        archiveFile: File,
        innerPath: String,
        password: String?
    ): InputStream {
        val normalizedTarget = normalizeEntryPath(innerPath)
            ?: throw FileNotFoundException(innerPath)

        val tar = openTarStream(archiveFile)
        try {
            var e = tar.nextEntry
            while (e != null) {
                if (normalizeEntryPath(e.name) == normalizedTarget) {
                    return tar
                }
                e = tar.nextEntry
            }
            tar.close()
            throw FileNotFoundException(innerPath)
        } catch (t: Throwable) {
            runCatching { tar.close() }
            throw t
        }
    }

    override fun resolveOutputExtension(algorithm: CompressionAlgorithm): String =
        when (algorithm) {
            CompressionAlgorithm.GZIP -> "tar.gz"
            CompressionAlgorithm.ZSTD -> "tar.zst"
            CompressionAlgorithm.LZ4 -> "tar.lz4"
            CompressionAlgorithm.XZ -> "tar.xz"
            CompressionAlgorithm.BZIP2 -> "tar.bz2"
            else -> "tar"
        }

    override suspend fun compress(
        request: CompressionRequest,
        vfsManager: VfsManager,
        onProgress: (OperationProgress) -> Unit
    ): VfsUri? = withContext(Dispatchers.IO) {
        val ext = resolveOutputExtension(request.algorithm)
        val archiveName = if (request.baseName.lowercase().endsWith(".$ext")) {
            request.baseName
        } else {
            "${request.baseName}.$ext"
        }

        val tempFile = File.createTempFile("compress_", ".$ext", cacheDir)
        try {
            val (items, totalBytes) = ArchiveUtils.collectFiles(vfsManager, request.sources)
            var processedBytes = 0L
            var processedItems = 0

            FileOutputStream(tempFile).use { fos ->
                val buffered = BufferedOutputStream(fos, 64 * 1024)
                val compressed = when (request.algorithm) {
                    CompressionAlgorithm.GZIP -> GzipCompressorOutputStream(buffered)
                    CompressionAlgorithm.ZSTD -> ZstdOutputStream(buffered)
                    CompressionAlgorithm.LZ4 -> FramedLZ4CompressorOutputStream(buffered)
                    CompressionAlgorithm.BZIP2 -> BZip2CompressorOutputStream(buffered)
                    CompressionAlgorithm.XZ -> XZCompressorOutputStream(buffered)
                    else -> buffered
                }
                TarArchiveOutputStream(compressed).use { tar ->
                    tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                    tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)
                    for ((node, relPath) in items) {
                        currentCoroutineContext().ensureActive()
                        if (node.isDirectory) {
                            tar.putArchiveEntry(TarArchiveEntry(relPath))
                            tar.closeArchiveEntry()
                        } else {
                            val entry = TarArchiveEntry(relPath).apply {
                                size = node.size.coerceAtLeast(0L)
                                modTime = Date(node.lastModified.takeIf { it > 0 }
                                    ?: System.currentTimeMillis())
                            }
                            tar.putArchiveEntry(entry)
                            vfsManager.openInputStream(node.uri).use { input ->
                                ArchiveUtils.copyStreamCancellable(input, tar) { delta ->
                                    processedBytes += delta
                                    onProgress(
                                        OperationProgress(
                                            currentItem = node.name,
                                            completedBytes = processedBytes,
                                            totalBytes = totalBytes.coerceAtLeast(1L),
                                            completedItems = processedItems,
                                            totalItems = items.size
                                        )
                                    )
                                }
                            }
                            tar.closeArchiveEntry()
                        }
                        processedItems++
                    }
                }
            }

            ArchiveUtils.writeFileToVfsWithOptionalSplit(
                sourceFile = tempFile,
                targetDir = request.targetDir,
                archiveFileName = archiveName,
                splitSizeBytes = request.splitSizeBytes,
                vfsManager = vfsManager,
                conflictSession = request.conflictSession
            )
        } finally {
            tempFile.delete()
        }
    }

    private fun normalizeEntryPath(rawPath: String): String? {
        val segments = rawPath
            .replace('\\', '/')
            .split('/')
            .filter { it.isNotEmpty() && it != "." }
        if (segments.isEmpty()) return null
        return segments.joinToString("/")
    }

    private fun openTarStream(archiveFile: File): TarArchiveInputStream {
        val volumeFiles = resolveLocalVolumeFiles(archiveFile)
        val rawStream = ArchiveUtils.openMultiFileInputStream(volumeFiles)
        val buffered = BufferedInputStream(rawStream, 64 * 1024)
        return try {
            buffered.mark(6)
            val magic = ByteArray(6)
            var readTotal = 0
            while (readTotal < magic.size) {
                val n = buffered.read(magic, readTotal, magic.size - readTotal)
                if (n == -1) break
                readTotal += n
            }
            buffered.reset()

            val unwrapped = unwrapCompressedStream(buffered, magic, readTotal) ?: buffered
            TarArchiveInputStream(unwrapped)
        } catch (t: Throwable) {
            runCatching { buffered.close() }
            throw t
        }
    }

    override fun matchesMagic(header: ByteArray, length: Int, file: File): Boolean {
        if (TarArchiveInputStream.matches(header, length)) return true

        val volumeFiles = runCatching { resolveLocalVolumeFiles(file) }.getOrDefault(listOf(file))
        val buffered = BufferedInputStream(ArchiveUtils.openMultiFileInputStream(volumeFiles), 8 * 1024)
        return try {
            val unwrapped = unwrapCompressedStream(buffered, header, length) ?: return false
            unwrapped.use { stream ->
                val tarHeader = ByteArray(512)
                var total = 0
                while (total < tarHeader.size) {
                    val n = stream.read(tarHeader, total, tarHeader.size - total)
                    if (n == -1) break
                    total += n
                }
                total > 0 && TarArchiveInputStream.matches(tarHeader, total)
            }
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { buffered.close() }
        }
    }

    private fun unwrapCompressedStream(
        buffered: InputStream,
        magic: ByteArray,
        readTotal: Int
    ): InputStream? = when {
        ArchiveUtils.hasPrefix(magic, readTotal, 0x1F, 0x8B) ->
            GzipCompressorInputStream(buffered)
        ArchiveUtils.hasPrefix(magic, readTotal, 0x28, 0xB5, 0x2F, 0xFD) ->
            ZstdInputStream(buffered)
        ArchiveUtils.hasPrefix(magic, readTotal, 0x04, 0x22, 0x4D, 0x18) ->
            FramedLZ4CompressorInputStream(buffered, true)
        ArchiveUtils.hasPrefix(magic, readTotal, 0x42, 0x5A, 0x68) ->
            BZip2CompressorInputStream(buffered, true)
        ArchiveUtils.hasPrefix(magic, readTotal, 0xFD, 0x37, 0x7A, 0x58, 0x5A, 0x00) ->
            XZCompressorInputStream(buffered)
        else -> null
    }
}