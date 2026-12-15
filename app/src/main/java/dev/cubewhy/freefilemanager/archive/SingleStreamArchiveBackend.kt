package dev.cubewhy.freefilemanager.archive

import com.github.luben.zstd.Zstd
import com.github.luben.zstd.ZstdInputStream
import com.github.luben.zstd.ZstdOutputStream
import dev.cubewhy.freefilemanager.vfs.VfsManager
import dev.cubewhy.freefilemanager.vfs.VfsUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.apache.commons.compress.compressors.gzip.GzipParameters
import org.apache.commons.compress.compressors.lz4.FramedLZ4CompressorInputStream
import org.apache.commons.compress.compressors.lz4.FramedLZ4CompressorOutputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import org.brotli.dec.BrotliInputStream
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale

class SingleStreamArchiveBackend(
    override val id: String,
    override val displayName: String,
    private val primaryExtension: String,
    override val supportedExtensions: Set<String> = setOf(primaryExtension),
    private val cacheDir: File? = null,
    private val algorithm: CompressionAlgorithm? = null,
    private val levelSpec: CompressionLevelSpec? = null,
    private val wrapInput: (InputStream) -> InputStream,
    private val wrapOutput: ((
        out: OutputStream,
        level: Int?,
        workers: Int,
        job: Job?,
        onCommittedBytes: (Long) -> Unit
    ) -> OutputStream)? = null,
    private val probeUncompressedSize: (File) -> Long = { 0L },
    private val magicMatcher: (ByteArray, Int) -> Boolean = { _, _ -> false }
) : ArchiveBackend {

    override val capabilities = ArchiveCapabilities(
        canRead = true,
        canModifyInPlace = false,
        compression = if (wrapOutput != null && algorithm != null && cacheDir != null) {
            CompressionCapabilities(
                supportsPassword = false,
                supportsSplit = true,
                supportsMultipleEntries = false,
                supportedAlgorithms = listOf(algorithm),
                defaultAlgorithm = algorithm
            )
        } else {
            null
        }
    )

    override fun compressionLevelSpec(algorithm: CompressionAlgorithm): CompressionLevelSpec? =
        if (algorithm == this.algorithm) levelSpec else null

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
        val volumeFiles = resolveLocalVolumeFiles(archiveFile)
        val firstVolume = volumeFiles.first()
        val innerName = stripExtension(archiveName)
        val size = runCatching { probeUncompressedSize(firstVolume) }.getOrDefault(0L)
            .coerceAtLeast(0L)
        return listOf(
            ArchiveEntryInfo(
                path = innerName,
                isDirectory = false,
                size = size,
                lastModified = firstVolume.lastModified()
            )
        )
    }

    override fun openEntryStream(
        archiveFile: File,
        innerPath: String,
        password: String?
    ): InputStream {
        val volumeFiles = resolveLocalVolumeFiles(archiveFile)
        val rawStream = ArchiveUtils.openMultiFileInputStream(volumeFiles)
        val buffered = BufferedInputStream(rawStream, 64 * 1024)
        return try {
            wrapInput(buffered)
        } catch (t: Throwable) {
            runCatching { buffered.close() }
            throw t
        }
    }

    override fun resolveOutputExtension(algorithm: CompressionAlgorithm): String = primaryExtension

    override suspend fun compress(
        request: CompressionRequest,
        vfsManager: VfsManager,
        onProgress: (OperationProgress) -> Unit
    ): VfsUri? = withContext(Dispatchers.IO) {
        val encoder = wrapOutput
            ?: throw UnsupportedOperationException("Backend '$id' is read-only")
        val workCacheDir = cacheDir
            ?: throw UnsupportedOperationException("Cache directory not configured for '$id'")

        val source = request.sources.singleOrNull()
            ?: throw IllegalArgumentException("'$displayName' supports compressing a single file only")
        if (source.isDirectory) {
            throw IllegalArgumentException("'$displayName' cannot compress a directory; use TAR instead")
        }

        val archiveName =
            if (request.baseName.lowercase(Locale.US).endsWith(".$primaryExtension")) {
                request.baseName
            } else {
                "${request.baseName}.$primaryExtension"
            }

        val resolvedLevel = levelSpec?.let { spec ->
            (request.compressionLevel ?: spec.defaultLevel).coerceIn(spec.min, spec.max)
        }
        val workers = request.workerThreads.coerceIn(1, ArchiveUtils.maxWorkerCount())
        val isParallelZstd = algorithm == CompressionAlgorithm.ZSTD && workers > 1

        val tempFile = File.createTempFile("compress_", ".$primaryExtension", workCacheDir)
        try {
            val totalBytes = source.size.coerceAtLeast(1L)
            var completedBytes = 0L
            val parentJob = currentCoroutineContext()[Job]

            FileOutputStream(tempFile).use { fos ->
                val buffered = ArchiveUtils.cancellableOutputStream(
                    BufferedOutputStream(fos, 64 * 1024),
                    parentJob
                )
                encoder(buffered, resolvedLevel, workers, parentJob) { committedDelta ->
                    completedBytes += committedDelta
                    onProgress(
                        OperationProgress(
                            currentItem = source.name,
                            completedBytes = completedBytes.coerceIn(0L, totalBytes),
                            totalBytes = totalBytes,
                            completedItems = 0,
                            totalItems = 1
                        )
                    )
                }.use { out ->
                    vfsManager.openInputStream(source.uri).use { input ->
                        ArchiveUtils.copyStreamCancellable(input, out) { delta ->
                            if (!isParallelZstd) {
                                completedBytes += delta
                                onProgress(
                                    OperationProgress(
                                        currentItem = source.name,
                                        completedBytes = completedBytes.coerceIn(0L, totalBytes),
                                        totalBytes = totalBytes,
                                        completedItems = 0,
                                        totalItems = 1
                                    )
                                )
                            }
                        }
                    }
                }
            }

            currentCoroutineContext().ensureActive()
            onProgress(
                OperationProgress(
                    currentItem = source.name,
                    completedBytes = totalBytes,
                    totalBytes = totalBytes,
                    completedItems = 1,
                    totalItems = 1
                )
            )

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

    override fun matchesMagic(header: ByteArray, length: Int, file: File): Boolean =
        magicMatcher(header, length)

    private fun stripExtension(fileName: String): String {
        val unsplitted = ArchiveUtils.stripNumericVolumeSuffix(fileName) ?: fileName
        val lower = unsplitted.lowercase(Locale.US)
        for (ext in supportedExtensions.sortedByDescending { it.length }) {
            val suffix = ".${ext.lowercase(Locale.US)}"
            if (lower.endsWith(suffix)) {
                val stripped = unsplitted.dropLast(suffix.length)
                if (stripped.isNotBlank()) return stripped
            }
        }
        return "data"
    }

    companion object {
        private fun createSafeLzma2Options(level: Int): LZMA2Options {
            val clamped = level.coerceIn(1, 9)
            if (clamped <= 7) return LZMA2Options(clamped)
            return LZMA2Options(7).apply {
                niceLen = if (clamped == 8) 128 else LZMA2Options.NICE_LEN_MAX
                depthLimit = if (clamped == 8) 128 else 0
            }
        }

        fun gzip(cacheDir: File) = SingleStreamArchiveBackend(
            id = "gz",
            displayName = "Gzip (.gz)",
            primaryExtension = "gz",
            cacheDir = cacheDir,
            algorithm = CompressionAlgorithm.GZIP,
            levelSpec = CompressionLevelSpec(min = 1, max = 9, defaultLevel = 7),
            wrapInput = { GzipCompressorInputStream(it) },
            wrapOutput = { out, level, _, _, _ ->
                GzipCompressorOutputStream(
                    out,
                    GzipParameters().apply { compressionLevel = level ?: 7 }
                )
            },
            magicMatcher = { h, len -> ArchiveUtils.hasPrefix(h, len, 0x1F, 0x8B) }
        )

        fun zstd(cacheDir: File) = SingleStreamArchiveBackend(
            id = "zst",
            displayName = "Zstandard (.zst)",
            primaryExtension = "zst",
            supportedExtensions = setOf("zst", "zstd"),
            cacheDir = cacheDir,
            algorithm = CompressionAlgorithm.ZSTD,
            levelSpec = CompressionLevelSpec(min = 1, max = 19, defaultLevel = 15),
            wrapInput = { ZstdInputStream(it) },
            wrapOutput = { out, level, workers, job, onCommittedBytes ->
                val resolvedLevel = level ?: 15
                if (workers > 1) {
                    ParallelZstdOutputStream(
                        delegate = out,
                        level = resolvedLevel,
                        workers = workers,
                        job = job,
                        onChunkCommitted = onCommittedBytes
                    )
                } else {
                    ZstdOutputStream(out, resolvedLevel)
                }
            },
            probeUncompressedSize = { file ->
                val header = ByteArray(18)
                val read = FileInputStream(file).use { it.read(header) }
                if (read > 0) {
                    val contentSize = Zstd.getFrameContentSize(header, 0, read)
                    if (contentSize > 0L) contentSize else 0L
                } else {
                    0L
                }
            },
            magicMatcher = { h, len -> ArchiveUtils.hasPrefix(h, len, 0x28, 0xB5, 0x2F, 0xFD) }
        )

        fun xz(cacheDir: File) = SingleStreamArchiveBackend(
            id = "xz",
            displayName = "XZ (.xz)",
            primaryExtension = "xz",
            cacheDir = cacheDir,
            algorithm = CompressionAlgorithm.XZ,
            levelSpec = CompressionLevelSpec(min = 1, max = 9, defaultLevel = 7),
            wrapInput = { XZCompressorInputStream(it) },
            wrapOutput = { out, level, _, _, _ -> XZOutputStream(out, createSafeLzma2Options(level ?: 7)) },
            magicMatcher = { h, len -> ArchiveUtils.hasPrefix(h, len, 0xFD, 0x37, 0x7A, 0x58, 0x5A, 0x00) }
        )

        fun bzip2(cacheDir: File) = SingleStreamArchiveBackend(
            id = "bz2",
            displayName = "Bzip2 (.bz2)",
            primaryExtension = "bz2",
            cacheDir = cacheDir,
            algorithm = CompressionAlgorithm.BZIP2,
            levelSpec = CompressionLevelSpec(min = 1, max = 9, defaultLevel = 7),
            wrapInput = { BZip2CompressorInputStream(it, true) },
            wrapOutput = { out, level, _, _, _ -> BZip2CompressorOutputStream(out, level ?: 7) },
            magicMatcher = { h, len -> ArchiveUtils.hasPrefix(h, len, 0x42, 0x5A, 0x68) }
        )

        fun lz4(cacheDir: File) = SingleStreamArchiveBackend(
            id = "lz4",
            displayName = "LZ4 (.lz4)",
            primaryExtension = "lz4",
            cacheDir = cacheDir,
            algorithm = CompressionAlgorithm.LZ4,
            levelSpec = null,
            wrapInput = { FramedLZ4CompressorInputStream(it, true) },
            wrapOutput = { out, _, _, _, _ -> FramedLZ4CompressorOutputStream(out) },
            magicMatcher = { h, len -> ArchiveUtils.hasPrefix(h, len, 0x04, 0x22, 0x4D, 0x18) }
        )

        fun brotli() = SingleStreamArchiveBackend(
            id = "br",
            displayName = "Brotli (.br)",
            primaryExtension = "br",
            wrapInput = { BrotliInputStream(it) },
            wrapOutput = null
        )
    }
}