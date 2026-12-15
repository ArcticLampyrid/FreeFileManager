package dev.cubewhy.freefilemanager.archive

import android.os.ParcelFileDescriptor
import android.system.OsConstants
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.zhanghai.android.libarchive.Archive
import me.zhanghai.android.libarchive.ArchiveEntry
import me.zhanghai.android.libarchive.ArchiveException
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class RarArchiveBackend : ArchiveBackend {
    override val id: String = "rar"
    override val displayName: String = "RAR (.rar)"
    override val supportedExtensions: Set<String> = setOf("rar")
    override val capabilities = ArchiveCapabilities(
        canRead = true,
        canModifyInPlace = false,
        compression = null
    )

    override fun matchFileNameScore(fileName: String): Int {
        if (MODERN_PART_RAR_REGEX.matches(fileName) || LEGACY_RAR_PART_REGEX.matches(fileName)) {
            return 3
        }
        val candidate = ArchiveUtils.stripNumericVolumeSuffix(fileName) ?: fileName
        return super.matchFileNameScore(candidate)
    }

    override fun isPotentialSplitVolume(fileName: String): Boolean {
        val lower = fileName.lowercase(Locale.US)
        return lower.endsWith(".rar") ||
                MODERN_PART_RAR_REGEX.matches(fileName) ||
                LEGACY_RAR_PART_REGEX.matches(fileName) ||
                ArchiveUtils.stripNumericVolumeSuffix(fileName) != null
    }

    override fun resolveVolumeNames(
        targetFileName: String,
        siblingFileNames: List<String>
    ): List<String> {
        // Modern RAR split volumes: <stem>.part1.rar, <stem>.part2.rar, ...
        val modernMatch = MODERN_PART_RAR_REGEX.matchEntire(targetFileName)
        if (modernMatch != null) {
            return collectModernRarVolumes(modernMatch.groupValues[1], siblingFileNames)
        }

        // Legacy RAR split volumes: <stem>.rar, <stem>.r00, <stem>.r01, ..., <stem>.s00, ...
        val legacyMatch = LEGACY_RAR_PART_REGEX.matchEntire(targetFileName)
        if (legacyMatch != null) {
            return collectLegacyRarVolumes(legacyMatch.groupValues[1], siblingFileNames)
        }
        if (targetFileName.lowercase(Locale.US).endsWith(".rar")) {
            val stem = targetFileName.dropLast(4)
            val hasLegacyParts = siblingFileNames.any { sibling ->
                val m = LEGACY_RAR_PART_REGEX.matchEntire(sibling)
                m != null && m.groupValues[1].equals(stem, ignoreCase = true)
            }
            if (hasLegacyParts) {
                return collectLegacyRarVolumes(stem, siblingFileNames)
            }
            return emptyList()
        }

        // Raw byte-split RAR volumes: <baseName>.001, <baseName>.002, ...
        val baseName = ArchiveUtils.stripNumericVolumeSuffix(targetFileName) ?: return emptyList()
        return ArchiveUtils.collectNumericVolumes(baseName, siblingFileNames)
    }

    private fun collectModernRarVolumes(
        stem: String,
        siblingFileNames: List<String>
    ): List<String> {
        val pattern = Regex("^${Regex.escape(stem)}\\.part(\\d+)\\.rar$", RegexOption.IGNORE_CASE)
        val matched = siblingFileNames.mapNotNull { name ->
            val m = pattern.matchEntire(name) ?: return@mapNotNull null
            val digits = m.groupValues[1]
            val index = digits.toIntOrNull() ?: return@mapNotNull null
            Triple(index, digits.length, name)
        }.sortedBy { it.first }

        if (matched.isEmpty()) {
            throw IOException("No RAR split volumes found for: $stem.part1.rar")
        }

        val padWidth = matched.first().second
        val byIndex = matched.associateBy { it.first }
        if (1 !in byIndex) {
            throw IOException("Missing first RAR volume: $stem.part${"1".padStart(padWidth, '0')}.rar")
        }

        val maxIndex = matched.last().first
        val ordered = ArrayList<String>(maxIndex)
        for (idx in 1..maxIndex) {
            val item = byIndex[idx]
                ?: throw IOException(
                    "Missing RAR volume: $stem.part${idx.toString().padStart(padWidth, '0')}.rar"
                )
            ordered.add(item.third)
        }
        return ordered
    }

    private fun collectLegacyRarVolumes(
        stem: String,
        siblingFileNames: List<String>
    ): List<String> {
        val mainName = siblingFileNames.firstOrNull {
            it.equals("$stem.rar", ignoreCase = true)
        } ?: throw IOException("Missing first RAR volume: $stem.rar")

        val partPattern = Regex("^${Regex.escape(stem)}\\.([r-z])(\\d{2,})$", RegexOption.IGNORE_CASE)
        val parts = siblingFileNames.mapNotNull { name ->
            val m = partPattern.matchEntire(name) ?: return@mapNotNull null
            val letter = m.groupValues[1].lowercase(Locale.US)[0]
            val num = m.groupValues[2].toIntOrNull() ?: return@mapNotNull null
            val orderIndex = (letter - 'r') * 100 + num
            orderIndex to name
        }.sortedBy { it.first }

        val byIndex = parts.associateBy { it.first }
        val maxIndex = parts.lastOrNull()?.first ?: -1
        val ordered = ArrayList<String>(parts.size + 1)
        ordered.add(mainName)
        for (idx in 0..maxIndex) {
            val item = byIndex[idx] ?: run {
                val letter = ('r' + (idx / 100))
                val num = (idx % 100).toString().padStart(2, '0')
                throw IOException("Missing RAR volume: $stem.$letter$num")
            }
            ordered.add(item.second)
        }
        return ordered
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

    private fun isRawByteSplitSet(volumeFiles: List<File>): Boolean =
        volumeFiles.size > 1 && ArchiveUtils.stripNumericVolumeSuffix(volumeFiles.first().name) != null

    override suspend fun readEntries(
        archiveFile: File,
        archiveName: String,
        password: String?
    ): List<ArchiveEntryInfo> {
        val (pfd, archive) = openRarArchive(archiveFile)
        try {
            val entries = mutableListOf<ArchiveEntryInfo>()
            while (true) {
                currentCoroutineContext().ensureActive()
                val entry = Archive.readNextHeader(archive)
                if (entry == 0L) break

                val rawPath = readEntryPath(entry).replace('\\', '/')
                if (rawPath.isBlank()) continue

                val fileType = ArchiveEntry.filetype(entry) and OsConstants.S_IFMT
                val isDir = fileType == OsConstants.S_IFDIR || rawPath.endsWith("/")
                val size = if (isDir) 0L else ArchiveEntry.size(entry).coerceAtLeast(0L)
                val mtimeMs = ArchiveEntry.mtime(entry).coerceAtLeast(0L) * 1000L

                entries.add(
                    ArchiveEntryInfo(
                        path = rawPath,
                        isDirectory = isDir,
                        size = size,
                        lastModified = mtimeMs
                    )
                )
            }
            return entries
        } catch (e: ArchiveException) {
            val msg = e.message.orEmpty()
            if (msg.contains("encrypt", ignoreCase = true) || msg.contains("password", ignoreCase = true)) {
                throw UnsupportedOperationException("Encrypted RAR archives are not supported by libarchive", e)
            }
            throw IOException(msg.ifEmpty { "Failed to read RAR archive" }, e)
        } finally {
            closeNativeArchive(archive, pfd)
        }
    }

    override fun openEntryStream(archiveFile: File, innerPath: String, password: String?): InputStream {
        val (pfd, archive) = openRarArchive(archiveFile)
        try {
            while (true) {
                val entry = Archive.readNextHeader(archive)
                if (entry == 0L) break

                val normalized = readEntryPath(entry).replace('\\', '/').trim('/')
                if (normalized == innerPath) {
                    return LibArchiveEntryInputStream(archive, pfd)
                }
            }
            closeNativeArchive(archive, pfd)
            throw FileNotFoundException(innerPath)
        } catch (e: ArchiveException) {
            closeNativeArchive(archive, pfd)
            throw IOException(e.message ?: "Failed to extract RAR entry: $innerPath", e)
        } catch (t: Throwable) {
            closeNativeArchive(archive, pfd)
            throw t
        }
    }

    private fun openRarArchive(archiveFile: File): Pair<ParcelFileDescriptor, Long> {
        val volumeFiles = resolveLocalVolumeFiles(archiveFile)
        val pfd = if (isRawByteSplitSet(volumeFiles)) {
            openConcatenatedPipe(volumeFiles)
        } else {
            ParcelFileDescriptor.open(volumeFiles.first(), ParcelFileDescriptor.MODE_READ_ONLY)
        }
        val archive = Archive.readNew()
        if (archive == 0L) {
            runCatching { pfd.close() }
            throw IOException("Failed to allocate libarchive reader")
        }
        try {
            Archive.readSupportFilterAll(archive)
            Archive.readSupportFormatRar(archive)
            Archive.readSupportFormatRar5(archive)
            Archive.readOpenFd(archive, pfd.fd, BLOCK_SIZE)
            return pfd to archive
        } catch (e: ArchiveException) {
            closeNativeArchive(archive, pfd)
            throw IOException(e.message ?: "Failed to open RAR archive", e)
        } catch (t: Throwable) {
            closeNativeArchive(archive, pfd)
            throw t
        }
    }

    private fun openConcatenatedPipe(volumeFiles: List<File>): ParcelFileDescriptor {
        val pipe = ParcelFileDescriptor.createPipe()
        val readFd = pipe[0]
        val writeFd = pipe[1]
        Thread(
            {
                try {
                    ParcelFileDescriptor.AutoCloseOutputStream(writeFd).use { output ->
                        ArchiveUtils.openMultiFileInputStream(volumeFiles).use { input ->
                            val buffer = ByteArray(BUFFER_SIZE)
                            while (true) {
                                val read = input.read(buffer)
                                if (read == -1) break
                                output.write(buffer, 0, read)
                            }
                        }
                    }
                } catch (_: Throwable) {
                    runCatching { writeFd.close() }
                }
            },
            "rar-split-volume-pipe"
        ).apply {
            isDaemon = true
            start()
        }
        return readFd
    }

    private fun readEntryPath(entry: Long): String {
        ArchiveEntry.pathnameUtf8(entry)?.let { return it }
        val rawBytes = ArchiveEntry.pathname(entry) ?: return ""
        return String(rawBytes, Charsets.UTF_8)
    }

    private fun closeNativeArchive(archive: Long, pfd: ParcelFileDescriptor) {
        if (archive != 0L) {
            runCatching { Archive.readClose(archive) }
            runCatching { Archive.readFree(archive) }
        }
        runCatching { pfd.close() }
    }

    private class LibArchiveEntryInputStream(
        private val archive: Long,
        private val pfd: ParcelFileDescriptor
    ) : InputStream() {
        private val closed = AtomicBoolean(false)
        private val buffer = ByteBuffer.allocateDirect(BUFFER_SIZE).apply { limit(0) }
        private val singleByte = ByteArray(1)

        override fun read(): Int {
            val count = read(singleByte, 0, 1)
            return if (count == -1) -1 else (singleByte[0].toInt() and 0xFF)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (closed.get()) throw IOException("Stream closed")

            if (!buffer.hasRemaining()) {
                val filled = refillBuffer()
                if (filled <= 0) return -1
            }

            val toCopy = minOf(len, buffer.remaining())
            buffer.get(b, off, toCopy)
            return toCopy
        }

        private fun refillBuffer(): Int {
            buffer.clear()
            try {
                Archive.readData(archive, buffer)
            } catch (e: ArchiveException) {
                throw IOException(e.message ?: "RAR read error", e)
            }

            buffer.flip()

            val bytesRead = buffer.remaining()
            if (bytesRead <= 0) {
                return -1
            }
            return bytesRead
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            runCatching { Archive.readClose(archive) }
            runCatching { Archive.readFree(archive) }
            runCatching { pfd.close() }
        }
    }

    override fun matchesMagic(header: ByteArray, length: Int, file: File): Boolean =
        // RAR4 (52 61 72 21 1A 07 00) & RAR5 (52 61 72 21 1A 07 01 00)
        ArchiveUtils.hasPrefix(header, length, 0x52, 0x61, 0x72, 0x21, 0x1A, 0x07)

    companion object {
        private const val BLOCK_SIZE = 64L * 1024L
        private const val BUFFER_SIZE = 64 * 1024
        private val MODERN_PART_RAR_REGEX = Regex("""^(.+)\.part(\d+)\.rar$""", RegexOption.IGNORE_CASE)
        private val LEGACY_RAR_PART_REGEX = Regex("""^(.+)\.([r-z])(\d{2,})$""", RegexOption.IGNORE_CASE)
    }
}