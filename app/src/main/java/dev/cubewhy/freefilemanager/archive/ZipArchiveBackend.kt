package dev.cubewhy.freefilemanager.archive

import android.os.ParcelFileDescriptor
import android.system.OsConstants
import dev.cubewhy.freefilemanager.vfs.VfsManager
import dev.cubewhy.freefilemanager.vfs.VfsUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.zhanghai.android.libarchive.Archive
import me.zhanghai.android.libarchive.ArchiveEntry
import me.zhanghai.android.libarchive.ArchiveException
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import org.apache.commons.compress.archivers.zip.ZipFile as CommonsZipFile

class ZipArchiveBackend(private val cacheDir: File) : ArchiveBackend {
    override val id: String = "zip"
    override val displayName: String = "ZIP (.zip)"
    override val supportedExtensions: Set<String> = setOf("zip", "apk", "jar", "aar")
    override val capabilities = ArchiveCapabilities(
        canRead = true,
        canModifyInPlace = true,
        compression = CompressionCapabilities(
            supportsPassword = true,
            supportsSplit = false,
            supportedAlgorithms = listOf(CompressionAlgorithm.DEFLATE, CompressionAlgorithm.STORE),
            defaultAlgorithm = CompressionAlgorithm.DEFLATE
        )
    )

    override fun canModify(archiveFile: File): Boolean {
        return capabilities.canModifyInPlace && runCatching {
            openLibArchiveForRead(archiveFile, password = null) { archive ->
                while (true) {
                    val entry = Archive.readNextHeader(archive)
                    if (entry == 0L) break
                    if (ArchiveEntry.isEncrypted(entry)) {
                        return@openLibArchiveForRead false
                    }
                }
                true
            }
        }.getOrDefault(false)
    }

