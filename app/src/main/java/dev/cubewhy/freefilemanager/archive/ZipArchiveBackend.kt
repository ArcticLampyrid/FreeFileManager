package dev.cubewhy.freefilemanager.archive

import android.os.ParcelFileDescriptor
import android.system.OsConstants
import dev.cubewhy.freefilemanager.vfs.VfsManager
import dev.cubewhy.freefilemanager.vfs.VfsUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.zhanghai.android.libarchive.Archive
import me.zhanghai.android.libarchive.ArchiveEntry
import me.zhanghai.android.libarchive.ArchiveException
import org.apache.commons.compress.archivers.zip.ParallelScatterZipCreator
import org.apache.commons.compress.archivers.zip.UnsupportedZipFeatureException
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.archivers.zip.ZipSplitReadOnlySeekableByteChannel
import org.apache.commons.compress.parallel.FileBasedScatterGatherBackingStore
import org.apache.commons.compress.parallel.ScatterGatherBackingStore
import org.apache.commons.compress.parallel.ScatterGatherBackingStoreSupplier
import org.apache.commons.compress.utils.MultiReadOnlySeekableByteChannel
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipException
import kotlin.coroutines.ContinuationInterceptor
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

    override fun matchFileNameScore(fileName: String): Int {
        if (PKWARE_SPLIT_PART_REGEX.matches(fileName)) {
            return 3
        }
        val candidate = ArchiveUtils.stripNumericVolumeSuffix(fileName) ?: fileName
        return super.matchFileNameScore(candidate)
    }

    override fun isPotentialSplitVolume(fileName: String): Boolean {
        val lower = fileName.lowercase(Locale.US)
        return lower.endsWith(".zip") ||
                PKWARE_SPLIT_PART_REGEX.matches(fileName) ||
                ArchiveUtils.stripNumericVolumeSuffix(fileName) != null
    }

    override fun resolveVolumeNames(
        targetFileName: String,
        siblingFileNames: List<String>
    ): List<String> {
        // PKWARE multi-volume ZIP: <stem>.z01, <stem>.z02, ..., <stem>.zip
        val pkwareMatch = PKWARE_SPLIT_PART_REGEX.matchEntire(targetFileName)
        if (pkwareMatch != null) {
            return collectPkwareSplitVolumes(pkwareMatch.groupValues[1], siblingFileNames)
        }
        if (targetFileName.lowercase(Locale.US).endsWith(".zip")) {
            val stem = targetFileName.dropLast(4)
            val hasSplitParts = siblingFileNames.any { sibling ->
                val m = PKWARE_SPLIT_PART_REGEX.matchEntire(sibling)
                m != null && m.groupValues[1].equals(stem, ignoreCase = true)
            }
            if (hasSplitParts) {
                return collectPkwareSplitVolumes(stem, siblingFileNames)
            }
            return emptyList()
        }

        // Raw byte-split ZIP: <baseName>.001, <baseName>.002, ...
        val baseName = ArchiveUtils.stripNumericVolumeSuffix(targetFileName) ?: return emptyList()
        return ArchiveUtils.collectNumericVolumes(baseName, siblingFileNames)
    }

    private fun collectPkwareSplitVolumes(
        stem: String,
        siblingFileNames: List<String>
    ): List<String> {
        val partPattern = Regex("^${Regex.escape(stem)}\\.z(\\d{2,})$", RegexOption.IGNORE_CASE)
        val matchedParts = siblingFileNames.mapNotNull { name ->
            val m = partPattern.matchEntire(name) ?: return@mapNotNull null
            val digits = m.groupValues[1]
            val index = digits.toIntOrNull() ?: return@mapNotNull null
            Triple(index, digits.length, name)
        }.sortedBy { it.first }

        if (matchedParts.isEmpty()) {
            throw IOException("Missing ZIP split parts for: $stem.zip")
        }

        val padWidth = matchedParts.first().second
        val byIndex = matchedParts.associateBy { it.first }
        if (1 !in byIndex) {
            throw IOException("Missing first ZIP volume: $stem.z${"1".padStart(padWidth, '0')}")
        }

        val maxIndex = matchedParts.last().first
        val ordered = ArrayList<String>(maxIndex + 1)
        for (idx in 1..maxIndex) {
            val part = byIndex[idx]
                ?: throw IOException(
                    "Missing ZIP volume: $stem.z${idx.toString().padStart(padWidth, '0')}"
                )
            ordered.add(part.third)
        }

        val finalZipName = siblingFileNames.firstOrNull {
            it.equals("$stem.zip", ignoreCase = true)
        } ?: throw IOException("Missing final ZIP volume: $stem.zip")
        ordered.add(finalZipName)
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

    private fun isPkwareSplitSet(volumeFiles: List<File>): Boolean =
        volumeFiles.size > 1 && PKWARE_SPLIT_PART_REGEX.matches(volumeFiles.first().name)

    override fun canModify(archiveFile: File): Boolean {
        if (!capabilities.canModifyInPlace) return false
        val isSplit = runCatching { resolveLocalVolumeFiles(archiveFile).size > 1 }.getOrDefault(true)
        if (isSplit) return false

        return runCatching {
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
        val volumeFiles = resolveLocalVolumeFiles(archiveFile)
        if (volumeFiles.size > 1) {
            return@withContext readSplitEntries(volumeFiles)
        }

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

    private suspend fun readSplitEntries(volumeFiles: List<File>): List<ArchiveEntryInfo> {
        val list = mutableListOf<ArchiveEntryInfo>()
        openCommonsSplitZip(volumeFiles) { zipFile ->
            val entries = zipFile.entries
            while (entries.hasMoreElements()) {
                currentCoroutineContext().ensureActive()
                val entry = entries.nextElement()
                val rawName = decodeCommonsZipEntryName(entry) ?: continue
                val isDir = entry.isDirectory || rawName.endsWith("/")
                val size = if (isDir) 0L else entry.size.coerceAtLeast(0L)
                val lastModified = entry.time.coerceAtLeast(0L)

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
        return list
    }

    override fun openEntryStream(
        archiveFile: File,
        innerPath: String,
        password: String?
    ): InputStream {
        val volumeFiles = resolveLocalVolumeFiles(archiveFile)
        if (volumeFiles.size > 1) {
            return openSplitEntryStream(volumeFiles, innerPath, password)
        }
        return openSingleLibArchiveEntryStream(archiveFile, innerPath, password)
    }

    private fun openSplitEntryStream(
        volumeFiles: List<File>,
        innerPath: String,
        password: String?
    ): InputStream {
        var channel: SeekableByteChannel? = null
        var zipFile: CommonsZipFile? = null
        try {
            channel = openSplitZipChannel(volumeFiles)
            zipFile = CommonsZipFile.builder().setSeekableByteChannel(channel).get()

            var matchedEntry: ZipArchiveEntry? = null
            val entries = zipFile.entries
            while (entries.hasMoreElements()) {
                val candidate = entries.nextElement()
                val normalized = decodeCommonsZipEntryName(candidate)?.replace('\\', '/')?.trim('/')
                if (normalized == innerPath) {
                    matchedEntry = candidate
                    break
                }
            }

            val entry = matchedEntry ?: throw FileNotFoundException(innerPath)
            val isEncrypted = entry.generalPurposeBit.usesEncryption()
            if (isEncrypted && password == null) {
                throw ArchivePasswordRequiredException(wrongPassword = false)
            }

            if (isEncrypted) {
                // CommonsZipFile does not decrypt WinZip AES entries; for raw byte-split ZIPs,
                // assemble a single archive file and delegate decryption to libarchive.
                runCatching { zipFile.close() }
                runCatching { channel.close() }
                if (!isPkwareSplitSet(volumeFiles)) {
                    val assembled = assembleByteSplitZipToCache(volumeFiles)
                    return try {
                        val delegate = openSingleLibArchiveEntryStream(assembled, innerPath, password)
                        object : FilterInputStream(delegate) {
                            override fun close() {
                                try {
                                    super.close()
                                } finally {
                                    runCatching { assembled.delete() }
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        runCatching { assembled.delete() }
                        throw t
                    }
                }
                throw UnsupportedOperationException(
                    "Encrypted entries in PKWARE .z01 multi-volume ZIPs are not supported"
                )
            }

            val raw = try {
                zipFile.getInputStream(entry)
            } catch (e: UnsupportedZipFeatureException) {
                if (e.feature == UnsupportedZipFeatureException.Feature.ENCRYPTION) {
                    throw ArchivePasswordRequiredException(wrongPassword = password != null, cause = e)
                }
                throw e
            }

            val boundZip = zipFile
            val boundChannel = channel
            return object : FilterInputStream(raw) {
                private var closed = false
                override fun close() {
                    if (closed) return
                    closed = true
                    try {
                        super.close()
                    } finally {
                        runCatching { boundZip.close() }
                        runCatching { boundChannel.close() }
                    }
                }
            }
        } catch (t: Throwable) {
            runCatching { zipFile?.close() }
            runCatching { channel?.close() }
            throw t
        }
    }

    private fun openSingleLibArchiveEntryStream(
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

    private fun openSplitZipChannel(volumeFiles: List<File>): SeekableByteChannel {
        return try {
            if (isPkwareSplitSet(volumeFiles)) {
                ZipSplitReadOnlySeekableByteChannel.forFiles(*volumeFiles.toTypedArray())
            } else {
                MultiReadOnlySeekableByteChannel.forFiles(*volumeFiles.toTypedArray())
            }
        } catch (e: ZipException) {
            throw IOException(e.message ?: "Invalid split ZIP archive", e)
        }
    }

    private inline fun <T> openCommonsSplitZip(
        volumeFiles: List<File>,
        block: (CommonsZipFile) -> T
    ): T {
        val channel = openSplitZipChannel(volumeFiles)
        return try {
            CommonsZipFile.builder().setSeekableByteChannel(channel).get().use(block)
        } catch (e: ZipException) {
            throw IOException(e.message ?: "Failed to read split ZIP archive", e)
        } finally {
            runCatching { channel.close() }
        }
    }

    private fun assembleByteSplitZipToCache(volumeFiles: List<File>): File {
        val tempFile = File.createTempFile("split_zip_", ".zip", cacheDir)
        try {
            ArchiveUtils.openMultiFileInputStream(volumeFiles).use { input ->
                FileOutputStream(tempFile).use { output ->
                    input.copyTo(output, WRITE_BUFFER_SIZE)
                }
            }
            return tempFile
        } catch (t: Throwable) {
            runCatching { tempFile.delete() }
            throw t
        }
    }

    private fun decodeCommonsZipEntryName(entry: ZipArchiveEntry): String? {
        val rawBytes = entry.rawName ?: return entry.name
        if (entry.generalPurposeBit.usesUTF8ForNames()) {
            return entry.name
        }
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

    override fun compressionLevelSpec(algorithm: CompressionAlgorithm): CompressionLevelSpec? =
        when (algorithm) {
            CompressionAlgorithm.DEFLATE -> CompressionLevelSpec(min = 1, max = 9, defaultLevel = 7)
            CompressionAlgorithm.STORE -> null
            else -> null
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

        val workDir = File(cacheDir, "zip_work_${System.currentTimeMillis()}").apply { mkdirs() }
        val outZipFile = File(workDir, archiveName)

        try {
            val (items, totalBytes) = ArchiveUtils.collectFiles(vfsManager, request.sources)
            val password = request.password?.takeIf { it.isNotEmpty() }
            val levelSpec = compressionLevelSpec(request.algorithm)
            val level = levelSpec?.let { spec ->
                (request.compressionLevel ?: spec.defaultLevel).coerceIn(spec.min, spec.max)
            } ?: 7

            val workerCount = request.workerThreads.coerceIn(1, ArchiveUtils.maxWorkerCount())
            val fileCount = items.count { !it.first.isDirectory }
            val canRunParallel = workerCount > 1 &&
                    password == null &&
                    fileCount > 1 &&
                    request.sources.all { it.uri.scheme == VfsUri.SCHEME_LOCAL }

            if (canRunParallel) {
                compressParallel(
                    outZipFile = outZipFile,
                    workDir = workDir,
                    items = items,
                    totalBytes = totalBytes,
                    algorithm = request.algorithm,
                    compressionLevel = level,
                    workerCount = workerCount,
                    vfsManager = vfsManager,
                    onProgress = onProgress
                )
            } else {
                compressSingleThreaded(
                    outZipFile = outZipFile,
                    items = items,
                    totalBytes = totalBytes,
                    algorithm = request.algorithm,
                    compressionLevel = if (levelSpec != null) level else null,
                    password = password,
                    vfsManager = vfsManager,
                    onProgress = onProgress
                )
            }

            currentCoroutineContext().ensureActive()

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

    private suspend fun compressParallel(
        outZipFile: File,
        workDir: File,
        items: List<Pair<dev.cubewhy.freefilemanager.vfs.VfsNode, String>>,
        totalBytes: Long,
        algorithm: CompressionAlgorithm,
        compressionLevel: Int,
        workerCount: Int,
        vfsManager: VfsManager,
        onProgress: (OperationProgress) -> Unit
    ) = withContext(Dispatchers.IO) {
        val parentJob = coroutineContext[Job]
        val openContext = coroutineContext.minusKey(Job).minusKey(ContinuationInterceptor) + Dispatchers.IO
        val cancelled = AtomicBoolean(false)
        val activeStreams = ConcurrentHashMap.newKeySet<InputStream>()
        val backingStores = ConcurrentHashMap.newKeySet<ScatterGatherBackingStore>()
        val scatterFiles = ConcurrentHashMap.newKeySet<File>()

        val processedBytes = AtomicLong(0L)
        val completedItems = AtomicInteger(0)
        val lastProgressMs = AtomicLong(0L)
        val progressLock = Any()

        val safeTotalBytes = totalBytes.coerceAtLeast(1L)
        // Reserve 85% for parallel entry compression and 15% for final archive assembly
        val compressionBudgetBytes = ((safeTotalBytes * 85L) / 100L).coerceAtLeast(1L)
        val mergeBudgetBytes = (safeTotalBytes - compressionBudgetBytes).coerceAtLeast(0L)
        val totalItemsCount = items.size

        val executor = Executors.newFixedThreadPool(workerCount) { runnable ->
            Thread(runnable, "zip-compress-worker").apply { isDaemon = true }
        }

        val cancellationHandle = parentJob?.invokeOnCompletion { cause ->
            if (cause != null) {
                cancelled.set(true)
                executor.shutdownNow()
                activeStreams.forEach { stream ->
                    runCatching { stream.close() }
                }
            }
        }

        val backingStoreSupplier = ScatterGatherBackingStoreSupplier {
            if (cancelled.get() || Thread.currentThread().isInterrupted) {
                throw IOException("Compression cancelled")
            }
            val scatterFile = File.createTempFile("scatter_", ".tmp", workDir)
            scatterFiles.add(scatterFile)
            val store = FileBasedScatterGatherBackingStore(scatterFile)
            backingStores.add(store)
            if (cancelled.get()) {
                backingStores.remove(store)
                scatterFiles.remove(scatterFile)
                runCatching { store.close() }
                runCatching { scatterFile.delete() }
                throw IOException("Compression cancelled")
            }
            store
        }

        val zipMethod = if (algorithm == CompressionAlgorithm.STORE) {
            ZipArchiveEntry.STORED
        } else {
            ZipArchiveEntry.DEFLATED
        }
        val effectiveLevel = if (algorithm == CompressionAlgorithm.STORE) {
            0
        } else {
            compressionLevel.coerceIn(1, 9)
        }

        val creator = ParallelScatterZipCreator(executor, backingStoreSupplier, effectiveLevel)

        fun emitCompressionProgress(itemName: String, force: Boolean = false) {
            if (cancelled.get()) return
            val now = System.currentTimeMillis()
            val prev = lastProgressMs.get()
            if (!force && now - prev < 50L) return
            if (!force && !lastProgressMs.compareAndSet(prev, now)) return
            synchronized(progressLock) {
                if (cancelled.get()) return
                val rawDone = processedBytes.get().coerceIn(0L, safeTotalBytes)
                val scaledDone = ((rawDone * compressionBudgetBytes) / safeTotalBytes)
                    .coerceIn(0L, compressionBudgetBytes)
                onProgress(
                    OperationProgress(
                        currentItem = itemName,
                        completedBytes = scaledDone,
                        totalBytes = safeTotalBytes,
                        completedItems = completedItems.get().coerceIn(0, totalItemsCount),
                        totalItems = totalItemsCount
                    )
                )
            }
        }

        try {
            for ((node, relPath) in items) {
                coroutineContext.ensureActive()
                val entryPath = if (node.isDirectory) "${relPath.trimEnd('/')}/" else relPath
                val mtime = node.lastModified.takeIf { it > 0L } ?: System.currentTimeMillis()

                if (node.isDirectory) {
                    val dirEntry = ZipArchiveEntry(entryPath).apply {
                        method = ZipArchiveEntry.STORED
                        size = 0L
                        crc = 0L
                        time = mtime
                    }
                    creator.addArchiveEntry(dirEntry) {
                        if (cancelled.get() || Thread.currentThread().isInterrupted) {
                            throw IOException("Compression cancelled")
                        }
                        completedItems.incrementAndGet()
                        ByteArrayInputStream(ByteArray(0))
                    }
                } else {
                    val fileEntry = ZipArchiveEntry(entryPath).apply {
                        method = zipMethod
                        time = mtime
                    }
                    creator.addArchiveEntry(fileEntry) {
                        if (cancelled.get() || Thread.currentThread().isInterrupted) {
                            throw IOException("Compression cancelled")
                        }
                        val openJob = Job(parentJob)
                        val rawStream = try {
                            runBlocking(openContext + openJob) {
                                vfsManager.openInputStream(node.uri)
                            }
                        } catch (ce: CancellationException) {
                            throw IOException("Compression cancelled", ce)
                        } finally {
                            openJob.complete()
                        }

                        if (cancelled.get()) {
                            runCatching { rawStream.close() }
                            throw IOException("Compression cancelled")
                        }
                        activeStreams.add(rawStream)
                        object : FilterInputStream(rawStream) {
                            override fun read(): Int {
                                if (cancelled.get() || Thread.currentThread().isInterrupted) {
                                    throw IOException("Compression cancelled")
                                }
                                val b = super.read()
                                if (b >= 0) {
                                    processedBytes.addAndGet(1L)
                                    emitCompressionProgress(node.name)
                                }
                                return b
                            }

                            override fun read(b: ByteArray, off: Int, len: Int): Int {
                                if (cancelled.get() || Thread.currentThread().isInterrupted) {
                                    throw IOException("Compression cancelled")
                                }
                                val count = super.read(b, off, len)
                                if (count > 0) {
                                    processedBytes.addAndGet(count.toLong())
                                    emitCompressionProgress(node.name)
                                }
                                return count
                            }

                            override fun close() {
                                activeStreams.remove(rawStream)
                                try {
                                    super.close()
                                } finally {
                                    completedItems.incrementAndGet()
                                }
                            }
                        }
                    }
                }
            }

            coroutineContext.ensureActive()

            val lastItemName = items.lastOrNull()?.first?.name.orEmpty()
            val writtenMergeBytes = AtomicLong(0L)
            val estimatedMergedBytes = AtomicLong(0L)

            val countingOut = object : FilterOutputStream(FileOutputStream(outZipFile)) {
                override fun write(b: Int) {
                    if (cancelled.get()) throw IOException("Compression cancelled")
                    out.write(b)
                    reportMergeProgress(1L)
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    if (cancelled.get()) throw IOException("Compression cancelled")
                    out.write(b, off, len)
                    if (len > 0) {
                        reportMergeProgress(len.toLong())
                    }
                }

                private fun reportMergeProgress(delta: Long) {
                    if (mergeBudgetBytes <= 0L || cancelled.get()) return
                    val merged = writtenMergeBytes.addAndGet(delta)
                    val now = System.currentTimeMillis()
                    val prev = lastProgressMs.get()
                    if (now - prev < 50L || !lastProgressMs.compareAndSet(prev, now)) return

                    var expectedTotal = estimatedMergedBytes.get()
                    if (expectedTotal <= 0L) {
                        val scatterSum = scatterFiles.sumOf { it.length().coerceAtLeast(0L) }
                        expectedTotal = (scatterSum + items.size * 128L).coerceAtLeast(1L)
                        estimatedMergedBytes.compareAndSet(0L, expectedTotal)
                        expectedTotal = estimatedMergedBytes.get()
                    }
                    val mergeRatio = (merged.toDouble() / expectedTotal.toDouble()).coerceIn(0.0, 0.99)
                    val reported = compressionBudgetBytes + (mergeBudgetBytes * mergeRatio).toLong()
                    synchronized(progressLock) {
                        if (cancelled.get()) return
                        onProgress(
                            OperationProgress(
                                currentItem = lastItemName,
                                completedBytes = reported.coerceIn(compressionBudgetBytes, safeTotalBytes),
                                totalBytes = safeTotalBytes,
                                completedItems = totalItemsCount,
                                totalItems = totalItemsCount
                            )
                        )
                    }
                }
            }

            ZipArchiveOutputStream(countingOut).use { zipOut ->
                zipOut.encoding = StandardCharsets.UTF_8.name()
                zipOut.setUseLanguageEncodingFlag(true)
                zipOut.setCreateUnicodeExtraFields(
                    ZipArchiveOutputStream.UnicodeExtraFieldPolicy.NOT_ENCODEABLE
                )
                zipOut.setFallbackToUTF8(true)
                zipOut.setLevel(effectiveLevel)
                zipOut.setMethod(zipMethod)
                creator.writeTo(zipOut)
            }

            coroutineContext.ensureActive()

            onProgress(
                OperationProgress(
                    currentItem = lastItemName,
                    completedBytes = safeTotalBytes,
                    totalBytes = safeTotalBytes,
                    completedItems = totalItemsCount,
                    totalItems = totalItemsCount
                )
            )
        } catch (e: ExecutionException) {
            coroutineContext.ensureActive()
            val cause = e.cause
            if (cause is IOException) throw cause
            throw IOException(cause?.message ?: "Parallel ZIP compression failed", cause ?: e)
        } finally {
            cancellationHandle?.dispose()
            executor.shutdownNow()
            activeStreams.forEach { stream ->
                runCatching { stream.close() }
            }
            runCatching {
                executor.awaitTermination(2, TimeUnit.SECONDS)
            }
            backingStores.forEach { store ->
                runCatching { store.close() }
            }
            scatterFiles.forEach { file ->
                runCatching {
                    if (file.exists()) file.delete()
                }
            }
        }
    }

    private suspend fun compressSingleThreaded(
        outZipFile: File,
        items: List<Pair<dev.cubewhy.freefilemanager.vfs.VfsNode, String>>,
        totalBytes: Long,
        algorithm: CompressionAlgorithm,
        compressionLevel: Int?,
        password: String?,
        vfsManager: VfsManager,
        onProgress: (OperationProgress) -> Unit
    ) {
        var processedBytes = 0L
        var processedItems = 0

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
                when (algorithm) {
                    CompressionAlgorithm.STORE -> add("zip:compression=store")
                    else -> {
                        add("zip:compression=deflate")
                        if (compressionLevel != null) {
                            add("zip:compression-level=$compressionLevel")
                        }
                    }
                }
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
        val PKWARE_SPLIT_PART_REGEX = Regex("""^(.+)\.z(\d{2,})$""", RegexOption.IGNORE_CASE)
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