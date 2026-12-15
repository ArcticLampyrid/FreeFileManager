package dev.cubewhy.freefilemanager.archive

import dev.cubewhy.freefilemanager.vfs.VfsManager
import dev.cubewhy.freefilemanager.vfs.VfsUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.apache.commons.compress.PasswordRequiredException
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.sevenz.SevenZMethodConfiguration
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.utils.MultiReadOnlySeekableByteChannel
import org.tukaani.xz.LZMA2Options
import java.io.File
import java.io.FileNotFoundException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.channels.SeekableByteChannel

class SevenZArchiveBackend(private val cacheDir: File) : ArchiveBackend {
    override val id: String = "7z"
    override val displayName: String = "7-Zip (.7z)"
    override val supportedExtensions: Set<String> = setOf("7z")
    override val capabilities = ArchiveCapabilities(
        canRead = true,
        canModifyInPlace = false,
        compression = CompressionCapabilities(
            supportsPassword = true,
            supportsSplit = true,
            supportedAlgorithms = listOf(
                CompressionAlgorithm.LZMA2,
                CompressionAlgorithm.LZMA,
                CompressionAlgorithm.DEFLATE,
                CompressionAlgorithm.BZIP2,
                CompressionAlgorithm.STORE
            ),
            defaultAlgorithm = CompressionAlgorithm.LZMA2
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

    private fun openSevenZFile(archiveFile: File, password: String?): SevenZFile {
        val volumeFiles = resolveLocalVolumeFiles(archiveFile)
        var channel: SeekableByteChannel? = null
        return try {
            val builder = SevenZFile.builder()
            if (volumeFiles.size > 1) {
                channel = MultiReadOnlySeekableByteChannel.forFiles(*volumeFiles.toTypedArray())
                builder.setSeekableByteChannel(channel)
            } else {
                builder.setFile(volumeFiles.first())
            }
            if (password != null) {
                builder.setPassword(password.toCharArray())
            }
            builder.get()
        } catch (e: PasswordRequiredException) {
            runCatching { channel?.close() }
            throw ArchivePasswordRequiredException(wrongPassword = password != null, cause = e)
        } catch (e: IOException) {
            runCatching { channel?.close() }
            if (password != null && hasEncryptedHeaders(volumeFiles)) {
                throw ArchivePasswordRequiredException(wrongPassword = true, cause = e)
            }
            throw e
        } catch (t: Throwable) {
            runCatching { channel?.close() }
            throw t
        }
    }

    private fun hasEncryptedHeaders(volumeFiles: List<File>): Boolean {
        var channel: SeekableByteChannel? = null
        return try {
            val builder = SevenZFile.builder()
            if (volumeFiles.size > 1) {
                channel = MultiReadOnlySeekableByteChannel.forFiles(*volumeFiles.toTypedArray())
                builder.setSeekableByteChannel(channel)
            } else {
                builder.file = volumeFiles.first()
            }
            builder.get().use { false }
        } catch (_: PasswordRequiredException) {
            true
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { channel?.close() }
        }
    }

    override suspend fun readEntries(
        archiveFile: File,
        archiveName: String,
        password: String?
    ): List<ArchiveEntryInfo> {
        val list = mutableListOf<ArchiveEntryInfo>()
        openSevenZFile(archiveFile, password).use { sevenZ ->
            for (e in sevenZ.entries) {
                currentCoroutineContext().ensureActive()
                val time = if (e.hasLastModifiedDate) e.lastModifiedDate.time else 0L
                list.add(
                    ArchiveEntryInfo(
                        path = e.name,
                        isDirectory = e.isDirectory,
                        size = e.size.coerceAtLeast(0L),
                        lastModified = time
                    )
                )
            }
        }
        return list
    }

    override fun openEntryStream(
        archiveFile: File,
        innerPath: String,
        password: String?
    ): InputStream {
        val sevenZ = openSevenZFile(archiveFile, password)
        try {
            var e = sevenZ.nextEntry
            while (e != null) {
                if (e.name.trim('/') == innerPath) {
                    val isEncrypted = e.contentMethods?.any {
                        it.method == SevenZMethod.AES256SHA256
                    } == true
                    if (isEncrypted && password == null) {
                        sevenZ.close()
                        throw ArchivePasswordRequiredException(wrongPassword = false)
                    }

                    val raw = sevenZ.getInputStream(e)
                    if (!isEncrypted) {
                        return object : FilterInputStream(raw) {
                            override fun close() {
                                sevenZ.use { _ ->
                                    super.close()
                                }
                            }
                        }
                    }

                    val probe = ByteArray(4096)
                    val probeRead = try {
                        val n = raw.read(probe)
                        if (n < 0) 0 else n
                    } catch (ex: PasswordRequiredException) {
                        runCatching { raw.close() }
                        runCatching { sevenZ.close() }
                        throw ArchivePasswordRequiredException(
                            wrongPassword = true,
                            cause = ex
                        )
                    } catch (ex: IOException) {
                        runCatching { raw.close() }
                        runCatching { sevenZ.close() }
                        throw ArchivePasswordRequiredException(
                            wrongPassword = true,
                            cause = ex
                        )
                    }

                    return ProbedEntryInputStream(probe, probeRead, raw) { sevenZ.close() }
                }
                e = sevenZ.nextEntry
            }
            sevenZ.close()
            throw FileNotFoundException(innerPath)
        } catch (t: Throwable) {
            runCatching { sevenZ.close() }
            throw t
        }
    }

    override fun resolveOutputExtension(algorithm: CompressionAlgorithm): String = "7z"

    override fun compressionLevelSpec(algorithm: CompressionAlgorithm): CompressionLevelSpec? =
        when (algorithm) {
            CompressionAlgorithm.LZMA2,
            CompressionAlgorithm.LZMA,
            CompressionAlgorithm.DEFLATE,
            CompressionAlgorithm.BZIP2 -> CompressionLevelSpec(min = 1, max = 9, defaultLevel = 7)
            CompressionAlgorithm.STORE -> null
            else -> null
        }

    override suspend fun compress(
        request: CompressionRequest,
        vfsManager: VfsManager,
        onProgress: (OperationProgress) -> Unit
    ): VfsUri? = withContext(Dispatchers.IO) {
        val archiveName = if (request.baseName.lowercase().endsWith(".7z")) {
            request.baseName
        } else {
            "${request.baseName}.7z"
        }
        val tempFile = File.createTempFile("compress_", ".7z", cacheDir)
        try {
            val (items, totalBytes) = ArchiveUtils.collectFiles(vfsManager, request.sources)
            var processedBytes = 0L
            var processedItems = 0

            val levelSpec = compressionLevelSpec(request.algorithm)
            val level = levelSpec?.let { spec ->
                (request.compressionLevel ?: spec.defaultLevel).coerceIn(spec.min, spec.max)
            }

            val methodConfig = when (request.algorithm) {
                CompressionAlgorithm.LZMA2 -> SevenZMethodConfiguration(
                    SevenZMethod.LZMA2,
                    createSafeLzma2Options(level ?: 7)
                )
                CompressionAlgorithm.LZMA -> SevenZMethodConfiguration(
                    SevenZMethod.LZMA,
                    createSafeLzmaOptions(level ?: 7)
                )
                CompressionAlgorithm.DEFLATE -> SevenZMethodConfiguration(
                    SevenZMethod.DEFLATE,
                    level ?: 7
                )
                CompressionAlgorithm.BZIP2 -> SevenZMethodConfiguration(
                    SevenZMethod.BZIP2,
                    level ?: 7
                )
                else -> SevenZMethodConfiguration(SevenZMethod.COPY)
            }

            val passwordChars = request.password?.takeIf { it.isNotEmpty() }?.toCharArray()
            SevenZOutputFile(tempFile, passwordChars).use { out ->
                out.setContentMethods(listOf(methodConfig))
                val buffer = ByteArray(64 * 1024)
                for ((node, relPath) in items) {
                    currentCoroutineContext().ensureActive()
                    val entry = SevenZArchiveEntry().apply {
                        name = relPath
                        isDirectory = node.isDirectory
                    }
                    out.putArchiveEntry(entry)
                    if (!node.isDirectory) {
                        vfsManager.openInputStream(node.uri).use { input ->
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read = input.read(buffer)
                                if (read == -1) break
                                out.write(buffer, 0, read)
                                processedBytes += read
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
                    }
                    out.closeArchiveEntry()
                    processedItems++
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

    private fun createSafeLzma2Options(level: Int): LZMA2Options {
        val clamped = level.coerceIn(1, 9)
        if (clamped <= 7) return LZMA2Options(clamped)
        return LZMA2Options(7).apply {
            niceLen = if (clamped == 8) 128 else LZMA2Options.NICE_LEN_MAX
            depthLimit = if (clamped == 8) 128 else 0
        }
    }

    private fun createSafeLzmaOptions(level: Int): LZMA2Options {
        val clamped = level.coerceIn(1, 9)
        if (clamped <= 7) return LZMA2Options(clamped)
        return LZMA2Options(7).apply {
            niceLen = if (clamped == 8) 128 else LZMA2Options.NICE_LEN_MAX
            depthLimit = if (clamped == 8) 128 else 0
        }
    }

    override fun matchesMagic(header: ByteArray, length: Int, file: File): Boolean =
        ArchiveUtils.hasPrefix(header, length, 0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C)
}