    override suspend fun readEntries(
        archiveFile: File,
        archiveName: String,
        password: String?
    ): List<ArchiveEntryInfo> = withContext(Dispatchers.IO) {
        val list = mutableListOf<ArchiveEntryInfo>()
        openLibArchiveForRead(archiveFile, password) { archive ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val entry = Archive.readNextHeader(archive)
                if (entry == 0L) break

                val rawName = decodeEntryPath(entry) ?: continue
                val isDir =
                    ArchiveEntry.filetype(entry) == OsConstants.S_IFDIR || rawName.endsWith("/")
                val size = if (isDir) 0L else ArchiveEntry.size(entry).coerceAtLeast(0L)
                val lastModified = (ArchiveEntry.mtime(entry) * 1000L).coerceAtLeast(0L)

                list.add(
                    ArchiveEntryInfo(
                        path = rawName,
                        isDirectory = isDir,
                        size = size,
                        lastModified = lastModified
                    )
                )
            }
        }
        list
    }

    override fun openEntryStream(
        archiveFile: File,
        innerPath: String,
        password: String?
    ): InputStream {
        val pfd = ParcelFileDescriptor.open(archiveFile, ParcelFileDescriptor.MODE_READ_ONLY)
        val archive = Archive.readNew()
        try {
            Archive.readSupportFilterAll(archive)
            Archive.readSupportFormatZip(archive)
            if (!password.isNullOrEmpty()) {
                Archive.readAddPassphrase(archive, password.toByteArray(StandardCharsets.UTF_8))
            }
            Archive.readOpenFd(archive, pfd.fd, READ_BLOCK_SIZE)

            var targetEntry = 0L
            while (true) {
                val entry = Archive.readNextHeader(archive)
                if (entry == 0L) break
                val normalized = decodeEntryPath(entry)?.replace('\\', '/')?.trim('/')
                if (normalized == innerPath) {
                    targetEntry = entry
                    break
                }
            }

            if (targetEntry == 0L) {
                throw FileNotFoundException(innerPath)
            }

            val isEncrypted = ArchiveEntry.isEncrypted(targetEntry)
            if (isEncrypted && password == null) {
                throw ArchivePasswordRequiredException(wrongPassword = false)
            }

            val rawStream = LibArchiveEntryInputStream(archive, pfd)
            if (!isEncrypted) {
                return rawStream
            }

            // Probe the first chunk to verify the password before returning the stream
            val probe = ByteArray(4096)
            val probeRead = try {
                val n = rawStream.read(probe)
                if (n < 0) 0 else n
            } catch (e: IOException) {
                runCatching { rawStream.close() }
                throw ArchivePasswordRequiredException(wrongPassword = true, cause = e)
            }

            return ProbedEntryInputStream(probe, probeRead, rawStream) {
                runCatching { rawStream.close() }
            }
        } catch (t: Throwable) {
            runCatching { Archive.readFree(archive) }
            runCatching { pfd.close() }
            throw t
        }
    }

    override fun writeEntry(archiveFile: File, innerPath: String, content: ByteArray) {
        modifyZip(archiveFile, putEntry = innerPath to content)
    }

    override fun createDirectory(archiveFile: File, innerPath: String) {
        modifyZip(archiveFile, putEntry = "${innerPath.trimEnd('/')}/" to ByteArray(0))
    }

    override fun deleteEntry(archiveFile: File, innerPath: String) {
        modifyZip(archiveFile, deletePrefix = innerPath)
    }

    override fun resolveOutputExtension(algorithm: CompressionAlgorithm): String = "zip"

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

        val workDir = File(cacheDir, "zip_work_${System.currentTimeMillis()}").apply { mkdirs() }
        val outZipFile = File(workDir, archiveName)

        try {
            val (items, totalBytes) = ArchiveUtils.collectFiles(vfsManager, request.sources)
            var processedBytes = 0L
            var processedItems = 0

            val password = request.password?.takeIf { it.isNotEmpty() }

            val pfd = ParcelFileDescriptor.open(
                outZipFile,
                ParcelFileDescriptor.MODE_CREATE or
                        ParcelFileDescriptor.MODE_TRUNCATE or
                        ParcelFileDescriptor.MODE_WRITE_ONLY
            )
            val archive = Archive.writeNew()
            try {
                Archive.writeSetFormatZip(archive)

                val options = buildList {
                    add(
                        when (request.algorithm) {
                            CompressionAlgorithm.STORE -> "zip:compression=store"
                            else -> "zip:compression=deflate"
                        }
                    )
                    if (password != null) {
                        add("zip:encryption=aes256")
                    }
                }.joinToString(",")
                Archive.writeSetOptions(archive, options.toByteArray(StandardCharsets.UTF_8))

                if (password != null) {
                    Archive.writeSetPassphrase(
                        archive,
                        password.toByteArray(StandardCharsets.UTF_8)
                    )
                }

                Archive.writeOpenFd(archive, pfd.fd)

                val buffer = ByteArray(WRITE_BUFFER_SIZE)
                val byteBuffer = ByteBuffer.wrap(buffer)

                for ((node, relPath) in items) {
                    currentCoroutineContext().ensureActive()
                    val entry = ArchiveEntry.new2(archive)
                    try {
                        val entryPath =
                            if (node.isDirectory) "${relPath.trimEnd('/')}/" else relPath
                        ArchiveEntry.setPathnameUtf8(entry, entryPath)
                        ArchiveEntry.setFiletype(
                            entry,
                            if (node.isDirectory) OsConstants.S_IFDIR else OsConstants.S_IFREG
                        )
                        ArchiveEntry.setPerm(
                            entry,
                            if (node.isDirectory) 0b111101101 else 0b110100100 // 0755 / 0644
                        )
                        ArchiveEntry.setMtime(entry, System.currentTimeMillis() / 1000L, 0L)
                        if (!node.isDirectory) {
                            ArchiveEntry.setSize(entry, node.size.coerceAtLeast(0L))
                        }

                        Archive.writeHeader(archive, entry)

                        if (!node.isDirectory) {
                            vfsManager.openInputStream(node.uri).use { input ->
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    val read = input.read(buffer)
                                    if (read <= 0) break
                                    byteBuffer.clear()
                                    byteBuffer.limit(read)
                                    while (byteBuffer.hasRemaining()) {
                                        Archive.writeData(archive, byteBuffer)
                                    }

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
                    } finally {
                        ArchiveEntry.free(entry)
                    }
                    processedItems++
                }

                Archive.writeClose(archive)
            } finally {
                runCatching { Archive.writeFree(archive) }
                runCatching { pfd.close() }
            }

            ArchiveUtils.writeFileToVfsWithOptionalSplit(
                sourceFile = outZipFile,
                targetDir = request.targetDir,
                archiveFileName = archiveName,
                splitSizeBytes = null,
                vfsManager = vfsManager,
                conflictSession = request.conflictSession
            )
        } finally {
            workDir.deleteRecursively()
        }
    }

    private fun modifyZip(
        hostFile: File,
        putEntry: Pair<String, ByteArray>? = null,
        deletePrefix: String? = null
    ) {
        val tempFile =
            File(hostFile.parentFile, "${hostFile.name}.tmp_${System.currentTimeMillis()}")
        try {
            CommonsZipFile.builder().setFile(hostFile).get().use { sourceZip ->
                ZipArchiveOutputStream(tempFile).use { out ->
                    val entries = sourceZip.entries
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        val clean = entry.name.trim('/')
                        if (deletePrefix != null && (clean == deletePrefix || clean.startsWith("$deletePrefix/"))) {
                            continue
                        }
                        if (putEntry != null && clean == putEntry.first.trim('/')) {
                            continue
                        }
                        val copyEntry = ZipArchiveEntry(entry.name).apply {
                            time = entry.time
                        }
                        out.putArchiveEntry(copyEntry)
                        if (!entry.isDirectory) {
                            sourceZip.getInputStream(entry).use { it.copyTo(out) }
                        }
                        out.closeArchiveEntry()
                    }

                    if (putEntry != null) {
                        val (name, bytes) = putEntry
                        val newEntry = ZipArchiveEntry(name).apply {
                            time = System.currentTimeMillis()
                        }
                        out.putArchiveEntry(newEntry)
                        if (!name.endsWith("/")) {
                            out.write(bytes)
                        }
                        out.closeArchiveEntry()
                    }
                }
            }
            if (!hostFile.delete() || !tempFile.renameTo(hostFile)) {
                throw IOException("Failed to replace archive file")
            }
        } catch (t: Throwable) {
            tempFile.delete()
            throw t
        }
    }

    override fun matchesMagic(header: ByteArray, length: Int, file: File): Boolean =
        ArchiveUtils.hasPrefix(header, length, 0x50, 0x4B, 0x03, 0x04) || // Local file header
                ArchiveUtils.hasPrefix(
                    header,
                    length,
                    0x50,
                    0x4B,
                    0x05,
                    0x06
                ) || // Empty archive EOCD
                ArchiveUtils.hasPrefix(header, length, 0x50, 0x4B, 0x07, 0x08) // Spanned archive

    private inline fun <T> openLibArchiveForRead(
        archiveFile: File,
        password: String?,
        block: (Long) -> T
    ): T {
        val pfd = ParcelFileDescriptor.open(archiveFile, ParcelFileDescriptor.MODE_READ_ONLY)
        val archive = Archive.readNew()
        try {
            Archive.readSupportFilterAll(archive)
            Archive.readSupportFormatZip(archive)
            if (!password.isNullOrEmpty()) {
                Archive.readAddPassphrase(archive, password.toByteArray(StandardCharsets.UTF_8))
            }
            Archive.readOpenFd(archive, pfd.fd, READ_BLOCK_SIZE)
            return block(archive)
        } finally {
            runCatching { Archive.readFree(archive) }
            runCatching { pfd.close() }
        }
    }

    private fun decodeEntryPath(entry: Long): String? {
        ArchiveEntry.pathnameUtf8(entry)?.let { return it }
        val rawBytes = ArchiveEntry.pathname(entry) ?: return null
        return try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(rawBytes))
                .toString()
        } catch (_: CharacterCodingException) {
            String(rawBytes, GB18030_CHARSET)
        }
    }

    private companion object {
        const val READ_BLOCK_SIZE = 64L * 1024L
        const val WRITE_BUFFER_SIZE = 64 * 1024
        val GB18030_CHARSET: Charset = Charset.forName("GB18030")
    }
}

private class LibArchiveEntryInputStream(
    private val archive: Long,
    private val pfd: ParcelFileDescriptor
) : InputStream() {
    private var closed = false
    private val singleByte = ByteArray(1)

    override fun read(): Int {
        val n = read(singleByte, 0, 1)
        return if (n == -1) -1 else (singleByte[0].toInt() and 0xFF)
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (closed) throw IOException("Stream closed")
        if (len == 0) return 0
        val byteBuffer = ByteBuffer.wrap(b, off, len)
        val startPos = byteBuffer.position()
        try {
            Archive.readData(archive, byteBuffer)
        } catch (e: ArchiveException) {
            throw IOException(e.message ?: "Failed to read archive entry", e)
        }
        val bytesRead = byteBuffer.position() - startPos
        return if (bytesRead == 0) -1 else bytesRead
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { Archive.readFree(archive) }
        runCatching { pfd.close() }
    }
}